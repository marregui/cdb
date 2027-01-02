# The package `internal.store.partition`

![Queries read a partition through PartitionReader and Version; a commit makes a new version with Dedup and PartitionRewrite; Parquet has a group of classes of its own](../images/pkg-store-partition-map.svg)

**In one paragraph.** A partition is one time slice of a table, such as one day, in one or more folders with a file or
two per column. This package reads such a folder and writes the next one. `Version` is a folder as a query sees it:
values straight from mapped files, with shortcuts to skip rows that cannot match. `PartitionRewrite` merges the rows of
a commit with the old ones into a new folder. The package also keeps the dictionaries of symbol columns, limits how many
files are mapped, says when a partition expires, and holds the interfaces of the Parquet module. The operators, the
planner and the catalog read through it; `internal.store` writes through it. It calls `store.files` for the disk and
reads the rows of a commit from the `RowBlock` of `store.wal`.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| maps column files and reads values from them | which versions a query sees: `TableState.Snapshot` in `internal.store` |
| skips rows by bounds and by constants | the query's filter, which still runs: `internal.exec` |
| merges new rows into a partition, in time order, a key's last row winning | the choice between appending in place, cutting and rewriting: `DefaultWriter` |
| maps texts to keys and back | forcing files and naming folders in `_txn`: `Checkpoint` |
| says when a version may be unmapped for a while | when a folder is deleted: `TableState` |
| says what a Parquet module must offer | the Parquet format: the module `cdb-parquet` |

