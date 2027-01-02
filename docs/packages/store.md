# The package `internal.store`

![The Store hands out readers, writers and appenders; five classes with a thread each work on the tables behind them](../images/pkg-store-map.svg)

**In one paragraph.** This package turns rows into committed tables and committed tables into snapshots. It owns one
data root: the folders of its tables, the lock on them, and the threads that move commits from the log into the column
files. The operators of `internal.exec`, the planner, the catalog, the embedded API `Cdb` and, for the server,
`internal.entry` call it, nearly always through `Store`. It calls four packages below it: `store.wal` for the log,
`store.partition` for the files of a partition, `store.schema` for definitions, and `store.files` for file operations.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| opens a data root, recovers its tables, closes them | encoding `_meta` and `_txn`: `TableFiles` in `store.files` |
| gives each table one writer at a time and any number of readers | the bytes of the log and their check: `Wal` in `store.wal` |
| decides which way a commit goes: through the log or straight to the files | merging rows into a partition: `PartitionRewrite` and `Dedup` in `store.partition` |
| applies logged commits, checkpoints, forces the log on a timer | the names and types of columns: `TableDef` in `store.schema` |
| says when a mapped file and a folder may go | mapping and unmapping them: `Version` and `Mappings` in `store.partition` |
| refuses growth the disk or the limit has no room for | turning SQL into calls: `internal.exec` and `internal.planner` |

