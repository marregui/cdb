# 8. cdb's row blocks share an arena per 100 ms epoch instead of a shared arena each

comando's record 170.

| Date | Status | Decided by |
|---|---|---|
| 2026-11-16 | accepted; built in task 170 | Miguel and Claude |

Read against comando `40e88b65`. Amends the Commit blocks row of [record 7](0007-cdb-heap-reduction.md).

## 1. Context

Record 7 gave each queued commit's row block its own `Arena.ofShared()`, closed by the block's owner. Closing a shared
arena stops every thread of the process for a handshake. An ingest soak on `40e88b65` (task 169, 17 min, the broker
flood) recorded 2,460,048 `HandshakeAllThreads` VM operations, 2,377 a second, 221 s of the VM thread's time, the
longest 5.3 s, against 1,418,594 applied commits; the six longest fell in the minutes the ingest loader's reads of its
table catalogue timed out (time-correlated, causation unchecked). Creating an arena per block was also 7.5 % of the
Java CPU samples.

## 2. Decision

| Part | Rule |
|---|---|
| Epochs | `store.BlockArenas`: blocks join the current epoch, one `Arena.ofShared()` tagged as row blocks with its byte count; an epoch takes new blocks until it is 100 ms old or holds 16 MiB, then the next join starts a new one |
| Close | an epoch's arena closes when it takes no more blocks and its last block left: at that leave, or by the applier's 10 s pass for an idle epoch past its age; so 10 shared-arena closes a second plus one per 16 MiB of commits, and none held while no commit comes |
| Owners | unchanged from record 7: request threads fill a block, the applier closes it after publish, the replay in a `finally`, a table's close for blocks never applied; a block's close gives its bytes back to the epoch |
| Chunks | an epoch cuts segments of up to 256 KiB from 1 MiB chunks it allocates (zeroed once), a larger one allocated alone; the epoch's bytes count whole chunks, so a small block holds a whole chunk and 16 MiB counts held memory. A commit-sized block's segments: 127 ns against 313 ns allocated one by one (a timing probe, median of 7 runs of 200,000 blocks, macOS, JDK 25) |
| After close | a closed block points its columns at a one-byte segment of a closed shared arena, so a read or write throws (`IllegalStateException`, or `IndexOutOfBoundsException` past that byte) instead of reaching bytes still mapped in an open epoch |
| Kept columns | an `UPDATE`, or an `ADD COLUMN` of a generated column, copies the columns it will write for each partition out of the shared epochs and closes the rows at once. All copies of a statement are in one arena of their own, closed once at its commit or rollback. In a shared epoch, each copy would hold the memory of the rows it came from until the commit |

## 3. Consequences

- Native memory is returned per epoch, not per block: an epoch holds every byte its blocks were given until its last
  block leaves, and a block never closed (a leaked block, a writer's pending block while it is leased) keeps its
  whole epoch.
- Measured on a fresh three-way ingest soak (new volumes, 18 min window, the same broker flood, `--log-force-ms 100`):
  12,793 handshakes in 20m46s, 10.3 a second (2,377 before), 5.4 s of VM-thread time (221 s in 17 min before),
  the longest 75.6 ms (5.3 s); GC paused 0.95 % of the time, longest 125 ms (3.47 %, 2.14 s); the ingest loader
  created its 53 tables in 20 s with no failed read (before: 18 reads timed out over 4 min). cdb held 1,703,327
  rows and its container memory stayed at 283–316 MiB from minute 5. Creating the segments (`Arena.allocate`)
  accounted for 6.6 % of the Java CPU samples.
