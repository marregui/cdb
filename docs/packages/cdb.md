# The package `dev.marregui.cdb`

![Callers use Cdb; Cdb parses, plans and runs a statement through the inner packages and answers with a CdbResult](../images/pkg-cdb-map.svg)

**In one paragraph.** This package is the door of the database. It holds every type a program that embeds cdb may use:
the open database `Cdb`, the answer `CdbResult`, the row writer `CdbAppender`, and the small types they speak with.
The work itself is done by the packages below it: `internal.sql` reads the text, `internal.planner` plans it,
`internal.exec` runs it and `internal.store` keeps the tables. A program calls this package directly. The HTTP and
PostgreSQL ports in `dev.marregui.cdb.server` call it too. In the server module the same package has one more class,
`CdbServe`, whose `main` starts a server process.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| opens and closes a database in one data folder | the folder's lock, the logs and the files: `Store` in `internal.store` |
| takes one SQL text through parse, plan and run | each of the three steps: `Parser`, `Planner`, `Executor` |
| plans again when a column change overtakes a statement | noticing the change: `Store.reader` and `Store.writer` |
| gives rows back whole (`run`) or in batches (`stream`) | JSON, Arrow and the PostgreSQL wire: `dev.marregui.cdb.server` |
| gives every statement its cancel, its read lag and its memory account | the checks inside the operators: `QueryContext`, `QueryMemory` |
| names the column types and the kinds of failure for every other package | the function and cast rules: `internal.expr` |

> **Learn: a facade.** In a restaurant you talk to the waiter. The waiter does not cook, wash or shop; he knows who
> does, in which order, and brings the plate back. If the kitchen changes its ovens, you still order the same way. A
> class that plays the waiter is called a *facade*. `Cdb` is one: about two hundred lines, no SQL logic, and a promise
> that the kitchen may change without your program noticing.

## 2. How it works

### 2.1 Opening

`Cdb.open(root)` makes the folder when it is missing and opens a `Store` in it. The store takes an exclusive lock on a
file in the folder, so one data folder is open once: a second open, from this process or another, fails with
"refuse to open store another store holds". `Cdb.open(root, options)` also takes `CdbOptions`: how commits are forced
to disk, the storage limit and the folder SQL may read files from. The options live as long as the open database.
They are not written to the folder.

Any number of threads may use one `Cdb`. Queries run side by side; changes of one table go one after the other.

### 2.2 The way of one statement

`run`, in all its forms, and `stream` go through the private method `planned`. A server comes in through
[`Engine`](entry.md), whose implementation here, `Cdb.ServerEngine`, binds the options of the request and then goes the
same way:

1. Read the clock once. `now()` has this value everywhere in the statement, also if it is planned again.
2. `Parser.parse(sql)` has made the tree. It happens once.
3. `store.plannedDefs()` makes a table lookup that notes every definition it hands out.
4. `Planner.planned(statement, defs, now)` makes the plan, with the cancel bound to `Store.READ_CANCEL`, as planning may
   search for files.
5. The plan runs, with those noted definitions bound to `Store.PLANNED_UNDER`, the cancel bound as in step 4, and a
   memory account of its own (`QueryMemory.scoped`).

In step 5 a change (`Plan.Change`) goes to `Executor.execute` and answers a number of rows. A query goes to
`Executor.open`, which gives a `Cursor`, and `CdbResult` pulls the pages out of it. A bound value reaches everything
the statement calls on this thread and ends with the statement, so no method needs an extra argument for it.

`describe(sql)` stops after planning: it answers the columns, with no rows. `explain(sql)` plans, then asks the
executor how it would run the plan. Neither runs the statement.

### 2.3 When a column changes in between

