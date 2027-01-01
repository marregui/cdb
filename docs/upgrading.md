# Upgrading cdb

![On start cdb reads every table's definition first; it opens a root it knows and leaves one it does not know as it was](images/upgrading-start.svg)

## In one paragraph

This page is for whoever runs cdb and moves it to another release. To upgrade, you replace the program and start it on
the same data root: there is no migration to run. A newer release opens the data of every older one. The other
direction has a limit, and this page says where it is, how cdb tells you when you cross it, and how to go back.

## 1. Upgrade

1. Read the "Upgrading" part of the [release notes](releases) of each release you pass.
2. Take a [backup](cdb.md#74-backup) with the release you run now, and keep its jar or the name of its image.
3. Stop the server. A busy one may take a little over a minute, so let it end by itself.
4. Replace the program, as the table below says.
5. Start it on the same data root, and read the log line of [§2](#2-what-cdb-does-on-start).

From 1.17.0 on, each start makes the data folder readable by its owner alone. A program that reads it as another
user, such as a copy job, must now run as the owner.

A program that embeds cdb: from 1.17.0 on, `written()` of a `CommitInDoubtException` can be false. The change is then
not shown by reads, and the next start may bring it back.

| You run | Replace it with |
|---|---|
| the jar | the new `cdb-<version>.jar`, checked against its `SHA256SUMS` |
| Homebrew | `brew update && brew upgrade cdb-server`, then `brew services restart cdb-server` if it runs as a service |
| the image | a container of `ghcr.io/marregui/cdb:<version>` with the same folder mounted at `/data` |
| cdb inside your program | the new version of the library |

You may skip releases: any older one upgrades straight to the newest.

## 2. What cdb does on start

| Step | What happens |
|---|---|
| 1. Lock | cdb locks the data root, so two servers never open it at once |
| 2. Check | It reads the definition and the last checkpoint of every table, before it changes any of their files |
| 3. Refuse, or go on | One table in a format it does not know, and it does not start: the error names the file, the format and the formats it reads. Every table's files stay as they were |
| 4. Recover | It undoes a change that a crash cut short, and replays the commits that were in the log and not yet in the column files |
| 5. Log | It writes one line that says what it opened, and serves |

The line of step 5:

```text
opened data root [root=/home/you/data/lab, version=1.16.0, tables=36, unavailable=0, formats=2..5]
```

| Value | Meaning |
|---|---|
| `version` | the cdb that opened the root |
| `tables` | the tables found |
| `unavailable` | those of them that could not be recovered; the others work, and a query of such a table says why |
| `formats` | the lowest and the highest table format in the root ([§3](#3-table-formats)); `none` without tables |

A warning `cannot rewrite definition of an unfinished change`, as on a full disk, or an unavailable table means that a
table's file may still hold a higher format than `formats` says. Fix the cause and start again.

A program that embeds cdb gets the same line through `System.Logger`, at level `INFO`.

**No data is rewritten because of an upgrade.** What an older release wrote stays as it is and is read as it is. A
table's definition changes only when you use something new in that table. A new `BOOLEAN` column is such a thing, and
the data of a client can make one: [§3.2](#32-a-boolean-made-before-1170).

## 3. Table formats

> **Learn: a format number.** A program that reads a file must know how the file is laid out. So the file says it, in
> a number at its start. A program that knows the number reads on. One that does not know it stops, which is better
> than reading the bytes wrongly. cdb puts the number in the first line of each table's `_meta` file.

A table has the lowest format that has everything its columns use. So a table that uses nothing new stays readable for
older releases, whatever cdb you run.

| Format | A table needs it for | Opened by |
|---|---|---|
| 2 | every other column, also a `BOOLEAN` one made before 1.17.0 | every release |
| 3 | a `JSON` column with a schema | 1.4.0 and later |
| 4 | a `TIMESTAMP_NS` column | 1.10.0 and later |
| 5 | a `UUID` column | 1.12.0 and later |
| 6 | a `DOUBLE[]` or `LONG[]` column | 1.12.0 and later |
| 7 | a [generated column](json.md#3-keep-a-value-of-a-document-in-its-own-column) | 1.12.0 and later |
| 8 | a `BINARY` column | 1.14.0 and later |
| 9 | [compression](cdb.md#55-compressed-partitions), `COMPRESSION ON` | 1.15.0 and later |
| 10 | being the table of a [materialised view](cdb-sql.md#114-materialised-views); the tables the view reads keep their format | 1.16.0 and later |
| 11 | a `BOOLEAN` column made by 1.17.0 or later: it [can be `NULL`](#32-a-boolean-made-before-1170) | 1.17.0 and later |

A table with several of them has the highest of their formats. **One table decides for the whole data root:** a release
that does not know its format refuses to start, for the other tables too.

Partitions can hold their table back as well, and no log line says so:

| A table holds | The table is opened by |
|---|---|
| a [detached partition](cdb.md#72-remove-data-yourself) | 1.2.0 and later |
| a partition detached `TO PARQUET` | 1.3.0 and later |
| a [compressed partition](cdb.md#55-compressed-partitions) | 1.15.0 and later |
| a partition [in parts](cdb.md#53-partitions): a late row can cut one of more than 65,536 rows | 1.17.0 and later |

### 3.1 The log says when a format goes up

From such a line on, fewer releases may be able to open the root. A column that raises its table's format:

```text
raised table format, cdb releases without it refuse the data root [table=rooms, from=2, to=8]
```

A new table with a format above that of every other table:

```text
created table in a format new to the data root, cdb releases without it refuse the data root [table=photos, format=8]
```

Dropping the columns, or the table, that need a format lowers it again, and so does `SET COMPRESSION OFF`.
The partitions compressed until then still close their table to an older release: [§4](#4-go-back-to-an-older-release) has the steps.

### 3.2 A BOOLEAN made before 1.17.0

Up to 1.16.0 cdb stored a missing `BOOLEAN` as `false`. From 1.17.0 on it is `NULL`, in the columns made from then on:

| The `BOOLEAN` column was made by | A missing value | Its table |
|---|---|---|
| 1.16.0 or before | is `false`, also in rows written after the upgrade | keeps its format |
| 1.17.0 or later | is `NULL` | has format 11 |

So the columns you have answer as before. A `BOOLEAN` that a query makes itself is now `NULL` where it was `false`: the
right side of a `LEFT JOIN` without a match, `NULL::BOOLEAN`, a `CASE` with no branch taken and no `ELSE`, and a missing
JSON member. `WHERE NOT r.ok` after a `LEFT JOIN` therefore drops the rows without a match; `r.ok != true` keeps them.

A [materialised view](cdb-sql.md#114-materialised-views) you have keeps the old rule for all of its query, so the rows
it stores and the rows it computes agree: a missing `BOOLEAN` is `false` in it, also inside a `count` or a `WHERE`. To
move a view to the new rule, drop it and create it again.

**The first new `BOOLEAN` column closes the data root to every older release.**
You need not write a `CREATE TABLE` for that. A client makes one when it sends `true` or `false` in a field that its
table lacks, or to a table that does not exist, over [`/write`](cdb.md#32-post-write-rows-in-as-line-protocol) or
[`/ingest`](cdb.md#35-post-ingesttable-json-lines-in). So does a new materialised view with a `BOOLEAN` in its answer,
or one that can be `NULL` anywhere in its query, and a view that compares whole rows of a `SELECT *` by `DISTINCT` or a
set operation such as `UNION`. The log names the table each time its format goes up ([§3.1](#31-the-log-says-when-a-format-goes-up)).

An older release would read the byte of a `NULL` as `true`, and a missing alarm would become an alarm. That is why it
has to refuse. The way back is the backup from before the upgrade: [§4](#4-go-back-to-an-older-release).

**To let an old column be `NULL`,** put a new one in its place. Stop what writes to the table, attach its detached
partitions, and send:

```sql
ALTER TABLE pumps ADD COLUMN alarm_new BOOLEAN;
UPDATE pumps SET alarm_new = alarm;
ALTER TABLE pumps DROP COLUMN alarm;
ALTER TABLE pumps RENAME COLUMN alarm_new TO alarm;
```

The column is now the last one of the table, so an `INSERT` without a list of columns takes its value last. A
materialised view that reads the column is `invalid` until the rename, then it works again. One with a `BOOLEAN` in its
answer keeps `false` for `NULL`; one without follows the new rule while it reads such a column. A `DEDUP` key cannot be
dropped.

A [generated column](cdb-sql.md#generated-columns) needs its expression again, or it becomes a plain one that new rows
leave `NULL`. Give it in the first statement,
`ALTER TABLE pumps ADD COLUMN alarm_new BOOLEAN GENERATED ALWAYS AS (doc ->> 'alarm') STORED`, and leave out the
`UPDATE`: cdb computes the old rows from their documents, with `NULL` where the member is missing.

The copied `false` values stay `false`: cdb cannot tell which of them were sent and which were missing. Where you know,
say so: `UPDATE pumps SET alarm = NULL WHERE pump = 'p2'`.

## 4. Go back to an older release

**With the backup.** This always works. Take it with the old release, before you upgrade:

1. Stop the server.
2. [Restore](cdb.md#75-restore) the backup into a new folder with the old jar.
3. Start the old jar on that folder.

Rows written after the backup are not in it. Keep the upgraded root: the newer release still opens it, and you can
export those rows.

**On the upgraded root.** An older release works when it knows every format and every kind of partition in it. Compare
`formats` in the newer release's start line, and the partitions, with the tables of [§3](#3-table-formats). What is too
new shows in one of two ways.

*A table's format is too new:* the old release stops with an error. From 1.10.0 on it has changed no table by then; an
earlier one may first have opened and recovered tables it knows, as on any start.

```text
refuse table of unknown format [file=/home/you/data/lab/rooms/_meta, format=8, supported=1..7]
```

*A partition is compressed or in parts, and the old release does not know that:* **it starts, and only that table
cannot be used.** `/ready` still answers with code 200, but its body is `{"status":"degraded"}`. The other tables work,
and the files of this one stay as they are. A query of it answers:

```text
cannot use table, startup recovery failed [table=rooms, cause=… cannot read table file line [file=…/_txn, line=@part=…
```

To make the root fit, start the newer release again and:

1. For 1.15.0 or before, drop every materialised view with `DROP MATERIALIZED VIEW …`, with the names from
   `SELECT view_name, query FROM materialized_views()`. Keep the queries: they make the views again later. Buckets whose
   rows a table no longer has are lost, so copy those into a table first.
2. Drop the columns or tables that need a higher format. A table with a detached partition refuses to drop a column, so
   attach its partitions first. For 1.16.0 or before, that means every `BOOLEAN` column made since 1.17.0, with its
   values: nothing turns it into one of the old kind. Drop every materialised view made since 1.17.0 that has a
   `BOOLEAN` in its query or its answer too. Restore the backup instead if you need them there.
3. For a release before 1.3.0, attach every Parquet partition, found with
   `SELECT name FROM table_partitions('rooms') WHERE format = 'parquet'`. Keep the disk space of
   [cdb §7.2](cdb.md#72-remove-data-yourself) free. For one before 1.2.0, attach or drop every detached partition.
4. For 1.14.0 or before, turn compression off with `ALTER TABLE rooms SET COMPRESSION OFF`, then write every compressed
   partition plain again: `ALTER TABLE rooms DECOMPRESS PARTITION LIST …`, with the names from
   `SELECT name FROM table_partitions('rooms') WHERE format = 'compressed'`.
   A day in parts that is compressed only in part has the format `native`: step 5 makes it plain.
5. For 1.16.0 or before, write every partition in parts as one again. First stop what writes to the tables: a late row
   would cut one again. Then stop the newer release and start it once more, as `_txn` files are brought up to date when
   it stops. List the partitions in parts with `grep '^@part=' /home/you/data/lab/*/_txn`: the folder names the table,
   and in `@part=2026-11-18.7` the partition is `2026-11-18`. For each, send
   `ALTER TABLE rooms DETACH PARTITION LIST '2026-11-18' TO PARQUET`, then
   `ALTER TABLE rooms ATTACH PARTITION LIST '2026-11-18'`. A materialised view is listed too and takes the same two
   statements.
6. Stop it, and start the older one. Read the body of [`/ready`](cdb.md#81-a-probe-get-ready): it must say `ready`, as
   code 200 comes with `degraded` too. Then query each table you changed here.

A backup has the formats of the tables it was taken from, so an older release may refuse a newer one's backup for the
same reasons.

## 5. How the promise is kept

A build of `main` opens every data root written by any release of cdb, from 1.0.0 on, and keeps writing to it.

| Test | What it proves |
|---|---|
| `CompatTest`, on every CI run | A small data root of each release, written by that release's own jar, opens. Every value reads back, a Parquet partition attaches (in roots from 1.3.0 on), a materialised view answers as before and follows its table (from 1.16.0 on), rows are inserted, a column is updated and one dropped, and all of it reads again after a reopen |
| `StoreFormatTest`, on every CI run | The log lines of this page, and that a refused root keeps every byte |
| [`rehearse.sh`](../tools/release/rehearse.sh), before every release | The release before is killed with commits in its log, and the new one opens them and keeps every row; then the way back of §4 to that release |
| [`rollback.sh`](../tools/backup/rollback.sh), by hand | The way back with a backup, from the newest release to 1.9.0 |

## 6. When you change what cdb writes

Rules for a change to the engine's files:

1. **Keep reading what every release wrote.** Never remove the code that reads a format.
2. **Give a new layout a new format number,** in `TableFiles`, and write it only for tables that need it. A table that
   does not use the feature keeps its format.
3. **Migrate late and in parts.** Convert a piece when it is next written, as a log of the first format becomes one of
   the second at its next cut. A start never rewrites data.
4. **Make each step whole or absent.** Write the new files, force them, then switch with one atomic rename.
5. **Say it.** Add the format to the table of [§3](#3-table-formats) and to the release notes, with the way back.
6. **Prove it.** After the release, add its data root to the fixtures of `CompatTest`
   ([Developing cdb §3](development.md#3-ci-and-release)).

## Where next

- [cdb, backup and restore](cdb.md#74-backup): the copy to take before you upgrade.
- [Release notes](releases): what each release changes.
- [The store's files](packages/store-files.md): what `_meta` and `_txn` hold.
