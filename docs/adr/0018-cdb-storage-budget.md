# 18. cdb checks the disk before each write that grows it

| Date | Status | Decided by |
|---|---|---|
| 2026-12-21 | accepted | Miguel |

## 1. Context

A probe filled a 48 MiB volume with commits of 20,000 rows each, which go through the log
([ADR 0003](0003-cdb-applies-commits-from-its-log.md)). Commits kept being answered from the log while the applier
lagged behind. The log reached 44 MB, and the apply then failed with `No space left on device`. The table was
suspended, and reads of it were refused. After a restart the store did not open at all: replaying the log needed
more space than was free. Nothing answered was lost. With 48 MiB freed, the store opened with every row.

Commits of 200,000 rows are written directly, without the log. On the same volume they failed cleanly with
`cannot commit`, and the table stayed readable.

## 2. Decision

| Question | Decision |
|---|---|
| When the check runs | Before a statement writes: in the commit of rows (SQL `INSERT`, line protocol, JSON ingest, the embedded writer, rows appended after a truncate or a partition drop included), in the commit of an `UPDATE` (every partition it rewrites together; on a table without partitions, the table's new values), and before an `ATTACH` of a Parquet partition (its values decoded: the uncompressed sizes its footer records, or the values read for a text column another writer encoded with a dictionary or delta strings), and before a restore copies a Parquet partition from a backup (the file's size; a restore opens its target with no limit, so only the free space applies). The applier, which writes commits already answered, is never checked. |
| Free space, always on | The free space must hold what the commit writes (a logged commit's rows twice: its log record, then its apply), the commits queued for the applier, every committed partition the apply will write anew, whole (since [ADR 0038](0038-cdb-partition-parts.md): the parts of it), by the applier's own rule (a row before the partition's last, at its last on a table with dedup keys, or into a partition that lacks a column added since), and a 64 MiB reserve for what the estimate leaves out, such as a checkpoint's files. |
| What happens at the limit | `--storage-limit SIZE` (`StoreOptions.storageLimitBytes`), none by default. A statement is refused when the root, the queued commits and its rows would pass the limit. Statements that free space are never refused: `DELETE`, `TRUNCATE`, the drops, `SET TTL`, `DETACH`, the column changes. Nothing is dropped to make room. |
| What the limit covers | One limit for the whole data root, tables and logs alike. No per-table limit. |
| How usage is counted | The root is measured by reading the size of every file, each file counted once by its file key, so a file that partition versions share through a hard link counts once ([ADR 0016](0016-cdb-shares-unchanged-column-files.md)). With a limit, a thread of its own measures it at open, every 10 s and right after a refusal; no committing thread measures. The estimates admitted since a measure began are added; what a statement writes after its check counts from when it is written, so a measure under way does not take it off. A statement's size is what its values take on disk: 8 bytes a number, 1 a boolean, a text's UTF-8 bytes plus 8, a symbol's too (as if new to the dictionary); columns a rewritten partition lacks count, written NULL. Queued commits count by what their apply will write, the partitions it writes anew included, until it is written. Statements checked at once see the same measure, so the limit holds to within the statements in flight. |
| Where usage shows | `SHOW STORAGE` and `storage()`: one row per table (data, older versions, log), then the root's row, each with the limit and the free space. |

## 3. Consequences

- The same probe, at 160 MiB: commits were refused with `refuse write, the disk is nearly full`, and the table was
  never suspended. Reads, an `UPDATE` of every row, a reopen while still full, and writes after space was freed all
  worked, on both the logged path and the direct path.
- A store on a volume with less than 64 MiB free takes no rows.
- Another program can still fill the disk. If one table's log cannot be replayed and checkpointed, the store opens
  with its healthy tables. It refuses access to the failed table and reports its name and recovery error at startup
  and in `SHOW STORAGE`. Its checkpoint and log retain the acknowledged writes. After freeing space, reopen the
  store to make the table available again.
- When cdb cannot measure a degraded table's files, `SHOW STORAGE` reports SQL `NULL` for unknown byte totals.
  With a storage limit configured, cdb refuses growth writes across the data root while its usage is unknown.
  Restore access to the files and reopen the store to recover the table.
- Measuring reads every file's size: 100 ms for 10,000 files on a laptop's SSD (macOS, APFS). It runs on its own
  thread, only when a limit is set; `SHOW STORAGE` measures on the caller's thread.
- A late row into a large partition is refused when the free space cannot hold a second copy of that partition (since
  [ADR 0038](0038-cdb-partition-parts.md), of the part the row falls in). The first review's
  probe (a 220 MB day partition, 84 MB free) had such a row suspend the table; it is now refused, and the table keeps
  taking rows in time order.
- A second review's probes passed the limit with the first sizing, a heap estimate checked per partition: text of
  three-byte characters (49 KiB written on a 32 KiB limit), an `UPDATE` that lengthens text in a table without
  partitions (224 KiB on 67 KiB), a compressed Parquet `ATTACH` (1.0 MiB on 82 KiB) and an `UPDATE` of six partitions
  that each fit the free space but not together. Sizing by the bytes written, per commit, refuses each.
