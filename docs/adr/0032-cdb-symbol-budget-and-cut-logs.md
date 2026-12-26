# 32. cdb bounds its symbol dictionaries by the heap, and keeps what recovery cuts off a log

| Date | Status | Decided by |
|---|---|---|
| 2026-12-26 | accepted | Miguel |

## 1. Context

Two faults could cost a user data that cdb had answered for.

- Every distinct text of a `SYMBOL` column is in the heap from the open on. A column of ids in a 256 MB heap took
  2,325,000 rows, and then the process died with an `OutOfMemoryError`. Each open after that died the same way, and no
  table of the data root could be read.
- Recovery ends a log at the first record it cannot read and cuts off the rest. Damage in the middle of a log looks like
  the torn end a crash leaves, so good records after the damage went without a trace but a warning.

## 2. Decision

| Question | Decision |
|---|---|
| Bound on symbols | a quarter of the maximum heap, for the dictionaries of all tables together, by an estimate per text. No option sets it |
| What is refused | the row that brings its column a new text while the bound is passed, before it is logged. Known texts, replays and opens are never refused |
| When it is asked | once per transaction, at its first row, so it costs one read of a counter. Transactions that began below the bound can pass it |
| A table the heap cannot hold | is degraded at the open, its files untouched, and the other tables open. Its error says that a larger heap may open it |
| Any other `Error` in an open | ends the open |
| What recovery cuts | is copied to `_wal.cut` beside the log and forced, before the cut, when it holds at least one frame header and is not all zeros. One copy per table, the newest |
| A copy that fails | is logged, and the open goes on |
| How it shows | the warning names the file, and `CdbHealth.cutLogs` and `cdb_wal_cut_logs` count the logs. `degraded()` does not change |

### 2.1 Why a cut log does not stop its table

A log whose force is timed is written to the disk in any order the system likes. A power cut alone can then leave a whole
record after a broken one, and neither commit was promised as durable. To refuse the table would turn a crash the store
is made for into an outage. The bytes are kept instead, for someone to look at.

### 2.2 Why the bound is on the heap and not on a count

The heap is what runs out. A count of texts would be right for one length of text and one heap.

## 3. Consequences

- A column of many distinct texts stops taking new ones at a point that depends on the heap. It has to be a `VARCHAR`.
- `DELETE` and `TRUNCATE` do not free texts, as the dictionary only grows. Dropping the column or the table does.
- A store that opens with more than a quarter of the heap in texts goes on with the texts it has, and takes new ones
  after a start with a larger heap.
- `BACKUP` fills a second store in the same process, whose dictionaries have no bound: it takes every text the store
  holds. The heap holds each text twice while it runs.
- `CdbHealth` has a new last component, so an embedding program that calls its constructor needs a new argument.
- A crash in the middle of a write leaves a `_wal.cut` as well. The file and the count say that a log was cut, not that a
  commit was lost.
- An older engine leaves `_wal.cut` where it is and does not read it.
