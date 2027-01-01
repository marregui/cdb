# The package `internal.catalog`

![The executor opens a catalogue listing through Catalog and a file read through FileCursor](../images/pkg-catalog-map.svg)

**In one paragraph.** This package makes rows that no table holds. Some describe the database itself: its tables,
columns, partitions, logs and disk use. Some come from outside: a CSV or Parquet file read with `read_csv` or
`read_parquet`. One source just counts, `long_sequence(n)`. All of them answer through the same `Cursor` as a table
scan, so you can filter, join and group them with plain SQL. The planner asks this package which columns a source has,
and `Executor` in `internal.exec` opens it. The rows come from the `Store` and from files checked by
`internal.store.files`.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| knows every table function but `read_csv` and `read_parquet` by name, its columns and its number of arguments | the texts `SHOW TABLES` and so on, which become these functions: `Parser` and the planner |
| turns the state of the store into rows | gathering that state: `Store.reader`, `walStatus`, `storageUsage`, `partitionListing` |
| reads the files of a query in order, the row groups of Parquet files ahead on the query's pool | which files a pattern means, and their columns when planning: `FileSources` in `internal.planner` |
| splits a CSV file into records and fields, and reads each value as its column's type | the bytes of a Parquet file: the reader behind `ParquetFormats` |
| notices a file that changes while it is read | the check itself: `ExternalFile` in `internal.store.files` |

> **Learn: a catalogue.** A library has books, and it has a catalogue: cards that say which books there are and on
> which shelf. You can sort the cards and search them as you do with books, but nobody wrote them as books. A
> database does the same with itself. Ask it "which tables do you have?" and it writes the cards at that moment, looks
> at its shelves while it writes, and gives them to you as an ordinary table.

## 2. How it works

### 2.1 A table function by name

`Catalog` is asked twice about the same function.

- **When the query is planned**, `Catalog.fields(function, args)` answers its columns. An unknown name fails with
  "unknown table function", and a wrong number of arguments with "wrong argument count". `describeFields` does the
  same for a statement whose arguments are not known yet, and does not look at their values.
- **When the query runs**, `Catalog.open(source, store, ctx)` checks the same things again and gives a `Cursor`.

