# The package `internal.exec.pool`

![The operators submit jobs of frames to the query pool; its workers and the query's own thread run them](../images/pkg-exec-pool-map.svg)

**In one paragraph.** This package lets one query use several cores. An operator that reads a table cuts its input into
*frames*, slices of the scan, and hands the pool a function that works out one frame's partial answer. The pool's
worker threads and the query's own thread share the frames between them, and the operator takes the partial answers in
frame order, whatever order they were finished in. The operators of `internal.exec` call it. `ParquetFrames`
in `internal.catalog` reads row groups on it, and an `INSERT` writes and forces the files of its commit. It uses the query's memory
account in `internal.vector`, the caller's `CdbCancel`, and nothing else of the engine.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| owns the threads that run parts of queries, one set for the whole process | cutting a scan into frames: `Frames` and `FrameSource` in `internal.exec` |
| shares the threads between the queries that run at once | the work in a frame and the merge of the partial answers: each operator |
| hands results back in frame order, so an answer does not depend on the number of threads | the budget of a query's memory: `QueryMemory` in `internal.vector` |
| carries a query's cancel and its failures between threads | deciding to cancel: the caller's `CdbCancel` |

> **Learn: split, work, merge.** To count the red cars in a long queue, four friends can each take a stretch, count
> theirs, and add up the four numbers. The count is right whoever finishes first. For some questions the order of adding
> matters: decimal numbers in a computer round a little at each step, so adding them in another order can change the
> last digit. cdb therefore always merges in frame order, and an answer has the same bits on one thread and on sixteen.

## 2. How it works

### 2.1 Submitting a job

An operator calls `QueryPool.submit(frames, work, ctx)`, most of them through `FrameSource.submit`. It gets a `Job<P>`
back at once, where `P` is the type of a partial answer: a hash table for `GROUP BY`, a list of pages for a plain scan.

The pool puts the job at the end of its queue and wakes as many workers as there are frames, at most all of them.
The first submit starts the threads, `cores − 1` daemon threads named `cdb-query-<n>`. The job is not queued when

- 256 jobs wait already (`MAX_JOBS`),
- the pool has no threads, as with `--query-threads 0`, or
- the pool is closed.

That is not an error. The query's own thread then runs every frame itself, one at a time, as it asks for them.

### 2.2 Who runs which frame

![A job of twelve frames on a pool of three workers: the window lets workers run four frames past the last one awaited](../images/pkg-exec-pool-window.svg)

A worker's loop is `take()`, `claimNext()`, `run(frame)`: find the oldest job with a frame it may claim, claim one
frame, run it, look again. It goes back to the queue after every frame, so a worker is never tied to one query.

The thread that submitted the job is its *consumer*. It calls `await(0)`, `await(1)` and so on, each frame once. When
the awaited frame has not started, the consumer runs it itself. When it is running elsewhere, the consumer runs other
frames if the results are small, as told below, and then parks until the runner wakes it. It looks at its cancel every
10 ms meanwhile.

Two rules follow, and both matter to an operator's author:

- **A query always moves.** It needs no free worker to finish, so a frame may submit a job of its own and wait for it
  without a deadlock, even on a pool of one thread.
- **Workers cannot run far ahead.** They claim frames only up to `threads + 1` past the last one awaited, the *window*.
  A finished partial takes memory until the consumer merges it, and the window bounds how many wait.

With that window a single slow frame, on one of a machine's slower cores for example, soon leaves the other workers with
nothing to claim. So `submit` takes a test for a small result, and the window is `4 * threads + 1` while every result
passes it. The thread that makes the first larger one puts the window back to `threads + 1`, for the rest of the job,
before it takes another frame. So no more large partials wait than before. `AggTable.mergeFrames` calls a partial of at
most 128 KiB small.

The pool has one thread fewer than the machine has cores, as the consumer works too. While the results are small and a
worker still runs the frame the consumer awaits, the consumer claims the next free frame in the window and runs it,
instead of parking. On a machine of 4 cores that is a quarter of the work. Once a result is not small, the consumer
parks as in any other job: the merge then takes long, and must not wait for a frame the consumer has just begun. A plain
`submit` never does this, as a consumer that stops early, at a `LIMIT`, would run a frame nobody reads.

Such a frame must not wait for memory: the partials that are done give theirs back when they are merged, and it is the
consumer that merges. So it runs in `QueryMemory.withoutWaiting`. Where there is no room, its work is dropped, the frame
is unclaimed again, and the consumer runs it when its turn comes, with all frames before it merged.

`await` gives a result out once and lets go of it, so a partial that has been merged can be freed while later ones run.

### 2.3 A frame's life, and failures

![A frame's three states, and what a failure at frame 5 does to the frames around it](../images/pkg-exec-pool-frame.svg)

A frame is claimed through a compare-and-set of its state, so exactly one thread runs it. `run` checks the cancel, binds
the query's `QueryMemory` to the thread it is on, applies the operator's function and keeps the result.

A failure, an `Error` included, is kept with its frame's number. Frames after it no longer start; frames before it do,
because one of them might fail as well. The consumer reads in order, so it meets the failure of the lowest failed frame,
the same one a single thread would have met. Every later `await` throws it again.

A cancelled query and an interrupted consumer count as a failure before every frame: nothing more starts. A frame
that is running notices the cancel at its next page, where the operators call `QueryContext.check()`.

### 2.4 Closing

`Job.close()` takes the job off the queue and returns once none of its frames runs. The operator closes the job first
and the table's snapshot after it, so no worker reads a file that was let go. `QueryPool.close()` ends a pool's own
threads and waits for them up to 10 seconds in all. On the shared pool it does nothing: its daemon threads end with
the process.

### 2.5 Threads and locks

| State | Guarded by |
|---|---|
| the queue of jobs, the workers, `started`, `stopped` | the pool's one `ReentrantLock`; never held while a frame runs |
| a frame's state, the claim index `next`, the count `running`, the failure | atomic operations on the job's own fields |
| `awaited`, `closed`, `waiter` | volatile fields that only the consumer writes |
| the shared pool and its configured size | `SHARED_LOCK`, a static lock |

### 2.6 What must stay true

- Results leave a job in frame order only. An operator that merged in the order of completion would give answers that
  change from run to run.
- A runner writes the result first and the state `DONE` second. The other way round, the consumer could read an empty
  result.
- A runner counts itself in `running` before it looks at `closed`, and `close` sets `closed` before it reads `running`.
  Either the close waits for the frame or the frame does not start.
- The consumer writes `waiter` before it reads a frame's state, and a runner reads `waiter` after it has written the
  state. So a wake-up is not lost.
- The shared pool's size is set once. `QueryPool.configure` refuses another size after the pool exists.

## 3. The classes

| Class | Role |
|---|---|
| `QueryPool` | Owns the threads and the queue. `shared()` is the process's pool, `of(n)` makes a pool of its own for tests, `configure(n)` sets the shared pool's size before its first use. Its nested `PoolJob` is the only implementation of `Job`: claims, window, failures, the wait. |
| `Job` | What an operator holds after a submit: `frames()`, `await(i)`, `close()`. Used by one thread, the consumer. |
| `QueryContext` | What travels with a query into every frame: the caller's `CdbCancel`, null when there is none, and the pool. `check()` throws "query cancelled". |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| run a new operator's work in parallel | `FrameSource.submit`, with `AggTable` as an example | `ParallelEquivalenceTest`: the same answer at every pool size |
| change how workers choose their next frame | `QueryPool.take`, `PoolJob.claimNext` | `QueryPoolTest` |
| change what a failure or a cancel stops | `PoolJob.fail`, `PoolJob.stopAt`, `PoolJob.waitFor` | `QueryPoolTest`, `ParallelLifecycleTest` |
| change the number of threads | `QueryPool.defaultThreads`; for one server, `--query-threads` | `DurableWriteTest` in the server's tests, for the option; none holds the default |

## Where next

- [cdb internals](../modules/cdb.md): the path of a whole query.
- [ADR 0005](../adr/0005-cdb-parallel-queries.md): why queries are split by frames.
- [cdb](../cdb.md): the server's options.
