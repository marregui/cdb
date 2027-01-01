# 38. cdb cuts a partition where a late row falls, and writes anew only what follows

| Date | Status | Decided by |
|---|---|---|
| 2026-12-31 | accepted | Miguel |

## 1. Context

A partition was one folder, sorted by time. Rows in time order went to the end of its files. One row that belonged among
the old ones had the whole partition written anew, for every batch that held one.

With 5.3 million rows in the day and 10,000 rows a second coming in, a fifth of them 1 s late, that wrote 279 to 358 MB
a second on an Apple M2 Max. A read of the new rows then waited 1.2 s, at the median. The cost grew with the day.

A query already reads a table as a list of sorted folders. Nothing in it asks that two of them belong to two days.

## 2. Decision

| Question | Decision |
|---|---|
| What a partition is | One folder, or several *parts* in time order. No timestamp is in two parts. Each part is a folder as before, so the read path did not change |
| A late row falls in a large part | The part is cut there, and the last part up to twice as far from its end, for the tail below. The rows before the cut stay in their files, and only the rest is written anew, in pieces. When fewer than 32,768 rows would stay, the part is written anew whole |
| How large a piece is | 65,536 rows, or a 64th of the partition, the new rows counted, when that is more. So a partition is cut into at most about 128 parts. One that grows keeps the parts it had, and can gain up to as many each time it doubles beyond 4 million rows |
| Rows fill a gap | They go to the end of the part before it. When that part was cut, and takes no more, they join the part after it while that is short. So a gap filled newest first does not leave a part per commit |
| Late rows keep coming | The newest rows stay in a short last part, the tail, which each batch with late rows writes anew. At twice its length, its oldest rows move to the end of the part before |
| How long the tail is | Twice as far as late rows reached since the last move, from 16,384 rows to one piece. It is not stored: an open starts from the least |
| A partition of up to one piece | It is written whole, as before |
| Limits | 2^31 − 1 rows, and 2 GB of text in a column, hold for the partition as before, so a backup, a `DELETE` and Parquet can still take it whole |
| How it is stored | One line per part in `_txn`, begun with `@part=`. A partition in one part keeps its old line |
| An older cdb | Refuses a table with such a line, and leaves its files as they are |
| Settings | None. A sender does not know how late its rows will be, and the tail follows them |

What else was considered:

| Instead | Why not |
|---|---|
| Hold late rows in memory until they are in order | Reads would miss answered rows, or have to merge them |
| Keep late rows in a file of their own, and merge when reading | Every query pays for it, also those over days without late rows |
| Smaller partitions, such as `HOUR` | They help, and the user can choose them. But a late row still has the whole hour written |

## 3. Consequences

- In the case of section 1 cdb now writes 6 MB a second, and a read waits 90 ms at the median. With rows 10, 30 and 60 s
  late it writes 17, 12 and 12 MB a second. Each figure is one run of 30 s.
- A row later than the tail reaches writes up to the part it falls in. Batches from all over the day, in no order,
  gain the least.
- A folder that was cut keeps the bytes of the rows after the cut until the store is next opened. `diskSize` and a
  storage limit count them: at most about the size of the day.
- `DELETE`, and a detach `TO PARQUET` and attach, write a partition as one part again.
- A table whose day was cut does not open in 1.16.0 or before.
  [Upgrading cdb](../upgrading.md#4-go-back-to-an-older-release) has the way back.
