# The package `internal.store.files`

![StoreFiles makes every change to the data root, TableFiles knows the text of the small files, and ExternalFiles and ExternalFile guard the way to files cdb did not write](../images/pkg-store-files-map.svg)

**In one paragraph.** This package is the store's hands on the disk. It creates, writes, links, moves, forces, cuts,
maps and deletes files, each in a way that a power cut cannot turn into a wrong answer. It also knows the text of the
two small files that describe a table, `_meta` and `_txn`, and it lets a query read Parquet and CSV files from one
folder and nowhere else. `internal.store`, `store.wal` and `store.partition` call it for the data root; the planner, the
plan and the catalog call it for the files of `read_parquet` and `read_csv`. It calls only the JDK, the table
definitions of `store.schema` and the JSON schema of `internal.json`. It starts no thread.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| changes files so that a crash leaves a known state | the order of the changes: `Checkpoint`, `DefaultWriter` and `Store` in `internal.store` |
| turns a definition and a checkpoint into text and back | when they are written: `Checkpoint` |
| gives every version folder and column its name, width and unit | the bytes in a column file: `store.partition` |
| finds the files a query names, and checks them when they are opened | what is in them: `internal.catalog` for CSV, `cdb-parquet` for Parquet |
| tells a test of every change it makes | deciding what a power cut would keep: `DiskModel` in the store's tests |