Both look the name up, in lower case, in one table of definitions: its arguments, its fields and what opens it. Two
names stand for one listing: `table_columns` and `show_columns`.
`information_schema.columns` is listed the same way, but only `FROM information_schema.columns` reaches it: no call can
name it. `one_row` has one row and no columns: it is what `SELECT 1` reads from. The list for users is in [cdb SQL, the
catalogue functions](../cdb-sql.md#131-show-and-the-catalogue-functions).

### 2.2 A listing

![table_partitions answers one row per partition: planned for its columns, then built whole when it is opened](../images/pkg-catalog-listing.svg)

Each listing is one static method of `Listings`, next to the list of its columns. The method asks the store, fills a
`PageBuilder` value by value, and gives the finished pages to a `PagesCursor`. So a listing is built whole when it is
opened, and it shows one moment of each table. That is fine for as many rows as a store has tables, columns and
partitions.

What a listing asks the store decides how much it costs:

| Listing | What it asks |
|---|---|
| `tables()` | a snapshot of each table, for its number of rows and its first and last time |
| `wal_tables()`, `wal_apply_stats()`, `SHOW WAL` | the counters of the logs in memory (`walStatus`); no snapshot |
| `table_columns(t)` | one snapshot, and every value of each SYMBOL column, to count the different ones |
| `table_partitions(t)` | the store's list of partitions, detached ones included |
| `storage()` | the size of the files, one row per table; a last row without a table name counts the whole folder |
| `materialized_views()`, `materialized_view_inputs()`, `materialized_view_stats()` | what `Views` holds in memory; the first also a snapshot of each view, for its number of rows |

Two cases need care, and `tables()` shows both. A table that did not open correctly is listed from its last known
definition, with `suspended` true and no row count. A table dropped while the listing runs is left out.

`tables()` and `wal_tables()` have more columns than cdb needs, so that tools which expect those names can ask cdb.
A column of `tables()` for something cdb does not measure is 0, false, NULL or a fixed default.

### 2.3 A sequence

`long_sequence(n)` gives the numbers 1 to n in a column `x`. `SequenceCursor` keeps two counters and fills a page when
it is asked for one, so a million rows need no more memory than a thousand. It looks at the query's cancel before each
page, because `n` may be huge. A negative `n` gives no rows.

### 2.4 Reading files

![A file is opened, read into pages and checked after every read for a change](../images/pkg-catalog-file.svg)

The planner gives a `FileScan` with the files, their columns, and the simple conditions of the `WHERE`. `FileCursor`
reads the CSV files one after the other, and leaves Parquet files to `ParquetFrames`. For a CSV file, `next()` does
this:

1. Check the cancel, and make a page. Only the columns the query needs get new memory. Each other column has one vector
   that all pages share and nobody reads.
2. Open the next file if none is open, with `CsvRows.open`.
3. Read into the page, then call `file.check()`. If the file's size, last write or identity is not what the statement
   first found, the query fails: "cannot read file that changed during the statement".
4. A page with rows is checked for time order and returned. A file at its end is closed, and the next one starts.

The check comes after every read, also after a failed one. A file that somebody rewrites can fail in many strange
ways, and the change is the reason worth telling. Any failure closes the cursor.

**Parquet files are read ahead.** `ParquetFrames` gives out the rows in the same order: file by file, row group by row
group. The query's thread reads the group it has come to, a page at a time. The groups after it, also those of the next
files, are read whole on the query's pool, one frame each, at most one more than the pool has threads. A file is
checked after every read, before its rows are handed out, and stays open until its last group is read.

The groups being read share the memory that a single one may take, and what waits for the query counts in its budget.
A group that finds no room is read when the query comes to it, so reading ahead never fails a query. A query that may
stop early, such as one with a `LIMIT`, takes four pages before anything is read ahead of it.

An `INSERT` also gets keys: a text that the file keeps in a dictionary arrives as its number there, and is decoded
once for each group instead of once for each row.

**Order.** When the plan relies on rows in time order, `checkOrder` compares every row with the one before it, across
files too. A row out of order, or without a time, fails the query. The file only claims to be sorted, and a wrong
claim would give wrong answers in the operators above.

**Skipping.** `FileTerms` lets the Parquet reader leave out a whole group of rows. The file stores the smallest and
the largest value of each group; `mayMatch` compares them with the condition, for example `$2 > 5`. If no value
between them can match, the group is not read. It is only a shortcut: the filter above still looks at every row that
is read.

### 2.5 CSV: records, fields, values

![One CSV record becomes one run of bytes with the end of each field and whether it was quoted](../images/pkg-catalog-csv.svg)

Two classes share the work. `CsvRecords` knows quotes, commas and line ends, and nothing of types. `CsvRows` knows
columns and types, and nothing of quotes.

`CsvRecords.next()` reads one record. It takes the quotes away and joins the fields into one run of bytes, with the
end of each field and a mark for the quoted ones. It works on bytes, so plain ASCII text goes into its column without
becoming a Java `String`. It fails with the file and the line when a quote stands inside an unquoted field, when text
follows a closing quote, when the closing quote is missing, and when a record is longer than 1 MiB.

`CsvRows` reads the first record as the header and finds each needed column there by name, in any case of letters.
Then it reads each value as its column's type:

| In the file | In a text column | In another column |
|---|---|---|
| nothing between two commas | NULL | NULL |
| `""` | the empty text; refused in a JSON column | refused, the text cannot be read as the type |
| other text | must be UTF-8; in a JSON column, valid JSON | read as a `CAST` reads it |

A value that does not fit names its place: `cannot convert CSV value [file=bad.csv, line=2, column=price, type=DOUBLE,
value=abc]`. A record with more or fewer fields than the header is refused as well.

One call reads until the page is full or 4 MiB of the file have passed. The second limit is for long lines: the query
gets back to its cancel check even when a page takes a long time to fill.

### 2.6 Threads

All but the row groups `ParquetFrames` reads ahead runs on the thread that pulls the rows. No class has a lock, and no
cursor is shared. A listing takes
its snapshot from the store and lets it go before it returns, so an open cursor over a listing holds no files.

### 2.7 What must stay true

- `fields` and `open` agree. Both read the name's one definition, so neither knows a name the other does not, and the
  pages have the columns that were planned.
- A cursor never returns an empty page. `PageBuilder.finish` drops one, and `FileCursor` reads on.
- A listing that needs a snapshot closes it, also when it fails.
- `file.check()` runs after every read of a file, before its rows leave the cursor.
- `FileTerms` may keep too much and never too little. When it is not sure, the answer is "may match".

## 3. The classes

| Class | Role |
|---|---|
| `Catalog` | The entrance: from a function's name and arguments to its columns (`fields`) and its rows (`open`). |
| `Listings` | One method and one list of columns for each listing: tables, columns, partitions, logs, storage, materialised views, `SHOW CREATE TABLE`. |
| `PageBuilder` | Collects rows value by value into pages of at most 1,024. |
| `PagesCursor` | A `Cursor` over pages that exist already. |
| `SequenceCursor` | The rows of `long_sequence(n)`, made one page at a time. |
| `FileCursor` | The rows of `read_csv` and `read_parquet`, with the check of their order; reads CSV files itself, one after the other. |
| `ParquetFrames` | The pages of a scan's Parquet files in order, their row groups read ahead on the query's pool. |
| `FileTerms` | Decides from the smallest and largest value whether a group of rows in a Parquet file may match. |
| `CsvRecords` | Splits a CSV file into records and fields: quotes, line ends, the limit on a record's length. |
| `CsvRows` | Turns CSV records into page rows: the header, the needed columns, each value read as its type. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| add a table function | a method and a list of columns in `Listings`; one entry in `Catalog.DEFINITIONS` | `CatalogDefinitionsTest`, `CatalogFieldsTest`, `CatalogIntegrationTest` |
| add a column to a listing | the list of columns and the method beside it, at the same position | `CatalogIntegrationTest`, `PartitionAndWalListingsTest`, `WalListingsTest`, `ViewListingsTest` |
| change what `information_schema.columns` says | `Listings.informationSchemaColumns`, `postgresTypeName` | `InformationSchemaColumnsTest`, `PgTypesInformationSchemaTest` |
| change which CSV files are accepted | `CsvRecords.next` for quotes and lines, `CsvRows.value` for values | `ReadCsvTest` |
| change how a file is guarded while it is read | `FileCursor.read` for CSV, `ParquetFrames` for Parquet; the check itself is `ExternalFile.check` | `FileAccessTest` |
| skip more of a Parquet file | `FileTerms.mayMatch` | `ReadParquetTest` |

## Where next

- [cdb SQL, read files](../cdb-sql.md#134-read-files-read_parquet-and-read_csv): the same functions, from the user's
  side.
- [The package `internal.plan`](plan.md): `Source` and `FileScan`, the two plans this package opens.
- [ADR 0024](../adr/0024-cdb-external-files.md): why a file is checked and which files may be read.
- [cdb internals](../modules/cdb.md): the operators that read these rows.
