# The package `internal.server.ingest`

![CdbServer gives a body's bytes to a parser, the parser writes rows into a Body, and the commit queue replays the bodies of many requests into one appender](../images/pkg-server-ingest-map.svg)

**In one paragraph.** This package turns the body of an HTTP write into rows of tables. A parser reads the bytes,
`IlpParser` for line protocol and `JsonLines` for JSON lines, and writes the rows into a `CommitQueue.Body` in memory.
`CommitQueue` then commits the rows of many requests together, one commit at a time for each table. `CdbServer` in
[`server`](server.md) is its only caller. It calls `IngestRows` of `internal.entry` and the `CdbAppender` of the engine,
and reads timestamps with `TimestampTexts` of [`server.wire`](server-wire.md).

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| reads line protocol and JSON lines straight from the bytes | reading the body, its size and its budget: `CdbServer` in [`server`](server.md) |
| says at which line and character a body is wrong | the HTTP status and the JSON of the error: `CdbServer`, `JsonWriter` |
| keeps the rows of a body until all of it is known to be sound | making tables and columns, checking types and schemas: `Store` in `internal.store` |
| joins the small writes of many clients into fewer commits | the commit itself, its log and its files: `internal.store`, `internal.store.wal` |
| waits until a durable write is on the disk | forcing the log: the store, through `CdbAppender.awaitDurable` |

> **Learn: group commit.** A ferry has a fixed cost for each crossing. If it leaves with every single car, most of the
> day goes into crossings. If it takes all cars that arrived while it was away, each crossing carries more and nobody
> waits longer than one trip. A database commit is such a crossing: writing the log and publishing a new state costs
> about the same for one row and for a thousand. cdb commits at once when nothing else runs. The rows that arrive during
> a commit share the next one, so the load itself sets the size of the groups, and there is no timer to choose.

## 2. How it works

### 2.1 Line protocol, in place

A line is `table,tag=value field=value,field=value timestamp`. `IlpParser.parse` walks the bytes with one index and
never makes a `String` for the whole body. `row` reads one line: the table's name, the tags as `SYMBOL` values, then
`field` for each field, then the timestamp. A line without one takes the time the body arrived, with the mark that it
was not given.

The first character tells a text or an array, a whole word tells a `BOOLEAN`, and the last character tells the rest:

| Text | Method on the row | Type |
|---|---|---|
| `"oslo"` | `stringColumn` | text |
| `42i` | `longColumn` | `LONG` |
| `7.25` | `doubleColumn` | `DOUBLE` |
| `true`, `T`, `f` | `booleanColumn` | `BOOLEAN` |
| `1790000000000000t`, `…n` | `timestampColumn`, `timestampNanosColumn` | a time in microseconds, in nanoseconds |
| `[1.5,null,2]`, `[1i,2i]` | the array columns | `DOUBLE[]`, `LONG[]` |

**Numbers.** Most fields are numbers, so they have a path of their own. A whole number of up to 18 digits is added up
digit by digit. A decimal number becomes an integer of at most 19 digits and a power of ten. When both are small enough,
one multiplication or division of two exact doubles gives the right answer. Else 128-bit arithmetic with a table of
powers of five gives it (the *Eisel-Lemire* method). When even that cannot decide the last bit, `Double.parseDouble`
does. Every way gives the same bits as the JDK, and `IlpNumberTest` compares them on random numbers.

### 2.2 A body in chunks

![A body kept in chunks of 256 KiB: the line that a chunk's end cuts is copied whole, parsed from the copy, and parsing goes on in the next chunk after it](../images/pkg-server-ingest-chunks.svg)

The body lies in pooled buffers, not in one array. Lines do not end where buffers end. `region` parses each chunk in
turn, and in every chunk but the last it writes the current row into a `RowBuffer` first. The row goes on to its target
when its line is whole. When the parser would look past the chunk's end, it throws `Incomplete`, one exception made
beforehand. Then `cutLine` copies the line from its start, with as much of the next chunk as it needs, and parses the
copy. Parsing goes on behind it.

The target therefore sees each row exactly once, and all the code that reads fields works on one plain array.
`IlpChunkTest` cuts a body at every byte and expects the rows of the uncut one.

### 2.3 JSON lines

`JsonLines.parse` reads one object a line. A `JsonLines` is made for one request: it knows the table, the name of the
timestamp member and the unit of a numeric one.

- Each member becomes a column: a string text, a whole number `LONG`, another number `DOUBLE`, `true` a `BOOLEAN`. A
  nested object becomes its text, and `null` leaves the value out.
- An array becomes its text too, handed over as `jsonArrayColumn`, since only the table knows whether that column holds
  `DOUBLE[]`, `LONG[]` or JSON. `IngestRows.jsonArray` decides at the commit.
- A text of either door goes to the table through `IngestRows.text` at the commit, for the same reason: a `BINARY`
  column reads it as base64, any other column takes it as it is.
- A line that is not valid UTF-8 or not a JSON object, and a member that appears twice, are refused.
- With a document column, the whole line goes into that `JSON` column, and only the timestamp is read out of it.

The timestamp may be a text or a whole number. A missing one means the time of arrival.

### 2.4 Rows in memory

![A batch keeps rows in parallel arrays, and a group with a refused batch drops everything written and replays the others](../images/pkg-server-ingest-batch.svg)

A `Body` is a `CdbAppender` that writes nowhere: it records. It keeps one `Batch` for each table of the body. A batch
holds no object per row or field. Each row has a place in a few arrays (its number in the body, its time, where its
fields start) and each field a place in others (name, type, value). They start at 16 rows and 64 fields and double. A
name that equals the one at the same place of the row before is stored as the same `String`, since the rows of a body
mostly look alike.

`Body` is an `IngestTimestampSink`, a `CdbAppender` that also takes the time in both units, whether the client gave it,
and JSON arrays. Only at the replay is it known whether the table counts in micro- or nanoseconds, so the batch keeps
both and `IngestRows.append` picks one. `Precision` does the conversion from the client's unit, and says when a time
does not fit.

### 2.5 The commit

![Three requests write the same table: the first commits its own body, the second commits its own and the third's together, and the third only waits](../images/pkg-server-ingest-commit.svg)

`CommitQueue.write(body, durable)` puts each batch into the queue of its table and waits for all of them. There is no
committer thread. The rule is in `Table.await`:

1. If nobody commits this table, this request's thread becomes the *committer*. `commitGroup` takes batches from the
   queue's head, up to 100,000 rows, and at least one.
2. The committer lets go of the queue's lock and opens one appender. `replayAll` copies the rows of every batch into it,
   and one `flush` commits them. Requests that arrive now queue up behind.
3. It takes the lock again, marks the batches done and wakes the waiting threads.
4. A thread whose batch is done returns. One whose batch still waits may be the next committer.

A thread waits at most 30 seconds for its batch to be taken and is then refused, as is one that was interrupted before.
A batch that was taken is waited for without an end: its rows may be in the table, so "refused" would be a lie.

**One bad row fails one request.** The store refuses a row while it is replayed, for example a text in a `DOUBLE`
column. The appender by then holds rows of other requests as well. `replayAll` discards everything written so far, takes
the refused batch out and replays the others from the start. The refused request learns the row's number (`Refusal`). A
failure that is no row's fault, such as a full disk, fails every batch of the group.

**A durable write waits outside.** The committer closes the appender, wraps it in a `Durability` and gives that to the
group's durable batches. Each of them waits on its own thread, 10 seconds at most, while the next group already commits.
A force that failed leaves the write *in doubt*, and time that ran out leaves it applied but not yet safe.
`NotDurableException` says which.

A body with rows for two tables is two commits. One may succeed and the other fail.

### 2.6 Threads and locks

| State | Guarded by |
|---|---|
| one table's queue, `committing`, the state of its batches | the queue's own lock, with one condition, `changed`; not held while the store is written |
| the map of tables | a `ConcurrentHashMap`; a queue is made and dropped inside `compute`, by the count of its `users` |
| the wait for one group's force | the lock of the shared `Durability` holder |
| a parser, a `Body`, a `Batch` that is not queued | nothing; one request's thread owns it |

Two tables have two queues and commit at the same time. The class starts no thread.

### 2.7 What must stay true

- **Nothing is queued before the whole body is parsed.** A malformed line then leaves no rows behind.
- **One committer a table.** The store lets one writer into a table at a time. A second committer would only wait there,
  on a lock that knows nothing of the queue.
- **A replay starts at row 0.** `discard` drops the rows of the sound batches too, so every live batch must be written
  again.
- **A taken batch is always marked done**, whatever the commit throws. Else its request waits for ever.
- **`IlpParser` counts an error's offset in characters**, since the client counts in the text it sent. It works out the
  number only when it refuses a line. `JsonLines` counts bytes, which is the same number while a line is ASCII.
- **The first refusal by row wins.** With refusals in two tables, a client learns of the one that comes first in its
  body.

## 3. The classes

| Class | Role |
|---|---|
| `CommitQueue` | The queues, one for each table, and the group commit: who commits, who waits, who is refused. |
| `CommitQueue.Body` | The rows of one request in memory, a batch for each table. The parsers write into it. |
| `CommitQueue.Batch` | One table's rows of one body, as arrays, with the state of their commit. |
| `CommitQueue.Refusal` | The row that the store refused, by its number in the body, and why. |
| `CommitQueue.NotDurableException` | Rows that are visible and not known to be on the disk, in doubt or only late. |
| `IlpParser` | Line protocol from bytes to rows: names, tags, fields, numbers, chunks. |
| `JsonLines` | JSON lines from bytes to rows, by member or as whole documents. |
| `IngestTimestampSink` | What a parser needs of an appender beyond `CdbAppender`: a time in two units, and JSON arrays. |
| `Precision` | The unit of a client's timestamps, `n`, `u`, `ms` or `s`, and its conversion to micros and nanos. |
| `IlpException` | A body that cannot be read, with the line and the character. `JsonLines` throws it as well. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| accept another kind of field in line protocol | `IlpParser.field` | `IlpParserTest`, `IlpChunkTest`, `IlpBytesTest` |
| make numbers faster | the number methods of `IlpParser` | `IlpNumberTest`: the JDK's bits on random numbers |
| map a JSON value to another type | `JsonLines`, and `Store.ingestJsonArray` behind `IngestRows.jsonArray` for arrays | `HttpQueryIngestTest`, and `ArrayTest` for arrays |
| change the size of a group or a wait | the constants of `CommitQueue` | `CommitQueueTest` for how a group forms; no test names the two numbers |
| change what a refused row does to its group | `CommitQueue.Table.replayAll` | `WriteAtomicityTest`, `CommitQueueTest` |
| change the wait for durable rows | `CommitQueue.write`, `Durability` in it | `DurableWriteTest` |

## Where next

- [`server`](server.md): what happens to a body before and after this package.
- [cdb, rows in](../cdb.md#32-post-write-rows-in-as-line-protocol): line protocol as a client writes it.
- [How a commit runs](../modules/cdb.md#4-how-a-commit-runs): what `flush` does.
- [JSON in cdb](../json.md): documents, schemas and arrays.