The path of a commit as a whole is drawn in [cdb internals, section 4](../modules/cdb.md#4-how-a-commit-runs), and the
files of a table in [its section 1](../modules/cdb.md#1-the-idea-columns-time-files). This page tells which class and
which lock does each step.

> **Learn: a snapshot.** Take a photo of a busy market stall. People go on buying, but your photo still shows the stall
> as it was. A snapshot does that for a table: it is a list of folders and row counts, and a reader keeps its list until
> it is done. New commits make a new list and leave the old one alone. So a long query never sees half a commit, and
> nobody has to stop writing while it runs.

## 2. How it works

### 2.1 The state of one table

`TableState` holds what the threads share about a table. Three numbers tell where its commits are:

| Number | Means | Moved by |
|---|---|---|
| `loggedTxn` | the last commit answered | `enqueue`, or `publish` for a direct commit |
| `appliedTxn` | the last commit a new reader sees | `publish` |
| `checkpointed().txn()` | the last commit `_txn` names on the disk | `recordCheckpoint` |

A `Snapshot` is an immutable record: a transaction number, a definition, the attached partitions and the detached ones.
Commits between `appliedTxn` and `loggedTxn` wait in the queue as `Queued` records, their rows in a `RowBlock` outside
the Java heap.

A table can stop taking commits in two ways, and both last until the store is opened again:

- **Poisoned**: a force or a checkpoint failed, or an error left the files in an unknown state. The first known cause is
  kept, and every refusal names it.
- **Suspended**: the applier could not write the table's logged commits. They stay in the log, and the next open replays
  them. A read that needs them is refused.

### 2.2 A logged commit

![Commit 43 goes from the writer to the applier and the checkpointer while the forcer and a reader do their part](../images/pkg-store-threads.svg)

A caller gets a `TableWriter` from `Store.writer`. That takes the table's *lease*, so there is one writer. Waiting
writers queue. A newcomer that is ready to wait goes behind them; one with a wait of zero takes a free lease at once.
Rows collect in the writer's `RowBlock` and nobody else sees them.

`DefaultWriter.commit` sends a commit through the log when it only adds rows, fewer than 100,000 of them, and its
record is estimated under 16 MiB. The steps, all on the caller's thread:

1. `admit` asks `StorageBudget` for room.
2. `checkApplicable` refuses what the applier could not write later, such as more text than one file can index. An
   answered commit must not fail on another thread, where nobody hears of it.
3. The rows are copied for the queue. Memory that runs out here leaves nothing in the log.
4. `Wal.append` writes and forces the record. Under a timed force it is `Wal.write`, unforced, and `LogForcer.dirty`
   sets the log's deadline.
5. `TableState.enqueue` puts the commit in the queue and moves `loggedTxn`.
6. `Applier.committed` tells the applier. Then `commit` returns.

If `enqueue` refuses, because the store closed or the table was poisoned meanwhile, `retract` cuts the record out of
the log again. Otherwise a commit the caller was told had failed would come back at the next open.

`ticket()` returns a `ForceTicket`. Without a timed force it is `DONE`. With one, `await` brings the log's force forward
to now and returns once it covers the record. It throws `CommitInDoubtException` when the force failed.

**Back-pressure.** `Applier.committed` holds a fast writer back, after its commit is logged and for at most 10 s in all:

- when the queued rows of the whole store pass 64 MiB, until they are down to half of that;
- while the table waits for the checkpointer and its log is past 64 MiB.

A writer that gives up waiting has lost nothing: its commit stands.

### 2.3 A direct commit

Everything else goes direct: a big batch, any change of the definition, a truncate, dropped partitions, and the columns
that an `UPDATE` replaces. The writer takes `applyLock` and works on its own thread:

1. It applies the queued commits, so the order of transactions holds.
2. `write` builds the next list of partitions and writes the files that changed.
3. `Checkpoint.run` makes them durable, and `_txn` names them.
4. `publish` shows them to readers.

There is no log record. So when a write or a force of step 3 fails before `_txn` is replaced, the new folders are
deleted, the commit is refused and the table is poisoned. When only the force after the replacement fails, readers see
the commit, but it may not survive a power cut. The table is poisoned, and the ticket throws `CommitInDoubtException`.

A column drop, a rename or a schema change first forces `_meta.prev`, a copy of the old definition. A failure restores
it, and an open after a crash uses it when `_txn` is still older than the change.

`write` serves the applier as well. For each partition that gets rows it takes one of three ways:

| `appendable` says | What happens |
|---|---|
| yes: no new row belongs before a committed one, every column has its files, and no failed commit left bytes there | they are written past the committed end of the same files; the new `Version` has a higher row count |
| no, and the partition is small | `PartitionRewrite` writes a new folder, named after the partition and the transaction |
| no, and it has more than 65,536 rows | `PartsWrite` keeps the rows before the first late one in their folder, and writes the rest in new ones. The partition is then in parts ([ADR 0038](../adr/0038-cdb-partition-parts.md)) |

The rows of a commit are read where the writer collected them, also when they go to several partitions.

An `INSERT` lends its query's threads to a commit that goes straight to the files, as `WriteFrames`. The files of new
partitions, one for each column, are then written side by side. The commit's own thread adds new texts to the
dictionaries before that, so nothing the threads read changes under them. A failed file fails the commit once no part of
it runs.

A reader is safe both ways: no byte below the row count of its version changes.

### 2.4 The applier's turn

![Five questions the applier asks at a table, and when it comes back if the answer is no](../images/pkg-store-turn.svg)

`Applier` has one thread for all tables of the store. A commit puts its table in a queue once, however many commits
follow. A reader that waits puts its table there too (`demanded`). The thread serves the tables queued when its pass
begins, then those whose deadline has come, and parks until the next deadline, for 1 s at most. `wake` makes it look at
every table: the queued rows are over half their budget.

A turn applies what was logged when it began, and no more. A table that commits faster than it is applied comes back at
the end of the queue, so it keeps no other table waiting for longer than a turn.

In a turn it applies the table's commits in batches. A batch is a `DefaultWriter` in replay mode: it takes the rows of several
commits, writes them as one and publishes the last one's number. `publish` takes the commits off the queue in the same
hold of the state lock that shows the new snapshot. A reader therefore never misses a commit and never sees one twice.

`ApplySchedule` decides how long a commit may wait when nobody asks for it. Large batches cost less per row, and short
waits give fresher answers, so the interval moves between 100 ms and 5 s.

A failed batch is tried again after 1 s, then after 2 s. The third failure suspends the table. An `Error`, such as
memory running out, suspends it at once, as its files may be half written. The thread itself goes on with the other
tables.

### 2.5 A checkpoint

![The eight steps of a checkpoint, and what an open finds after a power cut before, during and after the replacement of _txn](../images/pkg-store-checkpoint.svg)

`Checkpoint.run` moves the point from which a restart begins. It forces every file and folder the snapshot needs, and
only then replaces `_txn`. It runs under `applyLock`, so nobody writes column files meanwhile. New commits still go into
the log.

A row is visible once it is applied, which needs that lock. So when more than 64 forces are due, `Applier.forceAhead`
makes them first, on the checkpointer's thread and without `applyLock`. It holds the snapshot, so no folder goes under it.
`TableState` keeps the folders forced this way in `forcedAhead`, and `Checkpoint` leaves them out. `wrote` takes a folder
off again, also while its force still runs. Each folder is forced under `forceLock`, which a checkpoint holds for all its forces of column files.
A direct commit or the close therefore waits for one folder, then forces the rest itself
([record 36](../adr/0036-cdb-forces-ahead.md)).

The applier does not do this work, because a force can take seconds and every table would wait. It *hands* the table to
`Checkpointer`, whose own thread takes one table after another. Each table is handed over once until its checkpoint
ends. When the lock stays busy for 100 ms, the table goes to the end of the line. Direct commits and the close call
`Checkpoint` on their own threads. The direct commit of an `INSERT` shares the forces out to its query's threads: first
all files, then all new folders, and nothing that names them before both are done.

The log is cut only when it holds no record newer than the checkpoint. On a busy table that moment may not come, and the
log grows. Past 64 MiB the checkpointer therefore holds the log's monitor while it applies the queue and checkpoints:
appends wait, and the cut succeeds.

A checkpoint of a materialised view, or of a table that a view reads, also writes the `_view` file of that view when its
marks have changed, before `_txn` is replaced (2.12). Afterwards the log no longer holds the commits that would mark
them again. If the file cannot be written, a direct commit is refused and a background checkpoint tries again later; the
table takes commits all the same. Only after an open that could not write it is the next commit to a table the view
reads refused until the file is written: the commit may take the number of one that a power cut undid.

### 2.6 When a folder may go

![A folder outlives its last reader until a checkpoint stops naming it](../images/pkg-store-folder.svg)

Two groups need an old folder: readers with an older snapshot, and the next open, which reads the last `_txn`.
`TableState` counts holds per version and per folder.

- `letGo` unmaps a version when its last snapshot goes.
- The folder is deleted when none of its versions is held and no `_txn` that a power cut could bring back names it.
  After a failed folder force that can be the old file or the new one, so the folders of both stay.

`publish`, `release` and `recordCheckpoint` collect what may go under the state lock and free it after they let go of
the lock. Unmapping always comes before deleting.

Reading keeps files mapped, and that costs too. Every 10 s the applier calls `Store.sweepIdle`, which unmaps the files
of versions no read used for 60 s. The next read maps them again.

### 2.7 Compression by itself

`Compressor` looks at the tables every 10 s. In one defined with compression it notes each partition, or part of one, that is attached,
not of the newest and still plain, with the time it first saw that `Version`. Every commit that touches a partition makes a
new `Version`, so 60 s with the same one mean that the partition is quiet.

1. It holds the snapshot, and with it the files.
2. `ColumnPacker.compress` writes the small files into the folder `<partition>.0`. No commit has transaction 0, and an
   open deletes a folder no `_txn` names. The files are forced.
3. `DefaultWriter.adoptCompressed` runs with the lease and the `applyLock`. If the published list no longer has the
   `Version` that was read, nothing happens. Else it links the files into a new version folder and checkpoints.
4. The folder `<partition>.0` is deleted, whatever happened.

Steps 1 and 2 take no lock, however large the partition is. A partition in parts takes these steps, and a commit, for
each part.

### 2.8 A read

`Store.reader` returns the published snapshot at once when nothing is queued, or when the queued commits are younger
than the lag the reader allows. The dials are in [cdb, section 6.1](../cdb.md#61-two-dials-how-safe-how-fresh).
Otherwise it calls `demand`, queues its table and waits until the last commit answered before the read is applied. It
looks at its cancel every 50 ms. It gives up with "its logged commits are not applied yet" once 10 s pass in which the
table's apply, the checkpoint it waits behind, or the apply of a table before it in the queue
(`Applier.progressBefore`) wrote and forced no file. A disk that is slow but goes on therefore refuses no read. Once
the applier came to the table and found its `applyLock` held, only the holder counts until it lets go (`ApplyLock`):
what the applier does for other tables then brings the read no nearer. A suspended table is refused at once.

Two readers differ. `freshReader` applies the queue on the calling thread, for a statement that already holds the
writer. `backupReader` does the same and also lists the detached partitions.

A statement is planned before it reads. When a column was dropped or renamed in between, `Store.reader` throws
`DefinitionChanged` rather than read the wrong column.

### 2.9 Open, drop, close

**Open.** `Store.open` takes an exclusive lock on the file `_lock`, so two processes cannot write one root. It reads the
checkpoint of every table before it changes any file. Then, for each table, it deletes folders no checkpoint names, cuts
files back to their committed ends, and replays the log in batches of up to 100,000 rows, followed by one checkpoint.
The applier starts after that. A table that cannot be recovered is *degraded*: it is listed, its use is refused, and the
other tables open. `loadOrDegrade` treats an `OutOfMemoryError` the same way, as the table's symbols may be larger than
the heap; what was loaded of it is dropped before the next table. Any other `Error` ends the open. `cutLogs` counts the
logs whose scan cut bytes that may have been records. The whole open fails when a `_meta` cannot be read either, as nobody can tell the table's name, when
two folders hold the same table name, and when the folder of a dropped table cannot be deleted.

**Drop.** `Store.dropTable` takes the lease, then `applyLock`, waiting at most 10 s for it. It writes a forced marker
file and takes the table out of the catalog. From there a crash cannot bring the table back. Readers go on with their
snapshots, and the last one to close deletes the folder.

**Close.** `Store.close` stops the store's threads, then takes each table's lease, applies its queue, checkpoints and
closes it. The tables share a limit of 10 s. The other five stages have 10 s each as well: the applier with the
checkpointer, the storage walk, the compressor, the log force and, last, the folder deletions. So the waits of a close
add up to 60 s at most, and to 40 s without a storage limit and a log force interval. If a table is still busy, or a
compression or a force still runs, `close` throws and keeps the lock on the root, so no other process opens files still being written. A
second `close` finishes the work.

### 2.10 Room for symbols

A `SymbolTable` keeps every text of its column in the heap, and the next open must load it whole. So a store that takes
too many texts would stop opening. `SymbolBudget` counts what all the dictionaries hold, by an estimate per text, and is
full at a quarter of the maximum heap.

`DefaultWriter` asks it once, at the first row or page of a transaction. When it is full, `endRow` looks up each symbol of
each row and refuses the row that brings a new one, before anything is logged. A text that is missing may belong to a
commit that is answered and not applied yet, so the writer waits for the applier and looks again. Only the row is
refused: a group of `/write` requests is committed again without the request that sent it. `ParquetInflate` checks the
values of a Parquet partition that is attached.

Transactions that began below the limit can pass it. A replay and an open add texts whatever the budget says, as those
rows were answered. A dictionary gives its bytes back in `close`: when its table or column is dropped, or when a column
change that made it fails.

### 2.11 Room on the disk

`StorageBudget.admit` answers before a commit writes anything. Free space must hold what is being applied, what is
queued, this commit with the parts of partitions it writes anew, and a reserve of 64 MiB. With a storage limit, the size of the root
counts too. A thread measures it every 10 s and after a refusal by that limit. Between two measurements the budget adds
the bytes it has admitted. The applier is never refused. Neither is a commit that only drops, nor the rewrite of a
`DELETE`, as both free space. For the user's side see [cdb, section 7.6](../cdb.md#76-disk-space).

### 2.12 What a view has yet to compute

A [materialised view](../cdb-sql.md#114-materialised-views) is a table whose definition holds a query. The store does
not run the query. It keeps the ranges of the view that were never stored, or whose partitions were dropped from the
view, in the view's time. And it keeps two sets for each table the view reads, in the time of that table:

| Set | Holds | Grows when |
|---|---|---|
| written | what changed and is not in the view's rows yet | a commit adds, replaces or removes rows, or attaches a partition |
| gone | where the table's rows are no longer there, though the view may have stored their buckets | a partition is dropped, detached or expires: from its first row to its last. A commit that writes into that partition again takes it out |

For a view that reads the table with the mapping `FULL`, a range that is gone is also marked written: all of it is
computed again.

`Views` holds them for all views of the store, one `ViewState` for each. `DefaultWriter` marks a commit before a reader
can see it, and takes the mark back when the commit fails. So whoever sees new rows also sees that the view is behind.
A reader asks for a view's `Dirty`: the ranges and a version, which changes with each mark. A refresh hands back the
ranges it has computed, and only what nobody marked again meanwhile is taken off.

A set of ranges to compute holds at most 1,024. Past that, the two nearest join: more is computed than needed, never
less. Ranges whose rows are gone join only where they touch, as the rows between them would no longer be computed. There
are at most as many as partitions were ever dropped. Each takes about 33 bytes of `_view`, which is written whole, and a
commit walks all of them once for each partition it writes into.

A direct commit marks, writes `_view` and only then replaces `_txn`, all under the table's `applyLock`. `Store.create`
therefore takes the `applyLock` of each table a new view reads, before `createLock`. A view made and filled between the
two writes would lack the commit's rows, and a power cut would leave no mark of them. It waits up to ten seconds for a
commit under way, as a drop does, and then refuses. It waits holding nothing: when one lock is busy it gives back those
it has, waits for that one alone, and then tries the others again. So a long commit to one table of the view stops
neither reads nor writes of the others, and two creates cannot wait for each other.

`Checkpoint` writes the sets to `_view` when they have changed, and so does the close of the store. At open, `Store`
loads them before it replays any log, and each replayed commit marks as it did the first time. A view with no rows and
no `_view` file has everything to compute. One with rows whose file is lost, cut short or of a later format is
`invalid`: it answers what it stored, until `REFRESH MATERIALIZED VIEW … FULL` computes it again. Until then the file
stays as it is, so a release that knows its format can still read it. It lacks the changes that come meanwhile,
though: rows, partitions and columns alike. The first checkpoint that would have written them therefore puts the empty
file `_view.missed` beside it, and a later open that finds this file takes `_view` for unreadable, even when it can
read it. The refresh keeps the stored buckets whose rows no table has any more (`Views.repaired`), writes a new `_view`
and removes `_view.missed`.

A change of a table's columns marks the whole time of each view that reads it, under the number of its transaction, as
a transaction of rows marks its range (`Views.committed`). `Checkpoint` does it before the table's new `_meta` is in
place, so the new columns are never there without the mark, however the statement ends, and a refresh that read the old
columns cannot clear it.

Such a view also has to be planned again, as its query may no longer run. Nothing may go by its state before that. So
whoever changes columns, a statement or the line-protocol appender, tells `Views` twice: `columnsChanging` before the
new columns can be read, `columnsChanged` after the change, failed or not. `ViewState` counts both. It also keeps the
column list of each input that the last plan was made under. A view is due when the count moved, or when an input has
another list now. The lists are compared by identity: a change replaces the whole list, so a column dropped and added
again shows too. A view is also due once after it is added or the store is opened.

`Views.plan` runs the plan of a view that is due, for whoever comes first: a read, `EXPLAIN`, `materialized_views()`, a
refresh or the refresher's thread. One thread plans a view at a time. The others wait for it, 30 seconds at most, and
are then refused. The statement that changed the columns uses `Views.tryPlan`, which does not wait. A plan that finds
that the query no longer runs makes the view `invalid`, and is done. One that ends otherwise, as when it is cancelled,
leaves the view due. The plan itself is [`ViewRunner`'s](exec.md#212-reading-and-refreshing-a-view).

Only the refresh may write rows to the table of a view. It binds `Store.VIEW_WRITE`, and `DefaultWriter` refuses
everybody else. The refresher's thread belongs to `internal.exec`, since it runs queries, and hears of new marks
and of changed columns through `Views.Listener`.

### 2.13 Threads and locks

A thread that needs several locks takes them in this order. It never waits for one further up while it holds one further
down.

| Order | Lock | Guards |
|---|---|---|
| 1 | the lease, `TableState.lease` | the right to change the table; held from `Store.writer` to `TableWriter.close` |
| 2 | `TableState.applyLock` | column files, dictionaries, the sets `torn`, `written` and `created`, and every checkpoint |
| 3 | the monitor of `Wal` | the end of the log |
| 4 | the force monitor in `Wal` | one `Wal.force` at a time, and none beside a cut of the last record |
| 5 | `TableState.forceLock` | the forces of the column files: all of a checkpoint's, or those of one folder forced ahead of it |
| 6 | the state lock, `TableState.lock` | both snapshots, the holds, the queue, the folders forced ahead, the lease's own flag; never held while files are unmapped or deleted |

`Store.dropTable` takes `createLock`, which guards the catalog of tables, after the first two. `Store.create` takes it for
a view after the `applyLock` of each table the view reads, those in the order of their keys. The small monitor of each log
in `LogForcer` is taken last, and no force runs under it. So is the lock of `Views`: no file is touched and no listener is
called while it is held.

| Thread | Exists | Ends |
|---|---|---|
| `cdb-applier-<root>` | always | at close, before the tables |
| `cdb-checkpointer-<root>` | always | with the applier; what is still in its line is left to the close |
| `cdb-compressor-<root>` | always | at close, before the tables; it stops at the next block it packs |
| `cdb-log-force-<root>` | with a timed force | at close, after one last round over the logs |
| `cdb-storage-<root>` | with a storage limit | at close |

> **Learn: a lock order.** Two people want to cook, and there is one pan and one spoon. If one grabs the pan and the
> other the spoon, each waits for the other for ever. The rule "pan first, then spoon" ends that: whoever has the pan
> will also get the spoon. Programs have the same trouble with locks, and the same cure. All code takes them in one
> fixed order.

### 2.14 What must stay true

- `_txn` names only what is already forced. That is why the forces in `Checkpoint` come in that order.
- No committed byte is changed. Appends go past the end, and all else goes to a new folder.
- A commit is in the queue before it is answered. So a read that starts after the answer finds it.
- Showing a snapshot and taking its commits off the queue is one step under the state lock.
- After a failed force the table takes no more commits. The operating system may have dropped the bytes, so a second
  force that succeeds proves nothing.
- The applier never waits for a table's `applyLock`. One slow table must not stop the others.
- `Applier.wake` comes after `demand`. The other way round, the applier could look before the reader is counted.
- A commit marks the views over its table before it can be read. The other way round, a view could answer without it.

## 3. The classes

| Class | Role |
|---|---|
| `Store` | One open data root and the door to it: `reader`, `writer`, `appender`, `create`, `dropTable`, the listings, recovery at open, the order of the close. Knows all tables; the state of each is in `TableState`. |
| `TableState` | What is shared about one table: the snapshots, the holds, the queue, the lease, the three locks, poison and suspension. Its nested `Snapshot` is what readers hold and `Queued` is one logged commit that waits. |
| `ApplyLock` | The apply lock of one table. Tells a waiting read whether it is held, and since when. |
| `LateTail` | How many rows the last part of a partition keeps, so that late rows find it short. Its `Limits` are the sizes a partition is cut by. |
| `TableReader` | The interface operators read through: a definition and the versions of the partitions. Several threads may share one. |
| `DefaultReader` | The only `TableReader`: holds a `Snapshot` and lets go of it once, on `close`. |
| `TableWriter` | The interface for changes: rows, columns, partitions, then `commit`. For one thread. |
| `DefaultWriter` | The only `TableWriter`. Chooses logged or direct, writes partitions, and in replay mode does the applier's and the recovery's writing. |
| `PartRules` | The rules of where rows go in a partition: `DefaultWriter` writes by them and estimates a commit's bytes by them. |
| `GeneratedColumns` | Fills the generated columns of one row from its JSON source, for `DefaultWriter`. |
| `IlpAppender` | Takes rows for many tables, creates tables and columns it lacks, keeps one `TableWriter` per table. `flush` commits them one after another, not as one. |
| `Applier` | The thread that moves logged commits into the column files. Also counts the queued bytes and slows writers. |
| `ApplySchedule` | The interval of one table's applies, 100 ms to 5 s. Arithmetic only, no thread and no clock. |
| `Checkpointer` | The thread and the line of tables that wait for a checkpoint. `Applier` decides when one is due, `Checkpoint` how. |
| `Compressor` | The thread that compresses closed partitions of the tables defined with compression. |
| `Checkpoint` | The steps of one checkpoint, on whichever thread calls it. Decides how, not when. |
| `LogForcer` | The thread of the timed force: one deadline per log. A durable waiter moves the deadline of its log to now. |
| `ForceTicket` | What a commit leaves behind: `await` returns when the commit is durable. |
| `StorageBudget` | Admits or refuses a write by free space and by the storage limit, and measures the root. |
| `StorageUsage` | The answer to `SHOW STORAGE`: bytes in total and per table. |
| `Views` | What every materialised view has yet to compute, why one is `invalid`, and the numbers of the 60 minutes up to its last refresh or read that computed. One lock for all. |
| `ViewState` | The ranges of one view, for each table it reads, and the columns its query was last planned under. |
| `PartitionInfo` | One line of the partition listing, its format `NATIVE`, `COMPRESSED` or `PARQUET`. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| change what goes through the log | `DefaultWriter.commit`, `DefaultWriter.logged` | `StoreWalTest`, `StoreApplyTest`, `StorePowerCutTest` |
| change when a table is applied | `Applier.serve`, `ApplySchedule` | `ApplierQueueTest`, `ApplyScheduleTest`, `StoreApplyTest` |
| change when a checkpoint runs or who runs it | `Applier.dueForCheckpoint`, `Checkpointer` | `CheckpointerTest` |
| add a file a checkpoint must make durable | `Checkpoint.run`, then `Store.load` for the open | `StorePowerCutTest`, `StoreCrashTest`, `StoreTxnFolderForceTest` |
| change how rows reach a partition | `DefaultWriter.writePartitions`, `PartRules` | `StoreAppendTest`, `StoreApplyEquivalenceTest`, `BoundedRewriteTest`, `PartRulesTest` |
| change a snapshot's life | `TableState.publish`, `letGo`, `recordCheckpoint` | `StoreConcurrencyTest`, `StoreLincheckTest`, `StoreDropPowerCutTest` |
| change the timed force | `LogForcer`, the nested `Ticket` of `DefaultWriter` | `StoreTimedForceTest`, `TimedWriterTest`, `StoreTimedPowerCutTest` |
| change when a partition is compressed | `Compressor.serve`, `DefaultWriter.adoptCompressed` | `CompressedPartitionTest`, `CompressedPartitionPowerCutTest` |
| change a column operation | `DefaultWriter.writeColumnChange`, `relink` | `StoreColumnChangeTest`, `ColumnShareTest`, `ColumnChangePowerCutTest`, `ColumnAddPowerCutTest` |
| change drop or close | `Store.dropTable`, `Store.close` | `StoreDropTest`, `StoreCloseTest`, `StoreCloseBoundTest` |
| change what is refused for lack of room | `DefaultWriter.admit`, `StorageBudget.admit` | `StorageBudgetTest` |
| change when a new symbol is refused | `SymbolBudget`, `DefaultWriter.checkSymbols` | `SymbolBudgetTest`, `SymbolHeapTest` |
| add a way to change rows | `DefaultWriter.markViews`: the views over the table must hear of it | `ViewDirtyCommitTest`, `ViewDirtyPowerCutTest` |
| change how marked ranges are kept or joined | `ViewState`, `TimeSpans` in `internal.store.schema` | `ViewStateTest`, `TimeSpansTest` |
| accept another kind of field from an appender | `IlpAppender.writeRow` | `IlpAppenderTest`, `IlpAppenderBoundsTest` |

## Where next

- [cdb internals](../modules/cdb.md): the path of a commit and of a query through the whole engine.
- [How a write becomes durable](../cdb.md#6-how-a-write-becomes-durable): what a user is promised.
- [ADR 0003](../adr/0003-cdb-applies-commits-from-its-log.md): why commits are applied after the answer.
- [ADR 0030](../adr/0030-cdb-checkpointer.md): why checkpoints have a thread of their own.
- [ADR 0034](../adr/0034-cdb-compressed-partitions.md): what is compressed, when, and why it is off at first.
- [ADR 0035](../adr/0035-cdb-materialised-views.md): why a commit only marks a view.
