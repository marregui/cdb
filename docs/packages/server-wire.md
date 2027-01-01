# The package `internal.server.wire`

![The fifteen classes in three groups: what reads a request, what writes an answer, and what bounds and counts them](../images/pkg-server-wire-map.svg)

**In one paragraph.** This package knows the formats that go over the network and nothing of sockets or requests. It
turns the text and parameters of a client into one SQL statement that cdb can run, and rows into JSON, Arrow or
PostgreSQL messages. It also holds what both servers share: the numbers of their limits, the counters behind `/metrics`,
and the question whether a statement only reads. `CdbServer` and `PgSession` in [`server`](server.md) call it, and
[`server.ingest`](server-ingest.md) reads timestamps with its `TimestampTexts`. Of the engine it uses
[`internal.entry`](entry.md): the kind of a statement, the pages of an answer, and the account its buffers count in.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| splits a client's text into statements and puts values in place of `$1` | parsing and planning the statement: `Parser` and `Planner` behind `Cdb` |
| moves an error's position back into the text that the client sent | finding the error: the engine's `CdbException.position()` |
| writes rows as JSON, JSON lines, Arrow and PostgreSQL messages | where the bytes go, and when they are flushed: `CdbServer`, `PgSession` |
| answers what a PostgreSQL driver asks about the session | the state of the session: `PgSession` |
| says whether a statement only reads, and names the roles | who has which role: `Secrets` in `server` |
| holds the limits and the counters | enforcing the limits: the two servers |

> **Learn: text or bytes.** The number 7.25 can go over a wire as the four characters `7.25` or as the eight bytes that
> the processor uses. The text is easy to read and to write by hand, and each side works to convert it. The bytes need
> no conversion, but both sides must agree on every one of them. cdb offers both: JSON for a person or a script, and
> Arrow for a program that wants whole columns. The PostgreSQL protocol leaves the choice to the client, value by value.

## 2. How it works

### 2.1 From a client's text to one statement

