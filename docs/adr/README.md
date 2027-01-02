# Decisions

Each record says why one part of cdb is the way it is: the context, the decision, what it costs, and who decided.
Records 0001 to 0014 were written while cdb lived inside [comando](https://github.com/marregui/comando), so they
speak of comando, its metrics and its machine-wide server; each says which comando record number it had. A new
record takes the next number.

| # | Date | Decision |
|---|---|---|
| [0001](0001-cdb-comandos-own-database.md) | 2026-11-14 | cdb, comando's own database |
| [0002](0002-cdb-write-ahead-log.md) | 2026-11-15 | cdb commits through a write-ahead log |
| [0003](0003-cdb-applies-commits-from-its-log.md) | 2026-11-15 | cdb applies commits from its log, on a thread of its own |
| [0004](0004-cdb-threads.md) | 2026-11-15 | cdb's threads: one owner per kind of work. The 2026-12-19 amendment chooses platform threads for PostgreSQL connections. |
| [0005](0005-cdb-parallel-queries.md) | 2026-11-16 | cdb runs a query's scan-based operators over frames on a shared pool, merged in frame order |
| [0006](0006-cdb-timed-log-force.md) | 2026-11-16 | cdb's timed log force: an opt-in bound on what a power cut loses, with a per-request durable flag |
| [0007](0007-cdb-heap-reduction.md) | 2026-11-16 | cdb holds less on the heap |
| [0008](0008-cdb-row-block-epochs.md) | 2026-11-16 | cdb's row blocks share an arena per 100 ms epoch instead of a shared arena each |
| [0009](0009-cdb-page-borrow.md) | 2026-11-17 | cdb's aggregating operators borrow the scan's page instead of taking a new one per call |
| [0010](0010-cdb-is-the-machine-server.md) | 2026-11-17 | cdb becomes the machine's database server |
| [0011](0011-the-machine-server-is-named-cdb.md) | 2026-11-18 | The machine's server and metrics names |
| [0012](0012-cdb-destructive-sql-explain-and-access.md) | 2026-11-18 | cdb drops, deletes and explains, and its server lets in only holders of its secrets |
| [0013](0013-cdb-column-changes-backup-and-in-subqueries.md) | 2026-11-19 | cdb drops and renames columns, backs up and restores, and runs IN subqueries |
| [0014](0014-cdb-json-type.md) | 2026-11-21 | cdb has a JSON type: checked when written, stored as VARCHAR, read in place |
| [0015](0015-cdb-detached-parquet.md) | 2026-12-16 | cdb can keep a detached partition as one Parquet file, written by Apache Parquet Java inside the runnable jar |
| [0016](0016-cdb-shares-unchanged-column-files.md) | 2026-12-20 | cdb shares unchanged column files between partition versions: UPDATE, DELETE, DROP and RENAME COLUMN write only what changes |
| [0017](0017-cdb-tls.md) | 2026-12-21 | cdb serves TLS on HTTP and the PostgreSQL wire from one PKCS12 keystore folder; plain clients refused |
| [0018](0018-cdb-storage-budget.md) | 2026-12-21 | cdb checks free space and an optional storage limit before each write that grows the disk; `SHOW STORAGE` shows usage |
| [0019](0019-cdb-asof-join.md) | 2026-12-21 | cdb joins by time with ASOF JOIN: a merge of two ascending inputs, QuestDB's semantics, keys and TOLERANCE |
| [0020](0020-cdb-timestamp-ns.md) | 2026-12-21 | cdb adds nanosecond timestamps as a second timestamp type |
| [0021](0021-cdb-modules-and-package-order.md) | 2026-12-23 | cdb is three modules, two public packages and one checked order of packages |
| [0022](0022-cdb-readiness-and-metrics.md) | 2026-12-24 | cdb answers probes on `/ready` and Prometheus on `/metrics`; degraded is not unready, and no table name is a label |
| [0023](0023-cdb-query-memory.md) | 2026-12-24 | cdb holds all queries to one memory budget, half the heap by default, and refuses the one that would pass it |
| [0024](0024-cdb-external-files.md) | 2026-12-24 | cdb reads Parquet and CSV files as tables, from one folder the server's owner names |
| [0025](0025-cdb-uuid.md) | 2026-12-24 | cdb stores a UUID as two longs in a 16-byte slot, with QuestDB's reserved pattern for NULL |
| [0026](0026-cdb-arrays.md) | 2026-12-25 | cdb stores `DOUBLE[]` and `LONG[]` as a `VARCHAR` stores text, with an 8-byte unit |
| [0027](0027-cdb-generated-columns.md) | 2026-12-25 | cdb stores a JSON lookup as a generated column, computed once as the row is written |
| [0028](0028-cdb-arrow-stream.md) | 2026-12-25 | cdb streams a query's rows as Arrow record batches on `/arrow`, page by page, and a small Python client reads them |
| [0029](0029-cdb-replace-where.md) | 2026-12-25 | cdb replaces the rows of a time range by a query's rows in one commit: `INSERT … REPLACE WHERE` |
| [0030](0030-cdb-checkpointer.md) | 2026-12-25 | cdb checkpoints on a thread of its own |
| [0031](0031-cdb-binary.md) | 2026-12-25 | cdb stores a `BINARY` as a `VARCHAR` stores text, without the UTF-8 rule |
| [0032](0032-cdb-symbol-budget-and-cut-logs.md) | 2026-12-26 | cdb bounds its symbol dictionaries by the heap, and keeps what recovery cuts off a log |
| [0033](0033-cdb-log-space-laid-out.md) | 2026-12-27 | cdb lays out space in its log before small commits need it |
| [0034](0034-cdb-compressed-partitions.md) | 2026-12-28 | cdb compresses the partitions it no longer writes to, in a form that filters read without unpacking |
| [0035](0035-cdb-materialised-views.md) | 2026-12-29 | cdb stores the answer of a query as a materialised view, and computes the changed buckets when it is read |
| [0036](0036-cdb-forces-ahead.md) | 2026-12-30 | cdb forces the files of a large checkpoint before it takes the table's lock |
| [0037](0037-cdb-null-boolean.md) | 2026-12-30 | A `BOOLEAN` column made from now on can be NULL; one that exists keeps `false` for a missing value |
| [0038](0038-cdb-partition-parts.md) | 2026-12-31 | cdb cuts a partition where a late row falls, and writes anew only what follows |
| [0039](0039-cdb-span-joins.md) | 2027-01-01 | cdb joins on keys and a span of time by binary search, and reads only the right rows the left asks for, in an ASOF join too |
| [0040](0040-cdb-engine-server-contract.md) | 2027-01-01 | The server reaches the engine through one interface, and its writers read pages by column |
| [0041](0041-cdb-postgresql-answers.md) | 2027-01-01 | cdb answers as PostgreSQL does: NULL in comparisons, its place in an order, a sum past the range; a view that exists keeps its answers |
| [0042](0042-cdb-exact-scan.md) | 2027-01-02 | The scan alone decides a comparison with a constant, and compares 64 rows at a time while few match |
