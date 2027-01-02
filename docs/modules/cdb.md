# cdb internals

![cdb's internals: the clients, the three doors of the server, the Cdb facade, the engine's packages and the store](../images/mod-cdb-map.svg)

## In one paragraph

cdb is a database of tables of timestamped rows, stored by column and cut by time. It speaks SQL, answers
over HTTP and the PostgreSQL wire, and its published jar needs only a JDK to run. This page is for you if you change
the engine: its packages, the path of a query, the path of a commit, the files, the threads, the dependencies and
the tests.
To use cdb, read
[cdb](../cdb.md) and the [SQL guide](../cdb-sql.md). Why cdb exists:
[ADR 0001](../adr/0001-cdb-comandos-own-database.md).

## 1. The idea: columns, time, files

A table is a folder. A partition is one slice of time, in a sub-folder, or in several when
[late rows cut it](../cdb.md#53-partitions). A column is a file in each of them. Rows sit in timestamp order, so "the
last hour" is a short walk, not a search.

![The files of one table and the format of a log frame](../images/mod-cdb-files.svg)

| File | Holds |
|---|---|
| `_meta` | The table's definition: columns, types, JSON schemas and generated columns, the designated timestamp, the partition unit, the TTL, the dedup keys and whether partitions are compressed. For a materialised view also its query, its refresh clause and the tables it reads. |
| `_txn` | The last checkpoint: each partition's folder, row count and membership. Replaced by a rename, never edited. |
| `_wal` | The write-ahead log: every commit since that checkpoint. |
| `_wal.cut` | What the last open cut off the log as unreadable, when that may have held commits; only for someone to look at. |
| `_view` | Only for a materialised view: the time ranges of each table it reads that are yet to compute, and those it keeps because their rows are gone. |
| `_view.missed` | Empty. Says that `_view` could not be read and lacks changes that came since, so that no later open trusts it. |
| `<column>.sym` | The dictionary of a `SYMBOL` column: each distinct text once. |
| `<partition>.<txn>/<column>.d` | The values: 8 bytes for `LONG`, `TIMESTAMP`, `TIMESTAMP_NS`, `DOUBLE`; 16 for `UUID`, the high half first; 1 for `BOOLEAN`; a 4-byte key for `SYMBOL`. |
| `<partition>.<txn>/<column>.z` | In a compressed partition, in the place of the `.d` file of a number, a time or a `SYMBOL`: blocks of 4,096 rows, each value in 0, 1, 2 or 4 bytes ([store.partition, section 2.9](../packages/store-partition.md#29-compressed-columns)). |
| `<partition>.<txn>/<column>.i` | For `VARCHAR` and `JSON`: 8-byte end offsets into the `.d` file, which holds the UTF-8 text. For `DOUBLE[]` and `LONG[]`: the same offsets, in bytes, into a `.d` file of 8-byte elements. For `BINARY`: the same offsets into the bytes. |
| `<partition>.<txn>/data.parquet` | A detached partition kept as Parquet: the folder's only file, GZIP pages with checksums, cdb's column types in the file's key-value metadata. |

A detached partition keeps its version folder, and `_txn` names it in an `@detached=` entry. A compressed partition's
entry begins with `@packed=`, before `@detached=` if it has both. A partition that late rows cut into parts has one
entry per part, in time order, each begun with `@part=` before any other mark. The folders one commit writes for a
partition after the first have a second number, `<partition>.<txn>.<k>`. A detached partition kept
as Parquet is named in an `@parquet=` entry instead, with its row count, its column count and its smallest and largest
timestamps in the designated column's unit. A Parquet `TIMESTAMP_NS` column is `INT64` with logical type
`TIMESTAMP(NANOS)`, a `UUID` column is `FIXED_LEN_BYTE_ARRAY(16)` with logical type `UUID`, its bytes in the order of
the text, an array column is a three-level `LIST` of `DOUBLE` or `INT64`, and a `BINARY` column is `BINARY` without a
logical type. Partition boundaries and folder names use microseconds. Cdb reads the earlier partition records. A cdb
release from before Parquet partitions refuses an `@parquet=` entry before cleaning up that table's files. For opening a
store on an older release, see [Upgrading cdb](../upgrading.md).

Numbers in the native column files are little-endian. `PartitionBy` offers `NONE`, `HOUR`, `DAY`, `WEEK`, `MONTH` and
`YEAR`. A store holds at most 1,000 tables, a table at most 1,024 columns, a name at most 127 characters.

> **Learn: columnar storage.** A spreadsheet can be saved row by row or column by column. Row by row is good when you
> want one whole row. Column by column is good when you want one fact about many rows, such as the average price.
> The computer then reads one file of prices and nothing else. Values of one type sit side by side, so the processor
> runs through them fast. cdb stores every column as its own file and maps only the files a query names.

> **Learn: time partitions instead of a B-tree.** Most databases find rows with a B-tree, a sorted index that costs
> work at every insert. Data that arrives in time order is already sorted. cdb cuts the table into folders by time and
> keeps rows in timestamp order inside each. A query for a time range picks the folders by name, then finds its first
> row by binary search. Dropping old data means deleting whole folders.

## 2. What it offers

`Cdb` is the entry point of a program that runs cdb in its own process. The root package `dev.marregui.cdb` holds its
other public types: `CdbOptions`, `CdbResult`, `CdbHealth`, `CdbAppender`, `CdbType`, `CdbCancel`, `CdbException`,
`CommitInDoubtException`, `Timestamps` and `Uuids`.

| Call | Does |
|---|---|
| `Cdb.open(root)`, `Cdb.open(root, CdbOptions)` | Opens the store in a folder, creating it when missing, and replays its logs. |
| `run(sql)`, `run(sql, maxRows)`, `run(sql, offset, maxRows, cancel)` | Runs one statement and returns a `CdbResult`. |
| `stream(sql, offset, maxRows, cancel, batches)` | Runs a query and hands its pages to `batches` on the caller's thread, holding none. |
| `run(sql, maxRows, maxLagMillis)`, `run(sql, maxRows, maxLagMillis, cancel)` | The same, reading rows at most that many milliseconds old. |
| `readMaxLagMillis(millis)` | The read lag of a call that names none; 0 by default. |
| `describe(sql)`, `explain(sql)` | The columns a statement would answer, planned and not run; the plan as text. |
| `appender()` | A `CdbAppender`: rows in line-protocol style, committed by `flush()`. |
| `health()` | A `CdbHealth`: suspended tables, commits not yet applied, free space, refusals; from memory, for a monitor. |
| `tables()`, `close()` | The table names, sorted; a clean shutdown with a checkpoint. |

`Cdb` is thread-safe: any number of queries at once, one writer per table.

**Modules.** The repository builds three modules and packs them into the runnable jar:

| Module | Jar | Holds | Needs at run time |
|---|---|---|---|
| `engine` | `cdb-engine-<version>.jar`, about 1 MB | the database and its Java API | the JDK |
| `parquet` | `cdb-parquet-<version>.jar` | partitions kept as Parquet files | `engine`, Apache Parquet Java, Hadoop's client |
| `server` | `cdb-server-<version>.jar` | HTTP, the line protocol, the PostgreSQL wire, `CdbServe` | `engine`; `parquet` for roots with Parquet partitions |

The store finds `parquet` as a service (`ParquetFormats`). Without it, a statement that writes or reads a Parquet
partition is refused and changes nothing, and everything else works. A `BACKUP` of a table with a Parquet partition is
refused too, once it comes to that table, and its unfinished copy is removed.

**Packages.** A program may use the two public packages. Everything under `dev.marregui.cdb.internal` can change in any
release. The packages are listed from the bottom up: a class uses only its own package and the ones above it in this
table, and `CdbLayersTest` checks it. The name of each leads to the page that says how it works inside.

| Package | Role | Main classes |
|---|---|---|
| [`dev.marregui.cdb`](../packages/cdb.md) | Public. The API's values, which every package uses, and `Timestamps` | `CdbType`, `CdbException`, `CommitInDoubtException`, `CdbCancel`, `CdbAppender`, `CdbOptions` |
| [`internal.json`](../packages/json.md) | Checks and predicates over UTF-8 JSON | `Json`, `JsonPath`, `JsonSchema`, `JsonSchemaErrors`, `JsonLookup`, `JsonPredicate`, `JsonOperand`, `JsonEvaluator`, `JsonValue`, `JsonNumber`, `JsonEquality`, `JsonContainment`, `JsonEdit`, `JsonChildren`, `TextPattern` |
| [`internal.request`](../packages/request.md) | What a request asks of a statement beside its text | `StatementOptions`, `WireTexts`, `IngestKind` |
| [`internal.vector`](../packages/vector.md) | A page of rows, by column | `Vector`, `Page`, `Field`, `Cursor`, `VariableColumn`, `TextColumn`, `ArrayColumn`, `BinaryColumn`, `SymbolDictionary`, `Civil` (calendar dates), `TextValues` (text to a number or a boolean) |
| [`internal.store.schema`](../packages/store-schema.md) | A table's definition, and a view's | `TableDef`, `ColumnDef`, `Generated`, `PartitionBy`; `ViewDef`, `ViewInput`, `ViewMapping`, `RefreshPolicy`, `TimeSpans` (sorted time ranges) |
| [`internal.store.files`](../packages/store-files.md) | The files' formats, writes and forces | `TableFiles`, `ViewFiles` (the text of `_view`), `StoreFiles`, `StoreDiagnostics`, `ExternalFiles` (the files folder), `ExternalFile` |
| [`internal.store.wal`](../packages/store-wal.md) | The log and the rows it holds until they are applied | `Wal`, `RowBlock`, `BlockArenas` |
| [`internal.store.partition`](../packages/store-partition.md) | One partition: reading it, rewriting it, keeping it as Parquet | `Version`, `PartitionReader`, `PartitionRewrite`, `Dedup`, `Mappings`, `SymbolTable`, `ZoneMap`, `RangeLoops`, `ColumnPacker`, `PackedColumn`, `Retention`, `ParquetFormat`, `ParquetInflate`, `ExternalParquet`, `ExternalRows`, `ExternalSchema` |
| [`internal.parquet`](../packages/parquet.md) | The Parquet file of a detached partition, and the Parquet files of `read_parquet` (module `parquet`) | `ParquetPartitionCodec`, `ExternalParquetReader`, `FileGroups`, `GroupRows`, `FileColumn`, `ListValues`, `PageCodecs` |
| [`internal.store`](../packages/store.md) | Snapshots, commits and the threads behind them, which share the locks of section 5 | `Store`, `TableState`, `DefaultWriter`, `GeneratedColumns`, `Applier`, `ApplySchedule`, `Checkpointer`, `Checkpoint`, `Compressor`, `LogForcer`, `IlpAppender`, `StorageBudget`, `Views` and `ViewState` (what each view has yet to compute) |
| [`internal.sql`](../packages/sql.md) | Text to a syntax tree | `Lexer`, `Parser`, `Ast`, `SqlJson` (where a JSON value starts in a statement) |
| [`internal.plan`](../packages/plan.md) | The plan tree | `Plan`, `Bound`, `ColumnUse`, `PlanText` |
| [`internal.expr`](../packages/expr.md) | Expressions and functions, with their type rules | `Functions`, `ScalarFunctions`, `Signatures`, `Aggregate`, `Arithmetic`, `Comparison`, `Logic`, `Cast`, `InSet`, `Like`, `TimeFns`, `DateFormat`, `TextFns`, `BinaryFns`, `JsonFns`, `GeneratorFns` |
| [`internal.agg`](../packages/agg.md) | Aggregate functions | `Accumulator`, `Aggregates`, `VarianceAccumulator` and other implementations |
| [`internal.exec.pool`](../packages/exec-pool.md) | The threads of parallel queries, of Parquet files read ahead and of an `INSERT`'s files | `QueryPool`, `QueryContext` |
| [`internal.catalog`](../packages/catalog.md) | Table, column, partition, write-ahead log and storage listings; the rows of files | `Catalog`, `Listings` (`tables()`, `SHOW COLUMNS`, `show_wal()`, `SHOW STORAGE`), `FileCursor`, `ParquetFrames`, `FileTerms`, `CsvRows`, `CsvRecords` |
| [`internal.planner`](../packages/planner.md) | A syntax tree to a plan: names, types and the shape of the work | `Planner`, `SelectPlanner`, `Binder`, `EachQueryBinder`, `Ddl`, `GeneratedColumn`, `Pruning`, `ScanTerms`, `Pushdown`, `FileSources`, `Times`, `ViewPlanner` |
| [`internal.exec`](../packages/exec.md) | Operators over pages of rows, and the runners of statements that change data | `Executor`, `ScanCursor`, `FilterCursor`, `GroupByCursor`, `SampleByCursor`, `LatestOnCursor`, `SortCursor`, `LateReadCursor`, `JoinCursor`, `SpanJoinCursor`, `AsOfJoinCursor`, `AsOfRight`, `JsonEachCursor`, `EachRows`, `WindowCursor`, `ExchangeCursor`, `Frames`; `InsertRunner`, `ReplaceRunner`, `UpdateRunner`, `DeleteRunner`, `AlterRunner`, `ColumnRunner`, `DropRunner`, `BackupRunner`; for views `ViewSpans`, `ViewReads`, `ViewRunner`, `ViewRefresher` |
| [`dev.marregui.cdb`](../packages/cdb.md) | Public. The API's entry points | `Cdb`, `CdbResult`, `CdbHealth` |
| [`internal.entry`](../packages/entry.md) | The server's door to the engine, one layer with the entry points | `Engine`, `Answer`, `StatementKind`, `RowPage`, `PageColumn`, `AnswerMemory`, `EngineSetup` |
| [`internal.server.wire`](../packages/server-wire.md) | What both listeners share: SQL text with parameters, values as text and binary, limits, access | `PgSql`, `PgTypes`, `TimestampTexts`, `PgOutput`, `JsonWriter`, `ArrowWriter`, `QueryBody`, `Limits`, `Access`, `Role`, `Metrics` |
| [`internal.server.ingest`](../packages/server-ingest.md) | Rows from a request to a commit | `IlpParser`, `JsonLines`, `CommitQueue` |
| [`dev.marregui.cdb.server`](../packages/server.md) | Public. The listeners (module `server`) | `CdbServer`, `PgServer`, `Secrets`, `Tls` |
| [`dev.marregui.cdb`](../packages/server.md) | The server's `main` (module `server`); its name is the one every start command uses | `CdbServe` |

`CdbType` has twelve types: `BOOLEAN`, `LONG`, `DOUBLE`, `TIMESTAMP`, `SYMBOL`, `VARCHAR`, `JSON`, `TIMESTAMP_NS`,
`UUID`, `DOUBLE_ARRAY`, `LONG_ARRAY` and `BINARY`. Each type has a reserved NULL value; that of a `BOOLEAN` is the byte
3, and a column that can hold it needs `_meta` format 11 ([decision](../adr/0037-cdb-null-boolean.md)). Both timestamp
types reserve the smallest signed long. A `TIMESTAMP_NS` column needs `_meta` format 4 or later. The column layout and
WAL still hold one long for a timestamp, in the unit declared by its type.

A `UUID` is two longs, the high half first, in column files, the log, row blocks and vectors. NULL is the smallest
signed long in both halves, so one half alone never decides it. `Uuids` holds the type's text form, its order (both
halves unsigned, which is the order of the text), its hash and its NULL test, and every layer calls it. A `UUID` column
needs `_meta` format 5 or later. `ZoneMap` keeps the high halves of a `UUID` column and serves `=` alone: a block whose
range excludes the constant's high half is skipped. The other comparisons read every block.

An array is stored as a text is: bytes in `.d` and an end offset in `.i`. Code that only moves such a value asks
`CdbType.isVariable()` and serves both. `TableFiles.unit` gives the size of an element, 1 byte or 8, and
`Version.checkedEnd` refuses an end that is no multiple of it. In a vector, `VariableColumn` holds the offsets, the
growth and the memory count, `TextColumn` adds the characters and `ArrayColumn` the elements. Code that would
order or hash a value refuses an array through `Vector.arrayRefused`. `ArrayFns` holds the functions, element access
and element-wise arithmetic; it calls `Arithmetic` and `Folds` per element, as the functions over numbers do.
`ArrayElementAccumulator` keeps one accumulator of numbers per position. An array column needs `_meta`
format 6 or later.

A `BINARY` is stored as a text is, with a unit of 1 byte and no UTF-8 check. It is neither `isText()` nor `isArray()`,
so code that asks only those two passes it by: ask `isVariable()` to move a value, and `Vector.isKeyType` before
ordering or hashing one. `BinaryColumn` holds the values of a vector and `BinaryFns` the functions. A
`BINARY` column needs `_meta` format 8. A table is written in the lowest format that has all it declares; one with
`COMPRESSION ON` needs format 9, the table of a materialised view format 10, and one with a `BOOLEAN` column that can
be NULL format 11. So does a view whose query would answer otherwise under the rules of 1.16
([decision](../adr/0041-cdb-postgresql-answers.md)).

`JSON` is stored, read and compared as `VARCHAR` (`CdbType.isVarchar()`). The schema lives once per column in `_meta`
formats 3 to 11, with a marker for pending history validation. cdb still reads definitions in formats 1 and 2. Schema
rules compile when a definition is created or loaded. The row writer checks JSON grammar and, for new values, the
compiled rules before copying the bytes into the pending row block. WAL replay restores values admitted under the
definition in force at the time.

A [generated column](../json.md#3-keep-a-value-of-a-document-in-its-own-column) is an ordinary column whose `ColumnDef`
has a `Generated`: the JSON column it reads, the path, and whether the value is text or JSON. It needs
`_meta` format 7 or later. `GeneratedColumn` accepts the declared expression. Every write path ends a row in
`DefaultWriter.endRow`, and there `GeneratedColumns` copies the document out of the pending row block once, searches it
once for each column and fills the columns in. `JsonLookup` finds the value and `TextValues`, `Timestamps` and `Uuids`
convert it; the lookups and casts of `internal.expr` call the same classes, so a stored value and a query agree. The
log holds the filled values, and replay leaves them as they are. The scan sees a stored column, so the zone map prunes
on it.

A checked schema change holds the writer lease and apply lock. It drains queued WAL transactions, scans the
column in bounded batches and publishes the definition through a checkpoint. `_meta.prev` keeps the prior
definition recoverable until `_txn` names the schema change. Row files retain their layout.
For the SQL forms and schema lifecycle from a user's perspective, see [JSON in cdb](../json.md).

## 3. How a query runs

![A query: parse, plan, prune, a tree of cursors, a snapshot](../images/mod-cdb-query.svg)

1. **Parse.** `Lexer` and `Parser` turn the text into an `Ast`.
2. **Plan.** `Planner` and `Binder` resolve names and types and build a `Plan`, a sealed tree: `Scan`, `Filter`,
   `Project`, `Aggregate`, `SampleBy`, `LatestOn`, `Distinct`, `Sort`, `Limit`, `SetOp`, `Join`, `AsOfJoin`, `JsonEach`,
   `Window`, `Source` (a listing), `FileScan` (the rows of files), `Shared` (a `WITH` query read more than once),
   `ViewScan` (a materialised view) and `Explain`. A statement that changes data is a
   `Plan.Change`, such as `Insert`, `Update` or `DropTable`. `Pruning` narrows the time range from `WHERE`. `ScanTerms`
   turns each top-level `column <op> constant` into a scan term, unless another `AND` term could fail on a row (text
   read as a time, `substring` with a negative length): then the whole `WHERE` stays one filter, so a query fails on the
   same rows whatever the scan skips. Over a join, `Pushdown` moves each `AND` term that names one side's columns to
   that side (a `LEFT` join's right side keeps its terms above the join), where it narrows that side's scan the same
   way; it moves nothing when a term, or an `ON`, filter, projection or aggregate below the join, could fail. Over an
   ASOF join, which answers one row per left row, the terms on left columns that cannot fail move to the left; the
   right's stay above.
3. **Prune.** `ColumnUse` keeps only the columns the plan names, on each side of a join too. An ASOF join keeps of
   each right row only the columns read above it, its keys and its timestamp.
4. **Execute.** `Executor` builds one `Cursor` per plan node. Each cursor pulls a `Page` of up to 1,024 rows from
   the one below. A page is also full once it holds 960 KiB of text, arrays and bytes (`Page.isFull`), so any page may
   be short, not only the last. The document whose elements `json_each` lists first in a page does not count
   (`Page.leaveOutTexts`). A `Vector` holds one column of the page as a primitive array.
   A [subquery over the JSON of one row](../json.md#24-compute-over-the-array-of-each-row) is an expression:
   `EachQueryBinder` binds it with the row's columns it reads as arguments, and `EachRows` computes a page of rows
   at once, walking their elements in one pass and aggregating them by row number. It runs per frame like any other
   expression, and checks the query's cancel at each page of elements.
   The columns of a [`json_each(… COLUMNS(…))`](../json.md#23-turn-arrays-into-rows-and-rows-into-arrays) are no
   columns of its rows: `Rel` holds each as an expression over `value`, and `Binder` puts it where the name stands, so
   every later step sees the query written out.
5. **Read.** The scan takes a snapshot with one `Version` per attached partition. A column file is mapped into
   memory on its first read, through the JDK's `MemorySegment`.

Add a built-in that uses ordinary `name(args)` syntax to `ScalarFunctions`. Each declaration gives the binder
its argument and return type rules, and the executor its vector factory and evaluation properties.
`round` uses one declaration for both arities. The factory compiles a typed call once for its cursor, then the
resulting `VectorFn` evaluates each page. To accept quoted literals for `TIMESTAMP` parameters, add coercion
before the signature check in `Binder.function`. Its `timestampArg` helper supplies one position.
`datediff` also converts its other timestamp argument in the binder. Add the function to the appropriate
evaluation-safety list in `FunctionsCannotFailTest`.

The scan avoids work in six ways:

| Trick | What happens |
|---|---|
| Time range | Binary search on the timestamp file finds the first and last row of the range. |
| Zone map | Each block of 4,096 rows keeps its minimum, maximum and "has NULL". A block that cannot match is skipped. |
| Late materialisation | The scan tests its first term on 1,024 rows, each later term only on the rows still kept, then gathers only the rows that pass. A comparison with a constant is done here alone, without a filter above the scan. Every 8 chunks it reorders its terms, the one that keeps the fewest rows first. |
| Late read | `ORDER BY … LIMIT` of at most 10,000 rows reads the sort columns first, the rest for kept rows only. |
| Newest first | `LATEST ON` and `ORDER BY ts DESC` scan from the newest partition. An `ASOF JOIN` looks back so for the last right rows before its left starts. |
| Spans of a join | A join that bounds the right's time by the left's rows reads a much smaller left first, then only the right rows in its spans. |

A cursor may lend its page instead of handing over a new one (`Cursor.borrow()`). Only twelve classes may
borrow, and a test holds the list ([ADR 0009](../adr/0009-cdb-page-borrow.md)).

**Parallel queries.** A scan with its filters and projections is cut into frames of 65,536 rows. Each frame is a
job on `QueryPool`, whose threads are named `cdb-query-<n>`. The consumer merges the partial answers in frame
order. Pool size leaves the frame boundaries and merge order fixed. Floating-point aggregates can round differently
from an unframed calculation
([ADR 0005](../adr/0005-cdb-parallel-queries.md)). By default the pool has one thread fewer than the machine has cores.

**Query memory.** Every structure that keeps rows restates its size to the query's account, `QueryMemory`, after each
page: `RowsBuffer`, `AggTable`, the rows `SharedRows` keeps of a repeated `WITH` query, the frames read ahead (at most 2
MiB of them for a query `Cdb.stream` runs), `CdbResult`. An operator finds the account with `QueryMemory.current()` when
it is built. `Cdb.run` opens the account, and each pool worker binds it while it runs one of the query's frames. A new
operator that keeps rows must hold them the same way, and `QueryMemoryLimitTest` gets a statement for it ([cdb
§9.1](../cdb.md#91-query-memory), [ADR 0023](../adr/0023-cdb-query-memory.md)).

> **Learn: a snapshot.** Imagine photographing a whiteboard before someone keeps writing on it. You read your photo;
> they write on the board; neither waits. cdb gives each query such a photo: the list of partition folders and row
> counts at that moment. A writer never changes rows a photo shows. It appends past the counted rows, or builds a new
> folder. So a reader never blocks a writer, and its answer is consistent.

## 4. How a commit runs

![A logged commit is logged, queued, answered and applied later; a direct one checkpoints first](../images/mod-cdb-write.svg)

A commit takes one of two paths.

| Path | When | Order of work |
|---|---|---|
| Logged | Fewer than 100,000 rows and an estimated log payload below 16 MiB, with no definition change, truncate or partition drop | Append one frame to `_wal`, force it (or leave it to the timed force), queue the rows for the `Applier`, answer. The `Applier` writes the column files later. |
| Direct | At least 100,000 rows, an estimated log payload of at least 16 MiB, a definition change, a truncate, a table rewrite (`UPDATE`, `DELETE` or a `REPLACE WHERE` that removes rows), or a partition change | Apply the queued commits, write any changed column files, checkpoint, answer. |

Before either path, a commit that adds or rewrites rows passes `StorageBudget` (`DefaultWriter.admit`): the file
system's free space must hold the bytes its values take on disk (`diskBytes`), twice for a logged commit; the committed
rows its apply writes anew (`PartRules.rewriteBytes`: the part each row falls in and the partition's tail, by
`PartRules.appendable`, the rule `writePartitions` uses, with the columns a partition lacks written NULL); the bytes the queued commits' applies will write (`TableState.Queued.diskBytes`); and a
64 MiB reserve. With a storage limit (`CdbOptions.storageLimitBytes`), the root's measured bytes plus the queued bytes
plus the commit must fit. An `UPDATE`, or an `ADD COLUMN` of a generated column, passes it once at its commit, for the
columns it writes in all its partitions (by its new values when the table has no partitions); a commit that truncates or
drops partitions and appends rows passes it by those rows, unless it is a `DELETE` (`TableWriter.markDelete`); an
`ATTACH` of a Parquet partition passes it once, in the writer, by its values decoded
(`ParquetPartitionCodec.decodedBytes`: the footer's uncompressed sizes for plain pages, the values read for a text
column of dictionary or delta pages, 8 bytes per element for an array) plus the slot of each value, at least 8 bytes; an
import of a Parquet partition (`importDetachedParquet`, a restore) passes it by the file's size. What a direct commit,
an `ATTACH` or an import writes counts as applying until it is written, then as admitted (`StorageBudget.landed`), so a
measure under way when it lands does not take it off. A refusal writes nothing. The `Applier` is never checked, so
commits answered from the log are always applied. With a limit, a `cdb-storage-<root>` thread measures the root every 10
s and after each refusal ([ADR 0018](../adr/0018-cdb-storage-budget.md)).

For `DETACH PARTITION`, `ATTACH PARTITION` and `DROP DETACHED PARTITION`, the direct path applies queued commits and
then checkpoints membership. A native detach or attach keeps the partition's column files. `DETACH … TO PARQUET` first
writes each named native partition, attached or detached, as one Parquet file in a new version folder, reads it back
and compares every row before the file may be published (`ParquetPartitionCodec`). `ATTACH` of a Parquet partition
first writes its column files in a new version folder (`ParquetInflate`). One statement converts every partition it
needs to change, forces the new files and their folder entries, and then commits the whole list with one replacement
of `_txn`. A failure before that rename deletes the new folders. A reader that already holds a snapshot keeps the old
folders until it releases them, and a new snapshot leaves detached partitions out. Until then the disk holds both
forms of every converted partition; how much space to keep free is in [cdb §7.2](../cdb.md#72-remove-data-yourself).

`COMPRESS PARTITION` and `DECOMPRESS PARTITION` take the same path: new folders written by `ColumnPacker`, forced, and
named by one replacement of `_txn`. For a table with `COMPRESSION ON` the `Compressor` thread does it without a
statement. It writes the compressed files of a closed partition from a snapshot, into a folder no transaction names, and
forces them. Then it takes the writer, checks that the partition is still the one it read, links the files into a new
version folder and checkpoints. So a commit waits for the change of names and not for the compression
([ADR 0034](../adr/0034-cdb-compressed-partitions.md)).

**Materialised views.** Every commit into a table that a view reads also marks a time range, from its first changed row
to its last, in `Views`, before the commit can be read. That is all a write pays for a view. The marks are in the time
of the table. `ViewSpans` turns them into the buckets of the view, by the mapping that `ViewPlanner` found when the view
was made. A read of the view is a `ViewScan`: `ViewReads` cuts its time range into pieces, and reads the unmarked ones
from the view's table and computes the marked ones with the view's query. A refresh computes marked buckets and puts
them into the view's table as an `INSERT … REPLACE WHERE` does. Partitions that are dropped, detached or expired mark
nothing, except in a view with the mapping `FULL`: their buckets are kept, and `Views` remembers their ranges as gone
until rows are written there again. The marks go to the file `_view` when the store closes, and at each checkpoint of
the view or of a table it reads, before that table's `_txn` is replaced; the replay of the logs marks what came after
([ADR 0035](../adr/0035-cdb-materialised-views.md), [cdb SQL](../cdb-sql.md#114-materialised-views)).

The applier is one thread per store. It takes each table's queued commits in log order, up to 100,000 rows a
batch. Its pause between rounds adapts between 100 ms and 5 s. Queued rows wait in native memory (`RowBlock`,
`BlockArenas`); once the queued commits pass an estimated 64 MiB, a new commit waits up to 10 s for the applier.
The applier never waits for a table's apply lock: when another thread holds it (a checkpoint, a direct commit, or a
partition change that converts whole partitions for seconds), the applier skips that table and comes back to it 10 ms
later, so the other tables' commits keep being applied. Three failures in a row suspend the table's applying
([ADR 0003](../adr/0003-cdb-applies-commits-from-its-log.md),
[ADR 0008](../adr/0008-cdb-row-block-epochs.md)).

A batch lands in one of three ways:

| Rows are | The writer |
|---|---|
| In a new partition | Creates the folder. |
| After every committed row | Appends to the column files in place. |
| Anywhere else, or duplicates of upsert keys | Writes a new folder: two sorted runs merged, the last write winning (`Dedup`). |

A **checkpoint** forces the column files, replaces `_txn` by a rename, deletes replaced folders and cuts the log back
to its header. It runs after 256 applied commits, 16 MiB of log, 30 s without a checkpoint, a direct commit, or at
close. A direct commit and the close checkpoint on their own thread. For the other three, the applier hands the table to
the checkpointer, a second thread of the store: it checkpoints one table after another, each under that table's apply
lock, so a slow force of one table does not hold back the applies of the others. A table that waits its turn is still
applied, so its log grows: past four checkpoints' worth, 64 MiB, each commit into it waits up to 10 s for the
checkpoint.

**Late rows.** A snapshot lists a partition as one `Version` or as several, its *parts*: neighbours with the same lower
bound, in time order, no timestamp in two. A query reads them as it reads partitions, so nothing on the read path knows
of them; `PartitionReader.partsEnd` finds where a partition ends for the statements that take it whole.
`DefaultWriter.PartsWrite` gives each new row to the last part that starts at or before it. Rows in the gap after a part
that takes no more go to the part after it while that one is short, so a gap filled newest first does not leave a part
per commit. A late row cuts its part: older rows stay, as a `Version` of the same folder with fewer rows, and nothing is
appended to that folder again (`TableState.torn`). A *piece* is 65,536 rows, or a 64th of the partition when that is
more. The last part is cut where the late row falls or further from its end: at least 16,384 rows from it, and up to
twice as far as the late rows reach. Another part is cut only when it is longer than two pieces. A part of which less
than half a piece would stay is written anew whole, and so is a compressed one. The rest is written in pieces. The last
part, the tail, is written anew by each batch with late rows. When it holds twice the rows `LateTail` keeps, the oldest
move to the end of the part before it. See [ADR 0038](../adr/0038-cdb-partition-parts.md).

**Changes to committed rows.** No path writes into a column file below the rows its version committed: appends go past
the end, and anything else writes a new version folder. So a new version hard-links the files of every column it does
not change from the version before (`StoreFiles.link`, a copy where the file system has no hard links), and a reader
of the old version still reads its own rows. `TableChange.rewritePartitions` runs `UPDATE` and `DELETE` partition by
partition: it first scans only the columns the condition reads and skips a partition with no match. For a matching
partition, `DELETE` drops it (`TableWriter.dropPartition`) and appends the rows that stay; `UPDATE` appends every row
of it with the assigned columns only, and `TableWriter.replaceColumns` writes those columns into a new version that
links the rest. The generated columns that read an assigned column are written with it. An `ADD COLUMN` of a generated
column takes the same way for every partition, the new column alone being written, in the transaction that adds it
(`AlterRunner`). Until the commit, memory holds the replaced columns of every partition and, for one partition at a
time, the columns they are computed from. A table without partitions is rewritten whole. `INSERT … REPLACE WHERE`
(`ReplaceRunner`) takes the writer, reads the snapshot that holds every answered commit, and finds the rows of its
ranges by their positions, since a partition is sorted by time. It drops each partition with a row in them, appends
again the rows such a partition keeps, then appends the query's rows. One direct commit carries it all, so memory
holds the new rows and the kept ones until then. When no row lies in the ranges, it commits as any `INSERT`.
`Pruning.ranges` reads the condition, with the rules that narrow a scan ([ADR
0029](../adr/0029-cdb-replace-where.md)). `DROP COLUMN` and `RENAME COLUMN` write no rows: the commit gives each
partition a new version of links under the new names, and a renamed `SYMBOL` column keeps its dictionary. Each of
these is a direct commit.

> **Learn: a write-ahead log.** Before a careful cook changes the kitchen, they write the order on a slip and pin it
> up. If the lights go out, the slips say what was promised. A database does the same: it appends each commit to one
> file and makes the disk confirm it, then answers. Appending to one file is fast; updating many column files is slow
> and can wait. After a crash, cdb reads `_txn`, then replays the frames of `_wal`
> ([ADR 0002](../adr/0002-cdb-write-ahead-log.md)).

> **Learn: a CRC.** A CRC is a short number computed from a block of bytes, like a fingerprint. Write the block and
> its fingerprint together. On reading, compute the fingerprint again; if the two differ, the block is damaged. A
> power cut can leave half a frame at the end of the log. cdb stores a CRC32C in every frame, mixed with a random
> salt, and cuts the log at the first frame that fails.

**A timed force.** By default (`--log-force-ms 0`) there is no `LogForcer`, and each logged commit is forced
before its answer. With a timed force a logged commit is answered once written, unforced. The thread
`cdb-log-force-<root>` keeps one deadline per log, the interval after its first unforced record, and forces the logs
that are due one after another, outside every lock: the interval is a setting, not a bound on how late a force can
come. A durable request's wait brings its log's deadline to now. The settings and the durable request are in
[cdb §6.1](../cdb.md#61-two-dials-how-safe-how-fresh); the reasons in
[ADR 0006](../adr/0006-cdb-timed-log-force.md).

**Group commit.** In the server, `CommitQueue` lets one request commit for every request queued on the same
table. One force then pays for many writers. Tables commit in parallel.

## 5. Readers, writers and threads

A reader holds its snapshot and never blocks a writer. It waits only when it asks for rows fresher than
the applier has published, and then at most 10 s. A cancellation can end that wait early, including a wait for
source rows within a change statement. The read-lag settings are in
[cdb §6.1](../cdb.md#61-two-dials-how-safe-how-fresh).

A change waiting for a table's writer lease checks the statement's token at intervals of at most 50 ms while
waiting on the lease condition. Its source queries also check the token. INSERT checks it between source pages and
immediately before commit, releasing its writer and discarding staged rows if cancelled. A commit already in
progress and its subsequent durability wait report their own outcomes.

A writer takes locks in one fixed order, so two writers cannot deadlock:

1. the table's lease (`TableState.lease`), one writer per table
2. the apply lock (`TableState.applyLock`)
3. the log's monitor (`Wal`)
4. the force monitor
5. the state lock (`TableState.lock`)

`Views` has a lock of its own for the marks. It is taken last and held for a few steps in memory, never over a file.

| Thread | Kind | Work |
|---|---|---|
| `cdb-applier-<root>` | platform | Writes logged commits into the column files, hands a table due for a checkpoint to the checkpointer. |
| `cdb-checkpointer-<root>` | platform | Checkpoints the tables the applier hands it, one after another. |
| `cdb-compressor-<root>` | platform | Compresses closed partitions of the tables with `COMPRESSION ON`. |
| `cdb-view-refresher-<root>` | platform | Refreshes the materialised views, one after another, each when its refresh clause says so. |
| `cdb-query-<n>` | platform | Runs the frames of parallel queries. |
| `cdb-log-force-<root>` | platform | Forces the log on a timer, when that option is on. |
| `cdb-storage-<root>` | platform | Measures the data root every 10 s and after a refusal, when a storage limit is set. |
| `cdb-http-<n>` | virtual | One per HTTP request. |
| `cdb-http-deadline-<port>` | platform | One scheduler for HTTP statement deadlines. |
| `cdb-pg-accept-<port>` | platform | Accepts PostgreSQL connections. |
| `cdb-pg-session-<port>-<n>` | platform | One per admitted PostgreSQL connection, up to 64 plus four cancel-only connections per listener. |
| `cdb-pg-deadline-<port>` | platform | One scheduler for PostgreSQL startup and statement deadlines, and for closing a client that takes nothing of what is sent to it or does not finish a large message. |
| `cdb-serve-shutdown` | platform | The shutdown hook of `CdbServe`: holds the exit until the store has closed. |

In cdb's own code, only `CdbServe`, `Admission`, `PgServer`, `QueryDeadlines`, `Applier`, `Checkpointer`, `Compressor`,
`QueryPool`, `LogForcer`, `StorageBudget` and `ViewRefresher` create threads. A test checks cdb's own bytecode
([ADR 0004](../adr/0004-cdb-threads.md)). Every 10 s the applier releases the mapped files of each version no read used
for 60 s, so a version's files are released 60 to 70 s after its last read
([ADR 0007](../adr/0007-cdb-heap-reduction.md)).

## 6. The server

`CdbServe` runs the engine as a process of its own:
`java --enable-native-access=ALL-UNNAMED -cp cdb-<version>.jar dev.marregui.cdb.CdbServe <root> <port>` (the flag keeps
JDK 25 from warning when the bundled Hadoop code loads), or `./gradlew serve -Proot=<folder>` from the repository. It
opens an HTTP listener, and with `--pg-port` a second one for the PostgreSQL wire:

| Listener | Speaks |
|---|---|
| `CdbServer` | `GET /exec?query=…` answers JSON; `POST /query` takes the statement and its parameters in the body (`QueryBody`) and answers JSON or JSON lines; `/arrow` takes a query either way and answers an Arrow stream (`ArrowWriter`), one batch or more for each page `Cdb.stream` hands over, at most 16 streams at once beside the other requests; `POST /write` takes line protocol; `POST /ingest/<table>` takes JSON lines (`JsonLines`); `GET /ready` and `GET /metrics` (`Metrics`) tell the server's state from `Cdb.health()` |
| `PgServer` | A subset of the PostgreSQL wire protocol 3.0; counts its connections and statements in the `Metrics` of the `CdbServer` it is started with |

`Limits`, `CdbServer` and `PgServer` hold the bounds a request meets; their values are in [cdb §9](../cdb.md#9-limits).
`PgServer` gives a new connection 10 s to finish its startup. At capacity, up to four more connections may send a cancel
request within one second each, including any preceding SSL or GSSENC negotiation. With `--auth-dir`, `Secrets` reads
two files there, `secret` and `secret.readonly`; `Role` is `OWNER`, `READ_ONLY` or `NONE`. `Access` lets a read-only
caller run queries, `SHOW` and `EXPLAIN` only. With `--tls-dir`, `Tls` reads a PKCS12 keystore into one `SSLContext`:
`CdbServer` runs the JDK's `HttpsServer` instead of `HttpServer`, and `PgSession` answers an SSL request with `S` and
continues on the socket `PgServer` layers TLS over, refusing a startup that did not secure its connection and any bytes
sent between the SSL request and the handshake. Ports, flags and the folder layout are in [cdb](../cdb.md). The reasons
are in [ADR 0012](../adr/0012-cdb-destructive-sql-explain-and-access.md).

## 7. Dependencies allowed

- At run time cdb needs JDK 25 and the libraries that write and read Parquet partitions: Apache Parquet Java
  (`parquet-hadoop`), the Hadoop client API and runtime, and `slf4j-jdk14`, which sends their logging to the JDK's
  logger. Parquet's native Snappy and Zstandard codecs are left out; cdb writes GZIP, which runs in Java. `read_parquet`
  decodes Snappy and Zstandard with aircompressor, which is Java alone. The versions are in `gradle/libs.versions.toml`
  and the reasons in [ADR 0015](../adr/0015-cdb-detached-parquet.md).
- The published `cdb-<version>.jar` carries these libraries inside it, with the Parquet, Hadoop, aircompressor and SLF4J
  packages moved under `dev.marregui.cdb.internal.shaded`, so they do not meet an embedder's own copies. The jar is
  about 63 MB, 42 MB of it Hadoop, against about 1 MB for cdb's own classes. Some libraries they bring keep their
  package names: Commons Logging, Commons Pool, JTS, `javax.annotation`, and the copies of Jackson, fastutil, Thrift and
  OpenHFT that Parquet itself ships under `shaded.parquet`. The jar registers no JVM-wide service providers (StAX, name
  service) for them. A program that takes the module jars instead brings `parquet`'s libraries itself, or leaves
  `parquet` out.
- At compile time it adds JetBrains `annotations` (`compileOnly`), which never reach the jar.
- The tests add JUnit 6, AssertJ, ArchUnit, Lincheck, DuckDB and the PostgreSQL JDBC driver, the client the wire tests
  connect with. The versions are in `gradle/libs.versions.toml`.
- A program that embeds cdb depends on the runnable jar, or on `cdb-engine` alone, and calls `Cdb`; anything else
  reaches cdb over a door of the server. comando is one such embedder; the rule of which of its classes may call cdb
  lives in [comando's docs](https://github.com/marregui/comando/blob/main/docs/modules/db.md).

## 8. Tests

| Command | Runs |
|---|---|
| `./gradlew test` | Every test class of the three modules, and the rules between them. |
| `./gradlew testPageReuse` | The tests of the cursors, joins, windows, sorts, limits and as-of joins again with `Page`'s assertions off, so lent pages are refilled. |
| `./gradlew check` | `test`, `testPageReuse` and Checkstyle. |

A failed randomised test prints its seed; you replay it with the named environment variable, or with the property the
test prints: `CDB_ASOF_SEED0=7` is `-Dcdb.asof.seed0=7`. One rule in `build.gradle.kts` hands both to every test
([development](../development.md)).

| Test | Proves | Replay |
|---|---|---|
| `StorePowerCutTest` | A seeded workload survives a power cut at every point of a simulated disk; adversarial images and cuts during recovery are checked at every sixth point, every third with `CDB_POWERCUT_FULL=true`, which CI runs every night. | `CDB_POWERCUT_SEED` |
| `StoreDropPowerCutTest` | Simulated power cuts preserve a valid partition membership and the rows it names. | `CDB_POWERCUT_SEED` |
| `StoreWalTest` | The log's format, torn tails and replay. | `CDB_WAL_SEED` |
| `ArrayStoreTest` | Random arrays, NULL, empty and up to 100,000 elements, equal a plain list after a crash, a rewrite, a Parquet round trip, a restore and a reopen. | `CDB_DESTRUCTIVE_SEED0`, `CDB_DESTRUCTIVE_SEED1` |
| `ArrayDifferentialTest` | Every array function, operator, slice, cast and aggregate equals a plain loop over random arrays, NULL, empty and up to 100,000 elements, serial and parallel. | `-Dcdb.exec.seed` |
| `PgRowMemoryTest` | A row too large for the heap is an error on the PostgreSQL wire, and the connection goes on. | |
| `BinaryStoreTest` | Every byte value, NULL, empty and more than 1 MiB come back equal after a crash, a rewrite, a Parquet round trip and a reopen. | `CDB_DESTRUCTIVE_SEED0`, `CDB_DESTRUCTIVE_SEED1` |
| `BinaryDifferentialTest` | `length`, `=`, `encode`, `decode`, `convert_from` and `convert_to` equal plain Java over random bytes. | `CDB_EXEC_SEED` |
| `BinaryWireTest` | The same values written through each door read back equal through each door. | `CDB_BINARY_WIRE_SEED` |
| `CorruptArrayTest` | An array offset that cuts an element, passes its file or goes backwards is refused by name. | |
| `ArrayWireTest` | Random arrays written through each door and by SQL read back equal through each door, up to 100,000 elements; a malformed one is refused or read right, and nothing of a refused request is stored. | `CDB_ARRAY_WIRE_SEED` |
| `StoreApplyEquivalenceTest` | Applying in batches equals applying one commit at a time. | `CDB_APPLY_SEED` |
| `PartitionRewriteModelTest` | Seeded commits, late ones among them, read back as a plain list does, for partitions written whole and for ones cut into parts of a few rows, through reopens, renames, compression, detach and attach. | `-Dcdb.rewrite.seed` |
| `CutPartitionTest` | Every statement and a backup answer on a partition in parts as on the same rows in one. | |
| `ColumnShareTest` | `UPDATE`, `DELETE`, `DROP COLUMN` and `RENAME COLUMN` rewrite only the partitions and columns they change; the rest keep their files (same inode), the rows match a table written directly, and a held reader keeps its rows. | |
| `GeneratedColumnTest`, `GeneratedStoreTest`, `GeneratedColumnWireTest` | For random documents written through every door, each generated column equals the `CAST` of its lookup in a query, row by row and for every type, also after an `UPDATE`, `ADD COLUMN`, a reopen from the log, deduplication, a restore, a detach and attach, and a rename. | `CDB_GENERATED_SEED` |
| `GeneratedColumnDdlTest` | What a generated column's declaration accepts and refuses; `SHOW CREATE TABLE` creates the same table. | |
| `ColumnChangePowerCutTest` | Column changes, an `UPDATE` in place, an append after it, a `DELETE` and an `INSERT … REPLACE WHERE` survive a power cut at every point of a simulated disk that models hard links. | `CDB_POWERCUT_SEED` |
| `ColumnAddPowerCutTest` | A table that was never checkpointed opens with every row after a power cut or a failed force in a column change or a refused `SET TTL`, and a column an appender adds to an empty table comes with its row or not at all. `CDB_POWERCUT_FULL=true` tries every point. | |
| `ReplaceWhereTest`, `ReplaceWhereWireTest` | For random tables, ranges and queries, `INSERT … REPLACE WHERE` leaves the rows a `DELETE` and an `INSERT` leave, twice the same, and the files outside the range stay the same files; what it refuses changes nothing; over HTTP and the PostgreSQL wire too. | `CDB_REPLACE_SEED0`, `CDB_REPLACE_SEED1` |
| `JsonSchemaErrorsTest` | For random schemas and documents, the first entry of `json_schema_errors` is the violation a write reports, and no entry means the write is accepted. | `CDB_JSON_SCHEMA_SEED` |
| `CompatTest` | Every data root written by an earlier release, kept under `engine/src/test/resources/compat/`, opens, reads back, takes writes and reopens ([Upgrading cdb](../upgrading.md)). | |
| `ReadParquetTest`, `ReadCsvTest` | Every Parquet type and codec and every CSV form reads back value by value; an archived partition equals its attached rows; what cannot be read is refused by name. | |
| `FileAccessTest`, `FilesFolderAccessTest` | No path, link or pattern leaves the files folder, with either secret; no file stays open; a file that changes ends the statement. | |
| `LargeFilesTest` | A process with a 64 MiB heap aggregates a Parquet and a CSV file larger than it. | |
| `StoreLincheckTest` | Appends, `DELETE`, `TRUNCATE`, `DROP PARTITION`, `DROP TABLE`, `DROP COLUMN`, `RENAME COLUMN` and `count()` are linearizable (Lincheck). | |
| `ParallelEquivalenceTest` | Pools of 0, 1, 3 and 11 workers give the same answers. | `CDB_PARALLEL_SEED0`, `CDB_PARALLEL_SEED1` |
| `SqlDifferentialTest` | Generated statements of every query kind answer as DuckDB does; `CDB_SQL_STATEMENTS` raises their number, 4,000 by default. `SqlTimeLoopsTest` checks `SAMPLE BY`, `LATEST ON` and `NULL` against plain loops, `SqlQuestDbRulesTest` keeps the answers in which cdb differs from DuckDB on purpose. | `CDB_SQL_SEED0`, `CDB_SQL_SEED1` |
| `PostgresAnswersTest` | Statements answer as PostgreSQL does. `postgres/answers.tsv` keeps its answers, and `postgres/differences.txt` the statements in which cdb differs on purpose. | |
| `CompressedPartitionPowerCutTest` | A power cut at any point of a change to compressed partitions opens to a state some commit answered. | |
| `AnswerDigestTest` | Answers pinned by SHA-256 on pools of 1, 2 and 11 workers. | |
| `PageBorrowTest`, task `testPageReuse` | A page kept past its loan reads poison; the task runs again with the lender refilling one page. | |
| `PgProtocolTest` | Malformed and oversized PostgreSQL messages are refused, and the session stays usable. | |
| `TutorialFunctionsTest` | The tutorial's data generators and the `L` suffix on integer literals. | |
| `VarianceTest` | Sample and population statistics, nulls, extreme values and merges across partitions. | |
| `CorpusParseTest` | A corpus of query shapes parses; skipped unless `CDB_CORPUS` names the corpus. | |
| `CdbLayersTest` | A class uses only its own package and those below it, the public packages' signatures name no internal type, and the server names only the API, `internal.json`, `internal.request` and `internal.entry`. | |
| `CdbArchitectureTest` | Only the twelve classes of section 3 call `Cursor.borrow()`. | |
| `CdbThreadConfinementTest` | Only the eleven classes named in section 5 create threads. | |
| `ViewPowerCutTest`, `ViewsTest` | A view answers its query after a power cut, and more than 1,024 dropped days join no kept one. Every sixth point of the disk's work is tried; with `CDB_POWERCUT_FULL=true`, which CI runs every night, every point. | `CDB_POWERCUT_SEED` |
| `ViewDirtyCommitTest`, `ViewDirtyPowerCutTest` | Every way to change a table marks the views over it, and no mark is lost by a power cut. | |
| `ViewMappingTest`, `ViewSpansTest` | Which queries can be a view, and which buckets a changed row reaches. | |
| `ViewBackupTest` | A copied view keeps its query and what it has yet to compute. | |
| `ViewColumnInterleavingTest` | Views read while columns change, rows come in, and views are refreshed, dropped and made again: each answers its query, or is `invalid` with a reason and answers its stored rows. | |
| `ViewColumnPowerCutTest` | The same after a column change that fails or that a power cut ends; `CDB_POWERCUT_FULL=true` tries every point. | |

Each package has its own suites beside these: one per cursor in `internal.exec`, the parser in `internal.sql`, the
planner in `internal.planner`. Helpers that two modules' tests share are the engine's test fixtures
(`engine/src/testFixtures`).

## Where next

- [cdb](../cdb.md): run the server, connect, back up.
- [The SQL guide](../cdb-sql.md): every statement and function.
- [Development](../development.md): prerequisites, Gradle tasks, CI and release.
- [ADR 0002](../adr/0002-cdb-write-ahead-log.md): why a commit goes to a log first.
