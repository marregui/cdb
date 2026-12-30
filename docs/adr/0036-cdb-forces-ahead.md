# 36. cdb forces the files of a large checkpoint before it takes the table's lock

| Date | Status | Decided by |
|---|---|---|
| 2026-12-30 | accepted | Miguel |

## 1. Context

A checkpoint forces each file written since the last one, one after another, and held the table's apply lock for all of
them ([record 30](0030-cdb-checkpointer.md)). A row becomes visible when it is applied, which needs that lock. A read
waits 10 s for the commits answered before it, then is refused.

Commits that write many partitions leave many files. After 2,100 new days in a table of two columns, the checkpoint held
the lock for 26.6 s on an Apple M2 Max with nothing else forcing files. Two reads of a later row were refused with `its
logged commits are not applied yet`.

The new row needs none of those forces: it is in the log already.

## 2. Decision

| Question | Decision |
|---|---|
| When | The checkpoint would make more than 64 forces, counted as the columns of each folder and one for its entries. A smaller one is made as before, under the lock |
| How | The checkpointer lists the folders under the apply lock, lets it go, and forces them one after another. Then it takes the lock again and checkpoints. The checkpoint leaves out what is forced |
| A commit writes to a folder meanwhile | The folder does not count as forced, even if its force ends later, and is forced again |
| A commit replaces a partition meanwhile | The checkpointer holds the snapshot it took the list from, as a reader does, so the old folder stays until the forces end |
| Many folders are written meanwhile | The checkpointer lists and forces again, four times at most. Then the checkpoint takes the rest under the lock |
| Another thread needs a checkpoint | A direct commit, a change of the table and the close wait for the folder being forced, and no other. They force the rest themselves. The close waits within its own bound, then is refused. A drop waits for none, and ends the forces |
| A force fails | The table refuses commits until the store reopens, as after a failed force of a checkpoint. A checkpoint that waited for the files fails too: a second force could succeed and hide the pages the first one lost |
| What a power cut finds | Nothing new. `_txn` still names a file only after its force, and the log is cut only after `_txn` |

## 3. Consequences

- Reads of new rows go on while a large checkpoint forces its files. In the case of section 1 the longest wait of a read
  was 98 ms, in one run on the same Mac beside two test runs.
- A folder that commits keep writing to is forced again in each pass and by the checkpoint, five times at most.
- The other tables' checkpoints wait for up to four passes over one table. Their commits are applied and read meanwhile.
- A replaced partition's folder stays on the disk until the forces of that pass end.
- One commit that itself writes hundreds of partitions still becomes visible only when all are written. On a disk that
  other programs keep busy, that can take longer than a read waits.