The whole folder of a table is drawn in [cdb internals, section 1](../modules/cdb.md#1-the-idea-columns-time-files).

> **Learn: force.** When a program writes to a file, the bytes first land in the operating system's memory. That is
> quick, but a power cut loses them. *Forcing* a file tells the system to push the bytes to the device and to answer
> only when they are there. The name of a file is kept in its folder, which has to be forced as well: otherwise the
> bytes are safe and nobody can find them. A force is slow, so cdb writes a lot and forces few times, when it matters.

## 2. How it works

### 2.1 Replacing a small file

![Three steps replace _txn: a forced copy, an atomic rename, a forced folder; a power cut leaves the old text or the new one](../images/pkg-store-files-replace.svg)

`_meta` and `_txn` are small and are always written whole. `StoreFiles.replaceText` never writes into the old file:

1. `moveText` writes the new text into `<name>.tmp` and forces it. If a crash left such a file, it is deleted first.
2. It moves the copy over the old name with one atomic rename. Whoever opens the name sees the old text or the new one.
3. `forceReplacement` forces the folder, so the rename itself lasts.

Step 3 is special. When it fails, the new text is already visible, but a power cut may bring the old one back. The
method logs a warning and *returns* `Published.NotForced` with the exception instead of throwing it; `Published.DURABLE`
means durable. A caller has to look at the answer. `Checkpoint` calls the two halves apart, because it must note between
them that the rename has happened.

### 2.2 Two texts that describe a table

![The lines of a _meta and a _txn file of the table rooms, each with its meaning](../images/pkg-store-files-text.svg)

`TableFiles` turns records into text and text into records. It opens no file.

**`_meta`** says what the table *is*: its columns, time column, partitioning, TTL, dedup keys and compression. Its first
line is a format number. `encodeMeta` picks the lowest number, from 2 up, that has every type the columns use: JSON with
a schema needs 3, `TIMESTAMP_NS` 4, `UUID` 5, arrays 6, generated columns 7, `BINARY` 8, a table with compression 9, the
table of a materialised view 10, and a BOOLEAN column that can be NULL 11. The line of such a column ends in
`:nullable`. One without it was made by an earlier release and keeps `false` for a missing value. So an older cdb can
still open a table that uses nothing new, and refuses one it would misread. Only a view's `_meta` has the lines `view=`
(the query), `refresh=` and one `viewInput=` for each table it reads. A view that answers otherwise under the rules of
1.16 has `nullBooleans=true` and format 11 too. Without that line cdb plans the query by those rules, as the release did
that stored the view's rows: `false` for a BOOLEAN that is NULL, NULL equal to NULL, a LONG that wraps. The
[upgrade guide](../upgrading.md) lists them.

**`_txn`** says what the last checkpoint *reached*: the number of the last commit in the column files, and one line per
partition with its folder, its rows and how many of its columns have files. The lines that begin with `@` came later:
detached partitions, partitions kept as Parquet, compressed ones, parts of one partition, the number of columns, the TTL, and how many bytes of each symbol
dictionary count. `@detached=`, `@parquet=`, `@packed=` and `@part=` begin a partition's line, with tabs between its fields; the others hold
no tab. An engine that does not know a line refuses the file.

`decodeMeta` and `decodeTxn` refuse what they do not know: another format, an unknown key, a partition of zero rows. A
wrong guess here would misread every row after it.

A materialised view has a third text, **`_view`**, which `ViewFiles` turns into a record and back. It says what the
view has yet to compute: for each table it reads, the time ranges written since, and those whose rows are gone. It
begins with a format number of its own, and `ViewFiles` too refuses a line it does not know. Each `input=` line has five
fields: the table, the last of its transactions that the view's rows reflect, the last one a refresh read, the ranges
written and the ranges gone. An `invalid=` line holds why the view cannot be refreshed, or, with an empty kind, why its
result is not stored. A `change=` line holds what one later transaction took away or brought back. The last line
is `end=`; a file without it was cut and is refused. A second file, **`_view.missed`**, is empty. It says that `_view`
was kept because it could not be read, and that changes came since which it does not name.

When a commit drops or renames a column, or changes a JSON schema, the old `_meta` is kept as `_meta.prev` with a line
`txn=<n>`. A `_txn` older than
`n` belongs to that old definition. After a crash between the two replacements, the open pairs them this way.

### 2.3 Names on the disk

`TableFiles.folder` builds the name of a version folder from the partition and the commit that wrote it, for example
`2026-12-02.4217`. The part before the dot is a day, an hour, a week, a month or a year in UTC, or `default` for a table
without partitions. Two versions of one partition so never share a folder.

A column's name is part of a file's name. `checkName` therefore refuses an empty name, a leading dot, control
characters, and `/`, `\`, `:` and `,`. A name cannot lead out of the table's folder.

### 2.4 Growing, cutting and mapping

A column file has a *committed end*: the row count times the width of a value or, for the `.d` file of a text, JSON,
array or `BINARY` column, the end offset of the last row. A commit may add bytes past that end with `writeAt`, unforced.
If the commit does not finish, the bytes stay there. They do no harm, because readers count rows and never look at the
file's size.

`StoreFiles.map` maps a whole file for reading and closes its channel at once. That gives a hard rule: **a file that is
mapped is never cut.** Touching a mapped page that is past the end of its file kills the JVM. So column files are cut
only while a store opens, before anything maps them.

![trimTail puts a marker file down before it cuts, so an open after a second power cut knows that the cut may not have lasted](../images/pkg-store-files-trim.svg)

`trimTail` is that cut. The danger is a second power cut. The shorter length may have been only in the system's memory,
and the next open could read a length that then changes back under the writer. An empty file named `.trim-<hash>` guards
against it. It is made durable before the cut and deleted after the cut was forced. An open that finds it forces the
file again, even when the length looks right.

> **Learn: a note before you start.** You empty the bath and might be called away halfway. So you first stick a note on
> the door: "I am emptying the bath". Whoever comes next sees the note and checks the plug, even if the water looks
> gone. When the bath is truly empty, you take the note off. The marker file is that note: it costs one small file, and
> nobody has to trust how things look.

### 2.5 Sharing a file instead of copying it

When a column is dropped or renamed, the other columns do not change. `StoreFiles.link` gives the file a second name in
the new folder, a *hard link*. No byte is copied, and the file lives until its last name is deleted. Where the file
system has no hard links, `copyNew` copies the bytes in steps of 1 MiB. Both are unforced; the checkpoint forces them.

### 2.6 One process per data root

`lockExclusively` takes the system's lock on the file `_lock` of the data root. It returns `null` when anybody else
holds it, another process or a second store in the same one. `Store.open` then refuses. The lock ends with the channel,
so it goes when the process dies, and there is no stale lock file to clean up.

### 2.7 Files from outside

![A path is followed part by part and must stay in the files folder; a found file is checked before and after it is opened](../images/pkg-store-files-external.svg)

`read_csv` and `read_parquet` take a path a user typed. `ExternalFiles` is the one folder such a path may name. The
folder may not overlap the data root, or a query could read the store's own files.

`find` refuses an absolute path and any part that is `..`. It walks the rest part by part and looks at each without
following links. For a link it asks for the real target, which must lie in the folder. A link that leaves the folder and
a link to nothing get the same words, so a client cannot find out what exists elsewhere on the disk. Only the last part
may hold a `*`. A pattern gives its files in name order and refuses more than 10,000.

Between planning a query and reading the file, somebody may change it. An `ExternalFile` remembers the size, the time of
the last change and the system's key of the file. `open` compares them before and after it opens the file, and does not
follow a link in its place. The first check has a second reason: opening a pipe would wait for ever. The rules a user
sees are in [cdb, section 4.2](../cdb.md#42-the-files-folder).

### 2.8 Every change is told to a test

`StoreFiles` has one static field `recorder`, null outside tests. Each method that changes the disk tells it: created,
wrote, truncated, forcing, moved, linked, deleted. `StorePowerCutTest` feeds these into a model of a disk, takes the
state after each step, throws away what was not forced, and opens a store on the rest. That is how the order of forces
is checked, and it works only because nothing in the store changes a file any other way. A file that the Parquet library
writes is told afterwards, with `adopt`.

### 2.9 Threads and locks

The package has no lock of its own.

| State | Who may touch it |
|---|---|
| the methods of `StoreFiles` and `TableFiles` | any thread; who may change which file is decided by the locks of `internal.store` |
| `StoreFiles.recorder` | written by a test before and after the store runs; volatile |
| `ExternalFiles` | any thread; it holds one path and an atomic count of the open files |
| `ExternalFile.Opened` | the thread that reads the file; closing it twice is harmless |

An interrupt closes a `FileChannel` while it is being forced. Callers that force for others, as `Wal` does, clear the
interrupt before and put it back after.

### 2.10 What must stay true

- Every change to the data root goes through `StoreFiles`. A change made past it is one no power-cut test sees.
- A copy is forced before it is moved over a name. The other way round, a power cut could leave the name on an empty
  file.
- The answer of `replaceText` and `forceReplacement` is looked at. `Published.DURABLE` is the only one that means
  durable. A caller that can do nothing about the other calls `orThrow`.
- A column file is cut only before anything maps it.
- A new `@` line in `_txn` that is not a partition's holds no tab, and a new kind of column gets a new format number. An
  older engine must refuse what it does not know.
- `deleteTable` deletes the marker file last. A crash halfway leaves the marker, and the next open finishes the drop.
- `ExternalFiles` says the same words for "outside" and "a link to nothing".

## 3. The classes

| Class | Role |
|---|---|
| `StoreFiles` | Every operation that changes, maps or locks a file of the data root. Static methods, no state but the test's recorder. |
| `StoreFiles.Recorder` | What a test implements to see each change, or to fail one. |
| `StoreFiles.ForceFailed` | Says that `writeTellingForce` failed from the force on, not before it: the bytes may be on the device. |
| `Published` | What a file moved into its place came to: `DURABLE`, or `NotForced` with the cause. `orThrow` throws that cause. |
| `TableFiles` | The text of `_meta`, `_meta.prev` and `_txn`, the names of folders, the width of each type. Does no I/O. |
| `ViewFiles` | The text of `_view`: what a materialised view has yet to compute. Reads and replaces that file, and sets and removes `_view.missed`, through `StoreFiles`. |
| `ExternalFiles` | The files folder of `--files-dir`: finds the files a path names and refuses paths that leave it. |
| `ExternalFile` | One file found there, with the size, time and key it had. Opens it only when they still match. |
| `StoreDiagnostics` | Log lines for failure paths: a logger that throws cannot hide the first failure, and odd characters in a name are escaped. |
| `Growth` | The next length of an array that grows: doubled, up to the longest array Java allows. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| add an operation on files | `StoreFiles`, and a method of its `Recorder` | `StorePowerCutTest`; its `DiskModel` must learn the operation |
| add a line to `_meta` | `TableFiles.encodeMeta`, `decodeMeta`, `leastFormat` | `TableFilesTest`, `CompatTest` |
| add a line to `_txn` | `TableFiles.encodeTxn`, `decodeTxn` | `TableFilesTest`, `CompatTest`, `StoreTxnFolderForceTest` |
| add a line to `_view`, or to a view's `_meta` | `ViewFiles`; `TableFiles.encodeMeta`, `decodeMeta` | `ViewFilesTest`, `TableFilesViewTest` |
| add a column type | `TableFiles.leastFormat`, `width`, `unit`; then `store.wal` and `store.partition` | `TableFilesTest` |
| change how a file is replaced | `StoreFiles.moveText`, `forceReplacement` | `StoreFilesReplaceTest`, `StorePowerCutTest` |
| change how the open cuts files | `StoreFiles.trimTail` | `StorePowerCutTest`, `StoreWalTest` |
| change which outside files may be read | `ExternalFiles.find`, `ExternalFile.open` | `FileAccessTest`, `FilesFolderAccessTest` in the server's tests |

## Where next

- [store.partition](store-partition.md): what is in the column files this package creates.
- [store.wal](store-wal.md): the log, and how its forces are used.
- [How a write becomes durable](../cdb.md#6-how-a-write-becomes-durable): what a user is promised.
- [ADR 0016](../adr/0016-cdb-shares-unchanged-column-files.md): why unchanged column files are linked.
- [ADR 0024](../adr/0024-cdb-external-files.md): why outside files come from one folder.
