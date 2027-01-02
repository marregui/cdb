# The package `internal.store.schema`

![A TableDef holds ColumnDefs, a PartitionBy and dedup keys; the planner, the store and the listings read it](../images/pkg-store-schema-map.svg)

**In one paragraph.** This package says what a table is, without touching any row. A `TableDef` has the table's name,
its columns in order, which of them holds the time, how the table is cut into partitions, which columns make a row
unique, how long rows are kept, and whether old partitions are compressed. A `ColumnDef` describes one column. The planner makes a definition from `CREATE
TABLE`, and `internal.store` keeps it with the table and writes it to the disk. Everything that needs to know a
table's shape reads it. The package calls almost nothing: `CdbType` and `Timestamps` above it, and `JsonSchema` and
`JsonPath` of `internal.json`.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| describes a table and each of its columns | the rows: `internal.store` and its packages |
| makes the definition that follows from a change: a column added, dropped, renamed | deciding whether the change is allowed: `DefaultWriter` and `Store` |
| keeps indexes and names right after a change | rewriting the column files: `DefaultWriter` |
| finds a column by its name, in any case of letters | what a name in a query means: `Binder` in `internal.planner` |
| names the choices: partition sizes, partition actions, comparisons | acting on them: the store, the planner, the readers |

> **Learn: a schema.** A form has boxes with labels: "Name", "Date of birth", "Height in cm". The empty form is not
> about any person. Still, it tells you what every filled form will look like, and that "blue" is no answer for the
> height. The empty form of a table is its *schema*. If you change the form, you have to decide what happens to all
> the forms that are filled in already, and that is why a database guards its schemas well.

## 2. How it works

### 2.1 What a definition holds

| Part of `TableDef` | Meaning |
|---|---|
| `name` | the table's name, as it was written |
| `columns` | the `ColumnDef`s; a column's place in the list is its number everywhere in the store |
| `timestampIndex` | the place of the designated timestamp, the column that orders the rows; -1 for a table without one |
| `partitionBy` | how long a partition is: an hour, a day, a week, a month, a year, or no partitions |
| `dedupKeys` | the names of the columns that together make a row unique; empty when rows may repeat |
| `ttlMicrosOrMonths` | how long rows are kept: 0 for ever, above 0 in microseconds, below 0 in months |
| `compressed` | whether the store compresses closed partitions by itself: `COMPRESSION ON` |
| `view` | for the table of a materialised view, its `ViewDef`: the query, when to refresh, the tables it reads; `null` for any other table |

`ttlMicrosOrMonths` uses the sign because a month has no fixed length. `TTL 3 MONTHS` is `-3`, and the store counts calendar
months with it. `TTL 7 DAYS` is a number of microseconds.

`withColumn`, `withoutColumn` and the others do not change a definition. They answer a new one. Lists are copied when
a definition is made. So a thread that holds a `TableDef` can use it as long as it likes: it always describes the same
moment.

### 2.2 What a column holds

A `ColumnDef` has a name and a type, and for some types more:

- **SYMBOL**: a capacity, whether its values are cached, and whether it has an index. These settings are stored,
  and `table_columns(t)` lists them. The two-argument constructor gives a SYMBOL the capacity 256.
- **JSON**: a `JsonSchema` that new values must satisfy, and `pending` for a schema that old rows were not checked
  against.
- **BOOLEAN**: `nullAsFalse`, true for a column made before a BOOLEAN could be NULL. It stores and reads `false` for a
  missing value. `new ColumnDef(name, BOOLEAN)` can be NULL, and `asNullAsFalse()` answers the old kind, which only
  `TableFiles` needs when it reads an old definition.
- **Generated columns**: a `Generated` with the JSON column it reads and the path. `clause(name)` gives the SQL text
  again: `GENERATED ALWAYS AS (json_extract(doc, '$.name')) STORED`.

The constructor refuses combinations that make no sense: a schema on a column that is not JSON, a schema on a
generated column, a pending mark without a schema, `nullAsFalse` on a column that is not BOOLEAN.

### 2.3 Changing a definition

