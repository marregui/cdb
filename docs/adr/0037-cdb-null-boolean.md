# 37. A BOOLEAN column made from now on can be NULL

| Date | Status | Decided by |
|---|---|---|
| 2026-12-30 | accepted | Miguel |

It departs from one rule of [record 34](0034-cdb-compressed-partitions.md): that an upgrade must not close the way back by
itself.

## 1. Context

cdb stored a missing `BOOLEAN` as `false`. A machine that sent no `alarm` read as a machine without an alarm. Of three
machines, one of them silent, `count(alarm)` was 3, the share of alarms was 0.33 and not 0.5, and `WHERE NOT alarm` found
the silent one. Every other type kept a missing value as `NULL`.

## 2. Decision

| Question | Decision |
|---|---|
| How it is kept | One byte a row, as before: 0 false, 1 true, 3 `NULL`. The low bit is the value and the high bit says `NULL`, so `AND`, `OR` and `NOT` need no branch |
| `NOT`, `AND`, `OR` | Three values, as in standard SQL: `NOT` of `NULL` is `NULL`, `NULL AND false` is false, `NULL OR true` is true |
| Comparisons | Replaced by [record 41](0041-cdb-postgresql-answers.md): `NULL` when an operand is `NULL`. This record had left them true or false, so that where `alarm` is `NULL`, `alarm = false` was false and `alarm != true` was true |
| Which columns | Those made from this record on. A column that exists keeps `false` for a missing value, in new rows too, and answers as before |
| How the two are told apart | A mark on the column's line in `_meta`, `:nullable`. A `BOOLEAN` without it is of the old kind |
| How an older cdb is stopped | Format 11 for a table with a marked column. An older cdb reads any byte but 0 as true, so a missing alarm would become an alarm. A format it does not know stops its start before it changes a file |
| The way back | The backup from before. The first new `BOOLEAN` column closes the data root to older releases, also when a client's data makes it |
| The log | Keeps its format. Its reader accepts the byte 3 |
| A partition detached to Parquet | The column is optional when it can be `NULL`, and required when it cannot, as before |

**Why this departs from record 34.** Compression is a choice, so it could be off until asked for. A `BOOLEAN` column is
made by ordinary use. To keep the way back open, new columns would have to go on storing `false` until someone switches
the change on, and most users would never learn that their silent machines count as fine.

## 3. Consequences

- A `false` in a new column was sent, or computed from something that was. In an old column it may still mean "missing".
- `NOT alarm` and `alarm != true` differed where `alarm` is `NULL`, until [record 41](0041-cdb-postgresql-answers.md).
  [cdb SQL](../cdb-sql.md#a-boolean-that-is-null) has an example.
- For tables that exist, values that a query makes itself change: the right side of a `LEFT JOIN` without a match,
  `NULL::BOOLEAN`, a `CASE` with no branch taken and a missing JSON member are `NULL`. `WHERE NOT r.ok` after a `LEFT JOIN`
  drops the rows without a match.
- A materialised view that exists keeps the old rule for its whole query. Its stored rows were computed by it, and those
  whose input is gone cannot be computed again. A new view whose query has a `BOOLEAN` that can be `NULL`, or compares
  whole rows of a `SELECT *`, is marked `nullBooleans=true`, in format 11.
- `count(alarm)` has to read the column. Before, it was the number of rows.
- An old column becomes one that can be `NULL` only by [a new one in its place](../upgrading.md#32-a-boolean-made-before-1170).
- A Go client that scans into a plain `bool` gets an error for a `NULL`, and pandas makes the column `object`.

## 4. Alternatives not taken

| Alternative | Why not |
|---|---|
| Two bits a value | Reading and writing one value would touch its neighbours, and every existing file would need another reader. A flag is one byte beside eight for each number |
| A bitmap beside the values | A second file for each column and partition, to be kept in step through every write, copy and crash |
| The byte 2 for `NULL` | With 3 each bit has one meaning, and the logic needs no branch |
| Every column from the upgrade on | A `false` stored before would still mean "missing" in some rows, beside a `NULL` that says so in others. Tables that exist would change their answers |
| The new byte without a new format | An older cdb would read `NULL` as true, without an error |
| `NOT NULL` is true, as a comparison is | The most natural query, `WHERE NOT alarm`, would still count a silent machine as fine |
