# The package `internal.parquet`

![The engine finds ParquetPartitionCodec as a service; it writes and opens cdb's own partitions, and hands out the reader for files that others wrote](../images/pkg-parquet-map.svg)

**In one paragraph.** This package is the only place in cdb that knows Apache Parquet, a file format that keeps a table
column by column and compressed. It has two jobs. It writes one partition of a cdb table to a Parquet file and reads it
back, and it reads Parquet files that other programs wrote. It is a module of its own, `parquet`, and the engine does
not depend on it: the engine has the interface `ParquetFormat` in `internal.store.partition` and looks for an
implementation when the process starts to need one. The store, the backup, the catalog and the planner of the engine call
it through that interface.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| writes a partition to a file and proves that the file has the same values | when a partition is converted, and publishing the file: `internal.store` |
| opens such a file, checks it, and reads it row by row | unpacking it to cdb's own column files for a query: `ParquetInflate` in `internal.store.partition` |
| says how many bytes a file takes once decoded | the budget of the disk: `internal.store` |
| lists the columns of any Parquet file, and reads its rows as pages | which files a query may read: `internal.catalog` |
| skips row groups that cannot match a filter | what the filter is: `FileTerms`, behind `GroupFilter` |

> **Learn: the shape of a Parquet file.** The rows are cut into *row groups*. Inside a row group each column lies
> together, as one *column chunk*, and a chunk is cut into *pages*, each compressed alone. The *footer* at the end of
> the file lists the row groups, where each chunk starts and, often, the smallest and largest value in it. So a reader
> begins at the end, and can leave out the columns it does not need and the row groups that cannot hold what it looks
> for.

## 2. How it works

### 2.1 How the engine finds it

`ParquetFormats` in the engine asks Java's `ServiceLoader` for a `ParquetFormat`. This module names
`ParquetPartitionCodec` in a file under `META-INF/services`. A program that uses the engine without this module still
works. It gets an error only when a statement needs Parquet.

`ParquetPartitionCodec` has four methods for the engine: `write`, `open`, `decodedBytes` and `external`. The last one
hands out an `ExternalParquetReader`, for the files of others.

### 2.2 Writing a partition

![A partition's rows become row groups of about 384 KiB of values, and the finished file is read back and compared with the source before write returns](../images/pkg-parquet-write.svg)

`write(file, def, source)` gets the table's definition and a reader of the partition.

1. `schema` makes the Parquet schema. The designated timestamp is required, as it is never `NULL`, and so is a `BOOLEAN`
   column that keeps `false` for a missing value (`nullAsFalse`). All others are optional. An array is an optional list
   of optional elements.
2. `metadata` makes the notes for the footer: the version of cdb's layout, the partition's start, which column is the
   designated timestamp, and each column's cdb type. Parquet marks a `JSON` text, but it has one type for `SYMBOL` and
   `VARCHAR`, so without the note a `SYMBOL` would come back as a `VARCHAR`. A
   `BINARY` is a Parquet `BINARY` without a logical type.
3. `writeColumns` takes the rows in order. A row group ends once it has 384 KiB of values or 65,536 rows. Pages are
   compressed with GZIP and carry a checksum.
4. `write` then opens the finished file with `open`, reads it from the first row to the last, and compares every value
   with the source. A difference is an `IOException`, and the caller keeps the partition it had.

**Why small row groups.** Parquet keeps a whole row group in memory while it writes one. A conversion runs beside ingest
and queries, so it must stay small whatever the size of the partition. A wide row is never split, so a single huge row
can make a larger group.

**Why a dictionary for `SYMBOL` only.** A dictionary stores each different text once and then small numbers. Symbols
repeat, so they gain. Long texts seldom repeat. Text columns also carry no statistics, as Parquet would keep whole
texts as the bounds of each page.

**Why read it back.** After a conversion the Parquet file is the only copy of these rows. The check is the last moment
at which a mistake costs nothing.

`write` only fills the file that the caller names. The caller forces it to disk and makes it the partition's file.

### 2.3 Opening a partition

`open` gets the file and what the catalogue says of it: rows, smallest and largest timestamp. It reads the footer and
refuses the file unless the schema, the notes and the number of rows are what the table expects. A table may have gained
columns since, so a file with fewer columns is good. The later columns read as `NULL`, or `false` for a `BOOLEAN` that
cannot be `NULL`.

Releases before 1.17.0 computed a wrong start for a month or a year before the year 0 and wrote it into the notes.
`Retention.earlierStart` gives that start, and a file that holds it is good too. Any other start is refused.

The result is a cursor, `ParquetPartitionCodec.FileRows`: `next` moves to the next row, and `longValue`, `textValue` and
the like read a column of it. It only goes forward. While it goes, it checks what the footer cannot promise:

- every row group has the rows it claims, and each column that is not an array as many values;
- the first timestamp is the smallest, none goes back, and the last is the largest;
- in a file that was imported rather than written here, every JSON value is valid and follows the column's schema.

So damage shows up as an error on the row where it is met, with the file's name. It never becomes a wrong answer.

`decodedBytes` answers how much disk the partition needs when it is unpacked. The footer mostly knows. For a text column
stored with a dictionary the footer knows only the packed size, which can be far too small. Then the column is read and
its bytes are added up. A `SYMBOL` is left out of this rule, since its table keeps the dictionary once.

### 2.4 Reading a file that someone else wrote

![For each row group the reader looks at statistics, codecs and sizes before it reads a byte of values, then unpacks page by page into cdb's pages](../images/pkg-parquet-external.svg)

Here nothing can be trusted: not the sizes, not the counts, not the texts. `ExternalParquetReader` therefore looks at
the footer's claims first and spends memory after.

`schema(file)` lists the columns that cdb can read, with their cdb types, and those it cannot, by their Parquet type.
`FileColumn.of` decides. Decimals and floats become `DOUBLE`, dates and milliseconds become `TIMESTAMP`, a list is read
when its elements are doubles or whole numbers of 64 bits. A file with an unreadable column can still be queried for the
others.

Opening a file gives its row groups, `FileGroups`. Each group that is read gives an `ExternalRows` of its own, a
`GroupRows`, so several threads can each read one, and each `read(page)` fills one page. A group goes through four steps:

1. **Can it match?** `excluded` gives the filter each column's smallest and largest value. When no row can match, the
   group is skipped and none of it is read. A column without statistics never excludes a group.
2. **Can it be unpacked?** `PageCodecs.reads` accepts `UNCOMPRESSED`, `GZIP`, `SNAPPY` and `ZSTD`. Only columns of the
   query are looked at.
3. **Does it fit?** The chunks that the query needs, of all the groups being read at once, may take half of the heap at
   most.
4. **Read it.** The chunks are loaded. Each column must have as many values as the group has rows, except an array's,
   which `ListValues` checks.

A query that needs no column, such as `count(*)`, takes the number of rows from the footer and loads nothing.

After a skipped group `read` returns `true` with an empty page. The caller checks its cancel between two calls, and a
file with thousands of skipped groups would otherwise keep it waiting.

**Columns are read in runs.** `FixedValues` reads numbers, times, booleans and UUIDs for many rows in one loop, and
`TextValues` texts and bytes. A dictionary's values are made cdb's once, in `TextDictionary` for texts, and each row looks
its value up. A row group with arrays goes row by row, as only an array's elements say how long it is.

A page ends when it is full in rows or in bytes. It cannot be planned by the
file's size: a dictionary can repeat one long text in every row at no cost to the file. One row's texts, arrays and
bytes may take an eighth of the heap.

`ListValues` cuts the stream of elements of an array column into rows. Parquet stores two small numbers with each
element, the *levels*. They say whether an element begins a new list, and whether the list or the element is `NULL`. It
also checks that the lists end exactly where the row group does.

### 2.5 Memory

`PageCodecs` stands between Parquet's reader and the decompressors, since that is the last place where a page's size is
known and its memory not yet taken. `hold` adds each page to what its row group takes and refuses the one that passes
the limit. It also reports the sum to the query's memory (`QueryMemory`). A column has two pages alive at once, its
dictionary and one more, so `PageCodecs.Bounded` counts the first page and the largest of the others. `CountedPages`
counts a dictionary once more as objects, because a million empty texts are nothing in the file and forty megabytes as
Java objects.

SNAPPY and ZSTD run in Java, without native libraries. A page whose unpacked size is not the size it claims is refused.

When the heap runs out all the same, the reader turns the `OutOfMemoryError` into an error about this file, so one
damaged file costs one query and not the server.

### 2.6 Threads and what must stay true

Nothing here is shared. `ParquetPartitionCodec` and `ExternalParquetReader` keep no state between calls, and any thread
may call them. The rows of one row group belong to one thread at a time, and their caller closes them. Different threads
may read different groups of one file: `ChannelFile` gives each a stream with a place of its own, and a `TextDictionary`
never changes.

- **`write` returns only after the file was read back.** Everything after it trusts the file.
- **The names and the version in the footer's notes stay as they are.** Files on disk have them. A new layout needs a
  new version, and the old one must stay readable.
- **No claim of a foreign file is used before it is checked.** Sizes may be negative or enormous, and sums of them may
  overflow.
- **A file closes on every path.** `ParquetPartitionCodec.OwnedOutput` keeps the output stream, since Parquet's writer
  does not close it when it fails.
- **Every failure names the file.** The user has a folder of them.

## 3. The classes

| Class | Role |
|---|---|
| `ParquetPartitionCodec` | The service: writes, opens and sizes the partitions of cdb, and hands out the reader for other files. |
| `ParquetPartitionCodec.FileRows` | The cursor over one partition file, with its checks. |
| `ParquetPartitionCodec.SourceRows` | The partition being written, value by value: feeds the columns, and compares afterwards. |
| `ParquetPartitionCodec.OwnedOutput` | The output stream that is closed also when Parquet's writer fails. |
| `ExternalParquetReader` | Schema and rows of a Parquet file that any program wrote. |
| `FileGroups` | The row groups of one open file, found by its footer, which is read once. |
| `GroupRows` | The rows of one row group, into the engine's pages. |
| `ChunkPages` | The pages of one flat column of a group: which rows hold a value, and the decoder of the values. |
| `FixedValues` | Reads runs of numbers, times, booleans and UUIDs. |
| `TextValues` | Reads runs of texts and bytes. |
| `TextDictionary` | The texts of one dictionary, each checked and decoded once. |
| `CountedPages` | Counts a dictionary's memory before its values become objects. |
| `ChannelFile` | The checked open file, in the form that Parquet's reader takes; one stream for each thread. |
| `FileColumn` | One column of a foreign file: its cdb type, and how a stored value becomes a cdb value. |
| `ListValues` | The arrays of one column in one row group, one list a row. |
| `PageCodecs` | The decompressors, each behind a count of the memory it takes. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| store a new column type | `schema`, `SourceRows.append` and `matches`, `FileRows` in `ParquetPartitionCodec` | `ParquetPartitionCodecTest` |
| read another Parquet type | `FileColumn.of`, its `read` and its `range` | `ReadParquetTest` |
| change the size of row groups or pages | `ROW_GROUP_BYTES`, `PAGE_BYTES` | `ParquetPartitionCodecTest`: `wideRowsFitInAConstrainedJvm` |
| add a codec | `PageCodecs.reads` and `getDecompressor` | `PageCodecsTest`, `ReadParquetTest` |
| change what a query over files may take | `maxLoadBytes`, `ROW_SHARE`, `PageCodecs.hold` | `ReadParquetTest`, `PageCodecsTest`, `LargeFilesTest` |
| skip more row groups | `excluded` in `ExternalParquetReader`, `FileTerms` in the engine | `ReadParquetTest` |

## Where next

- [The dependencies of cdb](../modules/cdb.md#7-dependencies-allowed): the libraries that this module brings, and why.
- [ADR 0015](../adr/0015-cdb-detached-parquet.md): why old partitions become Parquet, and what happens at a crash.
- [ADR 0024](../adr/0024-cdb-external-files.md): why and how cdb queries files outside its store.
- [Query memory](../cdb.md#91-query-memory): the budget that a file's pages count against.
