# 30. cdb checkpoints on a thread of its own

| Date | Status | Decided by |
|---|---|---|
| 2026-12-25 | accepted; the forces of a large checkpoint moved out of the apply lock by [record 36](0036-cdb-forces-ahead.md) | Miguel |

## 1. Context

[Record 3](0003-cdb-applies-commits-from-its-log.md) gave the applier's thread two tasks: to write the logged commits of every
table into the column files, and to checkpoint a table that is due. A checkpoint forces each file written since the last
one. On a quiet disk a force takes 1 to 5 ms. While a backup and four builds kept the disk of a Mac busy, commits reached
the column files up to 116 s late, 56 reads were refused because they had waited too long, and no row was lost.
While one table's files are forced on the applier's thread, no other table's commits are applied.

## 2. Decision

| Question | Decision |
|---|---|
| Which thread | One platform thread per store, `cdb-checkpointer-<root>`, checkpoints the tables the applier finds due, one after another. A direct commit and the close still checkpoint on their own thread. |
| What a checkpoint does | Unchanged: the same files forced in the same order, under the table's apply lock. |
| The table meanwhile | The applier finds its apply lock held, serves the other tables and comes back. The table's new commits are answered from its log. Their rows, and a read that needs them, wait for the end of the checkpoint. A commit itself waits while the checkpoint cuts the log, and when the log is long, as the next row says. |
| A log that outgrows its checkpoints | A table that waits behind others is still applied, so its log grows. Past four checkpoints' worth, 64 MiB, each of its commits waits until the table is checkpointed, for 10 s at most, and is then answered. Its reads and the other tables go on. An embedded appender commits the tables of one flush one after another, so there a table that waits holds back those after it. |
| Hand-over | A table is in the checkpointer's queue at most once, so the queue is never longer than the store has tables. Under the lock the checkpointer asks again whether the table is still due. |
| Failure | As before: a failed force refuses the table's further commits until the store reopens, and an `Error` suspends the table. The thread goes on with the others. |
| Close | Waits for both threads within the bound the applier had, 10 s. |

## 3. Consequences

- A slow force delays the reads of its own table alone, but for what the tables share on the disk.
- With one force slowed by 200 ms, the worst time from a commit's answer to its row being read in another table was 468 ms
  over six runs before, and 251 ms after.
- An idle store does no more work than before: both threads park.
- A store has one more thread.
