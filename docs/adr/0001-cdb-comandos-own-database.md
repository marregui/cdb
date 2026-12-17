# 1. cdb, comando's own database

comando's record 158.

| Date | Status | Decided by |
|---|---|---|
| 2026-11-14 | accepted; built; storage amended by [record 2](0002-cdb-write-ahead-log.md); "JDK only" superseded by [record 15](0015-cdb-detached-parquet.md) | Miguel and Claude |

## 1. Context

comando and its local scripts kept 28 tables and about 329,000 rows of metrics and records. They wrote line protocol
over HTTP and read SQL results through `/exec`. In the five days to 2026-11-14, they ran 604 distinct query shapes across
234,973 executions. Miguel wanted a small Java database with a simple architecture and SQL chosen for that workload.

## 2. Decision

| Question | Rule | Why |
|---|---|---|
| where | module `cdb` in this repository, package `dev.marregui.cdb`, JDK only | no public interface other than comando |
| its surface | one public facade, `Cdb` (`open`, `run`, `explain`, `describe`, `appender`, `tables`, `close`), and `CdbServe`, the launcher; only `db.Cdb*` classes reach it, and only the facade, checked by `CdbArchitectureTest` | one way in keeps the inside free to change |
| layers | `sql` (text to syntax tree) → `plan` (names and types resolved; `Signatures` holds every type rule) → `exec` (a tree of cursors over pages of 1,024 rows; `exec/expr` compiles scalars, `exec/agg` holds accumulators) → `store`; beside them `catalog` (`tables()`, `table_columns()`, `SHOW`, `long_sequence`) and `serve` | no package depends upward |
| SQL | the initial workload used SELECT with WHERE, LATEST ON, SAMPLE BY, GROUP BY, ORDER BY, LIMIT, set operations, WITH, joins, one window shape, CREATE TABLE, UPDATE, SHOW and 26 functions. A PostgreSQL-wire ingest client also needed inserts, column addition, SET TTL, `coalesce` and `percentile_cont` | real queries determine which features to add |
| types | BOOLEAN, LONG, DOUBLE, TIMESTAMP (µs, UTC), SYMBOL, VARCHAR; INT, SHORT and BYTE are LONG, STRING is VARCHAR, DATE is TIMESTAMP; NULL is `Long.MIN_VALUE`, NaN or a null reference | six types cover every column of the 28 tables |
| storage | per table `_meta` (format 2: a SYMBOL column keeps its CAPACITY, NOCACHE and INDEX CAPACITY options; format 1 still reads, with the defaults), `_txn` (the checkpointed transaction, replaced through `_txn.tmp` and an atomic move), `_wal` (the commits since that checkpoint, one forced record each; 2026-11-15, [record 2](0002-cdb-write-ahead-log.md)), symbol files, and partition folders `<partition>.<txn>/` with one file per column, read through FFM mappings; a commit appends in place to a partition whose new rows all come after its committed ones, else rewrites that partition (its committed rows and the new merged, deduplicated on the upsert keys), unforced; a small commit is durable once its record is forced in `_wal`, and a checkpoint (every 256 records or 16 MiB, a commit of 100,000 rows or more, a definition change, a truncate, a close) forces the files and replaces `_txn`; `_txn` and the log's records say what is committed (2026-11-15; before, every commit rewrote, and every commit forced each file it wrote) | most writes add rows after the last: an append costs the new rows, a rewrite the whole partition; comando's `docs/cdb.md` §2 of that time |
| concurrency | one writer per table, any number of snapshot readers counted per folder (snapshots may share a folder at different row counts); a folder goes once no reader holds it and the checkpointed `_txn` does not name it; `/write` bodies parsed outside any lock and group-committed per table, tables in parallel (2026-11-15; before, one lock over every `/write`); one store per root, held by an exclusive file lock | a reader never sees a folder removed under it; concurrent writers of one table share one commit; two processes never publish over each other; comando's `docs/cdb.md` §3 of that time |
| rollout | write the same data to cdb and compare the captured queries' typed values, order, types and column names before putting cdb in charge | detect changes clients would see |

## 3. Consequences

- The first comparison of query results on 2026-11-14, after seeding all 28 tables, found 694 identical results out of
  951 queries.
- The strict compare on the captured corpus (2026-11-14): 559 queries compared, 495 identical, 64 checked departures,
  0 failing.
- PostgreSQL wire (2026-11-15, for the ingest client): `CdbServe ROOT PORT --pg-port N [--bind ADDR]` adds protocol
  3.0 (simple and extended query, text and binary values, type OIDs, trust authentication, no transactions: the status
  is tracked for the driver only); off unless asked. comando still reaches cdb in-process through `CdbAdapter`.
- Scans read only the rows in range and the columns
  the query reads, terms select before columns are read, the operators work on runs and in place, commits append and
  group; measured in comando's `docs/cdb.md` §4 of that time.
- Known gaps, each named where it is: `/write` keeps the rows of a batch before one the store refuses, and a body's
  other tables whole; a cdb build from before the append-in-place commits of 2026-11-15 refuses a store whose last
  append failed until a later build has opened it; a
  missing column file reads as NULLs rather than failing; each commit forced every file it wrote, about 35 ms on the
  development machine, the floor of a write's latency, until [record 2](0002-cdb-write-ahead-log.md) (2026-11-15): a small commit
  forces one log record, 7.0 ms median over `/write` (26.2 before); a write over several tables still pays one force per table.