![A statement is parsed once and planned again when a table's columns changed between its plan and its run](../images/pkg-cdb-replan.svg)

A plan names columns by their position. Between the plan and the run, another thread may drop or rename a column,
and position 3 would then be another column. No lock prevents this. The store checks instead: when it hands
out a table's reader or writer, it compares the table's definition with the one noted in step 3. If the first columns
are no longer the same, or the time column moved, it throws `Store.DefinitionChanged`, and `planned` starts again at
step 3 with a new plan. A column added at the end changes no position, so the plan stays good.

After 8 attempts (`PLAN_ATTEMPTS`) the statement fails with "cannot run a statement while table definitions keep
changing". A streamed query that has handed out rows is not planned again, because you would get the same rows twice.
It fails with "cannot finish a query whose table definitions changed".

### 2.4 A result

![A result of four pages: starts holds the first row of each, and row 1,400 is found in the third page](../images/pkg-cdb-result.svg)

`CdbResult.drain` keeps the pages the query made, each cut to its own size, and copies no value into rows. You ask
for a cell by row and column: `getLong(row, column)`, `getText(row, column)`. The array `starts` has the number of the
first row of each page and one more entry, the total. `pageOf(row)` first guesses `row / 1024`, which is right while
every page is full. Else it searches `starts` by halves.

Five things about reading a result:

- **NULL is a value of the type.** `isNull(row, column)` tells you. `Long.MIN_VALUE` stands for a NULL whole number or
  time, `NaN` for a NULL decimal, and a text, UUID or array is `null`.
- **`truncated()`** is true when `run` left out rows because of `maxRows`. A batch of a stream always says false.
- **`updateCount()`** is the number of rows a change touched, and -1 for a query.
- **Each accessor reads its own types.** `getLong` takes a LONG or a time, `getText` a SYMBOL, VARCHAR or JSON. On a
  column of another type it throws `refuse read of a column of another type`.
- **A result has at most 2,147,483,647 rows.** `run` refuses a larger one: give `maxRows`, or use `stream`.

`offset` and `maxRows` are applied here, page by page: whole pages are dropped or kept, and only the first and the
last one are cut.

### 2.5 Streaming

`stream` runs the same way but keeps no page. It calls your `CdbResult.Batches` with one small `CdbResult` per page,
in order, on the calling thread. A query without rows still gives one empty batch, so you always learn the columns.

While you work on a batch, the pool's threads go on reading, up to 2 MiB of pages ahead (`STREAM_AHEAD_BYTES`), and
then stand still. A slow receiver therefore costs little memory. `stream` refuses a statement that changes the
store.

### 2.6 Cancel, lag and failures

A `CdbCancel` is one flag that any thread may set. The statement looks at it while it searches files, before each
page, before a change begins, while it waits for a table's writer, and up to the moment before an `INSERT` commits. A
change that has begun to commit is not stopped: it reports how it ended. Use one token per statement.

`run(sql, maxRows, maxLagMillis)` lets a read be a little behind the newest commits, for this statement only.
`readMaxLagMillis` sets the same for every read that names none. The choice is explained in
[cdb, two dials](../cdb.md#61-two-dials-how-safe-how-fresh).

Every failure of a statement is a `CdbException`. Its message is a verb phrase and then the facts in brackets, and
`position()` is the place in the SQL text, or -1. A caller that must react asks for the kind:

| Question | True when | Worth another try |
|---|---|---|
| `isCancellation()` | the statement stopped at a cancel check | your choice |
| `isMemoryBusy()` | the query would fit if others did not use the memory | yes, later |
| `isOverMemory()` | the query is too large, however often it runs | no |
| `isOutOfRange()` | a sum, a product or a shifted time is past what its type holds | no |
| `isNotYetApplied()` | a read ran out of time while commits were still being applied | yes, later |
| `instanceof CommitInDoubtException` | the change is written, but the disk did not confirm it | look first: a repeat may double the rows |

A failure wrapped in another `CdbException` keeps its answers to the five questions. `CommitInDoubtException` is a type:
look for it among the causes too.

### 2.7 A server process: `CdbServe`

![CdbServe opens the store, the HTTP port and the PostgreSQL port in that order, and closes them in reverse when the process is told to stop](../images/pkg-cdb-serve.svg)

`main` reads the options, then checks one rule before it opens anything: an address that other machines can reach
needs `--auth-dir`. Without it the process prints the reason and ends with exit status 2. Then `open(options)` sets
the size of the query pool and of the query memory, and opens the `Cdb`. The order matters: both sizes are set before
the store could use them. The ports open after the store.

`main` then waits. When the process is told to stop, the thread `cdb-serve-shutdown` wakes `main`, which closes the
PostgreSQL port, the HTTP port and the store, in this order. The thread waits up to 75 seconds for that, because the
process ends when the thread does. `CdbServe.StopLog` keeps the log open for the same time, so that what the ports and
the store say while they close is not lost.

`main --restore <backup> <root>` runs no server. `restore` opens the backup as a store, which proves it is one, checks
every table, and copies the tables to a folder that must be absent or empty. The steps for an operator are in
[cdb, restore](../cdb.md#75-restore).

### 2.8 Threads and locks

| State | Guarded by |
|---|---|
| the tables, their files and their logs | `Store`, not this package: the field of `Cdb` that holds the store never changes |
| a `CdbResult` | nothing needed: it is not changed after it is built, so any thread may read it. The page read last is kept as a guess without order, and checked before use |
| a `CdbResult.Reader` | nothing: one thread uses it |
| the flag in `CdbCancel` | `volatile`: written by the cancelling thread, read by the statement and its workers |
| a `CdbAppender` | nothing: one thread uses it |
| the definitions, the cancel and the read lag of one statement | scoped values: bound for the call, not shared |
| the stop of a server | two latches: `stopped` frees `main`, `closed` frees the shutdown thread and the log |

### 2.9 What must stay true

- `Parser.parse` runs once per statement, and the clock is read once. A second plan must see the same `now()`.
- `store.plannedDefs()` is made anew for every attempt. With an old one the second plan would be refused as well.
- After the first batch of a stream, no path may plan the query again.
- The memory account of a result holds only the pages the result keeps. `drain` closes the cursor first and corrects
  the account after it (`memory.settle`).
- `CdbServe` sets the sizes of the pool and of the memory before `Cdb.open`.
- No public method, constructor or field of this package names a type of an `internal` package. `CdbLayersTest` checks
  it, and also that every package uses only the ones below it.

## 3. The classes

| Class | Role |
|---|---|
| `Cdb` | The open database: `run`, `stream`, `describe`, `explain`, `appender`, `tables`, `health`, `close`. Takes a statement from text to rows and plans it again when a column changed. |
| `CdbResult` | The answer: columns and pages of a query, or the row count of a change. Finds a cell by row and column. Its nested `Reader` reads row after row for a caller that writes a whole answer out, and checks a column's type with `assert` only. Its nested `Batches` is what you give to `stream`. |
| `CdbAppender` | The interface for writing rows without SQL: a table, values by column name, a time, `flush()`. Creates missing tables and columns. `IlpAppender` in `internal.store` implements it. |
| `CdbOptions` | How a database is opened: forced commits or timed ones, storage limit, files folder. A record that refuses negative numbers. |
| `CdbCancel` | The flag that asks one running statement to stop. |
| `CdbHealth` | A record of what a monitor asks: suspended tables, commits not yet applied, space, mapped files, logs cut at the open. `degraded()` says whether someone must act. |
| `CdbType` | The 11 column types with their SQL names, and questions the engine asks of a type, such as `isText()` and `isArray()`. |
| `CdbException` | Every failure: message, position in the SQL text, kind. |
| `CommitInDoubtException` | The one subclass of `CdbException`: a change that is written, while its durability is not confirmed. |
| `Timestamps` | Changes nanoseconds to microseconds and back, rounding down, and says what happens to a value that does not fit. |
| `Uuids` | A UUID as two `long` halves: text to halves and back, order, hash, NULL. |
| `CdbServe` | In the server module: `main` for a server process and for `--restore`; `CdbServe.Options` holds its parsed command line. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| change how a statement is planned, bound or planned again | `Cdb.planned` | `ColumnChangeRaceTest`, `StreamTest`, `ReadLagTest` |
| add a way to read a cell of a result | the accessors of `CdbResult`, with `getLong` as an example | `StreamTest`, `UuidTest` |
| change how rows are streamed | `CdbResult.stream`, `CdbResult.each` | `StreamTest`, `ResultOffsetTest` |
| add a kind of failure that callers must tell apart | `CdbException.Kind`, a factory and a question beside it; then `CdbServer` and `PgSession`, which turn kinds into status codes | `QueryMemoryLimitTest`, `ReadLagTest` |
| add a column type | `CdbType`; the compiler then shows you the switches without the new case | `UuidTest`, `TimestampNsTest` |
| add a server option | `CdbServe.parse`, `CdbServe.Options`, `CdbServe.open` | `DurableWriteTest` |
| change the restore | `CdbServe.restore`, `BackupRunner.restore` | `CdbServeRestoreTest` |

## Where next

- [cdb, inside your program](../cdb.md#23-inside-your-program): the same classes, from the user's side.
- [The package `internal.sql`](sql.md): the first step of `run`.
- [The package `internal.plan`](plan.md): what the second step gives to the third.
- [cdb internals](../modules/cdb.md): the path of a whole query, and of a write.
