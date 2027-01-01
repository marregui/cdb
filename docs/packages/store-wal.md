# The package `internal.store.wal`

![A commit's rows wait in a RowBlock in native memory while Wal writes their record to the file _wal; the applier and the checkpoint empty both](../images/pkg-store-wal-map.svg)

**In one paragraph.** This package keeps a commit safe between the moment it is answered and the moment its rows are in
the column files. `Wal` writes one record per commit after the last one in a file, forces it, and reads the records
back after a crash. `RowBlock` holds the rows of a commit column by column, outside the Java heap, and `BlockArenas`
shares that memory between blocks. The writer, the applier, the checkpoint, the timed force and the open of
`internal.store` call it. It calls `StoreFiles` for every change to the file and `TableFiles` for the text of a
definition.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| writes and forces the log of one table, and cuts it | which commits are logged, and when a caller is answered: `DefaultWriter` in `internal.store` |
| tells a crash's torn end from a damaged record | replaying the records: `Store` |
| says which records are on the device, and which are in doubt | when a timed force runs: `LogForcer` |
| holds the rows of commits in native memory and gives it back | sorting and merging them: `Dedup` and `PartitionRewrite` in `store.partition` |

The way of a commit through the whole engine is drawn in
[cdb internals, section 4](../modules/cdb.md#4-how-a-commit-runs).

> **Learn: a write-ahead log.** A waiter writes your order on a slip before the kitchen starts. If somebody drops a pan,
> the slips are still there, and the kitchen cooks from them again. A slip is quick to write: it always goes on the end
> of the pile. A database does the same. It writes each change at the end of one file, answers, and sorts the change
> into its proper place later.

## 2. How it works

### 2.1 The bytes of a record

![A commit of two rows as a frame of 56 bytes, what else a body can hold, and the two ways a scan treats a frame it cannot use](../images/pkg-store-wal-frame.svg)

The file `_wal` starts with 16 bytes: the letters `CWAL`, a version, and 8 random bytes, the *salt*. After it comes one
*frame* per commit: a length, a checksum, and the body. The body holds the commit's number, flags, the new definition if
the commit changed it, and the values, column by column. All numbers are little-endian. A symbol is logged as text and
gets its key again at the replay, so the log needs no dictionary.

The checksum is a CRC32C over the salt and the body. Each time the log is emptied, it gets a new salt. This matters
because emptying a file does not wipe the disk: after a power cut an old frame can show up again behind the new header.
It was written under another salt, so its checksum does not match, and it is not replayed a second time.

`encode` refuses a record of more than 2 GB before it writes anything.

The file is longer than its records. A record of at most 8 KiB (`AHEAD_FRAME`) that runs past the end of the file
writes 64 KiB of zeros (`AHEAD`) after itself, and the records after it land inside the file. That is for the force.
When a file has grown, the disk must take the record and the file's new length, on Linux two writes one after the
other. When it has not, the record is enough. A longer record lays nothing out, as it would soon use the space up.

Nothing but the length of the file says how much space there is. `frame` puts a record at the end of the last one,
`bytes()`, and asks the file for its length. No record starts with a zero, as its length comes first, so a scan ends
where the space begins.

### 2.2 Writing and forcing

There are two ways into the log.

- `append` writes the frame and forces it before it returns. The caller holds the log's monitor all the time. The force
  leaves out the file's modification time, which nothing here reads (`StoreFiles.forceData`).
- `write` only writes, and returns a *sequence number*. A later `force` makes it durable.

![Commits 14 to 16 are in a running force while 17 and 18 are written behind it, and what each waiter is told](../images/pkg-store-wal-force.svg)

`force` notes the last number written, forces the file, and then moves `forcedSeq` up to it. So one force serves every
commit written before it began. The force runs outside the log's monitor, and new records go on being written behind it.
A caller that wants to know waits in `awaitForced(seq, nanos)`: it answers true once `forcedSeq` has reached the number,
and false when the time is up.

> **Learn: the bus and the taxi.** A taxi takes one person and leaves at once. A bus leaves every ten minutes and takes
> everybody who is at the stop. Forcing each commit is the taxi: safe at once, and expensive for each. Forcing on a
> timer is the bus: one trip for all. The price is that a commit which has just been written is not on the disk yet.

### 2.3 When a write or a force fails

The two failures are not alike, and the log keeps them apart.

**A failed write leaves no trace.** `frame` remembers the end of the last record before it writes. If the write fails,
of the record or of the space after it, it cuts the file back to that end and forces the cut. Then it throws
`Wal.Undone`: the commit did not happen, and the table goes on. A log that cannot be opened for the write is the same
case without the cut, as no byte was written. If the cut fails too, or a force of this log has
failed, the commit is in doubt and the table takes no more commits.

**A failed force leaves a doubt.** The operating system may drop the pages it could not write and forget the error. The
next force would then succeed without them. So the first failure is kept for good. Every record past `forcedSeq` is *in
doubt*, each waiter for one gets a `CommitInDoubtException`, and every later force and append is refused. The table is
refused with it until the store is opened again, which reads what the disk really holds.

`retract(txn)` takes back the last record, for a commit that was logged and then refused. It cuts the record off and
forces the cut, so no replay can bring back a commit whose caller saw it fail. If that cut fails, the caller is told
that the commit is in doubt: `DefaultWriter.retract` throws a `CommitInDoubtException` whose `written()` is false.

### 2.4 Emptying the log

After a checkpoint the records are in the forced column files, and the log is not needed. `resetThrough(txn)` cuts it
back to its header, unless a newer record is in it; then it returns false and the log stays. `cut` works in this order:

1. cut the file to its header, forced,
2. write a header with a new salt,
3. count every record written so far as durable, as the checkpoint has them,
4. force the header.

If step 4 fails, nobody knows which salt the disk holds. A record written under the other one would be cut at the next
open, so this counts as a failed force: the table takes no more commits until it is opened again. If step 2 fails, `cut`
reads the header back. The new one is whole: it goes on. The old one is there: the commit that asked for the cut is
refused, and the next one tries again. Anything else counts as a failed force too. If step 1 cut the file and its force
failed, the table goes on, and the next commit starts with step 2.

A log that was opened may have old frames behind its end too: a crash can stop a cut before its new header, and a scan
cuts frames without one. Nothing in the file tells. So the first commit after an open also runs `cut` first, when no
record is in the log. An open by itself writes nothing, and a table can be read on a full disk.

A busy table may never have a moment without a newer record. `holdingAppends` runs a piece of work under the log's
monitor, so nobody can append meanwhile. The checkpointer uses it as its last resort.

### 2.5 Reading the log back

`Wal.open` reads the header and refuses an unknown format. It makes a new file when there is none, or when a crash cut
the header itself; no record can follow such a header. Version 1 of the log, without a salt, is still read.

`firstColumns` runs before that, for a table without a checkpoint, and changes nothing. It says how many columns the
first record has, so that the open can leave out a column whose `ADD COLUMN` did not finish.

`scan(afterTxn, def)` walks the frames. Records at or before the checkpoint are checked and skipped. The rest are
decoded into `Wal.Entry` records, each with a block of rows. Two kinds of trouble get two answers:

- **A frame that is not whole**, by its length or its checksum, ends the scan. Everything from there is cut off and the
  cut is forced. If only zeros follow, that is the space laid out, and nothing more is said. Otherwise it is the usual
  end of a log after a power cut. Damage in an older record looks the same, and there the cut loses commits that were
  answered as durable. So the scan logs a warning, `cut log after its last whole record`, with the bytes and records it
  kept and the bytes it cut, without the space after them. When these are at least as long as a frame's header,
  `keepCut` first copies them to `_wal.cut` beside the log, forced, in place of an earlier copy. The warning names the
  file and `cutRecords()` answers true. A copy that fails is logged, and the cut goes on. The table is not refused:
  with the timed force, a power cut alone can leave a whole record after a broken one.
- **A whole frame that makes no sense** is refused and nothing is cut: a commit number that is not the next one, columns
  that do not fit the definition, a boolean that is not 0, 1 or, for NULL, 3. The checksum shows that these bytes are
  the ones written, so a cut would throw away a commit.

The scan reads through a window of 1 MiB on the heap and does not map the file. It may cut that file, and a cut under a
mapping ends the JVM.

### 2.6 A block of rows

![Three rows in a RowBlock: one segment for the timestamps, four for the texts](../images/pkg-store-wal-block.svg)

A `RowBlock` keeps its rows by column, each column in pieces of native memory called *segments*. A type of fixed width
needs one: 8 bytes a row, 16 for a UUID, 1 for a boolean. A text, a JSON value, an array or a `BINARY` needs a start and
a length for each row beside the bytes, and a length of −1 is NULL. When a segment is full, the block takes one twice as
large, copies, and gives the old one back. `copyRows` copies texts that lie one after another in one piece.

Rows can share a text. When a page brings its texts as numbers of a dictionary, `takesTexts` stores the bytes of each
number once, and `setColumn` gives every row that has it the same start and length. `isShared` tells such a row.

The rows of a commit wait here until they are merged into the column files, and many commits can wait at once. On the
Java heap the garbage collector would have to deal with all of them. Outside it, somebody has to say when they are done:
that is `close`, and whoever holds the block last has to call it. A read after `close` throws; it can never see the
bytes of the next block.

One thing surprises: memory that is used again is not wiped. A fixed-width value holds old bytes until it is set. A
writer therefore sets every fixed-width column of a row, with `setNull` where there is no value. In a BOOLEAN column
that cannot be NULL, `setNull` stores `false`.

### 2.7 Many blocks, one arena

![Blocks A, B and C share an epoch, which closes when C, the last one, leaves; inside it a segment given back is used again](../images/pkg-store-wal-epoch.svg)

Java gives native memory back by closing an `Arena`. Closing one that several threads use makes every thread of the
process stop for a moment. With an arena per commit, thousands of small commits a second would mean thousands of stops.

`BlockArenas` therefore groups blocks into *epochs* with one arena each. A new block joins the current epoch. After
100 ms or 16 MiB the epoch is *retired*: new blocks join the next one. It closes when its last block leaves. Inside an
epoch, a segment given back is handed out again to the next block that needs one of its size class.

There are two sets. `shared` is for blocks that pass through quickly. `kept` is for copies that stay longer, made by
`RowBlock.copyOf`, so that one long-lived block does not hold back the memory of a hundred short ones. The applier calls
`sweep` on its pass, so an epoch closes even when no new block comes.

### 2.8 Threads and locks

| State | Guarded by |
|---|---|
| the end of the file, `records`, `lastTxn`, the salt | the monitor of the `Wal`; held by `write`, `append`, `retract`, `scan` and every cut |
| the force itself | `deviceForce`, held by `force` and by a cut of the last record. The force of `append` and the cut to the header hold only the monitor of the `Wal` |
| `forcedSeq` moving up, the first failure, the durable waiters | the monitor `forced` |
| the channel of the forces, `closed` | `channelLock` |
| `records()`, `bytes()`, `forcedSeq()` for a reader | volatile fields, so a status page never waits for a force |
| the rows of a `RowBlock` | no lock: one thread at a time, handed on through the queue of `internal.store`; while a commit writes its files several threads read it and none writes |
| which epoch is current, how many blocks each has | the lock of `BlockArenas` |
| the free segments and the chunk of an epoch | that epoch's `chunkLock` |

The order is the log's monitor, `deviceForce`, then `forced` or `channelLock`. A thread that holds `forced` takes none
of the others.

### 2.9 What must stay true

- A record is answered as durable only when its number is at or below `forcedSeq`.
- After a failed force, `force` and `append` refuse. One that succeeds would say more than anybody knows.
- `force` reads the last number *before* it forces. Read after, it would count a record the force did not cover.
- Commit numbers in the log have no gap. When a commit went straight to the files in between, `frame` cuts the old
  records first.
- The log is emptied only by a caller whose checkpoint is durable.
- Every emptying gives a new salt.
- Every `RowBlock` is closed once by its last owner, on every path. A block that is forgotten keeps the memory of its
  whole epoch.
- A block's columns are pointed at a closed segment before its memory is given back.

## 3. The classes

| Class | Role |
|---|---|
| `Wal` | The log of one table: the file `_wal`, its writes, forces, cuts and the scan. Knows bytes and numbers, not what a commit means. |
| `Wal.Entry` | One record read back: the commit's number, whether it empties the table, the definition if it changed, the rows. |
| `Wal.Undone` | Thrown when a write failed and was cut off again: the commit left nothing behind. |
| `RowBlock` | The rows of a commit in native memory, by column. Written by the writer or by a scan, read by the encoder, the merge and the applier. |
| `BlockArenas` | Where blocks get their memory: epochs of shared arenas, and the reuse of segments inside one. |
| `WalStatus` | One row of `wal_tables()`: how far a table's log and its applying are. Plain numbers, filled in by `TableState`. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| log another type of value | `Wal.encode`, `Wal.decode`, `RowBlock` | `WalTest`: `everyTypeAndEntryKindRoundTrips` |
| change the form of a record | the class comment of `Wal`, its `VERSION`, `Wal.open` | `WalTest`, `WalWindowTest`, `CompatTest` |
| change what a scan cuts and what it refuses | `Wal.scanInto` | `WalTest`, `StorePowerCutTest`, `StoreTimedPowerCutTest` |
| change the space laid out after the records | `Wal.frame`, `AHEAD`, `AHEAD_FRAME` | `WalSpaceTest`, `StoreLogSpaceTest`, the power-cut tests |
| change what a failed force does | `Wal.failed`, `Wal.awaitForced` | `WalTimedTest`, `WalChannelTest`, `StoreWalFailureTest` |
| change when the log is emptied | `Checkpoint` in `internal.store`, then `Wal.cut` | `StoreWalTest`, `WalTimedTest` |
| change how rows lie in memory | `RowBlock.room`, `copyValues`, `allocateColumn` | `RowBlockTest`, `RowBlockReuseTest`, `RowBlockThreadsTest` |
| change how native memory is shared | `BlockArenas.join`, `Epoch.allocate` | `BlockArenasTest`, `BlockArenasRecycleTest`, `IngestLeakTest` |
| show another number of a log | `WalStatus`, `TableState.status` | `WalReadersTest` for reading beside a force |

## Where next

- [store.partition](store-partition.md): where the rows of a block go.
- [store.files](store-files.md): what a force and a cut do on the disk.
- [ADR 0002](../adr/0002-cdb-write-ahead-log.md): why cdb has a log.
- [ADR 0006](../adr/0006-cdb-timed-log-force.md): why a force can wait for a timer.
- [ADR 0008](../adr/0008-cdb-row-block-epochs.md): why blocks share arenas.
