# 35. cdb stores the answer of a query as a materialised view

| Date | Status | Decided by |
|---|---|---|
| 2026-12-29 | accepted | Miguel |

It amends [record 4](0004-cdb-threads.md): an eleventh class owns a thread. It also replaces the position that views are
out of cdb's scope.

## 1. Context

A dashboard asks the same question every few seconds: the average of each minute, over a day. cdb read all rows of the
day each time, though only the newest minute had changed. The way around it was a second table that a program filled with
`INSERT … REPLACE WHERE` ([record 29](0029-cdb-replace-where.md)). That program had to know which minutes a late row
had changed, and between two of its runs the second table was behind.

cdb has what it takes to do this itself. Rows are in time order, every commit has one place where it becomes visible, and
a range of buckets can be replaced in one commit. A stored answer is worth having only if nobody must ask how old it is.

## 2. Decision

| Question | Decision |
|---|---|
| What a view answers | what its query answers on the tables as they are now. The stored rows are a cache. The refresh clause says who does the work and when, never whether an answer is right |
| The exception | buckets stay as stored when the rows they came from were dropped, detached or expired. That is how raw rows live a week and their averages for years. A row written later into a dropped partition makes all buckets of that partition live again. A view with the mapping `FULL`, one that only `FULL REFRESH` allows, keeps nothing |
| How cdb knows what is out of date | each commit marks one range of time, from its first changed row to its last, for every view that reads the table. It does so before the commit can be read. The range is in the time of the table, so a commit does not need to know the query |
| How many ranges | 1,024 for each table of a view. Past that the two nearest join: more is computed again, nothing is missed. Ranges whose rows are gone are never joined, as that would freeze the rows between them |
| From a changed row to its buckets | a mapping, found when the view is made: `EXACT` for a time bucket over one table or over two joined on the bucket, `BOUNDED` for `ASOF JOIN … TOLERANCE` |
| A query without a mapping | refused, with the reason. `FULL REFRESH` accepts it, and then any change computes the whole view again |
| What is always refused | a query whose answer can change with no commit to tell of it (`now()`, a table function), `FILL`, `IN (SELECT …)`, a `WITH` query read twice, another view, and a query without a time column |
| A read | joins, in time order, the stored rows of unmarked ranges and the query's rows for marked ones, within the range it asks for. A commit during its start makes it start again |
| What a read stores | nothing. It hands the ranges it computed to the refresher, not the rows. The refresher computes them again on its own snapshots, so no rows of a cut or outdated read reach the store |
| Who refreshes | one thread per store, one refresh after another. A refresh replaces whole buckets, a partition at a time, and is bounded by the query memory ([record 23](0023-cdb-query-memory.md)). The thread belongs to `internal.exec`, as it runs queries; the store only marks and tells, so the order of packages holds ([record 21](0021-cdb-modules-and-package-order.md)) |
| When | `ON READ`, the default, `ON COMMIT`, `ON CLOSE` or `EVERY` |
| Where it is kept | in a table of its own, so scans, partitions, TTL, compression and backup work as they do for any table. Only a refresh may write its rows |
| The marks after a crash | they are in a file `_view` beside the table, written at each checkpoint and at close. The replay of the logs marks what came after. If the file is absent or cannot be read and the view has rows, the view is `invalid` until `REFRESH … FULL`. A file that could not be read is kept, and marked by `_view.missed` once a change came that it lacks, of rows, partitions or columns: it is not trusted later |
| Compatibility | the definition of a view's table has format 10. A release before it refuses a data root that has a view, and one without views stays as it was |
| Numbers | what refreshes and reads cost, by minute, for the 60 minutes up to the last of them, in memory only |

## 3. Consequences

- A write pays for a view with one time range, whatever the query costs.
- When a table is written all the time, a read computes the newest buckets itself, unless the refresher was there first.
  Both give the same answer.
- With `ON READ`, a bucket is computed twice: once for the reader and once to be stored.
- A transaction with one row of today and one of last year marks a year. Rows that arrive far out of order cost
  computing.
- A bucket is kept after its rows are gone only if it was stored before. A view has to be refreshed before its table is
  cut.
- A view over two tables sees each at its own instant, as any query over two tables does.
- A table that a view reads cannot be dropped before the view. When a column the query reads goes, or an
  added one makes a name in the query mean two columns, the view is `invalid`: it answers what it stored and says why.
- After the first view, going back to an older release means dropping the views first.
- Not supported: a view of a view, totals without a time column, a declared schema for the answer, and a stream of the
  changes of a view.

## 4. Alternatives not taken

| Alternative | Why not |
|---|---|
| Refresh on a timer only, and answer what is stored | every reader would have to know the timer and add the newest rows itself |
| Update the view inside the commit | a write would wait for a query, and a slow view would slow the table |
| Keep the changed rows, and add them to the stored totals | it works for sums and counts, not for a deleted maximum or a median, and it stores the changes twice |
| Store the rows a read has computed | a read can be cut by a cancel or a limit, and another commit can outdate it before it ends |