![Renaming a column carries its dedup key and generated columns along; dropping one moves the timestamp's index](../images/pkg-store-schema-change.svg)

A definition refers to its columns in three ways: by place (`timestampIndex`), by name in `dedupKeys`, and by name in
the source of a generated column. Each change must keep all three right.

| Method | What it keeps right |
|---|---|
| `withColumn` | the new column goes to the end, so no place changes |
| `withoutColumn` | the timestamp's place moves down by one when an earlier column goes |
| `withColumnRenamed` | the dedup keys and the sources of generated columns take the new name |
| `withColumnSchema` | the column keeps its place, with the new schema |
| `withTtlMicrosOrMonths`, `withCompressed` | nothing refers to them |

For example, take a table `ev` with a JSON column `doc`, a column `name` generated from it, and the dedup keys `ts`
and `sym`. Rename `doc` to `body`, and the generated column reads `json_extract(body, '$.name')`. Rename `sym` to
`code`, and the dedup keys are `ts` and `code`.

### 2.4 Who says no

These methods trust their caller. Whether a change is allowed depends on the table, so its writer decides, and it does
so before it asks for the new definition. You then see one of these:

| Change | Refusal |
|---|---|
| drop the time column | "cannot drop the designated timestamp" |
| drop a column of the dedup keys | "cannot drop a dedup key" |
| drop a column that a generated column reads | "cannot drop a column a generated column reads" |

The limits are constants here, `MAX_COLUMNS` (1,024) and `MAX_NAME_LENGTH` (127), and are checked by the store when a
table or a column is made. Users find them in [cdb, limits](../cdb.md#9-limits).

### 2.5 On the disk

![The components of a TableDef and their lines in the _meta file of the table's folder](../images/pkg-store-schema-meta.svg)

`TableFiles` in `internal.store.files` writes a definition as lines of text, `key=value`, to a file `_meta` in the
table's folder. This is a real one, after the column `qty` was renamed to `amount` and `note` was dropped:

```
format=5
name=trades
partitionBy=DAY
timestamp=0
ttl=-3
dedup=
col=ts:TIMESTAMP
col=symbol:SYMBOL:capacity=256
col=price:DOUBLE
col=amount:LONG
col=id:UUID
col=doc:JSON
```

`format` is the lowest number that has all that the columns need. A table without newer column types therefore keeps
an older number, and a cdb that knows no newer one can read it. A table with `COMPRESSION ON` has one line more,
`compressed=true` after `dedup`, and format 9. The table of a materialised view has the lines `view=`, `refresh=` and
`viewInput=`, and format 10. A BOOLEAN column that can be NULL is written `col=alarm:BOOLEAN:nullable`, in format 11. So
is `nullBooleans=true`, for a view whose query answers otherwise under the rules of 1.16, such as one that compares a
value that can be NULL. It also stands on a view that compares whole rows of a `SELECT *`, where a column added later
can be one.

A column change writes the new `_meta` first and the table's new state, `_txn`, second. When it drops or renames a
column, or changes a JSON schema, the old text is kept in `_meta.prev` until `_txn` holds. If the process dies in
between, the next open finds the older `_txn` and puts the old definition back. An added column needs no copy, as it
is always the last one: the open keeps as many of the first columns as `_txn` names. It takes the TTL from `_txn`
too, so a `SET TTL` that was refused deletes nothing.

The `_txn` that `CREATE TABLE` writes names neither. The first change of a definition therefore replaces it before it
touches `_meta`, with one that names the columns and the TTL as they were. Releases up to 1.16.0 did not. For a store
one of them left between the two files, the open keeps as many columns as the first record of the log has, or all of
them when the log has no whole record.

### 2.6 The small types

`PartitionBy` cuts time in UTC. `PartitionAction` lists what `ALTER TABLE … PARTITION` can do: drop, detach, attach,
drop a detached one, detach as Parquet, compress and decompress. `Compare` is one of the six comparisons, from `EQ` to `GE`. A plan's scan
terms and the readers of the column files both need it, and `holds(order)` turns the result of a Java comparison
(negative, zero, positive) into yes or no.

A `ViewDef` is the definition of a materialised view: the text of its query, a `RefreshPolicy` and one `ViewInput` for
each table the query reads. A `ViewInput` says how a changed row of that table maps to buckets of the view. Its
`ViewMapping` is `EXACT` (its own bucket), `BOUNDED` (up to a fixed distance before or after) or `FULL` (all of them).
`nullBooleans` is false in a view an earlier release made, whose query then keeps the rules of that release for NULL,
`BETWEEN`, `||` and numbers out of range. It is false too in a new view whose query answers the same under both.
`TimeSpans` is a set of time ranges, sorted and apart, with the arithmetic on them: join, cut out, intersect.

### 2.7 Threads

All eleven types are records or enums that never change. There is no lock in the package. Which definition is the current
one is the store's question: it publishes a new `TableDef` together with the files that fit it.

### 2.8 What must stay true

- A definition is replaced and never changed in place. Snapshots, plans and running queries hold old ones.
- A column's place is its number in the files and in the plans. New columns go to the end; a plan made before the
  change then still fits.
- When a table has dedup keys, its time column is one of them.
- A new reference to a column, by name or by place, must be carried along by `withoutColumn` and `withColumnRenamed`.
- What `TableFiles` writes for a definition it reads back as an equal one, also from files of earlier formats.

## 3. The classes

| Class | Role |
|---|---|
| `TableDef` | The definition of a table, and the methods that answer a changed copy. Finds columns by name. |
| `ColumnDef` | The definition of a column: name, type, SYMBOL settings, JSON schema, generated or not. |
| `Generated` | What a generated column is computed from: the JSON column, the path, as text or as JSON. |
| `PartitionBy` | The length of a partition: `NONE`, `HOUR`, `DAY`, `WEEK`, `MONTH`, `YEAR`. |
| `PartitionAction` | What a statement may do to a partition: `DROP`, `DETACH`, `ATTACH`, `DROP_DETACHED`, `DETACH_PARQUET`, `COMPRESS`, `DECOMPRESS`. |
| `Compare` | The six comparisons, for scan terms and column readers. |
| `ViewDef` | The definition of a materialised view: query, refresh clause, inputs. |
| `ViewInput` | One table a view reads, and how its changes map to buckets. |
| `ViewMapping` | The kind of that mapping: `EXACT`, `BOUNDED`, `FULL`. |
| `RefreshPolicy` | When a view is refreshed: on read, on commit, on close with a delay, or on an interval. |
| `TimeSpans` | A sorted set of time ranges that do not touch. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| add a property to a column | `ColumnDef`, then `TableFiles.encodeMeta` and `decodeMeta`, then `Listings.showCreateTable` | `TableFilesTest`, `GeneratedStoreTest`, `JsonSchemaStoreTest` |
| add a way to change a table | a `with…` method in `TableDef`, then `DefaultWriter` | `StoreColumnChangeTest`, `AlterTest`, `ColumnRunnerTest` |
| allow or refuse a change | `DefaultWriter.dropColumn`, `renameColumn`, `addColumn` | `StoreColumnChangeTest`, `GeneratedColumnDdlTest` |
| add a partition length | `PartitionBy`; the compiler then shows the switches to complete | `TimestampNsTest`, `RetentionTest` |
| change the meaning of a TTL | `ttlMicrosOrMonths`, and `Retention` in `internal.store.partition` | `TtlCalendarTest`, `RetentionTest`, `DdlTtlTest` |
| add a property to a view | `ViewDef` or `ViewInput`, then `TableFiles.encodeMeta` and `decodeMeta`, then `Listings` | `TableFilesViewTest`, `ViewListingsTest` |
| change a limit | `TableDef.MAX_COLUMNS`, `TableDef.MAX_NAME_LENGTH` | `StoreColumnChangeTest` and `ColumnPlanTest` for a name, `StatementColumnLimitTest` for the columns of a statement, which are 16 times a table's |

## Where next

- [cdb SQL, make and change tables](../cdb-sql.md#11-make-and-change-tables): the statements behind these definitions.
- [ADR 0027](../adr/0027-cdb-generated-columns.md): why generated columns are stored.
- [The package `internal.catalog`](catalog.md): how a definition is listed.
- [cdb internals](../modules/cdb.md): how the store publishes a new definition.