How days and columns divide a table is drawn in [cdb, section 5](../cdb.md#53-partitions), and the folder in
[cdb internals, section 1](../modules/cdb.md#1-the-idea-columns-time-files).

> **Learn: a mapped file.** Usually a program asks for a piece of a file and gets a copy. With a mapping the file looks
> like a part of memory: the program reads at an address, and the system fetches the page behind it if it is not there
> yet. No copy is made, and two programs that read the same page share it. cdb never changes a committed byte, so a
> mapped column can be read by any number of threads without a lock.

## 2. How it works

### 2.1 What is in the folder

A column of fixed width has one file, `<column>.d`: value after value, 8 bytes each, 16 for a UUID, 1 for a boolean: 0
false, 1 true, 3 NULL. A symbol column holds 4-byte keys. A column of texts, JSON, arrays or bytes has two. `<column>.d`
holds the bytes of all values one after another, and `<column>.i` holds for each row the 8-byte offset where its value
ends. A NULL is stored as the bitwise complement of that offset, which is negative, so the next value still knows where
it starts. A compressed partition can have `<column>.z` in the place of the `.d` file of a number, a time or a symbol
([2.9](#29-compressed-columns)).

`Version.open` maps nothing. It checks that every file is long enough for the row count and reads the first and the last
timestamp. A folder may lack its *last* columns: they were added to the table later, and their rows are NULL, or
`false` in a BOOLEAN column that cannot be NULL. A missing file in the middle is refused.

A version reads by its row count and never by a file's size. A commit that failed may have left bytes past the end.

### 2.2 Mapping, pinning, letting go

![A version is unmapped, mapped or dropped; beside it the seven steps of one read](../images/pkg-store-partition-version.svg)

A column is mapped by the first read that needs it. All columns of a version share one `Arena`, so one close unmaps them
together. That close must not happen under a reader, whose read would fail halfway.

So every read *pins* the version: it adds one to a count and takes it away at the end. `releaseIfIdle` first shuts the
pins, and closes the arena only if it then finds no read counted. A read that finds the pins shut takes its count back,
waits on the version's lock, which the release holds, and then maps the files again. Reads need no lock as long as the
file is mapped.

The threads of one scan read the same version at the same time, 1,024 rows a step. With one count for all of them they
waited for each other's writes to it, longer than they read. So `Pins` keeps up to 16 counts, 128 bytes apart, and a
thread uses the one its id gives. Beside each count stands the time its last read ended. Only a release looks at all of
them.

Three callers end the mapping of a version that readers can see (a version that was never published is unmapped by the
code that made it):

- the applier, every 10 s, for versions that no read used for 60 s,
- `Mappings`, when room is needed for another file,
- `TableState`, for good, when the last snapshot has let go of the version. `unmap` marks it dropped, and a later read
  is refused.

### 2.3 A limit on mapped files

An operating system allows a process only so many mappings, and a large store has more files than that. One `Mappings`
per store counts them. Its limit is half of what the system allows, and 65,530 where the system does not say.

A read calls `reserve` before it maps. Below the limit that is one atomic addition. At the limit, one reader at a time
unmaps versions that nobody reads, until a quarter of the limit is free. A read is never refused: when every version is
in use, or when another reader has been making room for 100 ms, it goes past the limit. That is why the limit is only
half. What a user sees of this is in [cdb, section 9.2](../cdb.md#92-mapped-files).

### 2.4 Reading less: zone maps

![Four blocks of a column under temp > 30: one skipped, one kept without a read, two compared row by row; and what an append keeps](../images/pkg-store-partition-zones.svg)

A scan does not read every value and then throw most of them away. It first asks the version which rows match:
`refineLong`, `refineDouble`, `refineUuid` and `refineText` shorten a list of row numbers. The first three use a
`ZoneMap`. It keeps the smallest and the largest value of each block of 4,096 rows, and whether one is NULL. From these
alone, many blocks can be dropped or kept whole. For a UUID it knows only the high halves, which can drop a block but
never keep it whole.

A `ZoneMap` is built block by block, when a scan first meets the block, and it stays on the heap when the files are
unmapped. A version made by an append in place takes over the bounds of all full blocks.

The contract is in `PartitionReader`: what is left is exactly the rows that match, so the query needs no filter after
it. A row whose value is NULL does not match. One caller wants the NULLs too, the bound of a running operator
(`RuntimeBound`), and says so with the argument `nulls`. `refineText` also checks the stored offsets of *every* row of
its chunk, so a damaged file fails a query whatever order the conditions run in.

The rows of a block that the `ZoneMap` does not settle are compared in `RangeLoops`, in one of two ways. While fewer
than 8 of 64 rows are kept, 64 comparisons become the bits of one `long`, and only the bits that are set cost a write.
After that the rest of the block goes row by row, without a jump. A processor guesses where a jump goes, and guesses
badly when half of the rows are kept. Without one a row takes the same time whatever share is kept. Some conditions go row
by row from the start: `!=`, a bound of zero on a `DOUBLE`, the rows an earlier condition left, and the codes of a
compressed column, in loops of `PackedColumn`.

`countBoth` answers a `count()` with two number conditions in one loop, which reads both columns for every row and has no
jump at all. It needs both columns mapped and not compressed, no `!=`, and in each block a range shorter than half of all
longs; else the caller refines twice. `sum` adds up a range of a `DOUBLE` column where it is mapped, for a query that
wants no more of it.

`symbol = 'a'` compares keys, not texts. A text the dictionary does not hold matches no row, and no key is read.
Otherwise the keys are read 64 at a time in a loop without a branch, which tells whether the key is among them. Only a
group that has it is looked at row by row. When most groups have it, the rest of the chunk goes row by row at once.

> **Learn: the label on the box.** You look for photos from August in twenty boxes. On each box somebody wrote the
> first and the last date inside. You open only the boxes whose dates touch August, and a box that is all August you
> carry away unopened. The label is tiny and cheap to read. It cannot tell which photo you want, but it tells quickly
> where not to look. A zone map is such a label on every 4,096 rows.

### 2.5 Symbols

![Five rows of the column room hold 4-byte keys; the file room.sym lists the three texts in the order they were first seen](../images/pkg-store-partition-symbols.svg)

A `SymbolTable` belongs to a column of the whole table, not to one partition. The writer calls `intern` to get a key for
a text, through a hash table. A reader goes the other way, from the key into an array. Only one thread writes. It puts
the new text into the array, publishes the array, and raises `size` last, so a reader that sees the size also sees every
text below it. A reader that has a text and wants its key, for a constant in a condition, probes the same hash table: the
writer puts a key into its slot after the text is in the array, and publishes a larger table once every key is in it.

The rows of a commit do not each ask it. `SymbolKeys` finds a row's key by the bytes of its text, or by their
place when rows of the block share one copy of a text, and asks the table once per distinct text, at the first row that has it. The keys are the ones the table would give asked row by row.

New texts reach the file when a checkpoint calls `sync`, in pieces of about 64 MiB, forced. `_txn` then notes how many
bytes count. On open the file is cut to that length. A file that is *shorter* has lost texts that rows refer to, and is
refused: those rows would read as NULL.

For `room = 'attic'` the version looks the key up once and compares keys, not texts. It remembers the last constant per
column. A query's result carries the bytes of a text, not a `String`. For code that does need a `String`, such as the
compare of dedup keys in a rewrite, a `TextCache` keeps up to 1,024 short values of a text column.

### 2.6 Merging new rows into a partition

`DefaultWriter` first sorts the pending rows by partition. A partition is one version, or several *parts* that late rows
cut it into ([cdb, section 5.3](../cdb.md#53-partitions)). For each partition `Dedup.order` gives the order of the new
rows: by timestamp, rows of one timestamp in the order written. With dedup keys, only the last row of each key stays.

If no new row belongs before an old one, the writer adds them to the end of the old files and calls `Version.appended`.
With dedup keys they must be later than every old row, because an equal timestamp could replace one. Otherwise the
writer writes a part anew. `PartitionRewrite` can start its plan at any old row, so a large part keeps the rows before
the first late one. It can write the plan in slices, one folder each, or append a slice to a version. A slice never
ends between two rows of one timestamp. A small partition is one slice, one new folder:

![Five committed rows and two new ones become five runs; with the dedup keys ts and room one old row is left out](../images/pkg-store-partition-merge.svg)

1. `plan` walks over the new rows and finds where each goes. The search jumps ahead in growing steps and then halves the
   range, starting where the last search ended. The result is a list of *runs*: old rows from here to there, new rows
   from here to there.
2. Each column is then written alone, run by run. Old values are copied from the mapped files as whole ranges of bytes.
   There are two exceptions. The text of a symbol is looked up again in the dictionary, and the end offsets in an `.i`
   file are moved to where the values now stand.

Without dedup keys a new row goes after the old rows of its timestamp. With keys, the old rows of that timestamp are
compared by a hash of their keys and then by value, and a replaced row is left out of the runs.

A rewrite holds one buffer of 1 MiB per file being written, whatever the size of the day. The files are not forced; the
checkpoint does that. A partition of more than 2^31 − 1 rows is refused before a folder is made, and so is a column
whose values would pass 2 GB: both limits hold for all parts of a partition together. If the rewrite fails, its caller
deletes the folders it made.

`writeColumns` writes only the files of some columns into a folder. It serves changes that leave the others as they
were; those are linked, not copied.

### 2.7 When a partition ends

`Retention` is arithmetic on times and has no state. `floor` and `next` give the start of a partition and of the one
after it, in UTC, with weeks from Monday. `expired` is true when the partition's *end* is older than the TTL, so no row
goes too early. The age counts from the newest row, but never from a time in the future: one row dated 2099 must not
empty the table.

### 2.8 Partitions as Parquet

A detached partition can be kept as one file `data.parquet`. The engine does not contain a Parquet library. The package
holds interfaces, and `ParquetFormats` looks for an implementation on the classpath when it is first needed. Without
one, Parquet is refused with a message that names `cdb-parquet`.

- **To Parquet.** `ParquetFormat.write` writes a `Version` as a file and compares every row it reads back before it
  returns, so no `_txn` ever names an unchecked file. The writer then makes a `Version.parquet` for it. Such a version
  has row counts and times, and refuses to read columns.
- **Back.** `ParquetInflate.write` takes the rows in order and writes column files. All buffers together take up to
  8 MiB. A file with more or fewer rows than the record says is refused.
- **Files from outside.** `ExternalParquet` reads files any program wrote, for `read_parquet`. It answers with an
  `ExternalSchema` and an `ExternalRows`. `CsvRows` in the catalog is an `ExternalRows` as well, so the operator that
  reads a file does not care which kind it is.

### 2.9 Compressed columns

`ColumnPacker` writes a column of numbers, times or symbol keys as one file `<column>.z`, and `PackedColumn` reads it. The
file has a header, a list with one entry per block of 4,096 rows, and the blocks. An entry says where its block starts,
which *form* it has, its smallest value, its unit (for a `DOUBLE` the decimal places) and its largest code.

| Form | A row takes | Its value |
|---|---|---|
| `SAME` | nothing | the smallest one |
| `BYTE`, `SHORT`, `INT` | 1, 2 or 4 bytes, a code | a number or time: smallest + unit · code. A `DOUBLE`: (smallest + code) / 10^places. A symbol: smallest key + code, never `INT` |
| `FLOAT` | 4 bytes | the `DOUBLE` that is this float exactly |
| `PLAIN` | 8 bytes, 4 for a key | itself |

With NULLs in the block, code 0 is NULL. The packer takes the narrowest form that gives back *every bit* of every value,
tried on each one, and keeps the plain file if the column would shrink by less than an eighth.

- **A read** decodes a run of rows straight into the arrays of a `Vector`, which gets them through the interface
  `ColumnSource`. Any row can be read alone, since all codes of a block are equally wide.
- **A filter** first looks at the block's entry, which serves as its zone map. If that does not settle the block, the
  constant is turned into a code by a binary search, and codes are compared. No value is computed.
- **Damage.** The header and the entries have a CRC, checked when the column is mapped. Each symbol key is checked
  against the dictionary, as in a plain file. A flipped bit in a number's code gives another number, as it does there.

`Version.packed` says whether a folder may hold such files. The store sets it from `_txn`. A `Version` never finds it out
from the files, so a missing `.d` file in a plain partition is still a missing file.

> **Learn: codes instead of values.** Say how far each house is from the start of the street, not its place on the globe.
> The numbers get short, and you can still tell which house comes first. That is why cdb can compare codes: the order of
> the codes is the order of the values.

### 2.10 Threads and locks

| State | Guarded by |
|---|---|
| the arena, the mapping of a column, `dropped` | the lock of the `Version` |
| "a read is in flight" | the counts of `Pins`, atomic, and its flag `shut`; no lock on the way of a read |
| how many snapshots hold a version | the state lock of `TableState`, not this package |
| zone maps, cached texts, the last constant | atomic arrays; two threads may build the same value, and either result is right |
| the count of mappings | an atomic number; `roomLock` lets one reader at a time make room |
| a `SymbolTable` | one writer, the holder of the table's `applyLock`; readers go through three volatile fields, and read a slot of the hash table with an acquire |
| `Dedup`, `Retention` | no state |

`roomLock` is taken before a version's lock, and never while a thread holds a pin or a version's lock. Otherwise two
readers that make room could wait for each other.

### 2.11 What must stay true

- A committed byte of a column file never changes. Mapped readers and carried zone maps depend on it.
- A read writes the time before it takes its pin away. A release that sees no pin then also sees the time.
- A read counts itself and then looks at `shut`; a release sets `shut` and then looks at the counts. In any other
  order, each could miss the other.
- A pin is taken away on the thread that took it, as the thread's id says which count it is in.
- A `refine` method keeps the rows that match and no others. Nothing above the scan tests them again, so a mistake here
  gives a wrong answer, not a slow one.
- Zone maps are carried only for an append in place, and only for full blocks.
- A key of a dictionary keeps its text for ever, and a key is on the disk before a `_txn` names rows that use it.
- `Mappings.reserve` is called without a pin.
- A packed file is never appended to. A version with one is written anew, plain, by the first row that reaches it.
- Reads go by the row count. A file may be longer.

## 3. The classes

| Class | Role |
|---|---|
| `PartitionReader` | The interface of one partition for a query: rows, filters, the seek by timestamp. Has slow default forms, so a test needs few methods. |
| `Version` | The only one in the engine: one folder, mapped when read. Also what a rewrite copies from and what a snapshot lists. |
| `ZoneMap` | Smallest and largest value per 4,096 rows of a number, time or UUID column, and what follows from them for a condition. |
| `RangeLoops` | The loops that compare the rows of one block of a number or time column with a range. |
| `PackedColumn` | The file of one compressed column: reads runs and single rows, and filters on codes. |
| `ColumnPacker` | Writes the files of a compressed partition from a `Version`, and plain ones from a compressed one. |
| `TextCache` | Up to 1,024 short texts of one text column, for code that reads `String`s; a query's result does not use it. |
| `Mappings` | Counts the mapped files of the whole store and unmaps unused versions at the limit. |
| `SymbolTable` | The dictionary of one symbol column: text to key, key to text, and its file. |
| `SymbolBudget` | Counts what the dictionaries of a store hold of the heap, and says when they are full. |
| `SymbolKeys` | The keys of one symbol column of a commit's rows, found by bytes or by the place of a shared text; asks the `SymbolTable` once per text. |
| `Dedup` | The order of a commit's new rows and which of them a later one replaces. Knows only the `RowBlock`. |
| `PartitionRewrite` | Merges those rows with an old version, or with its end, into new folders or onto another version. |
| `WriteFrames` | Who writes and forces the files of a commit: the calling thread, or the threads that an `INSERT` lends. |
| `Retention` | Where a partition starts and ends, and whether the TTL has passed. |
| `ParquetFormat` | What the Parquet module offers for cdb's own partitions: write one, open one. Its nested `Rows` gives the values in order. |
| `ParquetFormats` | Finds the module's `ParquetFormat` on the classpath, once, or refuses. |
| `ParquetInflate` | Turns the rows of a Parquet partition back into column files. |
| `ParquetPartition` | Tells a backup about a partition kept as Parquet: file, rows, times. Also says whether a file is cdb's own or imported. |
| `ExternalParquet` | What the module offers for Parquet files from outside: the schema and the rows, with groups left out by their bounds. |
| `ExternalSchema` | The columns of an outside file, those it cannot read, and its time column. |
| `ExternalRows` | The rows of an outside file, page by page, Parquet or CSV. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| read another type of value | `Version`, with a default form in `PartitionReader` | `VersionReadTest`, `VersionKernelsTest` |
| add or speed up a filter of the scan | `Version.refine`, `ZoneMap.verdict`, `RangeLoops` | `VersionKernelsTest`, `RangeLoopsTest`, `ZoneMapUuidTest`, `VersionCarryTest`, `RefineCorruptTextTest` |
| change when files are mapped or let go | `Version.acquire`, `releaseIfIdle` | `VersionLazyMapTest`, `StoreIdleReleaseTest` |
| change the limit on mappings | `Mappings` | `MappingsTest` |
| change how rows are merged | `PartitionRewrite.plan` | `PartitionRewriteModelTest`, `PartitionRewriteFailureTest` |
| change the memory a rewrite takes | the nested `Sink` of `PartitionRewrite` | `BoundedRewriteTest` |
| change which row of a key wins | `Dedup.order` and `PartitionRewrite.plan`, together | `PartitionRewriteModelTest` |
| change the dictionary's file | `SymbolTable.open`, `sync` | `SymbolTableTest`, `SymbolTornWriteTest`, `SymbolSyncFailureTest` |
| change when a partition expires | `Retention.expired` | `RetentionTest` |
| change what is checked at open | `Version.open` | `MissingFileReadTest`, `CorruptArrayTest` |
| add a form of block | `ColumnPacker.block`, `PackedColumn`, with a new version number in the header | `PackedColumnTest`, `PackedVersionKernelsTest` |
| change partitions kept as Parquet | `ParquetFormat`, `ParquetInflate` | `ParquetPartitionStoreTest`, `ParquetPartitionPowerCutTest` |

## Where next

- [store.files](store-files.md): how the files are made, linked and cut.
- [store.wal](store-wal.md): where the rows wait before they are merged.
- [What a query touches](../cdb.md#54-what-a-query-touches): the same ideas from the user's side.
- [ADR 0015](../adr/0015-cdb-detached-parquet.md): why detached partitions can be Parquet.
- [ADR 0034](../adr/0034-cdb-compressed-partitions.md): why partitions are compressed this way.
- [ADR 0016](../adr/0016-cdb-shares-unchanged-column-files.md): why a column change writes no row.
