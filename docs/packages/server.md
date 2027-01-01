# The package `server`

![Clients reach CdbServer over HTTP and PgServer over the PostgreSQL protocol; both use the wire classes and call the database, and writes go through the commit queue](../images/pkg-server-map.svg)

**In one paragraph.** This package puts one open database on the network. `CdbServer` answers HTTP requests, and
`PgServer` speaks the PostgreSQL wire protocol, so that `psql` and the JDBC driver work unchanged. Both decide who may
come in, how much may run at once and how long, then call the same `Cdb` that a Java program calls. `CdbServe`, the
program behind `cdb serve`, starts them; a Java program can do so too, with `CdbServer.start` and `PgServer.start`. The
formats that go over the wire are in [`server.wire`](server-wire.md), and the way from a write's body to the store is
in [`server.ingest`](server-ingest.md).

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| listens, on HTTP or HTTPS and on the PostgreSQL port | which ports and options: `CdbServe` in `dev.marregui.cdb` |
| tells the owner, a reader and a stranger apart: `Secrets`, `Gate`, `Tls` | whether a statement only reads: `Access` in [`server.wire`](server-wire.md) |
| bounds requests, sessions, bodies and time | the numbers: `Limits` in `server.wire`, with their table in [cdb, limits](../cdb.md#9-limits) |
| runs a statement and turns a failure into an HTTP status or an SQLSTATE | the statement itself: `Cdb` in `dev.marregui.cdb` |
| reads a body and says what became of it | parsing rows and committing them: [`server.ingest`](server-ingest.md) |
| calls the writers of answers and sends what they write | bytes and text: `JsonWriter`, `ArrowWriter`, `PgOutput` in `server.wire` |

> **Learn: a bound for every wait.** A shop with one door and no closing time fails in a simple way: a few customers who
> never leave keep everyone else out. A server is the same. Whoever connects and says nothing, sends a letter a minute
> or never reads the answer holds a place that another client needs. The cure is to count the places and put a limit on
> each wait. This package has a count for requests, streams and sessions, a budget for the bytes of bodies, and a time
> for the start of a session, for a query and for an answer that nobody reads.

## 2. How it works

### 2.1 One HTTP request

![A request passes six stages, each of which may refuse it with its own status; a failure after the status went out cuts the connection](../images/pkg-server-request.svg)

`CdbServer.start` makes the JDK's `HttpServer`, or `HttpsServer` when there is a TLS identity, and gives it `Admission`
as its executor. The JDK therefore calls `Admission.execute` for each request. That takes one of the 64 request permits
and starts a virtual thread for the request. With no permit left it throws, and the JDK closes the connection without an
answer. That costs least at the moment the server has least to give.

The JDK sends the head and the body of an answer in two parts. `start` therefore sets
`sun.net.httpserver.nodelay` to `true`, unless the operator gave a value, before it makes the server: without it, Linux
holds the second part back for about 40 ms on a connection that stays open. The JDK reads the property once in a JVM. A
program that made another JDK HTTP server before it embeds cdb must set the property itself.

On the request's own thread the way is a set of wrapped calls:

1. `guarded` lets no `Error` out. The JDK's server would lose its connection to one without closing it. When the heap
   is full, `guarded` waits until there is room again (`awaitHeap`) and then drops the connection.
2. `counted` times the request and gives its status to [`Metrics`](server-wire.md#25-counting). `/ready` and `/metrics`
   are not counted.
3. `handle` asks `CdbServer.admit` for the client's `Role` and calls the endpoint. A failure nobody expected becomes a
   500. The log line then names the path and never the statement, because a statement may hold private values.
4. The endpoint reads its request. `/exec` takes the statement from the address (`answerParameter`), `/query` from the
   body (`answerBody`), and `/arrow` accepts both. A body of a query may have 1 MiB at most.
5. `answer` opens the query's memory account, `QueryMemory.scoped`, which stays open until the last byte is written.
   `answerCounted` checks the role and the row limit.
6. `answerRun` runs the statement and writes the answer. A JSON answer starts when all its rows are found, and goes out
   in chunks as it is formatted. An Arrow stream goes out batch by batch while the query still runs.

**A failure has two forms.** Until the first byte of an answer goes out, a failure is a status and a JSON object with
`error`, and `position` where the statement is at fault. After that byte the status cannot change any more. The server
then throws, so the connection closes without HTTP's last chunk. A client that checks for that chunk can always tell a
cut answer from a whole one.

A JSON answer keeps its rows in memory, so it has a bound of its own (`Limits.MAX_ROWS`). A request that asks for all
rows reads one past that bound, so an answer over it is refused and never silently shortened. An Arrow stream keeps no
rows and has no such bound.

**Arrow streams have places of their own.** A stream lives as long as its client reads, so 16 slow readers would
otherwise take 16 request permits for minutes. `Admission.startStream` gives the request's permit back and takes one of
16 stream permits. When all are taken it waits 250 ms and then answers 503, at once when the server stops. The deadline
differs as well: it ends when a batch is ready and starts again when the client has it. It bounds the time to the *next*
batch, not the whole stream.

### 2.2 One HTTP write

`write` serves `/write` and `ingest` serves `/ingest/<table>`. Both end in `receive` and the private `write` after it:

1. The body takes its size from a budget that all requests share, a `Semaphore` counted in bytes. No room for 5 seconds
   means 503. Then the body is read into memory. For `/write`, a body of at most 1 MiB or of unknown length goes into
   pooled buffers of 256 KiB (`BodyBuffers`) while they last; any other body goes into an array of its own.
2. The whole body is parsed into a `CommitQueue.Body`. Nothing has touched a table yet, so a malformed line 900 leaves
   no trace of lines 1 to 899.
3. With `create=false`, a table that does not exist means 404.
4. `CommitQueue.write` commits the rows, perhaps together with those of other requests, and returns when they are
   visible. With `durable=true` it returns when they are on the disk.
5. The answer is 204. A row that the store refused means 400: the body is parsed once more into a `RefusingAppender`,
   which throws the refusal at that row, and the parser adds the line's number. A durable write that is applied but not
   yet forced is 202, and one whose force failed is 500.

`/ingest/<table>?doc=<column>` can make its table. `makeDocumentTable` runs `CREATE TABLE IF NOT EXISTS`, unless the
request says `create=false`, and then adds the document column if it is missing, both before the body is read. A name
from the address goes into that SQL, so names with a quote or a control character are refused first.

### 2.3 One PostgreSQL session

![A PostgreSQL connection starts with length-only packets, may switch to TLS, gives its secret, and then alternates between ready and skipping](../images/pkg-server-session.svg)

`PgServer.accept` takes a connection, `admit` finds it a place, and `serve` runs a `PgSession` on a thread of its own.
The session has two parts.

**`startup`** reads packets that have a length and a code but no type byte. It answers an SSL request with `S` and puts
TLS around the socket, or with `N`. Bytes that arrived together with the SSL request are refused: they came in clear
text, and someone between client and server could have put them there. `authenticate` asks for a password when the
server has secrets, and `greet` sends the parameters and the key for a later cancel. On a server with TLS a start
without it is refused. The whole start has 10 seconds, however slowly the bytes come.

**`run`** then reads one message at a time and answers it in `message`:

| Message | Method | What it does |
|---|---|---|
| `Q` Query | `query` | splits the text into statements and runs each; the first error stops the rest |
| `P` Parse | `parse` | keeps a statement under a name |
| `B` Bind | `bind` | turns each parameter into an SQL literal and keeps the bound text as a *portal* |
| `D` Describe | `describe` | names the columns and their types; for that it runs the planner with placeholder values |
| `E` Execute | `execute` | runs the portal and sends rows, at most as many as the client asked for |
| `C`, `H`, `S`, `X` | `close`, `flush`, `ready`, end | drops a statement or a portal, sends what is buffered, ends an exchange, ends the session |

An error in one of the messages of the extended protocol sets `skipping`. The client has usually sent the next messages
already, and they rest on the one that failed. The session drops them until the `Sync`, and then both sides agree again.

`Execute` may take a part of the rows, for a driver with a fetch size. The portal keeps its result, and the next
`Execute` goes on where the last one stopped. What it keeps counts in the memory of queries until the last row is sent
or the portal ends.

**There are no transactions.** `BEGIN`, `COMMIT` and `ROLLBACK` are accepted, and each statement applies at once. They
change the letter in `ReadyForQuery`, and they decide how long a portal lives: until `COMMIT` or `ROLLBACK`, or, without
a `BEGIN`, until the `Sync`. A driver with a fetch size therefore works with autocommit off. `PgSql.local` answers them,
`SET` and a few `SHOW` and `SELECT` forms that drivers send, without the engine.

**What one session can hold is bounded.** A message over 64 KiB takes twice its bytes, for itself and its text, from a
budget the sessions share, and waits for them as an HTTP body does for its own (`hasShare`). It holds them until it is
answered, so the budget is apart from that of HTTP: a client slow to read cannot stop the HTTP side. It has 120 s to
arrive. The texts and parameters of the statements and portals it keeps have a limit for the session and one for all
sessions together (`kept`); `DEALLOCATE` and `DISCARD ALL` drop them. A client that takes nothing of its answer for
120 s loses the connection: the session's thread is stuck in the write then, so `PgServer.writeDeadline` looks from
the timer thread, every 30 s, and closes the socket.

**An `Error` ends the session.** A stack or a heap that ran out may have left the session half changed. `broken` tells
the client, if no message is cut in the middle, and the connection closes.

**Cancel** arrives on a second connection, since the first one is busy. `greet` gave the client a process number and a
random key. `PgServer.cancel` finds the session by the number, compares the key, and cancels the `CdbCancel` of the
statement that runs. Four extra places exist for this alone, so a cancel gets in when all 64 sessions are taken.

### 2.4 Who may do what

| Check | Where | Refuses |
|---|---|---|
| a request with an `Origin` header | `CdbServer.admit` | 403: it comes from a web page, and no page is a client of cdb |
| a `Host` that is not this machine, on a loopback address | `CdbServer.admit` | 403: a page could have its own name lead here |
| the secret, as a bearer token or a password | `Secrets.roleOf` | 401, or SQLSTATE 28P01 |
| a changing statement from the read-only role | `Access.readOnly`, called by `answerCounted` and `PgSession.allow` | 403, or 42501 |
| any body for `/write` or `/ingest` from the read-only role | `write`, `ingest` in `CdbServer` | 403 |

`Secrets.load` reads two files of an access folder, and makes them on the first start: 64 hexadecimal digits each,
readable by the owner only. It writes a new secret to a temporary file and then links it to its name, so two servers
that start together end with one secret. It refuses a file that is not exactly a secret, and two equal ones. `roleOf`
compares with both secrets each time and in constant time, so the time of an answer tells nothing. Without an access
folder every client is the owner; `CdbServe` then allows a loopback address only.

`Tls.load` reads `keystore.p12` and its password file from a folder that has its own option. No keystore means no TLS. A
keystore that cannot be used is an error at the start, not a silent fall back to clear text.

### 2.5 Threads and locks

![Each kind of thread the two servers start, how many there are, and what ends the work it does](../images/pkg-server-threads.svg)

An HTTP request has a virtual thread, a PostgreSQL session a platform thread. The timers are platform threads too, so a
deadline fires even when every carrier of virtual threads is busy with queries.

| State | Guarded by |
|---|---|
| the places for requests, streams, sessions and cancels; the bytes of bodies and of large PostgreSQL messages | semaphores |
| a server's running queries (`queries`), and whether it cancels each new one (`stopping`) | the monitor of `queries` |
| who cancelled a query first, its deadline or the stop | an atomic reference, set before the query's cancel |
| the open sockets of `PgServer`, and its `closed` | the monitor of `open` |
| the live sessions, by process number | a `ConcurrentHashMap` |
| a session's `running` statement | a volatile field, read by the thread that brings a cancel |
| since when a session writes, or reads a large message | a volatile time and flag each; the session's thread writes them, the timer thread reads them |
| the rest of a session: statements, portals, buffer | nothing; one thread owns it |

### 2.6 Closing

`CdbServer.close` stops the listener and gives the requests in flight 1 second to answer. Halfway through it cancels the
running queries, and from then on each new one: both are answered 503, `stopping`. Then it closes the connections and
waits up to 5 seconds for the requests' threads. A write still queued then has had no answer: it is committed if its
turn comes before the store closes, else it is lost. An answered write was committed before its answer. `PgServer.close`
closes its listener, cancels its queries, closes the sockets and waits as long. Neither closes the database: whoever
opened it does that, after the servers.

### 2.7 What must stay true

- **No interrupt while a thread is in the store.** An interrupt during a read or a force closes the file's channel, for
  every other thread too. A query ends through its `CdbCancel`. Only a thread that writes to its client may be
  interrupted, and [`ResponseBound`](server-wire.md#24-a-client-that-stops-reading) guards that border.
- **An answer is closed only when it is whole.** Closing the chunked stream writes the last chunk, which says "this was
  all". The code after a failure must not close it.
- **No query falls between its start and a stop.** `watch` looks for a stop and adds the query under one lock; the stop
  sets its flag and cancels what is registered under the same lock. So either the stop sees the query, or the query sees
  the stop.
- **A cancelled query has one cause.** The first of deadline and stop is recorded before the cancel is set. The status,
  the header and the text come from that record, never from the clock.
- **A body is parsed whole before a row is queued.** Else one bad line would leave the lines before it in the table.
- **Statement text stays out of the log.** Log lines name a path or a kind of failure.
- **A place that was taken is given back on every way out**, an `OutOfMemoryError` included. A lost permit is lost until
  the next start.

## 3. The classes

| Class | Role |
|---|---|
| `CdbServer` | The HTTP side: the listener, the seven endpoints, statuses, body budget and close. |
| `Admission` | The executor of the JDK's server: request and stream permits. |
| `CdbServer.Gate` | What a request must show: the secrets, and the `Host` rule. `CdbServer.admit` makes a `Role` of it, or refuses. |
| `CdbServer.Backend` | What the endpoints need of a database. `CdbBackend` gives it from a `Cdb`; tests give their own. |
| `CdbServer.ArrowAnswer` | Takes the pages of a streamed query and sends them as Arrow batches, with the deadline between them. |
| `BodyBuffers` | The pool of 256 KiB buffers for write bodies. |
| `RefusingAppender` | The appender of the second parse, which throws the store's refusal at the refused row. |
| `QueryDeadlines` | One server's running queries and its timer thread: cancels each at its deadline, and those still running half a second into a stop. |
| `Unavailable` | The causes of a `503`, as the header `Cdb-Unavailable` names them. |
| `PgServer` | The PostgreSQL side's listener: places, threads, start-up, idle and write times, cancel by key, close. |
| `PgSession` | One PostgreSQL connection: start-up, messages, statements and portals, errors as SQLSTATE. |
| `Secrets` | The two secrets of an access folder, and the `Role` each one gives. |
| `Tls` | The TLS identity of a folder with a keystore, as an `SSLContext`, or none. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| add an HTTP endpoint | `CdbServer.start` for the context, `Metrics.Endpoint` for its count | `CdbServerTest`, `CdbServerAccessTest` |
| change which status a failure gets | `CdbServer.answerRun`, `CdbServer.write` | `CdbServerLimitsTest`, `QueryMemoryServerTest`, `DurableWriteTest` |
| change how a stream runs or ends | `CdbServer.ArrowAnswer`, `Admission.startStream` | `ArrowServerTest` |
| support another PostgreSQL message or parameter | `PgSession.message`, `PgSession.greet` | `PgProtocolTest`, `PgServerTest` |
| answer another `SET` or `SHOW` of a driver | `PgSql.local` in `server.wire` | `PgServerTest` |
| change an SQLSTATE | `PgSession.refusal`, `PgSession.messages` and the codes at the top of the class | `PgSecurityTest`, `QueryMemoryServerTest` |
| change who gets in | `CdbServer.admit`, `Secrets`, `Tls` | `CdbServerAccessTest`, `SecretsTest`, `TlsTest` |
| change places, deadlines or close | `Admission`, `PgServer.admit`, `QueryDeadlines`, `PgServer.writeDeadline` | `PgCancelSchedulerTest`, `PgCancelCapacityTest`, `PgServerLifecycleTest`, `PgStartupDeadlineTest`, `PgProtocolTest` |
| change what a session may keep | `PgSession.keep`, `PgSession.dropPortals`, `PgSession.hasShare` | `PgProtocolTest`, `QueryMemoryServerTest` |

## Where next

- [`server.wire`](server-wire.md): the formats that both servers read and write.
- [`server.ingest`](server-ingest.md): from a body to a commit.
- [cdb, the three doors](../cdb.md#3-the-three-doors): the endpoints as a client sees them.
- [ADR 0012](../adr/0012-cdb-destructive-sql-explain-and-access.md) and [ADR 0017](../adr/0017-cdb-tls.md): why access
  and TLS are the way they are.