![A parameter's literal is longer than its $1, so a position in the bound text is moved back to the client's text through the literal's four numbers](../images/pkg-server-wire-located.svg)

The engine runs a plain text without parameters. A parameter therefore becomes an SQL literal inside the text. This has
a rule and a price.

**The rule: the literal is made here, never by the client.** `PgTypes.literal` turns a PostgreSQL parameter into a
literal by its declared type, and `QueryBody` does so for a member of `params` in a JSON body. A text gets its quotes
doubled, so no value can end its own literal and go on as SQL. `PgSql.bound` puts the literals in place of `$1`, `$2`
and so on. It walks the text and passes over quotes, comments and inline JSON, where a `$1` is only text. A short text
can name one long parameter many times, so `bound` adds up the length first and refuses a text over 16 MiB of
characters before it builds one.

**The price: positions move.** The engine reports an error at a position in the text it saw. `bound` answers a
`Located`: the text to run, the client's own text, where the statement begins in it, and four numbers for each literal.
`Located.offset` walks these numbers and gives the position in the client's text. It counts code points there, as
PostgreSQL does. A position inside a literal becomes that of its `$n`.

`PgSql.statements` uses the same record for a text with several statements. It splits at each `;` outside quotes,
comments and inline JSON, and each part knows its start.

`QueryBody.parse` accepts a plain text, or a JSON object with `sql` and `params`. It refuses an unknown member, one that
appears twice, and more parameters than the statement has places. A typo is thus an error and not a silent default.

`PgSql.local` answers what a driver sends at the start or around its work and what cdb has no table for: `SET`, `BEGIN`,
`COMMIT`, `DEALLOCATE`, `DISCARD`, `SHOW` of a parameter, `SELECT version()`. The result is a `Local` with a command tag, perhaps one
row, and perhaps a change to the session, such as a new `cdb.max_lag_ms`.

### 2.2 Rows out, as text

`JsonWriter` takes an [`Answer`](entry.md): the rows, and what kind of statement gave them. It reads them with
`CdbResult.Reader`, which finds a row's page once for all its values.

It appends to a `StringBuilder` and hands it on after 8,192 characters. It never holds a large answer whole.
`result` writes the form that `/exec` has: the query, the columns, the rows in `dataset`, the count. `lines` writes a
first line with the query and the columns, then one line with an array for each row. A number that JSON cannot say, such
as an infinite one, becomes `null`. `dateTime` works a date out with whole numbers instead of `java.time`, since most
rows have a time.

`PgTypes` and `PgOutput` do the same for PostgreSQL.

![The 23 bytes of a PostgreSQL DataRow for the values 42, NULL and ab, and the length that PgOutput fills in when the message ends](../images/pkg-server-wire-message.svg)

Every message starts with its length, which is known only at its end. `PgOutput.begin` leaves four bytes free, and `end`
fills them in. A message that was begun and never ended is dropped by the next `begin`, so a row that fails halfway
leaves no trace on the wire.

`PgOutput` writes to the client in pieces of 16 KiB and notes when each one starts. `stalledNanos` tells from that how
long the client has taken nothing, and `PgServer` closes the connection of one that takes nothing for too long.

`PgTypes.value` writes one value in the format that the client chose for its column. Text is the default. Binary has a
trap: PostgreSQL counts microseconds from the year 2000 and cdb from 1970, so `PgTypes` moves each binary timestamp. The
number that names a type to a driver, its *OID*, comes from `PgTypes.oid`.

### 2.3 Rows out, as Arrow

![An Arrow stream is a schema message, record batches and an end mark; a batch's body holds each column's validity, offsets and values, padded to eight bytes](../images/pkg-server-wire-arrow.svg)

`ArrowWriter` writes the Arrow stream format itself, without a library. `batch(page, from)` writes one record batch and
answers the next row to write. The caller calls it until all rows of the page are out. The first call also writes the
schema, before its batch. When the client asked for dictionaries, the first batch decides which `SYMBOL` columns get
one. Each call then writes a dictionary message for each of them, before its record batch: it holds the texts of that
batch alone and replaces the one before. `end` writes the mark.

It fills the buffers a column at a time. Numbers and times are copied as one block, and a `SYMBOL`'s text is encoded at
its first row and copied from there for the next ones (`EncodedSymbols`).

A batch ends once its buffers hold 1 MiB, so a page of long texts becomes several batches. Only a single row longer than
that goes out as one large piece, so the server's buffers stay small too. They are counted in the query's memory
(`AnswerMemory.hold`). Where a batch ends can only be told row by row. So when the columns turn out to fill it, the
batch is started again a row at a time, and those after it start that way until a page fits in one batch. When all
buffers together have grown past 2 MiB, they are let go before the next batch or the new start.

A column is up to four buffers, one after the other:

- *validity*: one bit a row, 1 for a value. It is empty when the batch has no `NULL` in the column.
- *offsets*: for a text, an array or a `BINARY`, where each row's part begins, one number more than there are rows.
- *validity of elements*: for an array only.
- *data*: the values themselves, little-endian, as most processors keep them. The bytes of a UUID are in reading order.

The metadata in front of a batch is a *FlatBuffer*, a format in which a table points to its parts by distance.
`FlatBuffer` builds it from its last byte to its first. A part must exist before something can point to it, so in this
order one pass is enough. Its positions count from the end, as they then stay right while the buffer grows at the front.

### 2.4 A client that stops reading

![The bound runs while the thread writes to its client and is off while it reads the store; a timer that fires for a turn that has ended does nothing](../images/pkg-server-wire-bound.svg)

A thread that writes to a client who reads nothing waits in the socket. The JDK's server has a timeout for this,
`maxRspTime`, but it starts at the request's last byte and so counts the query too. cdb leaves it unset, and
`ResponseBound` bounds the writing alone: `start` sets a timer, `end` stops it, and the timer interrupts the thread,
which closes the socket. The same interrupt during a read of the store would close a file for all its readers. So the
timer must hit a write or nothing.

Each `start` begins a new *turn*, and the timer carries the number of its turn. `expire` compares it under the object's
lock. When the turn has ended, it does nothing. When the interrupt was sent just before `end`, `end` clears it. After
`end` returns, no interrupt of the bound can reach the thread.

### 2.5 Counting

`Metrics` counts HTTP requests by endpoint and status and PostgreSQL statements by SQLSTATE, each with a histogram of
ten bounds between one millisecond and one minute. The counters are `LongAdder`s, so threads do not wait for one
another. `text` writes them for Prometheus, together with the health of the store. An answer that broke off after its
status went out counts as `cut`, not as the 200 it began with. The statuses worth an alarm, such as 408, 503 or `53200`,
are there with 0 from the start, because an alarm on a series that does not exist yet misses its first event.

### 2.6 Reading or changing

`Access.readOnly` asks for the [`StatementKind`](entry.md#22-what-ran), which the engine's own parser tells, and says yes
to a query, `SHOW` and `EXPLAIN`. It
does not look at the first word, since `WITH` may begin either kind. A text that does not parse counts as reading: it
changes nothing, and the engine then answers with the proper error.

`Limits.deadlineMillis` makes one exception: a `BACKUP` has no deadline, since it may rightly take longer than any
query.

### 2.7 Threads and what must stay true

`Metrics` is shared by all threads. `ResponseBound` is shared by a request's thread and the timer. Every other object
here belongs to one thread, and most of the classes have only static methods.

- **No value reaches the SQL text except as a literal made here.** It is what keeps a parameter from being read as SQL.
- **Quotes, comments and inline JSON are skipped in the same way** by `statements`, `parameterCount` and `bound`. If
  they differed, the count of parameters and the places they go to would not fit.
- **An unfinished PostgreSQL message is never sent.** `end` sends after it has closed its message, and `begin` drops
  one that was never ended. `flush` sends all that is buffered, so a caller calls it between messages only.
- **Every Arrow buffer starts at a multiple of eight**, and the metadata's length is one too. The Arrow format asks for
  it.
- **A cut stream has no end mark.** `ArrowWriter.end` runs only after the last batch.

## 3. The classes

| Class | Role |
|---|---|
| `Access` | Whether a statement only reads, by parsing it. |
| `Role` | What a client may do: nothing, read, or everything. |
| `Limits` | The numbers that bound both servers, and the deadline of one statement. |
| `ReadLag` | Reads `max_lag_ms` from a parameter or a `SET`: how old a query's view may be. |
| `QueryBody` | The body of `/query` and `/arrow`: a text, or `sql` with `params`. |
| `PgSql` | Work on SQL text without running it: split, count and bind parameters, answer session statements. |
| `PgSql.Located` | A statement to run and the way back from its positions to the client's text. |
| `PgSql.Local` | The answer to a statement that never reaches the engine. |
| `PgTypes` | PostgreSQL's view of cdb's types: OIDs, values as text or binary, parameters as literals. |
| `TimestampTexts` | The timestamp texts of clients, to the microsecond and the nanosecond. |
| `ParameterTexts` | The parameters of one Bind, and which text constants are a `BINARY`'s own bytes: a parameter without a type is decided by its place. |
| `PgOutput` | The buffer of PostgreSQL messages, with their lengths, their sending and how long a client has taken nothing. |
| `JsonWriter` | Answers and errors of the HTTP endpoints as JSON or JSON lines. |
| `ArrowWriter` | Answers of `/arrow` as an Arrow stream: schema, then each batch after its dictionaries, end mark. |
| `FlatBuffer` | The metadata of the Arrow messages, built from back to front. Only `ArrowWriter` uses it. |
| `ResponseBound` | Ends a write to an HTTP client that does not read. |
| `Metrics` | The counters of both servers and the text of `/metrics`. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| send a new column type to clients | `PgTypes.oid` and `value`, `JsonWriter`, `ArrowWriter` | `PgValueTest`, `JsonWriterTest`, `ArrowWriterTest`, `PgTypesInformationSchemaTest` |
| accept a new type of parameter | `PgTypes.literal`, `PgTypes.placeholder`, `QueryBody` | `PgServerTest`, `HttpQueryIngestTest` |
| answer another statement of a driver | `PgSql.local` | `PgSqlVersionTest`, `PgServerTest` |
| fix the position of an error | `PgSql.Located.offset` | `PgErrorPositionTest` |
| change the size of Arrow batches | `SPLIT_BYTES` in `ArrowWriter` | `ArrowWriterTest`: long texts, long arrays, many columns |
| make a statement count as a change or as a read | `Access.readOnly` | `AccessTest`, `CdbServerAccessTest` |
| count something new | `Metrics`, and the place that sees the event | `MetricsTest`, `ReadyMetricsTest`, `PgMetricsTest` |
| change a limit | `Limits`, and its row in the [table of limits](../cdb.md#9-limits) | `CdbServerLimitsTest` |

## Where next

- [`server`](server.md): the two servers that call these classes.
- [`server.ingest`](server-ingest.md): rows on their way in.
- [cdb, Arrow streams](../cdb.md#36-arrow-rows-as-an-arrow-stream) and [cdb from Python](../python.md): the reader's end
  of a stream.
- [ADR 0028](../adr/0028-cdb-arrow-stream.md): why cdb writes Arrow itself.
