# cdb: a time-series database

![cdb: clients reach three doors or call the library, and the data lives in one folder of column files](images/cdb-overview.svg)

## In one paragraph

cdb is a small database for data that arrives with a timestamp: measurements, events, a log of what happened when.
It stores each table in time partitions with one file per column. On a table partitioned by day, a question about
Tuesday can skip the other days' files. Run it as a server with HTTP and PostgreSQL wire endpoints, or open it as
a Java library inside your program. Both modes run from one jar that needs only a JDK.

This page is the user's guide: when to use cdb, how to run it, how to reach it, how it keeps your data, and where
its edges are. The SQL language has its own page, [cdb SQL](cdb-sql.md). The engine's internals are in
[the cdb module](modules/cdb.md).

## 1. When to use it

Whether cdb fits your data, and when to pick another database: [When it fits](../README.md#when-it-fits). The
types a column can have: [cdb's column types](types.md).

Why cdb exists: [the record of its start](adr/0001-cdb-comandos-own-database.md).

## 2. Run it

cdb is one engine. You run it as a server, or you embed it in a Java program. Either way it owns one folder, the
data root, and only one process holds a folder at a time.

![Two ways to run cdb: a server of your own, or a library inside a program; comando is one such program](images/cdb-run.svg)

### 2.1 Get cdb

cdb needs Java 25 and nothing else. Each release on [GitHub](https://github.com/marregui/cdb/releases) carries one
jar, `cdb-<version>.jar`, and a file `SHA256SUMS`. Check the download before you run it:

```sh
shasum -a 256 -c SHA256SUMS
```

To build the jar yourself, run `./gradlew shadowJar` in the repository. It lands in `build/libs/`, named
`cdb-0.0.0-SNAPSHOT.jar` unless you pass `-Pversion=<version>`. Other Gradle tasks are in
[developing cdb](development.md#2-gradle-tasks).

This guide describes the `main` branch. A release is cut from it now and then, so a feature described here can be
missing from the latest release until the next one; build from `main` to have all of them.

With [Homebrew](https://brew.sh), on macOS or Linux, the repository is a tap. The formula installs the latest
release's jar, Java 25 and a command, `cdb-server`, which takes the arguments of
[`CdbServe`](#22-a-server-of-your-own):

```sh
brew tap marregui/cdb https://github.com/marregui/cdb
brew install marregui/cdb/cdb-server
cdb-server ~/data/lab 9000 --pg-port 8812 --auth-dir ~/data/lab-secrets
```

Or let Homebrew keep it running, from login to logout, with `brew services start cdb-server`. The service listens
on `127.0.0.1`, ports `9000` and `8812`. Its data is in `$(brew --prefix)/var/cdb/db`, its secrets in
`$(brew --prefix)/var/cdb/auth` and its log in `$(brew --prefix)/var/log/cdb-server.log`. Java options go in the
variable `JDK_JAVA_OPTIONS`, such as `JDK_JAVA_OPTIONS=-Xmx2g`. Homebrew's own formula `cdb` is another program.

Each release is also a container image for Intel and ARM machines, `ghcr.io/marregui/cdb:<version>`; the tag `latest`
is the newest release. The image runs `CdbServe` on `/data/db`, HTTP on port `9000` and the PostgreSQL wire on
`8812`, bound to all addresses inside the container, with the secrets in `/data/auth`
([§4](#4-access-two-secrets)). Its Java runtime holds only the modules the jar needs, on a distroless base with no
shell, as user `65532`. Mount a folder at `/data` and map the ports to loopback:

```sh
mkdir -p cdb-data
docker run -d --name cdb --stop-timeout 80 --user "$(id -u):$(id -g)" -p 127.0.0.1:9000:9000 \
  -p 127.0.0.1:8812:8812 -v "$PWD/cdb-data:/data" ghcr.io/marregui/cdb:latest
```

To run what is on `main`, build the image from a clone with `docker build -t cdb .` and name `cdb` instead. A service
should name a version rather than `latest`, so that an upgrade happens when you decide it.

The owner secret is then in `cdb-data/auth/secret`. Arguments after the image name are added to the server's
options ([§2.2](#22-a-server-of-your-own)), such as `--query-threads 4`; `--auth-dir` is always set, as
`CdbServe` refuses a non-loopback address without it. So is `--tls-dir /data/tls`: a keystore put in
`cdb-data/tls` turns TLS on at the next start ([§4.1](#41-tls)). `--stop-timeout` gives cdb the time a stop can
take ([§2.2](#22-a-server-of-your-own)); Docker's own default is 10 s.

### 2.2 A server of your own

`CdbServe` serves one folder. The jar has no main class of its own, so you name it:

```sh
java --enable-native-access=ALL-UNNAMED -cp cdb-<version>.jar dev.marregui.cdb.CdbServe ~/data/lab 9000 \
  --pg-port 8812 --auth-dir ~/data/lab-secrets
```

It creates the folder when it is missing, and prints one line when it is ready:

```text
cdb serving [root=/Users/you/data/lab, address=127.0.0.1, port=9000, pgPort=8812, auth=true, tls=false]
```

Stop it with Ctrl+C or a `TERM` signal. cdb ends its connections, writes the tables' checkpoints and exits. That
is quick on an idle server and can take up to 75 s on a busy one, so give a service manager or a container at
least 80 s before it kills the process. A kill loses no answered write; the next start replays the log, and takes
longer for it.

The examples on this page use ports `9000` and `8812`. When another process already holds one of them, such as
comando's machine cdb ([§10](#10-cdb-inside-comando)), choose free ports and use them in the examples too.

| Option | What it sets | Default |
|---|---|---|
| `<root> <port>` | the data folder and the HTTP port | required |
| `--pg-port N` | adds the PostgreSQL wire on port `N` | no PostgreSQL wire |
| `--bind ADDR` | the address both listeners bind | `127.0.0.1` |
| `--auth-dir DIR` | the folder that holds the two secrets ([§4](#4-access-two-secrets)) | none: every client is the owner |
| `--tls-dir DIR` | the folder of the TLS identity; with a keystore in it, both doors require TLS ([§4.1](#41-tls)) | none: plain |
| `--storage-limit SIZE` | the most disk the data root may take, in bytes or with `K`, `M`, `G` or `T` (powers of 1024) ([§7.6](#76-disk-space)) | none |
| `--files-dir DIR` | the folder `read_parquet` and `read_csv` read files from ([§4.2](#42-the-files-folder)) | none: both are refused |
| `--log-force-ms N` | how long an answered write may wait for the disk ([§6](#6-how-a-write-becomes-durable)) | `0`: never |
| `--read-max-lag-ms N` | how stale a read may be ([§6](#6-how-a-write-becomes-durable)) | `0`: never |
| `--query-threads N` | workers that run parts of a query in parallel; `0` runs each query on its caller's thread | cores − 1 |
| `--query-memory SIZE` | the memory all running queries may hold together, written as `--storage-limit` is ([§9.1](#91-query-memory)) | half the Java heap |
| `--restore <backup> <root>` | restores a backup and exits ([§7.5](#75-restore)) | |

A negative `--log-force-ms`, `--read-max-lag-ms` or `--query-threads` is refused before anything opens.

`CdbServe` refuses to listen beyond your own machine without secrets. `--bind 0.0.0.0` with no `--auth-dir` prints
`refuse to bind a non-loopback address without --auth-dir [bind=0.0.0.0]` and exits with status 2.

From a clone of the repository, `./gradlew serve` starts the same server from the sources:

```sh
./gradlew serve -Proot=$HOME/data/lab -Pport=9100 -PpgPort=8813
```

| Property | Passes | Default |
|---|---|---|
| `-Proot` | the data root | `~/.comando/cdb` |
| `-Pport` | the HTTP port | `9100` |
| `-PpgPort` | `--pg-port` | no PostgreSQL wire |
| `-Pbind` | `--bind` | `127.0.0.1` |

The task passes no `--auth-dir`, so it serves every client as the owner, and only on a loopback address.

The default root, `~/.comando/cdb`, is the folder comando opens for a connection whose host is `cdb`
([§10](#10-cdb-inside-comando)). To follow the examples on this page, pass a root of its own with `-Proot`, as
above.

### 2.3 Inside your program

The same engine is a library. Put the jar on your classpath and open a folder with `dev.marregui.cdb.Cdb`. There is
no server and no port: your code calls the engine directly. A program may use the packages `dev.marregui.cdb` and
`dev.marregui.cdb.server`; `dev.marregui.cdb.internal` can change in any release.

A program that keeps no Parquet partition can take `cdb-engine-<version>.jar` instead, about 1 MB with no library to
bring: `DETACH PARTITION … TO PARQUET` is then refused, and so are `read_parquet`, attaching a Parquet partition and
backing up a store that holds one. The runnable jar carries the libraries cdb reads and writes
Parquet with; which of them keep their own package names is in
[cdb internals §7](modules/cdb.md#7-dependencies-allowed). Start the JVM with `--enable-native-access=ALL-UNNAMED`:
without it, JDK 25 prints a warning the first time a statement reads or writes Parquet, because the bundled Hadoop
code tries to load its native library. JDK 25 also warns about `sun.misc.Unsafe` the first time `read_parquet` reads a
Snappy or Zstandard file; `--sun-misc-unsafe-memory-access=allow` silences it.

```java
try (Cdb cdb = Cdb.open(Path.of("/Users/you/data/lab"))) {
    cdb.run("CREATE TABLE rooms (ts TIMESTAMP, room SYMBOL, temperature DOUBLE)"
            + " TIMESTAMP(ts) PARTITION BY DAY");
    CdbResult result = cdb.run("SELECT room, avg(temperature) FROM rooms", 100);
    for (int row = 0; row < result.rowCount(); row++) {
        System.out.println(result.getText(row, 0) + " " + result.getDouble(row, 1));
    }
}
```

| `Cdb` method | Does |
|---|---|
| `open(root)`, `open(root, new CdbOptions(logForceMillis))` | opens the data root, creating the folder when it is missing; the second form is `--log-force-ms` |
| `open(root, new CdbOptions(logForceMillis, storageLimitBytes, filesDir))` | the same with a storage limit (`0` for none) and the files folder (`null` for none), as `--storage-limit` and `--files-dir` |
| `run(sql)`, `run(sql, maxRows)` | runs one statement; a query keeps at most `maxRows` rows when it is positive |
| `run(sql, offset, maxRows, cancel)` | skips the first `offset` query rows and checks `CdbCancel` during query execution, including a change's source queries |
| `run(sql, maxRows, maxLagMillis)`, `run(sql, maxRows, maxLagMillis, cancel)` | lets this query's reads lag by up to `maxLagMillis` ms |
| `readMaxLagMillis(ms)` | the default lag of every read, as `--read-max-lag-ms` |
| `stream(sql, offset, maxRows, cancel, batches)` | hands a query's rows to `batches` page by page, as they are found, and keeps none; refuses a statement that changes the store |
| `describe(sql)` | the columns `sql` would answer, without running it |
| `explain(sql)` | the plan as text, as `EXPLAIN` answers it |
| `appender()` | a line-protocol writer: `table(…)`, `symbol(…)`, then `stringColumn`, `longColumn`, `doubleColumn`, `booleanColumn` or `timestampColumn(name, value)`, `at(micros)`, then `flush()`; `awaitDurable(timeoutMillis)` waits until the flushed rows are on the disk, and answers false when the time runs out |
| `tables()` | the tables' names, sorted |
| `health()` | a `CdbHealth`: suspended tables, the logs' backlog, free space and refusals, without measuring the data root ([§8.2](#82-metrics-get-metrics)) |
| `close()` | checkpoints every table and lets the folder go |

Use `timestampNanosColumn(name, nanos)` for a nanosecond field and `atNanos(nanos)` for the designated
timestamp. If the table is missing, `atNanos` creates it with a nanosecond designated timestamp. On an existing
nanosecond table, `at(micros)` scales the supplied microseconds exactly.

Use `uuidColumn(name, uuid)` for a `java.util.UUID`, or `uuidColumn(name, high, low)` to give its two 64-bit halves
without making an object. Both add a `UUID` column when the table lacks one.

Use `doubleArrayColumn(name, values)` for a `double[]` and `longArrayColumn(name, values)` for a `long[]`. Both add the
column, `DOUBLE[]` or `LONG[]`, when the table lacks it, and copy the values before they return.
`binaryColumn(name, bytes)` does the same for a `byte[]` and a `BINARY` column.

A change that throws `CommitInDoubtException` is written, but the disk did not confirm it. Look at the table before you repeat it: a
repeat can double the rows. The exception can also be the cause of another `CdbException`.

A SQL change waiting for a table's writer lease checks for cancellation before taking the lease. An INSERT checks
while reading its sources and immediately before starting its commit.
If a check stops it, all staged rows are discarded. UPDATE and DELETE check cancellation while running their
IN subqueries, before rewriting the target table, and within a `LIKE` over long texts. A commit already in progress runs to its normal outcome.
If a committed INSERT is waiting for its durable write, it reports the outcome of that wait even if a cancel arrives.

A `CdbResult` gives `columnCount()`, `columnName(c)`, `type(c)`, `rowCount()`, `updateCount()` (the statement's
change count or `-1` for a query), `truncated()`, and the values through `isNull`, `getLong`, `getDouble`, `getBoolean`,
`getText` and `getUuid`. `getUuidHigh` and `getUuidLow` answer a UUID's halves without making an object.
`getDoubleArray`, `getLongArray` and `getBinary` answer a new array, or `null` for a `NULL`. `getBoolean` answers
`false` for one, so ask `isNull` first where the difference matters.
A statement cdb refuses throws `CdbException`; its `position()` is the offset in the SQL text, or `-1`.
`Cdb` is safe to share between threads: any number of queries run at once, and one writer at a time changes a table.

Embedded, nothing bounds a query's time or its rows unless you do: the deadline and the result limit of
[§9](#9-limits) belong to the two network doors. A program can open those doors itself, with
`dev.marregui.cdb.server.CdbServer.start(cdb, address, secrets)` and `PgServer.start(cdb, address, secrets)`, as
`CdbServe` does.

> **Learn: an embedded database or a server.** A database server is a program of its own: your program sends it
> questions over a network connection and waits for answers. An embedded database is a library: it runs inside your
> program, and a question is a method call. Embedded saves the trip and the setup, and it dies with your program.
> A server lets many programs, on many machines, share one copy of the data. cdb is both: `Cdb` is the library, and
> `CdbServe` is a small program that wraps it in HTTP and the PostgreSQL wire.

## 3. The three doors

cdb listens on HTTP and on the PostgreSQL wire. There is no line-protocol TCP port: rows go in over HTTP.

| Door | You send | You get | Made for |
|---|---|---|---|
| `GET /exec` | one SQL statement in the URL | JSON | scripts, `curl`, dashboards |
| `POST /write` | rows, one per line | status `204` | fast ingestion |
| PostgreSQL wire | SQL, as a PostgreSQL client | rows | pgjdbc, Grafana, `psql`, SQL tools |
| `POST /query` | SQL in the body, with parameters | JSON, or JSON lines | programs, gateways, JSON documents ([§3.4](#34-post-query-sql-in-the-body)) |
| `GET /arrow`, `POST /arrow` | a query, in the URL or in the body | an Arrow stream, sent as the rows are found | notebooks, DataFrames, large results ([§3.6](#36-arrow-rows-as-an-arrow-stream)) |
| `GET /ready`, `GET /metrics` | nothing | the server's state | probes and Prometheus ([§8](#8-watch-it)) |
| `POST /ingest/<table>` | one JSON object per line | status `204` | gateways and programs that speak JSON ([§3.5](#35-post-ingesttable-json-lines-in)) |

The examples below talk to the server started in [§2.2](#22-a-server-of-your-own). They read the owner secret
first:

```sh
SECRET=$(cat ~/data/lab-secrets/secret)
```

### 3.1 `GET /exec`: SQL in, JSON out

```sh
curl -G http://127.0.0.1:9000/exec -H "Authorization: Bearer $SECRET" \
  --data-urlencode "query=CREATE TABLE rooms (ts TIMESTAMP, room SYMBOL, temperature DOUBLE)
                          TIMESTAMP(ts) PARTITION BY DAY TTL 1 WEEK DEDUP UPSERT KEYS(ts, room)"
```

```json
{"ddl":"OK"}
```

A query answers with its columns, its rows and a count:

```json
{"query":"SELECT * FROM rooms",
 "columns":[{"name":"ts","type":"TIMESTAMP"},{"name":"room","type":"SYMBOL"},{"name":"temperature","type":"DOUBLE"}],
 "timestamp":0,
 "dataset":[["2026-11-18T21:06:40.000000Z","kitchen",21.5],
            ["2026-11-18T22:06:40.000000Z","attic",17.25],
            ["2026-11-19T21:06:40.000000Z","kitchen",22.0]],
 "count":3}
```

`timestamp` is the position of the table's time column, or `-1` when the result has none.

An [array column](cdb-sql.md#array-columns) answers a JSON array of numbers. `SELECT ARRAY[0.5, NULL, 2.5] AS wave`:

```json
{"query":"SELECT ARRAY[0.5, NULL, 2.5] AS wave",
 "columns":[{"name":"wave","type":"DOUBLE[]"}],
 "timestamp":-1,
 "dataset":[[[0.5,null,2.5]]],
 "count":1}
```

An empty array is `[]` and a `NULL` array `null`. JSON has no infinity, so an infinite element is `null` too, as an
infinite `DOUBLE` is.

| What you send | What comes back |
|---|---|
| a query | `columns`, `dataset`, `count` |
| `CREATE TABLE` | `{"ddl":"OK"}` |
| any other change: `INSERT`, `UPDATE`, `DELETE`, `ALTER`, `TRUNCATE`, `DROP`, `BACKUP` | `{"dml":"OK","updated":n}` |
| a statement cdb refuses | status `400` and `{"query":…,"error":…,"position":…}` |

| Parameter | Meaning |
|---|---|
| `query` | the statement |
| `limit=n` | at most `n` rows |
| `limit=lo,hi` | rows `lo` to `hi`, counted from 1 |
| `max_lag_ms=n` | this read may miss writes younger than `n` ms ([§6](#6-how-a-write-becomes-durable)) |

An error names what is wrong and where. `SELECT nope FROM rooms` answers
`"error":"cannot find column [column=nope]","position":7`.
Malformed UTF-8 in the decoded query is refused with HTTP `400` and `invalid UTF-8 [offset=N]`.

### 3.2 `POST /write`: rows in, as line protocol

Each line is one row: the table, its tags, its fields, its time.

```sh
curl -X POST "http://127.0.0.1:9000/write?precision=s" -H "Authorization: Bearer $SECRET" \
  --data-binary 'rooms,room=kitchen temperature=21.5 1795036000
rooms,room=attic temperature=17.25 1795039600
rooms,room=kitchen temperature=22 1795122400'
```

| Part of a line | Example | Becomes |
|---|---|---|
| table | `rooms` | the table; cdb creates it when it is missing |
| tag | `room=kitchen` | a `SYMBOL` column; into an existing `UUID` column, as for a text field |
| field, whole number | `count=3i` | `LONG` |
| field, number | `temperature=21.5` | `DOUBLE` |
| field, text | `note="door open"` | `VARCHAR`; into an existing `JSON` or `UUID` column, the text must be JSON or a UUID, and into an existing `BINARY` column the bytes as base64 with its padding, or the line is refused. cdb never makes a `UUID` or `BINARY` column from a line |
| field, true or false | `ok=t` | `BOOLEAN` |
| field, time | `seen=1795036000000000t` | `TIMESTAMP`, in microseconds |
| field, time | `seen=1795036000000000123n` | `TIMESTAMP_NS`, in nanoseconds |
| field, array of numbers | `wave=[0.5,-1.5,null]` | `DOUBLE[]` |
| field, array of whole numbers | `counts=[1i,2i,null]` | `LONG[]`; into an existing `DOUBLE[]` column, each becomes a `DOUBLE` |
| trailing number | `1795036000` | the row's time |

| Parameter | Meaning |
|---|---|
| `precision` | the unit of the trailing time: `n` nanoseconds (the default), `u` microseconds, `ms`, `s` |
| `durable=true` | wait for durability confirmation before returning `204` |
| `create=false` | refuse, with 404 and no row written, a body with a row for a table that does not exist, rather than make the table by day with no TTL; a writer whose table has its own DDL makes it and sends the body again |

An array has no spaces inside, and its elements are of one kind, all with `i` or all without:

```sh
curl -X POST "http://127.0.0.1:9000/write?precision=s" -H "Authorization: Bearer $SECRET" \
  --data-binary 'spectra,motor=motor-7 wave=[0.5,-1.5,null],counts=[1i,2i,null] 1795036000'
```

`[]` and an array of only `null` go into a column of either type, and make a `DOUBLE[]` column when it is missing. An
infinite element is a number too large for a `DOUBLE`, such as `1e999`. cdb reads the text form alone: a client that
writes arrays in the line protocol's binary form is refused with a message that names the text form.

A table that cdb creates this way gets a time column named `timestamp` and `PARTITION BY DAY`. An explicit
`precision=n` gives each new table in the request a `TIMESTAMP_NS` designation. With no explicit precision or
with another unit, cdb creates a `TIMESTAMP` designation. For an existing table, cdb converts the trailing time
to the unit of its designated column.

For a durable write, `202` with `wrote rows, not yet durable` means the durability wait expired or was interrupted.
A `500` with `commit in doubt` means the force failed. The error gives the cause, which might be a log force
failure or a directory force failure after checkpoint replacement. Both bodies include `"written": true` and
`"durable": false`, with the same text in `error` and `message`. The rows have committed and may still be waiting
for the applier.

Check the outcome with a fresh read before retrying. Deduplication prevents duplicates only if the retry
supplies the same values for every deduplication key, including an explicit timestamp. A `503` that refuses
the body budget occurs before the body is admitted.
For both timestamp types, cdb returns HTTP `400` if a line gives a trailing time and a field named after the
designated column. Without a trailing time, a field of the designated type (`t` for `TIMESTAMP`, `n` for
`TIMESTAMP_NS`) supplies the row time. A field of another type with that name is refused. When the line supplies
neither, cdb uses the arrival time. Embedded `at` and `atNanos` always supply the row time and raise
`CdbException` if a field has the designated column's name.
On `TIMESTAMP_NS` columns, a trailing time in nanoseconds or a field with suffix `n` keeps all digits.
Microsecond field values with suffix `t` scale exactly to nanoseconds when the field's column is `TIMESTAMP_NS`.
Into a `TIMESTAMP` column, an `n` field, or the nanoseconds given to `atNanos`, floors to whole microseconds.
A new field in an accepted row adds a column. A refused row leaves the schema of an existing table as it was.
A line with a field or tag named after a [generated column](json.md#3-keep-a-value-of-a-document-in-its-own-column) is
refused.

For JSON column declarations and writes through either HTTP endpoint, see
[JSON in cdb](json.md#1-create-a-column-and-write-a-document).

cdb reads the whole body before it writes anything. One malformed line refuses the body with status `400`, and
nothing is written. Malformed UTF-8 is a line error too. A body whose only line is
`rooms,room=a temperature=warm` gets:

```json
{"code":"invalid","message":"could not parse field value [line=1, offset=25]","line":1}
```

Bodies that arrive together for one table share one commit, so many small writers cost one trip to the disk. A body
that spans several tables commits table by table.

### 3.3 The PostgreSQL wire

cdb implements PostgreSQL's wire protocol 3.0 for clients such as `psql` and pgjdbc. Use the port you set with
`--pg-port`.

| Setting | Value |
|---|---|
| host, port | the `--bind` address and the `--pg-port` you started cdb with |
| user, database | any name; cdb ignores both |
| password | the owner secret or the read-only secret |
| TLS | configured with `--tls-dir`. When an identity is loaded, cdb requires TLS for normal startup |

Without a TLS identity, connect in plaintext:

```sh
PGPASSWORD=$SECRET psql "host=127.0.0.1 port=8812 user=admin dbname=cdb sslmode=disable"
```

```text
jdbc:postgresql://127.0.0.1:8812/cdb
```

Simple queries, prepared statements with `$1` parameters and query cancellation all work. There are no
transactions: each statement applies when it runs, and `BEGIN`, `COMMIT` and `ROLLBACK` change no data. A result that a
client fetches in parts can be fetched until the `COMMIT` or `ROLLBACK`; in Java, set a fetch size with autocommit off.
A `JSON` column is described as PostgreSQL's `json` (type OID 114), so a client shows it as JSON; its values are their text.
A `TIMESTAMP_NS` column uses PostgreSQL's `timestamp` (type OID 1114). Text results carry nine fractional digits.
Binary results floor to whole microseconds, and a bound PostgreSQL timestamp on insert scales from microseconds.
A `UUID` column is PostgreSQL's `uuid` (type OID 2950), in results and as a parameter, as text or as 16 bytes.
A `BINARY` column is its `bytea` (type OID 17), as the text `\x01ff` or as the bytes themselves. pgjdbc's `setBytes`
and `getBytes` use it. A parameter sent as text needs no cast where a `BINARY` goes, and one that is not in the `\x`
form is refused. A parameter in the binary format without a type is its own bytes where a `BINARY` goes: a column's
value in `VALUES` or `SET`, or beside a `BINARY` in a comparison, `||`, `concat`, `coalesce`, `CASE` or the default of `lag` and `lead`. Elsewhere, as in the list
of a `SELECT`, write `$1::BYTEA`.
A `DOUBLE[]` column is PostgreSQL's `float8[]` (type OID 1022) and a `LONG[]` column its `int8[]` (type OID 1016), in
results and as a parameter, as PostgreSQL's text `{0.5,NULL,2.5}` or its binary form. A parameter of more than one
dimension, or whose first element is not at position 1, is refused. In `VALUES` and in `SET` it needs no cast; elsewhere
write `?::DOUBLE[]`, as many clients send a parameter without its type. The server builds each row's message whole, so
a row too large for its heap ends the query with an error (`54000`), and the connection goes on. In Java:

```java
var insert = connection.prepareStatement("INSERT INTO spectra (timestamp, motor, wave) VALUES (now(), ?, ?)");
insert.setString(1, "motor-8");
insert.setArray(2, connection.createArrayOf("float8", new Double[]{0.5, null, 2.5}));
insert.executeUpdate();
var rows = connection.createStatement().executeQuery("SELECT wave FROM spectra WHERE motor = 'motor-8'");
rows.next();
var wave = (Double[]) rows.getArray(1).getArray(); // [0.5, null, 2.5]
```

For a server-prepared query, Describe reports the result type of a cast, including with pgjdbc's
`prepareThreshold=-1`. Execution applies the cast to the bound value.
A parameterized `EXPLAIN` reports its text column during Describe and plans its body on Execute.
Describe checks the syntax of a write and reports no result columns. Execute validates its bound values.

cdb reports two versions. At startup it sends `server_version` `11.3`, which `SHOW server_version` and a driver's
product version, such as pgjdbc's `getDatabaseProductVersion()`, also return. `SELECT version()` answers
`PostgreSQL 12.3, compiled by cdb <version>, 64-bit`.

For TLS, configure certificate trust and use `verify-full` as shown in [§4.1](#41-tls). On a plaintext connection,
the password travels in plain text. Use a trusted tunnel, such as SSH, for plaintext beyond your own machine.

A session has two settings of its own:

| Statement | Effect on this session |
|---|---|
| `SET cdb.max_lag_ms = 200` | reads may miss writes younger than 200 ms |
| `SET cdb.durable = on` | an `INSERT` waits for the disk before it answers |
| `RESET cdb.max_lag_ms`, `RESET cdb.durable` | back to the server's default |

When a statement raises `CommitInDoubtException`, the wire sends an ERROR with SQLSTATE `40003`
(`statement_completion_unknown`) and the exception's message. The change was written and its durability is
unconfirmed. See [SQL writes](cdb-sql.md#12-change-rows-insert-update-delete).

### 3.4 `POST /query`: SQL in the body

The statement travels in the body, so nothing is URL-encoded and inline JSON is written as it is. The body is the
statement as plain text, or a JSON object with the statement and its parameters:

```sh
curl -X POST http://127.0.0.1:9000/query -H "Authorization: Bearer $SECRET" \
  --data-binary '{"sql": "SELECT * FROM rooms WHERE room = $1 AND temperature > $2", "params": ["kitchen", 21]}'
```

Parameter `n` takes the place of `$n` as a literal of its JSON kind:

| Parameter | Becomes |
|---|---|
| a string | quoted text; a quote inside it is text, and a date-like string stays text. `decode($1, 'base64')` makes bytes of it; the body's limit of 1 MiB counts the base64, so one holds about 780 kB of them |
| a whole number | `LONG` |
| any other number | `DOUBLE` |
| `true`, `false` | `BOOLEAN` |
| `null` | SQL `NULL` |
| an object or an array | its text cast to `JSON`; `$1::DOUBLE[]` or `$1::LONG[]` makes an array of numbers of it |

SQL binding refuses comparisons between JSON and either timestamp type, including JSON supplied as a parameter.
To pass an instant, bind its ISO text and cast it to the timestamp column's type.

Write the cast where SQL needs an array of numbers. This compares each sample with a given pattern:

```sh
curl -X POST http://127.0.0.1:9000/query -H "Authorization: Bearer $SECRET" \
  --data-binary '{"sql": "SELECT motor, dot_product(wave, $1::DOUBLE[]) AS score FROM spectra", "params": [[2, 1, 0.5]]}'
```

A lambda's body (`x => …`) takes no JSON value, bound or written; pass an array as the function's first argument.

The answer has the shape of `/exec`'s ([§3.1](#31-get-exec-sql-in-json-out)), with one difference: a `JSON` column's
values are the JSON they hold, not strings of it. `/exec` keeps answering them as strings.

| Parameter in the URL | Meaning |
|---|---|
| `format=ndjson` | JSON lines: first `{"query","columns","timestamp"}`, then one array per row, each line ended by a newline |
| `limit`, `max_lag_ms` | as for `/exec` |

A body member other than `sql` and `params`, a repeated one, or more parameters than the statement's highest `$n`
is refused with `400` before anything runs. A position in an error counts characters of the `sql` you sent, not of
the statement with its parameters in place. A body over 1 MiB is refused with `413`. The read-only secret runs here
what it runs on `/exec`.

### 3.5 `POST /ingest/<table>`: JSON lines in

Each line of the body is one JSON object, one row of the table the path names:

```sh
curl -X POST http://127.0.0.1:9000/ingest/rooms -H "Authorization: Bearer $SECRET" \
  --data-binary '{"ts": 1795036000000, "room": "kitchen", "temperature": 21.5}
{"ts": "2026-11-18T22:06:40Z", "room": "attic", "temperature": 17.25}'
```

| Member | Becomes |
|---|---|
| a string | `VARCHAR`; into an existing `JSON` or `UUID` column, the text must be JSON or a UUID, and into an existing `BINARY` column the bytes as base64 with its padding, or the line is refused |
| a whole number | `LONG`; into an existing `DOUBLE` column it becomes a `DOUBLE`, and `-0` becomes `0.0`: write `-0.0` to keep the sign |
| any other number | `DOUBLE` |
| `true`, `false` | `BOOLEAN` |
| an object or an array | its text; into a `JSON` column, checked as `/write` checks it; into a `DOUBLE[]` or `LONG[]` column, an array of numbers and nulls |
| `null` | the column left unset |
| a value for a [generated column](json.md#3-keep-a-value-of-a-document-in-its-own-column) | refused; `null` is taken as no value |
| `ts` | the row's time: text such as `2026-11-18T21:06:40Z`, or a whole number in `precision`; left out, the arrival time |

An array of numbers needs its column declared, because a missing column is made for the array's text:

```sh
curl -X POST http://127.0.0.1:9000/ingest/spectra -H "Authorization: Bearer $SECRET" \
  --data-binary '{"ts": 1795036060000, "motor": "motor-9", "wave": [0.25, null, 0.75], "counts": [3, 4]}'
```

A `LONG[]` takes whole numbers, as a `LONG` column does: `4.5` or `1.0` in one refuses the body.

| Parameter | Meaning |
|---|---|
| `ts=<member>` | read the row's time from this member instead of `ts` |
| `precision` | the unit of a numeric time: `ms` (the default), `s`, `u`, `n`; ignored for a `TIMESTAMP_NS` time column, which always reads nanoseconds |
| `doc=<column>` | store each line whole in this `JSON` column; cdb makes the table and the column when missing, and the row's time is still read from its member |
| `durable=true`, `create=false` | as for [`/write`](#32-post-write-rows-in-as-line-protocol), including `202` and `500` with `"written": true` and `"durable": false` after a committed write |

As with `/write`, a missing table is made with a `timestamp` column and `PARTITION BY DAY`, and a new member adds a
column. The whole body is one commit: a malformed line, a repeated member, or a value of another type than its
column refuses the body with `400`, names its line, and writes nothing. With `doc=`, the table and column made
before the body was read stay made.

For an existing `TIMESTAMP_NS` column, `/ingest` accepts time text with up to nine fractional digits or a whole
number of nanoseconds since 1970. This includes the designated column, for which the numeric unit comes from the
column type. SQL parameters cast to `TIMESTAMP_NS` accept the same forms. HTTP query results name the column type
as `TIMESTAMP_NS` and return ISO text with nine fractional digits. They answer a `UUID` as its lower-case text
and a `BINARY` as base64.

A body whose second line starts with `{"ts": "yesterday"` gets:

```json
{"code":"invalid","message":"invalid timestamp [member=ts, value=\"yesterday\"] [line=2, offset=7]","line":2}
```

### 3.6 `/arrow`: rows as an Arrow stream

`/arrow` answers a query in the streaming format of [Apache Arrow](https://arrow.apache.org/docs/format/Columnar.html),
which DataFrame tools read without parsing text. From Python, use [the client](python.md); this section is for other
programs.

```sh
curl -G http://127.0.0.1:9000/arrow -H "Authorization: Bearer $SECRET" \
  --data-urlencode "query=SELECT * FROM rooms" -o rooms.arrows
```

`GET` takes the parameters of [`/exec`](#31-get-exec-sql-in-json-out), `POST` the body of
[`/query`](#34-post-query-sql-in-the-body) and its parameters `limit` and `max_lag_ms`. It runs reads only: a statement
that changes the store is refused with `400`, for the owner too.

The answer uses `application/vnd.apache.arrow.stream`, with one schema, record batches of up to 1,024 rows and an end
marker. Either method accepts `symbol_dictionary=true` or `symbol_dictionary=false` in the URL. A true value asks for
dictionary indices on `SYMBOL` columns. An empty result uses UTF-8. A column also uses UTF-8 if its first batch is
full, at least half its rows have values and the dictionary would save too little space. The encoding is fixed for
the stream. The current dictionary for each encoded column precedes each record batch. The default sends `SYMBOL`
as UTF-8.

A page that takes more than 1 MiB goes as several batches. cdb sends each batch as the query
finds it and does not keep the answer, so its limits differ from the other doors':

| What | On `/arrow` |
|---|---|
| Rows in the answer | no limit, unless you set `limit` |
| Time for the whole | no limit |
| Time without a finished batch | 60 s; before the first batch, status `408` |
| Time for the client to take one batch | 120 s |
| Streams at once | 16, apart from the 64 requests in flight; one more waits up to 250 ms for a place, then is refused with `503` |
| Pages read ahead of the client | 2 MiB for each stream |

A client that reads slowly slows its query down: while it does not take a batch, the query stands still. The query keeps
what it holds until it ends: the files it reads, its place among the 16 streams, and its
[query memory](#91-query-memory). That is three things, however many threads run the query:

- the page being sent, tens of kilobytes for a table of numbers
- the batch made from it, about 1 MiB at most
- the pages read ahead, 2 MiB at most

Together that is some 3 MiB for each stream, and 50 MiB for all 16. Dictionary encoding adds per-batch scratch space
for the selected columns, also charged to query memory. These queries keep more:

| Query | Keeps as well |
|---|---|
| `ORDER BY`, a window function, `LIMIT` with the last rows | the rows it needs for the answer |
| `GROUP BY`, `SAMPLE BY`, `DISTINCT`, `LATEST ON`, `UNION`, `EXCEPT`, `INTERSECT` | its groups or distinct rows; a `GROUP BY` over a table or a join also the groups of the parts its threads work on |
| a join, an `IN` subquery | the rows of one side, or the subquery's values |
| a `WITH` query used twice | its rows, up to a thirty-second of the query memory; past that it runs twice |
| `read_parquet` | the row group it is reading and those read ahead, not all of them |
| a single text, array or `BINARY` longer than 1 MiB | the whole value, in its page and in its batch; shorter ones end a page once it holds 960 KiB of them |

When a client does not take a batch in time, cdb drops the connection and ends the query. A client that leaves is
noticed when cdb next sends it a batch: a query that searches long for its next row runs on, and keeps its place among
the 16, until it finds one or 60 s have passed.

An error before the first byte is answered as `/exec` answers it, or `/query` for a body. Later the status is already
sent, so cdb drops the connection without the end marker and counts the request with status `cut`
([§8.2](#82-metrics-get-metrics)). Each stream that ends early leaves one line in the log with its reason: the query
failed, the client left or stopped reading, or the server was stopped.

A program of your own must notice such a cut. The answer comes over HTTP/1.1 in chunks, and only a whole one has the
last, empty chunk; most HTTP libraries raise an error without it. Do not judge by the Arrow end marker,
`ff ff ff ff 00 00 00 00`: a batch can end in the same bytes, and some Arrow libraries accept a stream without it. A
proxy that passes the answer on without chunks hides the cut, so the Python client refuses such an answer.

The Arrow type of each column is in [the client's page](python.md#7-types). An infinite `DOUBLE` arrives as infinity.
The JSON of the other endpoints has no infinity and gives `null` in its place.

Why it works this way: [Arrow streams over HTTP](adr/0028-cdb-arrow-stream.md).

## 4. Access: two secrets

cdb has no user accounts. It has two secrets, and each one is a role.

![The four checks a request passes before cdb runs it](images/cdb-access.svg)

| File in the auth folder | Role | May run |
|---|---|---|
| `secret` | owner | every statement, `/write` and `/ingest` |
| `secret.readonly` | reader | `SELECT`, `SHOW` and `EXPLAIN` only |

Each secret is 64 lowercase hexadecimal characters and a newline, made from 32 random bytes. cdb creates the auth
folder and both files at its first start, and only your user can read them. To rotate a secret, delete its file and
restart cdb. A file that holds anything else stops the start, naming the file.

| Door | How you present the secret | A wrong or missing secret | A reader asks for a change |
|---|---|---|---|
| HTTP | header `Authorization: Bearer <secret>` | status `401` | status `403` |
| PostgreSQL wire | the password | SQLSTATE `28P01` | SQLSTATE `42501` |

Two more checks guard the HTTP door, before the secret is even read:

- A request with an `Origin` header is refused with `403`. Browsers add that header; scripts do not.
- When cdb is bound to loopback, the `Host` header must name `127.0.0.1`, `localhost` or `[::1]` with cdb's port.

Without `--auth-dir`, cdb serves every client as the owner. That suits a test on your own machine and nothing else.

> **Learn: why a local server distrusts the browser.** A server on `127.0.0.1` feels private, because no other
> machine can reach it. Your browser can, though, and your browser runs code from every page you visit. A hostile
> page can tell the browser to send a request to `http://127.0.0.1:9000`. Browsers mark such requests with an
> `Origin` header that names the page. cdb refuses every request that carries one, so a web page can never read or
> change your data. The secret then stops other programs and other users of your machine.

Why two secrets and not accounts:
[destructive SQL, EXPLAIN and access](adr/0012-cdb-destructive-sql-explain-and-access.md).

### 4.1 TLS

A secret sent over plain HTTP or the plain PostgreSQL wire can be read by anyone on the network path. For clients on
another machine, give cdb a TLS identity: `--tls-dir <folder>`, a folder holding `keystore.p12`, a PKCS12 keystore with
one private key and its certificate chain, and `keystore.password`, the keystore's password as text. When the folder
holds a keystore:

| Door | With TLS | A client without TLS |
|---|---|---|
| HTTP | served as HTTPS only, on the same port | its request fails the handshake |
| PostgreSQL wire | the client asks for TLS (`sslmode=require`, `verify-ca` or `verify-full`) | refused with SQLSTATE `28000` |

A folder without a keystore serves plain, as without the option, and the start line says which: `tls=true` or
`tls=false`. A keystore without its password, or with a wrong one, stops the start, naming the file. TLS does not
replace the secrets: `--auth-dir` is still what admits a client. cdb asks no client for a certificate. A cancel
request (pgjdbc's query timeout, `Statement.cancel`) is taken with or without TLS, as PostgreSQL takes it.

To make a self-signed identity for a server known by its address, with the JDK's `keytool`:

```sh
mkdir -p cdb-tls && printf '%s\n' "$(openssl rand -hex 16)" > cdb-tls/keystore.password
keytool -genkeypair -alias cdb -keyalg EC -groupname secp256r1 -dname CN=cdb -ext SAN=ip:192.0.2.10,dns:cdb.lan \
  -validity 365 -storetype PKCS12 -keystore cdb-tls/keystore.p12 -storepass "$(cat cdb-tls/keystore.password)"
keytool -exportcert -rfc -alias cdb -keystore cdb-tls/keystore.p12 -storepass "$(cat cdb-tls/keystore.password)" \
  > cdb.pem
```

Give the clients `cdb.pem` to trust: `curl --cacert cdb.pem https://…`, and pgjdbc
`?sslmode=verify-full&sslrootcert=cdb.pem`. The Docker image reads its identity from `/data/tls`
([§2.1](#21-get-cdb)): put the two files there and restart the container.

### 4.2 The files folder

`read_parquet` and `read_csv` ([cdb SQL §13.4](cdb-sql.md#134-read-files-read_parquet-and-read_csv)) read files from
one folder, and only when you name it: `--files-dir DIR`, or `CdbOptions.filesDir` in a program. **Every client may
read every file in that folder**, the reader's secret included, so put nothing in it that a reader must not see.

- A path is relative to the folder. An absolute path, a `..` and a symbolic link that leads out of the folder are
  refused with `refuse path outside the files folder [path=…]`. The answer is the same whether or not the file outside
  exists.
- A link to a file inside the folder works. If a pattern matches one link that leads out, the whole statement is
  refused.
- The folder must exist when cdb starts. It may not be, hold or sit in the data root, the `--auth-dir` folder or the
  `--tls-dir` folder: cdb then refuses to start.
- cdb only reads the folder. Another program may add files at any time. To replace a file, write the new one under
  another name and rename it.

cdb checks each path before it opens the file, once it is open, and after every read. A program that can write to the
folder is trusted: a hard link in it reaches the file it names.

## 5. How data is stored

A database in cdb is a folder, the data root. Each table is a folder inside it. Each partition has its own folder
with column files, or several when late rows cut it ([§5.3](#53-partitions)), or a folder with one Parquet file when
you archived it ([§7.2](#72-remove-data-yourself)). The diagram shows a table partitioned by day.

![A cdb table on disk: one folder per day, one file per column, and the few files a query reads](images/cdb-storage.svg)

A [materialised view](cdb-sql.md#114-materialised-views) is a table too. Beside its rows it keeps its query and a list
of the time ranges that are yet to compute. One background thread, `cdb-view-refresher-<root>`, stores the views of a
database, one after another.

### 5.1 Tables and their time column

A table can name a `TIMESTAMP` or `TIMESTAMP_NS` column as its designated timestamp with `TIMESTAMP(ts)`.
cdb sorts the rows and splits the table by that column. The partition boundaries and TTL operate at microsecond
resolution. Rows within a nanosecond table keep their full precision for sorting and deduplication.

### 5.2 Column types

The types a column can have, with their sizes, ranges and limits: [cdb's column types](types.md). One of them keeps
more than its rows:

A `SYMBOL` column stores each distinct text once, in `<column>.sym`, and a small number per row. Ten million rows
that say `kitchen` or `attic` cost four bytes each, and comparing them is comparing numbers.

cdb keeps every distinct text of every `SYMBOL` column in the heap, about 120 bytes for a text of 36 characters. The
texts of all tables together may take a quarter of the maximum heap. Past that, a row that brings its column a new
text is refused, and rows with known texts go on:
`refuse new SYMBOL value, ... a column of many distinct values takes VARCHAR [table=…, column=…, bytes=…, limit=…]`.
Every way to write rows is held to it, `ATTACH PARTITION` of a Parquet partition included. A statement or a flush that
began below the limit is not refused, so one large batch can pass it. `DELETE` and `TRUNCATE` leave the texts in place;
`DROP COLUMN` and `DROP TABLE` free them. Give a column of ids the type `VARCHAR`, or cdb a larger heap.

### 5.3 Partitions

`PARTITION BY` chooses how much time one partition holds.

| `PARTITION BY` | One partition holds | Its folder's name |
|---|---|---|
| `HOUR` | one hour | `2026-11-19T14` |
| `DAY` | one day | `2026-11-19` |
| `WEEK` | one week | `2026-W47` |
| `MONTH` | one month | `2026-11` |
| `YEAR` | one year | `2026` |
| `NONE` | the whole table | `default` |

On disk each name ends with the number of the transaction that wrote the folder, as in `2026-11-19.2`. When cdb
must write rows anew, it writes a new folder under a new number. A reader that began earlier keeps the old folder
until it finishes.

**Late rows.** Rows that come in time order are added to the end of the day's files. A row that is late lands among rows
the day already holds. A small day, of up to 65,536 rows, is then written anew. A larger one is cut into *parts*: the
rows before the late one stay in their folder, and only those after it are written again, with the new row in its place.
A day in parts has several folders, as in `2026-11-19.2`, `2026-11-19.7` and `2026-11-19.7.1`. Each holds a stretch of
the day, and no two hold the same time. It is still one partition in every statement and listing.

While late rows keep coming, cdb keeps the newest rows of the day in a short last part, the *tail*. A commit with late
rows writes that part anew and leaves the rest of the day alone. The tail grows with how late the rows are, from 16,384
rows up to 65,536, or up to a 64th of the day when that is more. A row later than the tail reaches cuts the part it
falls in, which writes more: up to that part's rows. Batches from every hour of a day, in no order, cost the most.

cdb writes a part column by column, a MiB at a time: the heap this needs grows with the commit, not with the day, so a
day many times the size of the heap is written within it. If it fails part way, cdb deletes the new folders before the
commit reports the failure, and the old ones stay the table's. Opening a table deletes any folder its `_txn` file does
not name. A folder that was cut keeps the bytes of the rows after the cut until the store is next opened.

**A day in parts closes its table to 1.16.0 and before.** No setting asks for it and no log line tells of it: the
first late row into a day of more than 65,536 rows does it. [Upgrading cdb](upgrading.md#4-go-back-to-an-older-release)
has the way back.

A new folder shares the files of the columns that did not change with the folder before it: they are hard links to
the same files, so they cost no write and no disk space. cdb never writes into a file below the rows its last commit
holds, so a reader of the old folder still reads its own rows. Statements that change rows rewrite only what they
must:

| Statement | Writes |
|---|---|
| `UPDATE` | the assigned columns, and the generated columns that read one of them, of each partition, or part of one, that holds a matching row; the others keep their folders |
| `COMPRESS`, `DECOMPRESS PARTITION LIST` | the columns that change their form, of each partition named ([§5.5](#55-compressed-partitions)) |
| `ADD COLUMN` of a generated column | that column, in every partition |
| `DELETE` | each partition that holds a matching row, whole and in one part; other partitions keep their folders |
| `INSERT … REPLACE WHERE` | the partitions the new rows go to, and those the range cuts, whole; a partition wholly in the range is dropped, one outside it keeps its folder. With no old row in the range it writes what an `INSERT` does |
| `DROP COLUMN`, `RENAME COLUMN` | no rows: each partition gets a new folder of links to the files it keeps |

A day in parts gets one such folder per part, about 3 ms each: a `RENAME COLUMN` took 232 ms on a day in 64 parts, and
47 ms on the same 8.6 million rows in one. Queries over that day took up to a fifth longer.

A table without partitions (`PARTITION BY NONE`, or no designated timestamp) is one folder, so `UPDATE` and `DELETE`
write it whole. A `WHERE` that calls a generator (`rnd_double`, `rnd_symbol`, `timestamp_sequence`) must see every row
once, in table order, so it writes every partition. A file system without hard links gets copies instead of links, with
the same result.

A partition detached `TO PARQUET` holds one file, `data.parquet`, inside the data root. cdb needs that file to
open the data root. To keep a copy elsewhere, take a backup ([§7.4](#74-backup)). To query a copy, put it in the
files folder and read it with `read_parquet` ([§4.2](#42-the-files-folder)).

Days are UTC days.

### 5.4 What a query touches

The scan range selects one day. cdb uses timestamp metadata to locate the rows, then reads `temperature` to calculate
the average.

```sql
EXPLAIN SELECT avg(temperature) FROM rooms WHERE ts >= '2026-11-19' AND ts < '2026-11-20'
```

```text
Aggregate keys=[] aggs=[avg(temperature):DOUBLE=avg($2)] -- parallel over frames
  Scan rooms [0, 1, 2] [2026-11-19T00:00:00Z, 2026-11-20T00:00:00Z) -- reads [temperature], frames on the pool
```

The scan line says it all: the time range it reads, and the columns it reads. `EXPLAIN` is your tool to check
that a query touches as little as you expect.

> **Learn: columnar storage.** Picture a table on paper. A row store keeps it row by row: all of Monday's first
> reading, then all of the second. A column store keeps it column by column: every time, then every room, then
> every temperature. To average the temperature, a row store reads everything, and a column store reads one column.
> A column also holds one kind of value, so it packs tightly and a processor runs through it fast. cdb is a column
> store: each column is its own file of fixed-size values, and a query maps only the files it names.

> **Learn: a B-tree or time partitions.** Most databases find rows with a B-tree: a sorted index, like the index
> of a book, that leads to any row in a few steps. It is great for "find order 4711". Each insert must also update
> the tree, wherever that row belongs. Time-series data has a simpler shape: new rows come at the end, and questions
> ask for ranges of time. So cdb keeps no tree. It sorts rows by time and cuts them into folders by day. It finds
> the start of a range by halving the day's timestamps until it lands. Dropping a day is deleting a folder.

### 5.5 Compressed partitions

Measurements repeat themselves. A temperature has one or two decimals, a clock ticks at the same pace, and a day has a
handful of rooms. A plain column file spends 8 bytes on each number all the same. A compressed one keeps, for each 4,096
rows, the smallest value and how far each row is above it, which mostly fits in one or two bytes.

```sql
ALTER TABLE rooms SET COMPRESSION ON
```

From then on cdb compresses each partition by itself, once a newer one follows it and nothing has reached it for a
minute. The newest partition stays plain, so a save costs what it did. Queries need no change, and every value comes back
exactly as you wrote it.

What it does to 6.2 million readings of a wind farm, three days in hourly partitions, on an Apple M2 Max:

| | Plain | Compressed |
|---|--:|--:|
| on disk | 324 MB | 75 MB |
| output and wind over all of it, a point every 5 minutes | 3.5 ms | 3.8 ms |
| the temperature of 24 gearboxes over a day, a point a minute | 16 ms | 16 ms |
| what the new firmware gained, over every reading | 96 ms | 94 ms |
| the dashboard's 14 questions, all at once | 188 ms | 186 ms |

| Question | Answer |
|---|---|
| Which columns | `LONG`, `TIMESTAMP`, `TIMESTAMP_NS`, `DOUBLE` and `SYMBOL`. Texts, JSON, UUIDs, arrays, bytes and booleans stay as they are |
| Which numbers gain | those of a few digits and those that lie close together: 21.5, counters, times. Numbers that use every digit, such as `rnd_double()`, gain nothing, and cdb keeps their plain file |
| Which partitions are compressed | `SELECT name, format, diskSize FROM table_partitions('rooms')`. `format` is `compressed`, or `native` for one that is plain, or plain in part after a late row; `diskSize` is in bytes |
| One partition, now | `ALTER TABLE rooms COMPRESS PARTITION LIST '2026-11-18'`. Other writes to the table wait until it ends, about a tenth of a second for a million rows. When cdb compresses by itself, they do not wait |
| A row that arrives late | is saved as ever. The part of the partition it falls in ([§5.3](#53-partitions)) is written anew, plain, and compressed again a minute later |
| `UPDATE` | the partition stays compressed. After a `DELETE` it is plain until cdb compresses it again |
| Disk space | cdb writes the small files before it deletes the large ones, so it needs room for both for a moment |
| Backup | It holds the rows, in plain files, and the setting. A restored table compresses itself again |
| Going back | First `ALTER TABLE rooms SET COMPRESSION OFF`, so that no more are compressed. Then `ALTER TABLE rooms DECOMPRESS PARTITION LIST '2026-11-18'` writes plain files again. An older cdb needs both, for every table: [the steps](upgrading.md#4-go-back-to-an-older-release) |

Compression is off until you ask for it, because an older cdb cannot open a data root that uses it
([Upgrading cdb §3](upgrading.md#3-table-formats)). Why it is done this way:
[compressed partitions](adr/0034-cdb-compressed-partitions.md).

### 5.6 Data roots from earlier releases

cdb opens every data root written by an earlier release, from 1.0.0 on, with no migration. An older release may refuse
a root, or a backup, that a newer one wrote. [Upgrading cdb](upgrading.md) says what cdb checks on start, which feature
needs which release, and how to go back. An older release refuses a root that holds a materialised view, or a `BOOLEAN`
column made by 1.17.0 or later, and cannot use a table with a day that late rows cut ([§5.3](#53-partitions)).

## 6. How a write becomes durable

"Durable" means the data survives a crash or a power cut. cdb answers a write only after one small, safe step, and
does the heavy work later.

![How a write becomes durable in cdb: the log first, the column files later](images/cdb-write-path.svg)

1. A commit arrives: an `INSERT`, or a batch of line-protocol rows.
2. cdb appends one record to the table's log, the file `_wal`.
3. cdb forces that record to the disk. Small records go into space the log laid out before, 64 KiB at a time, so the
   file keeps its length and the disk has less to write.
4. cdb answers. From here on, the commit survives a crash.
5. Later, a background thread, the applier, moves logged commits into the column files, sorted and deduplicated.
6. A checkpoint forces the column files, replaces `_txn`, and cuts the log short.

Changes that skip the log include commits of 100,000 rows or more, commits whose estimated log record reaches
16 MiB, definition changes, `TRUNCATE`, `DELETE`, `UPDATE`, `DROP PARTITION` and an `INSERT … REPLACE WHERE` that
removes rows. Each first applies the commits still in the log, then writes the table's files and checkpoints.
`DETACH PARTITION`, `ATTACH PARTITION` and `DROP DETACHED PARTITION` skip the log too: each applies the commits
still in the log, then checkpoints the table's new lists of attached and detached partitions. See
[§7.2](#72-remove-data-yourself) for the work each statement does.

If cdb replaces `_txn` but cannot force the directory entry, a direct SQL rewrite or definition change reports
`commit in doubt` with the cause. The new snapshot is visible immediately. After a power loss, either checkpoint
may survive. The table refuses further commits until cdb reopens the store.

After a crash, cdb opens each table at its last checkpoint, replays the records still in the log, and checkpoints. If
the crash cut the last record in half, cdb discards that half and logs the warning
`cut log after its last whole record`. Such a record belongs to a commit that never got its answer, unless you let
answers go out before the disk has the record ([§6.1](#61-two-dials-how-safe-how-fresh)). A record damaged on the disk
ends the log in the same way: cdb keeps the records before it and discards it and all that follow.

What cdb discards is first copied to `_wal.cut` in the table's folder, when it is long enough to have held a record and
is not all zeros. The warning names the file as `copy=…`, and `cdb_wal_cut_logs` counts the logs cut that way since the
start. The table stays open. A crash in the middle of a write leaves such a file too, so it is no proof of a lost
commit; it is what remains to look at. The next cut of that table's log replaces the file, `DROP TABLE` removes it and a
backup leaves it out. Delete it when you no longer need it. If the disk has no room for the copy, cdb logs that and goes
on without it.

If cdb identifies a table but cannot read or force its checkpoint, trim its uncommitted rows or recover its write-ahead
log at startup, cdb opens the other tables and logs the failed table and cause. A table whose `SYMBOL` texts do not fit
in the heap is such a table: its error says that a larger heap may open it. The failed table is degraded until the
next open. Reads and writes report its name and the recovery error. The name stays reserved, and a whole-store backup
reports the same failure. Inspect the cause in `SHOW STORAGE`. Once the fault is cleared, reopen the store to recover
its acknowledged writes from the checkpoint and log. If cdb cannot establish the catalog because a directory is
inaccessible, it refuses to open the store before recovering any tables.

> **Learn: the write-ahead log.** Writing a row into sorted column files touches several files, and a crash halfway
> leaves a mess. So a database first writes down what it is about to do, in a file it only ever appends to. An
> append is one write in one place, and it is quick to push to the disk. If the machine dies, the database reads
> that log at the next start and finishes the job. The log comes ahead of the real write, hence the name. In cdb
> the log is `_wal`, one per table, and the applier is the part that catches up.

> **Learn: a checksum (CRC).** How does cdb know that a log record is whole? Before it writes a record, it runs
> the record's bytes through a formula that yields a short number, a checksum. It stores that number with the
> record. On reading, it runs the formula again and compares. A record cut short by a crash, or damaged on the
> disk, gives a different number with near certainty. cdb uses the checksum CRC32C on every log record.

### 6.1 Two dials: how safe, how fresh

By default cdb is as safe and as fresh as it can be. You can trade a little of either for speed.

| Dial | Default | You may relax it | Where |
|---|---|---|---|
| Safety of a write | every commit reaches the disk before its answer | answer first, reach the disk within `N` ms | `--log-force-ms N`; embedded, `new CdbOptions(N)` |
| Freshness of a read | a read sees every write answered before it began | a read may miss writes younger than `N` ms | `--read-max-lag-ms N`, `max_lag_ms=N`, `SET cdb.max_lag_ms`; embedded, `readMaxLagMillis(N)` |

A read waits up to 10 s for the writes answered before it. When a slow disk or a backup keeps them from the column
files for longer, the read is refused with `its logged commits are not applied yet`: HTTP `503`, or SQLSTATE `55P03` on
the PostgreSQL wire. Nothing is lost, and the same read works once cdb has caught up. A read that allows a lag need not
wait. When the message says `suspended=true`, cdb gave up on the table and waiting does not help:
[§8.2](#82-metrics-get-metrics) says what to do.

With `--log-force-ms N`, a crash of the cdb process still loses nothing. A power cut can lose the answered writes
of about the last `N` ms. One write can insist on the disk anyway: `durable=true` on `/write`,
`SET cdb.durable = on`, or `awaitDurable(timeoutMillis)` on an embedded appender after its `flush()`.

Readers and writers do not wait for each other. Any number of readers run at once, each on a fixed snapshot of the
table. One writer at a time changes a table.

The reasons, in order:
[the write-ahead log](adr/0002-cdb-write-ahead-log.md),
[commits applied from the log](adr/0003-cdb-applies-commits-from-its-log.md),
[the timed log force](adr/0006-cdb-timed-log-force.md).

## 7. Keeping and removing data

![How data leaves a cdb table by TTL, and how a backup and a restore move a whole store](images/cdb-lifecycle.svg)

### 7.1 TTL: old data leaves by itself

A table with `TTL 1 WEEK` keeps about a week of data. cdb counts back from the table's newest row, not from the
clock, and drops each partition that ends before that window starts. It drops whole folders, so expiry costs
almost nothing.

```sql
ALTER TABLE rooms SET TTL 1 MONTH
```

A TTL must be a whole number of partitions. `SET TTL 36 HOURS` on a table partitioned by day is refused:

```text
cannot set TTL that is not a multiple of the partition size [table=rooms, ttl=36 HOURS, partitionBy=DAY]
```

A table with `PARTITION BY NONE` takes no TTL. A row stamped in the future does not expire the rest: cdb then
counts back from now. A detached partition waits outside TTL ([§7.2](#72-remove-data-yourself)).

A [materialised view](cdb-sql.md#114-materialised-views) has a TTL of its own, and none until you set one. It keeps
the buckets it stored when TTL drops the rows they came from. So a table can hold raw rows for a week, and a view over
it their averages for years. A row written later into a dropped day
[makes its buckets live again](cdb-sql.md#when-the-tables-under-a-view-change).

### 7.2 Remove data yourself

| You want to | Statement | Cost |
|---|---|---|
| drop one day | `ALTER TABLE rooms DROP PARTITION LIST '2026-11-18'` | deletes a folder |
| drop days by a condition | `ALTER TABLE rooms DROP PARTITION WHERE ts < '2026-11-01'` | deletes folders |
| empty the attached part of the table | `TRUNCATE TABLE rooms` | removes the attached partitions |
| remove chosen rows | `DELETE FROM rooms WHERE …` | writes anew the partitions that hold a matching row ([§5.3](#53-partitions)) |
| remove the table | `DROP TABLE rooms` | removes the table and all its partitions; refused while a materialised view reads it |
| remove a materialised view | `DROP MATERIALIZED VIEW room_hours` | removes the view and its rows; the tables it reads stay |
| set days aside and keep their files | `ALTER TABLE rooms DETACH PARTITION LIST '2026-11-18'` | a checkpoint |
| archive days as Parquet | `ALTER TABLE rooms DETACH PARTITION LIST '2026-11-18' TO PARQUET` | writes each day as one Parquet file and reads it back; a day in parts is first joined in a plain copy, which needs its space for a moment |
| bring them back | `ALTER TABLE rooms ATTACH PARTITION LIST '2026-11-18'` | a checkpoint plus a rewrite to column files for any Parquet partitions |
| delete days set aside | `ALTER TABLE rooms DROP DETACHED PARTITION LIST '2026-11-18'` | deletes folders |

Detaching, attaching and dropping detached partitions need a partitioned table. cdb first applies any commits still
in the log. It then checkpoints the whole membership change in one transaction. A failure before that checkpoint
keeps the previous partition versions and removes the newly written files. After a crash, cdb removes any unfinished
versions when it opens the table.

Some failures also stop the table taking commits until cdb restarts: a disk error or running out of memory while the
checkpoint is written, and running out of memory at any point of an `ATTACH`, which may have half-added values to a
`SYMBOL` column's dictionary. Every later write to that table fails with
`refuse commit to failed table [table=…]`. Reopening the store (restarting `CdbServe`) reads whichever checkpoint
survived. If the failure came before the `_txn` rename, that is the checkpoint from before the statement. Any other
failure leaves the table writable, and the statement can be retried.

If cdb writes the `DROP TABLE` marker but cannot force it, it reports `drop in doubt` with the cause. The table
disappears from the running store's catalog, its files stay on disk, and its name stays reserved until reopen.
On reopen, cdb forces any surviving marker before deleting those files. If the marker was lost in a power cut,
the table is available again. If two folders hold the same table name, cdb refuses to open and names both folders.

A plain `DETACH` keeps the partition's column files. `DETACH … TO PARQUET` keeps it as one local, GZIP-compressed
Parquet file. It also converts partitions previously detached in column files. `ATTACH` and
`DROP DETACHED PARTITION` take any format. Other Parquet readers can open the archive file
([§5.3](#53-partitions)).

A conversion writes the new form of every partition it names before its one checkpoint, and a query already
running keeps the old form until it finishes. Keep free disk space for both forms of every partition the statement
converts. To need less, name fewer partitions per statement.

The statement holds the table's writer until it ends. Other writes to that table wait meanwhile, and a line-protocol
or HTTP write that waits 30 seconds fails. On a laptop, a conversion takes about 2 seconds per million rows to
Parquet and half a second per million rows back, so on a table that is being written, name a few partitions per
statement. Writes to other tables go on.

Checked JSON schema changes also hold the table's writer and pause its WAL apply for the scan. See
[Change a JSON schema](json.md#5-change-a-schema-on-an-existing-column) for the wait limit and measured scan cost.

Detached partitions survive restarts, backups and restores. New queries hide them, and cdb rejects writes into
their time ranges until they are attached or dropped. TTL, `UPDATE`, `DELETE`, `TRUNCATE` and `DROP PARTITION`
act on attached partitions only. `DROP TABLE` removes all of the table's partitions.

An attach puts the partition back under the table's TTL. When it lies before the TTL window, the next ordinary
commit can drop it. To keep an old archived day, back it up or raise or clear the TTL (`SET TTL 0 DAYS`) before
you attach it.

A materialised view keeps the buckets it stored of a partition you drop or detach. An attach marks them, and they are
computed again from the rows that are back
([cdb SQL §11.4](cdb-sql.md#when-the-tables-under-a-view-change)).

`ADD COLUMN` works while partitions are detached; after an attach, their older rows read `NULL` in the new column.
`ADD COLUMN` of a generated column, `DROP COLUMN`, `RENAME COLUMN` and JSON schema DDL
(`SET SCHEMA`, including `FOR NEW WRITES`, `VALIDATE SCHEMA` and `DROP SCHEMA`) require all partitions to be attached.
`SHOW PARTITIONS` lists attached and detached partitions with their state and format ([§8](#8-watch-it)). The
statements, their answers and the names they skip: [cdb SQL](cdb-sql.md#113-alter-truncate-drop).

Why Parquet: [a detached partition as one Parquet file](adr/0015-cdb-detached-parquet.md).

### 7.3 Replace a row instead of adding one

`DEDUP UPSERT KEYS(ts, room)` makes a pair of time and room unique. A second row with the same pair replaces the
first one, whole. The keys must include the designated timestamp. A client can then send a batch twice without
creating duplicates.

To replace every row of a time range in one step, whatever its keys, use
[`INSERT … REPLACE WHERE`](cdb-sql.md#121-replace-the-rows-of-a-time-range).

### 7.4 Backup

```sql
BACKUP TO '/backups/2026-11-19'
```

cdb copies every table into that folder while reads and writes go on. The answer counts the tables:
`{"dml":"OK","updated":2}`.

- The folder is an absolute path outside the data root, and it must not exist yet.
- cdb builds the copy beside it, under a temporary name, and renames it when it is whole. The folder holds a
  complete backup or nothing.
- Each table is copied at one committed moment. Two tables may be copied at slightly different moments.
- A materialised view is copied as it was when the backup began, with the ranges it had yet to compute. When a table
  it reads took a commit meanwhile, the copy of the view computes everything again after the restore. A view made
  during the backup is not in it, nor is one dropped before its turn to be copied. A view whose stored state cannot be
  read is `invalid` in the copy too, until `REFRESH MATERIALIZED VIEW … FULL`.
- A backup preserves partition membership and format ([§7.2](#72-remove-data-yourself)).
- A backup rewrites the column files of every table. It copies each Parquet file byte for byte and reads every row
  of it back. Only the owner secret may run it.
- A damaged Parquet file fails the backup and leaves the target path absent.
- A backup has no deadline: it runs as long as the store needs, and the client is answered at its end.
- A cancel request ends a backup and removes the copy, at the next page of rows or the next Parquet file. So does the
  server's stop, unless the backup finishes within the second that requests in flight get to answer.
- If the client loses its connection, look at the folder. While the backup runs it is empty. A finished backup fills
  it, and a failed one removes it. A crash can leave it empty, with a `.tmp-` folder beside it; delete both.
- Which releases open a backup: [Upgrading cdb §3](upgrading.md#3-table-formats).

**Tables that belong together.** Rows written to two tables while the backup runs can end up with one table's row in
the copy and the other's missing. To copy related tables at the same moment, pause their writers for the whole
backup:

1. Stop sending writes, and wait until every write already sent is answered. A backup reads every answered write.
2. Run `BACKUP TO`, and wait for its answer.
3. Resume the writers.

If you cannot stop every writer, stop the server and start it on a port the writers do not use, run the backup there,
then restart it on its usual port.

**On a schedule.** A backup on the same disk does not survive the disk. For each run:

1. Back up into a new folder.
2. Restore the copy into an empty folder, start a server on it, and compare its tables and row counts with the source.
3. Copy the backup to another machine and delete the old ones.
4. Report a failed run somewhere you will see it.

The time between two backups is the most data you can lose. The time to fetch, restore and start one is how long you
are down. Measure both on your own data: on an Apple silicon laptop, a store of 36 tables and 1.7 million rows
(320 MB) took 12 s from the compressed copy to every table counted.

### 7.5 Restore

A backup is itself a cdb data root. To restore, stop the server and run:

```sh
java --enable-native-access=ALL-UNNAMED -cp cdb-<version>.jar dev.marregui.cdb.CdbServe \
  --restore /backups/2026-11-19 ~/data/lab
```

```text
cdb restored [backup=/backups/2026-11-19, root=/Users/you/data/lab, tables=[clicks, rooms]]
```

The target root must be absent or an empty folder, and it must not lie inside the backup. cdb refuses a root that
holds anything: `refuse to restore into a data root that is not empty`. Restore starts no server; start one on the
new root after.

A restore reads every row of each Parquet file back. A damaged one fails the restore, and an absent target root stays
absent. An older release may refuse a backup of a newer one ([Upgrading cdb §4](upgrading.md#4-go-back-to-an-older-release)).

To go back to an earlier release, see [Upgrading cdb §4](upgrading.md#4-go-back-to-an-older-release).

The reasons: [column changes, backup and IN subqueries](adr/0013-cdb-column-changes-backup-and-in-subqueries.md).

### 7.6 Disk space

Two checks keep a full disk from stopping a table. Both run before a statement writes anything. A refused statement
changes nothing, and reads go on.

- **Free space**, always on. A commit that adds rows needs free space for what it writes: its rows twice when they go
  through the log (once in the log, once in the table when the log is applied), once when the commit is large enough to
  be written directly. It also needs space for the commits still waiting in the log and a reserve of 64 MiB. Some rows
  make cdb write old rows anew: a row older than the partition's last row, a row at its last timestamp on a table with
  dedup keys, and any row into files written before an `ADD COLUMN`. A commit with such rows also needs space for the
  parts they fall in ([§5.3](#53-partitions)): a whole partition when it is small or not cut yet. A row in a gap between
  two parts counts the part after it, and any row at the end of a partition in several parts counts its last part. A
  restore that copies a Parquet partition from a backup needs space for the file, or the restore fails. Without the
  space a commit needs, the commit is refused:
  `refuse write, the disk is nearly full [table=rooms, freeBytes=74162176, neededBytes=76708864]`.
- **A storage limit**, when you set one: `--storage-limit 50G`, or `new CdbOptions(0, limitBytes)` in a program.
  An `INSERT`, a line-protocol or JSON write, an `UPDATE`, an `ADD COLUMN` of a
  [generated column](json.md#3-keep-a-value-of-a-document-in-its-own-column), an `ATTACH PARTITION` of a Parquet
  partition and a `DECOMPRESS PARTITION` are refused when the data root, the commits waiting in the log and what the statement writes would pass it:
  `refuse write, the storage limit is reached [table=rooms, usedBytes=…, queuedBytes=…, bytes=…, limitBytes=…]`.

`SELECT`, `DELETE`, `TRUNCATE`, `DROP TABLE`, `DROP PARTITION`, `SET TTL`, `COMPRESS PARTITION`, `SET COMPRESSION`,
`DETACH`, an `ATTACH` of a partition detached in column files, `DROP COLUMN`, `RENAME COLUMN`, `ADD COLUMN` of any other column and `CREATE TABLE` are never
refused, so you can always make room. A `DELETE`, a `COMPRESS PARTITION` or a `DETACH … TO PARQUET`
writes the partitions it changes anew before it removes the old ones ([§7.2](#72-remove-data-yourself)), so it needs
free space for them while it runs.

`SHOW STORAGE` shows what the data root takes. It has one row per table, then a row for the whole root with a NULL
`table_name`:

```text
table_name | data_bytes | version_bytes | log_bytes | total_bytes | limit_bytes | free_bytes   | state     | error
clicks     |         98 |             0 |    320039 |      320137 |  1073741824 | 214857756672 | available | NULL
rooms      |   10000289 |             0 |        16 |    10000305 |  1073741824 | 214857756672 | available | NULL
NULL       |   10000387 |             0 |    320055 |    10320442 |  1073741824 | 214857756672 | NULL      | NULL
```

`data_bytes` counts the partitions the table's committed state names, attached and detached, and its own small
files. `version_bytes` counts older partition versions, kept while a query still reads them or until the next
checkpoint. `log_bytes` counts the records in the table's log and its `_wal.cut`. It leaves out the space the log laid
out for the next commits, up to 64 KiB of disk for a table with commits in its log, and so does the storage limit.
Here `clicks` has its rows in its log, not yet checkpointed into partitions. A file that two versions share through a hard link ([§5.3](#53-partitions)) counts once, in the newer
version. `limit_bytes` is 0 when no limit is set. The same listing is the table function `storage()`.
For a table whose startup recovery failed, `state` is `degraded` and `error` gives the cause.
Its disk breakdown uses the partition folders named by the visible checkpoint. If the checkpoint rename could
not be forced, any older folders still needed after a power cut count as version bytes.
If the checkpoint or previous definition cannot be read, cdb leaves the table's files in place. The table's byte
counts and the root's breakdown are NULL, but the root's total still includes those files when they can be measured.
If cdb cannot measure a degraded table, its byte counts and the root's byte totals are NULL. With a storage limit
set, cdb refuses statements that add rows or rewrite columns until it completes a measurement.

How the limit counts:

- cdb measures the data root by reading the size of every file: when it opens, then every 10 seconds on a thread of
  its own, and at once after it refuses a statement. It adds the size of each statement it has let through since,
  from when the statement's files are written, so a measure that runs while they are written does not lose them.
  Reading the sizes takes about 100 ms for 10,000 files on a laptop's SSD; no write waits for it.
- Space freed by a `DROP` counts after the next measure. A refused statement can be retried: the refusal starts that
  measure. `SHOW STORAGE` measures at once.
- Files cdb may not read, such as a mount point's `lost+found`, are not counted.
- A statement's size is the size of the values it writes, as they take the disk: 8 bytes a number, 16 a `UUID`, 1 a
  boolean, a text's UTF-8 bytes plus 8, a symbol's too (counted as if new to the table), 8 an array's element plus 8 the
  array, a `BINARY`'s bytes plus 8. Rows that go through the log count twice: once when logged, once more, with any
  part of a partition their apply writes anew, until the applier writes them.
- An `UPDATE` is checked once, at its commit, by the new column files of every partition it rewrites together, columns
  added since a partition was written included (they are written NULL). On a table without partitions it writes the
  whole table anew, and is checked by the size of the table's new values. A `DELETE` writes fewer rows than it frees,
  and is not checked. A program that truncates a table or drops partitions through the embedded writer, and appends rows
  in the same commit, is checked by the rows it appends.
- An `ATTACH` of a Parquet partition is checked by the uncompressed size the Parquet file's footer records, plus 8 bytes
  per value, or 16 for a `UUID`. An array counts 8 bytes for each of its elements. A compressed file can be much smaller
  than the columns it becomes, and a `NULL` takes room in a column alone. A text column that another program wrote with
  a dictionary or with delta strings is read first and counted by its values, as its footer then records only the
  encoded form.
- Statements checked at the same moment are each checked against the same measure, so together they can pass the
  limit by their own sizes. The limit bounds the data root to within the statements running at once.
- A commit already answered is always applied, whatever the limit and the free space.
- The reserve covers what the estimates leave out, such as the files of a checkpoint.

The disk can still fill when another program writes to it. A commit can then fail with `cannot commit [table=…,
txn=…, cause=…]` and the cause can include `No space left on device`. A log write that fails before its force is cut
back and refuses that commit only; the table goes on taking writes. An embedded `CdbAppender` keeps the refused rows
for its next `flush()` or `discard()`; `/write`, `/ingest` and SQL answer the error, and the request can be sent
again once space is free. A failed log force refuses further writes to the table until reopen. If cdb logs that it
could not cut the failed append and the commit is in doubt, the table also refuses writes until reopen; check the
recovered result before resending. If applying the log fails, the table is suspended ([§8](#8-watch-it)). Free space
before restarting so cdb can replay and checkpoint the log.

Why these checks: [a storage budget checked before each write](adr/0018-cdb-storage-budget.md).

## 8. Watch it

cdb answers questions about itself in SQL. Each of these is a statement you run through any door.

| Statement | Shows |
|---|---|
| `tables()` | every table: its time column, partitioning, TTL, dedup, row count |
| `SHOW CREATE TABLE rooms` | the statement that recreates the table; for a view also [its TTL and compression](cdb-sql.md#131-show-and-the-catalogue-functions) |
| `SHOW COLUMNS FROM rooms` | each column, its type, whether it is a dedup key |
| `SHOW PARTITIONS FROM rooms` | one row per partition ([listing fields](cdb-sql.md#131-show-and-the-catalogue-functions)) |
| `wal_tables()` | each table's log state, and whether the table is suspended |
| `wal_apply_stats()` | how far the applier is behind: pending commits, rows, bytes, lag |
| `materialized_views()`, `materialized_view_inputs()`, `materialized_view_stats()` | each [materialised view](cdb-sql.md#see-the-state-of-a-view): its state, what is yet to compute, what refreshes and reads cost per minute |
| `SHOW STORAGE` | what each table and the whole data root take on disk, the storage limit and the free space ([§7.6](#76-disk-space)) |
| `EXPLAIN <query>` | the plan: the time range and the columns the query reads |

A table shows `suspended` when cdb fails three times in a row to apply its log, or once when the failure is an
error such as running out of memory, which may leave its files half-written. It then refuses new commits and
keeps the logged ones. `last_error` in `wal_apply_stats()` says what went wrong. To bring the table back, restart
cdb: it reopens the table and replays the log.

The server's own log is its standard output and standard error: send them to a file if you want to keep them. It names
request paths and never the text of a query.

Watch that log for the warning `cut log after its last whole record`, which cdb writes when it opens a table. After a
kill or a power cut it can appear: the crash interrupted a write. After a clean stop the log holds no records, so the
warning means that something damaged the file: check the disk ([§6](#6-how-a-write-becomes-durable)).

### 8.1 A probe: `GET /ready`

`/ready` tells a container platform or a load balancer whether to send work here. It needs no secret and names no
table:

```sh
curl http://127.0.0.1:9000/ready
```

```json
{"status":"ready"}
```

| Answer | Means | Do |
|---|---|---|
| `200`, `ready` | the store is open and takes writes | |
| `200`, `degraded` | reads go on, but some writes are refused: a table is suspended, or there is no space for new rows | read the metrics below to see which |
| `503`, `unavailable` | the store is closing, or cannot read its disk's free space | wait for the next start; if cdb is not stopping, `/metrics` answers `500` and cdb's log names the cause |
| connection refused | cdb is stopped, or still replaying its logs | wait; after a kill with much in the log, a start takes longer |
| connection closed with no answer | 64 requests are already in flight ([§9](#9-limits)) | ask again; a probe should fail only after a few misses in a row |

A probe of a server bound to a loopback address must name it as `127.0.0.1`, `localhost` or `[::1]` with its port, as
every client does ([§4](#4-access-two-secrets)).

### 8.2 Metrics: `GET /metrics`

`/metrics` answers the Prometheus text format to either secret. Give the scraper the read-only one:

```yaml
scrape_configs:
  - job_name: cdb
    authorization:
      credentials_file: /etc/prometheus/cdb-secret.readonly
    static_configs:
      - targets: ['127.0.0.1:9000']
```

| Metric | Shows |
|---|---|
| `cdb_tables`, `cdb_tables_suspended` | the tables, and those that refuse commits |
| `cdb_wal_pending_commits`, `cdb_wal_pending_rows`, `cdb_wal_pending_bytes` | what is answered and logged, and not yet in the column files, a suspended table's left out |
| `cdb_wal_lag_seconds` | the age of the oldest such commit |
| `cdb_storage_free_bytes` | the disk's free space |
| `cdb_storage_limit_bytes`, `cdb_storage_used_bytes` | the storage limit and what the data root takes; only with `--storage-limit` |
| `cdb_storage_accepts_rows` | `1`, or `0` once every statement that adds rows is refused |
| `cdb_storage_refusals_total{reason}` | commits refused because the `disk` was nearly full or by the `limit`, from every door; `/write` requests that arrive together can share one commit |
| `cdb_mapped_files`, `cdb_mapped_files_limit` | the partition files mapped into memory, and the number past which cdb releases the ones no read is using ([§9.2](#92-mapped-files)) |
| `cdb_wal_cut_logs` | the logs whose unreadable end was cut when cdb opened and may have held commits; the bytes are in the table's folder as `_wal.cut` ([§6](#6-how-a-write-becomes-durable)) |
| `cdb_query_memory_limit_bytes`, `cdb_query_memory_used_bytes` | the memory queries may hold together, and what they hold of it now, estimated ([§9.1](#91-query-memory)) |
| `cdb_query_memory_refusals_total` | queries refused for want of memory, from every door |
| `cdb_http_requests_total{path,status}` | HTTP requests; status `cut` is a connection dropped before its answer was whole |
| `cdb_http_request_duration_seconds{path}` | a histogram of how long they took |
| `cdb_http_overload_total` | connections closed because 64 requests were in flight |
| `cdb_arrow_streams` | Arrow streams being sent, of the 16 there may be ([§3.6](#36-arrow-rows-as-an-arrow-stream)) |
| `cdb_pg_connections` | open PostgreSQL wire connections, those sending a cancel request included |
| `cdb_pg_connections_refused_total` | PostgreSQL wire connections refused because 64 were open, those closed then for a slow startup included |
| `cdb_pg_statements_total{status}` | PostgreSQL wire statements; status is `ok`, the SQLSTATE of the error answered, or `cut` for a connection dropped before its answer was whole |
| `cdb_pg_statement_duration_seconds` | a histogram of how long they took |

The counters start at zero with the process. Statements over the PostgreSQL wire are in the `cdb_pg_` metrics, not in
the `cdb_http_` ones. The `cdb_pg_` metrics show only when that wire is served: with `--pg-port`, or, embedded, when
`PgServer.start` is given the `CdbServer` that shows them.

Each statement of a simple query counts. A prepared statement counts when its first `Execute` is answered: fetching its
later rows does not count again, nor does an error or a lost connection during those fetches. `SET`, `SHOW`, `BEGIN`
and the like count each time they are executed. A prepared statement refused before it is executed, as one with a
syntax error usually is, counts once with its SQLSTATE, and so does a query text or an `Execute` that cannot be read.
One prepared and never executed does not count, nor does an empty statement.

When a connection drops, a statement whose answer was already sent whole keeps its own status; only the others are
`cut`. A statement's time ends when its answer is written to the output. The send that follows is added when it carries
that answer alone; when it carries the answers of several statements, it is in none of their times.

These alerts cover what an operator must act on:

| Alert when | It means | Do |
|---|---|---|
| `up == 0` | cdb is down, or replaying its logs | read its log; if it is starting, wait |
| `cdb_tables_suspended > 0` | a table refuses writes and keeps the logged ones | read `last_error` in `wal_apply_stats()`, fix the cause, then restart cdb |
| `cdb_storage_accepts_rows == 0` for a minute | every new row is refused; reads go on | free space on the disk, or make room with `DROP PARTITION`, `DELETE` or a shorter TTL; `SHOW STORAGE` names the largest tables; with a limit, raise it |
| `increase(cdb_storage_refusals_total[5m]) > 0` | some writes no longer fit | the same, before all of them are refused |
| `cdb_wal_lag_seconds > 60` | the column files fall behind the log | read `wal_apply_stats()` for the table; send fewer, larger batches |
| `cdb_wal_cut_logs > 0` | a log ended in bytes cdb could not read, after a crash or because the disk damaged it | without a crash before the start, check the disk; compare the table's newest rows with their source, and keep `_wal.cut` |
| `increase(cdb_query_memory_refusals_total[5m]) > 0` | queries need more memory than they may hold | narrow or stagger the heavy ones, or raise `--query-memory` and the heap |
| `increase(cdb_http_requests_total{status="503"}[5m]) > 0` | large bodies waited more than 5 s for memory, a query found it in use, a read waited more than 10 s for the writes before it, or all 16 streams of `/arrow` were taken | send smaller bodies, or fewer at once; for `/exec`, `/query` and `/arrow`, see the alerts above on the log and the query memory; if `cdb_arrow_streams` stays at 16, close the readers no one uses |
| `increase(cdb_http_requests_total{status="408"}[5m]) > 0` | queries ran past 60 s, on `/arrow` without a first batch | narrow their time range |
| `increase(cdb_http_overload_total[5m]) > 0` | too many requests at once | fewer clients, or reuse connections |
| `increase(cdb_pg_statements_total{status=~"57014\|54000\|53200\|55P03"}[5m]) > 0` | PostgreSQL wire statements were cancelled or ran past 60 s (`57014`), had too many rows or needed too much memory (`54000`), found the memory in use (`53200`), or waited more than 10 s for the writes before them (`55P03`) | narrow their time range, or aggregate; for `53200`, stagger the heavy ones; for `55P03`, see `cdb_wal_lag_seconds` |

The 99th percentile of write latency is
`histogram_quantile(0.99, rate(cdb_http_request_duration_seconds_bucket{path="/write"}[5m]))`.

An embedded program gets the store's numbers from `Cdb.health()`.

Why they are shaped this way: [readiness and metrics](adr/0022-cdb-readiness-and-metrics.md).

## 9. Limits

Every limit refuses loudly, except the one on mapped files, which refuses nothing. cdb never cuts a result short in
silence.

| What | Limit | When you reach it |
|---|---|---|
| Time for one statement other than `BACKUP`, on a network door; on `/arrow`, time without a finished batch ([§3.6](#36-arrow-rows-as-an-arrow-stream)) | 60 s | HTTP `408`; PostgreSQL wire SQLSTATE `57014` |
| Rows in one result, on a network door other than `/arrow` | 1,000,000 | HTTP `400`; PostgreSQL wire SQLSTATE `54000` |
| Memory all running queries hold together | half the Java heap, or `--query-memory` | HTTP `400` or `503`; PostgreSQL wire SQLSTATE `54000` or `53200` ([§9.1](#91-query-memory)) |
| Partition files mapped into memory | 65,530, or on Linux half of `vm.max_map_count` | cdb releases the files no read is using ([§9.2](#92-mapped-files)) |
| Groups in memory (`GROUP BY`, `SAMPLE BY`, `LATEST ON`, `DISTINCT`) | 1,000,000 | `cannot hold more groups in memory [limit=1000000]` |
| Distinct rows in memory (`UNION`, `EXCEPT`, `INTERSECT`) | 1,000,000 | `cannot hold more distinct rows in memory [limit=1000000]` |
| Rows an `IN` subquery returns | 1,000,000 | `cannot run an IN subquery past its rows [limit=1000000]` |
| Distinct right-side keys retained by a keyed `ASOF JOIN` | 1,000,000 | `ASOF join key limit reached [limit=1000000]` |
| Rows `SAMPLE BY … FILL` makes: the buckets from the first to the last, times the keys | 10,000,000 | `cannot fill this many buckets [limit=10000000, …]` |
| Body of one `/write` or `/ingest` | 16 MiB | the request is refused |
| Shared body budget for `/write`, `/ingest`, `/query` and `/arrow` | 64 MiB | HTTP `503` after 5 s of waiting |
| PostgreSQL wire messages over 64 KiB, together: twice the length of each, until it is answered | 64 MiB | SQLSTATE `53200` after 5 s of waiting |
| Body of one `/query` or `/arrow` | 1 MiB | HTTP `413` |
| HTTP requests in flight, the streams of `/arrow` not among them | 64 | the connection is closed |
| Streams of `/arrow` at once | 16 | after 250 ms of waiting for a place, HTTP `503`, `refuse a stream over the limit of streams at once [limit=16]` |
| Pages a stream of `/arrow` reads ahead of its client ([§3.6](#36-arrow-rows-as-an-arrow-stream)) | 2 MiB | the query waits for the client |
| Open HTTP connections, standalone server default | 128 | the connection is closed |
| Time to read an HTTP request, standalone server default | 30 s | the connection is closed |
| Time to write an HTTP response, counted from when the answer is ready (for an unknown path or a malformed request, from when the request starts); on `/arrow`, for each batch by itself | 120 s | the connection is closed |
| PostgreSQL wire connections | 64 | up to 4 more may send a cancel request within 1 s each |
| An idle PostgreSQL wire connection | 300 s | cdb closes it |
| Time a PostgreSQL wire client takes nothing of the answer sent to it | 120 s | cdb closes the connection, within 150 s. The buffers between them hide a slow client: one that reads less than about 5 KB a second can be closed too; fetch such an answer in parts |
| Time a PostgreSQL wire client takes to send a message over 64 KiB | 120 s | cdb closes the connection, within 150 s |
| Prepared statements on one connection | 1,024 | the statement is refused |
| Parameters of one statement on the PostgreSQL wire | 65,535 | `refuse parameter over the limit` |
| Prepared statements and portals on one PostgreSQL wire connection, together: the characters of their texts, and 4 bytes for a parameter's type, 16 for its place, and 128 and its bytes for one sent without a type | 33,554,432 | SQLSTATE `54000`; close some of them |
| The same of all PostgreSQL wire connections together | a quarter of the Java heap, at least 33,554,432 | SQLSTATE `53200` |
| A statement's text with its parameters in it | 16,777,216 characters | HTTP `400`; PostgreSQL wire SQLSTATE `42000` |
| Nesting of expressions, operator chains and subqueries | 256 levels | the statement is refused |
| Tables in one data root, materialised views included | 1,000 | `CREATE TABLE` and `CREATE MATERIALIZED VIEW` are refused |
| Time ranges to compute in one materialised view, for each table it reads | 1,024; ranges of dropped rows have no bound | the two nearest join, so more is computed again than changed |
| Columns in one table | 1,024 | the statement is refused |
| Columns in one statement: those of every `SELECT` in it, with their group keys, sort expressions, aggregates and window functions, and those each join adds | 16,384 | the statement is refused |
| Files one `read_parquet` or `read_csv` pattern matches | 10,000 | the statement is refused |
| One CSV record, its quoted line breaks included | 1 MiB | the statement ends, naming the file and line |
| Memory the Parquet row groups a query reads at once need: the pages of the columns the query reads | half the heap, and what is left of the query memory ([§9.1](#91-query-memory)) | the statement ends, naming the file; when the query memory is short, it is refused as any query is |
| A table or column name | 127 characters | the statement is refused |
| `TIMESTAMP_NS` instant (UTC) | `1677-09-21T00:12:43.145224193Z` through `2262-04-11T23:47:16.854775807Z` | timestamp literals and exact conversions from `TIMESTAMP` refuse values outside the range |
| Rows of one partition, values of one column in one partition, and rows of one commit | about 2 billion rows; about 2 GB; about 2 GB | the commit is refused ([how large a value can be](types.md#4-how-large-a-value-can-be)) |
| Distinct texts of all `SYMBOL` columns | a quarter of the maximum heap, estimated | a row with a new text is refused ([§5.2](#52-column-types)) |
| Processes on one data root | 1 | `refuse to open store another store holds [root=…]` |
| Disk the data root takes | `--storage-limit`, none by default | `refuse write, the storage limit is reached [...]` ([§7.6](#76-disk-space)) |
| Free disk space | what the statement writes (logged rows twice), the log not yet applied, and 64 MiB | `refuse write, the disk is nearly full [...]` ([§7.6](#76-disk-space)) |

A network deadline can cancel a write while it waits for a writer lease or runs a source query. Once the
commit starts, it runs to its normal outcome.

### 9.1 Query memory

A query that sorts, groups, joins, removes duplicates or runs a window function keeps rows in memory, and so does its
answer until it is sent.
On [`/arrow`](#36-arrow-rows-as-an-arrow-stream) the answer is not kept; a page of it, the batch made from it and the
pages read ahead count.
cdb estimates what each query keeps and holds all of them to one budget, so that a heavy report is refused before it
takes the memory that writes and other queries need. The budget is half the Java heap; `--query-memory 2G` sets another.
Give Java a larger heap with `-Xmx` when you raise it.

| Refusal | Means | HTTP | PostgreSQL wire |
|---|---|---|---|
| `cannot hold the query's rows in memory [...]` | the query needs more than the whole budget | `400` | `54000` |
| `cannot hold the query's rows in memory while other queries use it [...]` | it would fit if it ran alone; try it again later | `503` | `53200` |

When several heavy queries fill the budget together, the one that started first waits up to 5 s for the others, which
are refused, so the first goes on if it fits the budget by itself. A stream of `/arrow` that has sent its first batch no
longer counts as the first, as its client may be slow and the others would be refused for as long. It counts again
while it waits for more memory itself, so of several such streams one goes on.

The first 1 MiB of each query is free of the budget, so a small query runs however much the others hold. Rows that a
query only reads or passes on are not counted, except those a stream of `/arrow` holds for its client. They move in
pages of at most 1,024 rows, and a page takes no further row once it holds 960 KiB of text, arrays and bytes, so each
thread needs a few megabytes for them however many long values the query reads. Three cases take more:

- a single text, array or `BINARY` of many megabytes;
- a window function that brings a text from another row, as `lag(s)` does: it adds up to 1,024 texts to a page that
  its own texts already filled;
- an expression that writes a long text of its own for each element of a document, as `d.doc || e.value` over
  `json_each(d.doc) e` does. It writes up to 1,024 of them at once, so a document of 1 MB takes 1 GB. The document
  itself, or a function of it alone, is held once for all its elements in a page, and the first document of a page
  does not count to its 960 KiB.

For those give Java a larger heap, or lower `--query-threads`. To make a query keep less, read a shorter time range,
select fewer columns, or add a `LIMIT` to an `ORDER BY`: cdb then keeps only the rows it will answer.

The budget covers the rows of a `WITH` query kept for its second use, up to an eighth of the budget, and up to a
thirty-second in a stream of `/arrow`: past that the query runs again instead of being refused. It also covers the rows
an `INSERT` keeps until its commit, with `REPLACE WHERE` also the rows that stay in the partitions its range cuts, the
row groups a `read_parquet` is reading or has read ahead, and an answer that a PostgreSQL client fetches in parts, until
its last part is sent. It does not cover the rows an `UPDATE` or a `DELETE` rewrites. An embedded program gets the
default budget, shared by every data root it opens.

Why it works this way: [one memory budget for all queries](adr/0023-cdb-query-memory.md).

### 9.2 Mapped files

cdb reads a partition by mapping its files into memory: one file for each column a query reads, two for a `VARCHAR`,
`JSON`, array or `BINARY` column. It releases them 60 s after their last read. The operating system limits how many
files can be mapped. On Linux the limit is for each process, `vm.max_map_count`. On macOS mapped files count among the
open files of the whole machine, so a program that maps too many leaves none for the others.

For each data root, cdb keeps to half of `vm.max_map_count` on Linux, and to 65,530 files where it cannot read a
limit, as on macOS. A query that needs more still runs: cdb first releases files that no read is using, and maps them
again when they are needed, which takes some tens of microseconds a file. When the reads in progress use all of them,
the count passes the limit by what they are reading: no query is refused for it. At the limit, cdb logs `store at its
limit of mappings`, at most every 10 minutes. A program that opens several data roots has this limit for each of them,
so on Linux raise `vm.max_map_count` when it opens more than one with many partitions.

When `cdb_mapped_files` stays near `cdb_mapped_files_limit`, queries read many small partitions. Partition by a longer
unit, such as `MONTH` in place of `DAY`, or on Linux raise `vm.max_map_count` and restart cdb.

## 10. cdb inside comando

[comando](https://github.com/marregui/comando) embeds cdb, and offers it to you in two ways. Both are the engine of
this page; only the folder and the door differ.

| In comando | What it is | Folder |
|---|---|---|
| the machine's cdb, the connection `local cdb` | one `CdbServe` for the whole machine, started by comando, bound to `127.0.0.1`: HTTP `9000`, PostgreSQL wire `8812` | data in `~/.comando-cdb/cdb/`; the secrets `secret` and `secret.readonly` in `~/.comando-cdb/` |
| a connection whose host is `cdb` or `cdb:<folder>` | cdb opened inside comando's process, as in [§2.3](#23-inside-your-program): no server, no port | `cdb` alone is `cdb/` in comando's data folder; `cdb:<folder>` names any other |

To reach the machine's cdb from a script, read the owner secret from `~/.comando-cdb/secret` and use the doors of
[§3](#3-the-three-doors) on those ports. One process holds a folder at a time, so never open `~/.comando-cdb/cdb`
with a `cdb:` host, or with a server of your own, while the machine's cdb runs: the second one gets
`refuse to open store another store holds [root=…]`.

comando starts the machine's cdb, restarts it when it stops answering or a table is suspended ([§8](#8-watch-it)),
and shows its log in a menu. Those menus, commands and restart rules are comando's:
[Workbench](https://github.com/marregui/comando/blob/main/docs/workbench.md) describes them.

Why one server for the machine: [cdb is the machine's server](adr/0010-cdb-is-the-machine-server.md).

### 10.1 Report on agent run times

In comando, run this query against `local cdb` after it has recorded completed subagent calls. The
`comando_agent` table records the requested subagent type and its elapsed time in milliseconds.
The query counts completions with a recorded duration by type over the last seven days. It also shows
the approximate median and 90th percentile in minutes.

```sql
SELECT CAST(type AS VARCHAR) AS agent_type, count() AS runs,
       round(approx_percentile(duration_ms, 0.5, 3) / 60000.0, 1) AS p50_min,
       round(approx_percentile(duration_ms, 0.9, 3) / 60000.0, 1) AS p90_min
FROM comando_agent
WHERE ts > dateadd('d', -7, now()) AND duration_ms IS NOT NULL
GROUP BY agent_type
ORDER BY agent_type;
```

### 10.2 Keep the events of a coding harness

A harness that runs coding agents, such as comando, produces three kinds of event worth keeping. Each kind gets a table
of its own, with a row per event. The names and rows here are invented; every statement and answer was run on cdb
1.12.0.

| Table | A row is written when | It answers |
|---|---|---|
| `turns` | the model has answered once | what the tokens go to, how long an answer takes |
| `tool_calls` | a tool has returned | which tools fail or are slow, and why |
| `agent_runs` | a subagent has ended | what a subagent costs, how often it is stopped; the report of [§10.1](#101-report-on-agent-run-times) runs on it too |

```sql
CREATE TABLE turns (
    ts TIMESTAMP, host SYMBOL, session VARCHAR, turn_id VARCHAR, model SYMBOL,
    input_tokens LONG, output_tokens LONG, duration_ms LONG
) TIMESTAMP(ts) PARTITION BY DAY TTL 90 DAYS DEDUP UPSERT KEYS(ts, turn_id);

CREATE TABLE tool_calls (
    ts TIMESTAMP, host SYMBOL, session VARCHAR, call_id VARCHAR, tool SYMBOL, outcome SYMBOL, duration_ms LONG,
    input JSON SCHEMA ({"type":"object","required":["exit"],"properties":{"exit":{"type":"integer"}}})
) TIMESTAMP(ts) PARTITION BY DAY TTL 90 DAYS DEDUP UPSERT KEYS(ts, call_id);

CREATE TABLE agent_runs (
    ts TIMESTAMP, host SYMBOL, session VARCHAR, run_id VARCHAR, type SYMBOL, outcome SYMBOL,
    duration_ms LONG, tokens LONG
) TIMESTAMP(ts) PARTITION BY DAY TTL 90 DAYS DEDUP UPSERT KEYS(ts, run_id);
```

Four choices carry over to a harness of your own:

- **A session is a column, not a table.** Its start, its end and its cost are the oldest row, the newest row and the
  sum of its `turns`. No row has to be changed when it goes on.
- **`SYMBOL` for a value from a short list, `VARCHAR` for an id.** Hosts, tools and models repeat; sessions and calls
  do not.
- **A dedup key on the event's id.** A harness that got no answer sends the event again with the same `ts`, and the
  table holds it once ([§7.3](#73-replace-a-row-instead-of-adding-one)).
- **`JSON` for what differs from tool to tool.** A schema refuses an event without the members your reports read
  ([JSON in cdb](json.md)). A member that most reports read earns a column of its own.

A few rows to ask about:

```sql
INSERT INTO turns VALUES
    ('2026-03-02T09:00:00', 'host-01', 's-101', 't-1', 'large', 21000, 900, 14200),
    ('2026-03-02T09:04:00', 'host-01', 's-101', 't-2', 'large', 26500, 400, 8100),
    ('2026-03-02T15:30:00', 'host-02', 's-201', 't-3', 'small', 8000, 250, 2300),
    ('2026-03-03T10:00:00', 'host-02', 's-202', 't-4', 'large', 18000, 1200, 17900),
    ('2026-03-03T10:07:00', 'host-02', 's-202', 't-5', 'small', 9500, 300, 2600);

INSERT INTO tool_calls VALUES
    ('2026-03-02T09:00:20', 'host-01', 's-101', 'c-1', 'search', 'ok', 120, {"exit":0}),
    ('2026-03-02T09:01:05', 'host-01', 's-101', 'c-2', 'test', 'error', 41000, {"exit":1,"failed":3}),
    ('2026-03-02T09:05:10', 'host-01', 's-101', 'c-3', 'test', 'ok', 39500, {"exit":0,"failed":0}),
    ('2026-03-02T15:30:40', 'host-02', 's-201', 'c-4', 'build', 'error', 60000, {"exit":124}),
    ('2026-03-03T10:01:00', 'host-02', 's-202', 'c-5', 'build', 'ok', 22000, {"exit":0}),
    ('2026-03-03T10:08:00', 'host-02', 's-202', 'c-6', 'test', 'error', 43000, {"exit":1,"failed":1});
```

The tokens of each day, by model:

```sql
SELECT ts, model, count() AS turns, sum(input_tokens) AS input, sum(output_tokens) AS output
FROM turns WHERE ts >= '2026-03-02' SAMPLE BY 1d;
```

```text
ts                          | model | turns | input | output
2026-03-02T00:00:00.000000Z | large |     2 | 47500 |   1300
2026-03-02T00:00:00.000000Z | small |     1 |  8000 |    250
2026-03-03T00:00:00.000000Z | large |     1 | 18000 |   1200
2026-03-03T00:00:00.000000Z | small |     1 |  9500 |    300
```

The tools, by how often they fail and how long they take:

```sql
SELECT tool, count() AS calls, sum(CASE WHEN outcome = 'error' THEN 1 ELSE 0 END) AS failed,
       max(duration_ms) AS slowest_ms
FROM tool_calls WHERE ts >= '2026-03-02' GROUP BY tool ORDER BY failed DESC, tool;
```

```text
tool   | calls | failed | slowest_ms
test   |     3 |      2 |      43000
build  |     2 |      1 |      60000
search |     1 |      0 |        120
```

Each failed call, its exit code from the document, and the model whose turn made it. The `ASOF JOIN` takes the
session's newest turn at or before the call:

```sql
SELECT c.ts, c.tool, c.input ->> 'exit' AS exit_code, t.turn_id, t.model
FROM tool_calls c ASOF JOIN turns t ON session
WHERE c.outcome = 'error' ORDER BY c.ts;
```

```text
ts                          | tool  | exit_code | turn_id | model
2026-03-02T09:01:05.000000Z | test  |         1 | t-1     | large
2026-03-02T15:30:40.000000Z | build |       124 | t-3     | small
2026-03-03T10:08:00.000000Z | test  |         1 | t-5     | small
```

The last thing each session did, for a list of who is at work:

```sql
SELECT session, ts, tool, outcome FROM tool_calls
WHERE ts >= '2026-03-02' LATEST ON ts PARTITION BY session ORDER BY session;
```

```text
session | ts                          | tool  | outcome
s-101   | 2026-03-02T09:05:10.000000Z | test  | ok
s-201   | 2026-03-02T15:30:40.000000Z | build | error
s-202   | 2026-03-03T10:08:00.000000Z | test  | error
```

What such a load asks of one server, with the numbers of a half-hour run: [the soak](soak.md).

## Where next

- [The map of the docs](README.md): every page, and which to read first.
- [cdb SQL](cdb-sql.md): the language, statement by statement.
- [The cdb module](modules/cdb.md): the engine inside, its packages, threads and measurements.
- [Design records](adr/README.md): why cdb is the way it is.
- [comando's tutorial](https://github.com/marregui/comando/blob/main/docs/tutorial.md):
  a first session with the machine's cdb, SQL panels and plots.
