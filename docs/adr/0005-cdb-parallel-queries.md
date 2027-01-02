# 5. cdb runs a query's scan-based operators over frames on a shared pool, merged in frame order

comando's record 165.

| Date | Status | Decided by |
|---|---|---|
| 2026-11-16 | accepted; built in task 166 | Miguel and Claude |

Read against comando `7619532d`.

## 1. Context

A cdb query ran its cursor tree on the request thread, even when other cores were free. The thread-confinement test
allowed no executor below the servers and the applier. Miguel asked to spread operator work across cores, with
repeatable answers and one shared pool of cores minus one.

## 2. Decision

| Part | Rule |
|---|---|
| Pool | `exec.QueryPool`: one per process (`shared()`), platform daemon threads `cdb-query-<n>`, cores − 1 by default, `CdbServe --query-threads N`. Workers claim one frame of the oldest job with frames left, so concurrent queries share the cores. A frame not started when its consumer awaits it runs on the consumer: no query waits on a busy or empty pool. A sixth thread owner in `CdbThreadConfinementTest` |
| Frames | `exec.Frames`: per partition in the scan's time range, its rows cut at multiples of 65,536 counted from the partition's first row. Depends on the snapshot and the query only, never on the pool's size |
| Segment | `exec.FrameSource`: a `Scan` under only `Filter` and `Project` nodes whose expressions depend on the current row only. It owns one `TableReader` snapshot for all its frames and closes it after every frame of the operator is done |
| Merge | partials merged on the consumer in frame order, never completion order: the same bits for any pool size. `Accumulator.merge` per aggregate (first keeps its own, last takes the later frame's, exact and approximate percentiles keep the value lists of every frame, and `AggTable.settle` works each group's result out as a pool task after the last merge); `AggTable.merge` appends a partial's new groups in its first-seen order, so the group order is the serial one |
| Operators | GROUP BY and SAMPLE BY: a partial table per frame. LATEST ON: the latest row per key per frame. DISTINCT: per frame, deduplicated again in frame order. ORDER BY: per-frame stable sort (or the first k rows), k-way merged with ties by frame. LIMIT: frames in order, later frames not started once met. Set operations: the right side read once, the left per frame. Joins: the right side built once and shared read-only, the left probed per frame, out in left frame order; one with a span of time may read its left first ([ADR 0039](0039-cdb-span-joins.md)). GROUP BY above such a join, and a join whose left side is one, with or without filters and projections between: each frame is joined and aggregated, or joined again, in one go (`exec.FramedCursor`). Window: input per frame; with PARTITION BY, each partition as a pool task. An operator over a non-segment input runs as before |
| Streaming | `exec.ExchangeCursor`: a segment's pages in frame order, one job of all its frames; a job's workers run at most the pool's threads + 1 frames past the one awaited (4 per thread and 1 more until a partial table of a GROUP BY or SAMPLE BY takes over 128 KiB), so the partials held ahead of the merge are bounded |
| Failure | a frame's failure stops the frames after it not yet started; the frames before it run, so the consumer, reading in frame order, meets the lowest failed frame's failure, as the serial run would; a LIMIT met before it answers |
| Cancel | `QueryContext(CdbCancel, QueryPool)`: checked before each frame and page, so a cancel reaches frames already on the pool |

## 3. Consequences

- A GROUP BY of 6,220,800 rows ASOF-joined to 36 took 198 ms while the joined rows were aggregated on one thread, and
  37 ms per frame; without the join it takes 27 ms (M2 Max, 12 threads, 2026-12-27).
- The partials of a GROUP BY or a SAMPLE BY are counted beside the query's own rows, since each frame can hold every
  group: above a join since 2026-12-27, over a scan since 2027-01-02. Where they have room:
  [ADR 0023](0023-cdb-query-memory.md). When one finds none, the consumer makes that frame's partial itself. One partial then stands beside the groups, where a single thread needed none: a total above a join takes 1.2
  to 1.6 times the memory it did, at any number of threads. Adding the rows straight to the groups would save it and
  make the last digits depend on the free memory. Over a scan of 16 frames with the same 20,000 groups in each, on 11
  workers, a GROUP BY is answered with 2 MiB and a SAMPLE BY with 3, where partials held by the query took 16 and 24.
- A double sum or average, above a join too, groups its additions by frame, so it may differ from the serial cdb's: usually in the last
  digits, but cancellation or overflow can change the whole value (1, 1e17, -1e17 gives 0 serially and 1 when a
  frame ends after the 1), as any change of summation order can. Every other answer is the serial one, and every
  run gives the same bits.
- Since 2026-12-26 a run of 32 rows or more of one group is added in eight sums side by side (`Vector.sum`), or row by
  row when that sum is not finite, as with a NULL in the run. The runs come from the snapshot and the plan, so the
  rule stands: the pool's size and the threads' timing never change a bit.
- A query's CPU can reach the pool's size: concurrent heavy queries share the pool, and the applier keeps its own
  thread.
- Measured in task 166 (comando's `docs/cdb.md` §4), 2 M-row bench, 11 workers: B 12 → 3.5 ms, D 58 → 11 ms, F 14 → 3.2 ms,
  C 17 → 12 ms, E 22 → 18 ms, A unchanged at 1 ms.

## 4. Alternatives not taken

| Alternative | Why not |
|---|---|
| A pool per query | thread churn per query; G-7.10 (a platform thread per repeated work) |
| Frames sized by the pool | answers would change with the core count |
| Merge in completion order | different bits on each run |
| Virtual threads per frame | CPU-bound work (G-16.4) |
