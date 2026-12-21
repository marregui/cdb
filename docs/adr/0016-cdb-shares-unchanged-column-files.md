# 16. cdb shares unchanged column files between partition versions

| Date | Status | Decided by |
|---|---|---|
| 2026-12-20 | accepted | Miguel |

## 1. Context

[ADR 0013](0013-cdb-column-changes-backup-and-in-subqueries.md) made `DROP COLUMN` and `RENAME COLUMN` rewrite the
whole table through a truncate and a re-append, and `UPDATE` and `DELETE` took the same path. Each cost time and
disk in proportion to the table, whatever share of it changed: on a laptop, a 3-million-row table of 30 day
partitions took about 1.7 s to drop or rename a column and 2.2 s to update one day. No path writes into a column
file below the rows its version committed: appends go past the end, and any other change writes a new version
folder. So two versions can share a file.

## 2. Decision

| Statement | What it writes |
|---|---|
| `UPDATE` | For each partition with a matching row, a new version whose assigned columns are written and whose other columns are hard links to the files before; a partition without a match keeps its version |
| `DELETE` | Each partition with a matching row, whole; a partition without a match keeps its version |
| `DROP COLUMN`, `RENAME COLUMN` | No rows: each partition gets a new version of hard links to the files it keeps, under their new names; a renamed `SYMBOL` column keeps its dictionary |

A table without partitions is still rewritten whole, and so is every partition when the `WHERE` calls a generator
(`rnd_double`, `rnd_symbol`, `timestamp_sequence`), which must see each row once, in table order. A file system
without hard links gets copies. Each statement is one direct commit, as before; the power-cut model of the disk
models a link as a second name for one file.

## 3. Consequences

- The cost of an `UPDATE` follows the partitions it matches and the columns it assigns, and that of a column drop
  or rename follows the number of partitions, not the rows.
- A filter still reads the columns its condition uses in every attached partition, to find the ones that match.
- A version's folder no longer owns its files alone. Deleting an old folder removes names only, so a file stays
  while a newer version links it.
- The planner still refuses an `UPDATE` of a dedup key, which could make two rows one.
