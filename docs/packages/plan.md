# The package `internal.plan`

![The planner builds Plan and Bound; the executor, the function compiler and EXPLAIN read them](../images/pkg-plan-map.svg)

**In one paragraph.** This package is the language in which the planner tells the executor what to do. A `Plan` is a
tree of steps: scan this table, keep these rows, sort them. A `Bound` is an expression inside a step, with every name
replaced by a column's position and every type known. The package holds these two trees and two tools that read them:
`ColumnUse` finds which columns each scan must read, and `PlanText` prints a plan for `EXPLAIN`. `internal.planner`
builds the trees. `internal.exec` runs them, and `internal.expr` compiles the expressions. Nothing here opens a table.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| names every step the engine can do, 19 for queries and 18 for changes | choosing the steps: `Planner`, `SelectPlanner`, `Ddl` in `internal.planner` |
| carries all that a step needs, so that nobody looks at the SQL text again | names, types and the meaning of the text: `Binder` in `internal.planner` |
| says which columns each scan must read (`ColumnUse`) | reading them, and choosing threads: `Executor` and its cursors |
| prints a plan (`PlanText`) | the notes after `--` in `EXPLAIN`: `Executor.explain` |

> **Learn: a plan.** A recipe says "peel, cut, fry". You read it from the end to the start when you ask what you need:
> to fry, I need cut potatoes; to cut, I need peeled ones. A database plan is read the same way. Each step asks the
> step below it for its next rows, and the lowest step reads the table. The recipe can be written, printed and
> improved before anybody lights the stove.

## 2. How it works

### 2.1 Two trees

A `Plan` node is a record. It has the child it reads from, what it does with the rows, and `fields()`, the columns it
gives. `SELECT symbol, avg(price) … WHERE … GROUP BY symbol ORDER BY symbol LIMIT 10` becomes a chain of five:
`Limit`, `Sort`, `Aggregate`, `Filter`, `Scan`.

A `Bound` node is a part of an expression. There are five kinds:

| Kind | Example | Its text in `EXPLAIN` |
|---|---|---|
| `Column` | the fourth column of the child's rows | `$3` |
| `Constant` | a number, a text, a time, NULL | `1` |
| `Call` | a function, and every operator too: `>` is a call named `>` | `>($3, 1)` |
| `Agg` | an aggregate over many rows | `avg($2)` |
| `WindowCall` | a function with `OVER (…)` | the call with its groups and its order |

The most important rule of the package is what `$3` means. **It is a position in the output of the child, not in the
table.** The same column can be `$3` in a filter and `$0` above a projection. A join has two children, and the
positions run on: first the columns of the left one, then those of the right one.

Both types are sealed interfaces: the compiler knows every kind of node. A `switch` over them needs no default case.
So when you add a node, the build fails at every such `switch` that does not handle it yet.

### 2.2 The nodes of a query

| Nodes | What they do |
|---|---|
| `Scan`, `Source`, `FileScan` | the start of a chain: a table, a listing, files |
| `Filter`, `Project`, `JsonEach` | row by row: keep some, compute columns, one row per element of a JSON array |
| `Aggregate`, `SampleBy`, `LatestOn`, `Distinct` | many rows to one: per group, per stretch of time, the newest, the different ones |
| `Sort`, `Limit`, `Window` | order, a cut, and values that look at neighbour rows |
| `Join`, `AsOfJoin`, `SetOp` | two inputs: by a condition, by time, or one after the other |
| `ViewScan` | a materialised view: it holds the scan of the view's table, the plan of the view's query and the tables that query reads. `Executor` decides at the start of the read which part of the time comes from which |
| `Shared` | a `WITH` query that the statement reads more than once: one node with several parents, so the plan is no longer a tree there |
| `Explain` | a plan that is printed and not run |

`Scan` carries more than a table's name, because the cheapest row is one that is never read:

- a **time range** `[from, to)`, so that whole partitions are left out;
- **spans**, a `TimeRanges` inside that range, when the condition allows several stretches of time: the rows between
  them are not read. The condition stays in the `Filter`, so a scan without its spans answers the same;
- **terms**, simple comparisons such as `$3 > 1`, that the scan checks while it reads;
- `newestFirst`, to read from the end of the table.

A table scan drops exactly the rows its terms do not hold for, those with NULL too. So the planner takes a comparison
with a constant out of the `Filter`, and a condition on the designated timestamp that the range fully enforces. When the
scan enforces every condition, the `Filter` disappears. A term made from a computed value, such as `now()`, stays in the
`Filter` too, and so does every condition over a file or a materialised view.

A `Plan.SortKey` says where its NULLs come. `EXPLAIN` names the place only when it is not the usual one, which is last
ascending and first descending: `Sort [$0 NULLS FIRST]`, `Sort [$0 desc NULLS LAST]`.

### 2.3 The nodes of a change

`Plan.Change` is its own sealed family: `CreateTable`, `Insert`, `Update`, `Delete`, `Truncate`, `DropPartitions`,
`DropTable`, `AddColumns`, `DropColumn`, `RenameColumn`, `SetTtl`, `SetCompression`, `SetJsonSchema` and `Backup`, and
for materialised views `CreateView`, `DropView`, `SetRefresh` and `RefreshView`. A change answers no columns. The type alone tells `Cdb` whether a statement may be streamed and which method of the executor runs it.

`Insert` holds one source for each row of `VALUES`, or one query. With `REPLACE WHERE` it also holds the time ranges
it replaces, a `TimeRanges`: sorted, not touching, both ends included. `TimeRanges.holds` finds a time in them by
halves.

### 2.4 Which columns a scan reads

![Each node tells its child which columns it needs; the scan of trades reads four of its seven columns](../images/pkg-plan-columns.svg)

A column that nobody uses should not be read from the disk. `ColumnUse.analyse(plan)` walks from the root to the
scans. At the root every column is needed. Each node then turns "what my parent needs from me" into "what I need from
my child":

| Node | It asks its child for |
|---|---|
| `Filter`, `Sort`, `LatestOn` | what the parent needs, and the columns it looks at itself |
| `Project` | the columns its expressions read, all of them, used above or not |
| `Aggregate`, `SampleBy` | the columns of its keys and aggregates, `SampleBy` also its time; nothing of the parent |
| `Limit` | what the parent needs |
| `Shared` | what any of its parents needs |
| `Join`, `AsOfJoin` | what the parent and the condition need, split at the width of the left side |
| `Distinct`, `SetOp`, `Window` | everything |

The answer is one array of booleans per scan. The scan keeps its shape: position 3 stays position 3, and a column that
is not needed is left empty. So `ColumnUse` never has to change the plan. It tells scans apart by identity, not by
content, because a table joined to itself gives two scans that look the same.

### 2.5 A query inside a query

![An IN subquery is a plan inside a constant until the statement opens, and a set of values after that](../images/pkg-plan-subquery.svg)

`symbol IN (SELECT …)` is a call named `in_query`. Its second argument is a `Constant`, and the value of this constant
is a `Bound.Subquery`: a whole plan. Before the first row, `Executor.open` runs that plan once and puts a constant
with the set of values in its place. From then on the filter tests a value against a set and knows nothing of a query.
Records are not changed, so the executor builds a new node for this. A plan without subqueries stays the same object.

A subquery over the JSON of one row is a `Bound.EachQuery`, the constant argument of a call named `each_query`. Its
answer is different for every row, so no set can replace it. The executor puts an `EachRows` in its place. It answers
for a page of rows at a time, and it checks the statement's cancel.

### 2.6 The text of a plan

`PlanText.of(plan)` prints one line per node, each child two spaces further in. `EXPLAIN` passes a second argument, a
function that gives a note for a node, and prints it after `--`. The executor makes the notes: what runs in parallel,
which columns are read. This is a real answer:

```
Limit 0, 10 -- serial
  Sort [$0] -- serial
    Aggregate keys=[symbol:SYMBOL=$1] aggs=[avg(price):DOUBLE=avg($2)] -- parallel over frames
      Scan trades [0, 1, 2, 3, 4, 5, 6] [2026-01-03T00:00:00Z, +inf) terms [$3 > 1] -- reads [symbol, price], selects on [qty], frames on the pool
```

Read it from the bottom. The scan has all seven positions and opens three columns: two whose values it hands on, and
`qty`, which only chooses the rows. Its range enforces the time condition and its term the one on the quantity, `$3`, so
there is no `Filter`. The aggregate gives two columns, so in the sort above it `$0` is `symbol`.

A plan is also printed for a change, and is not run: `Update trades set $2=*($2, 2) where =($1, 'ETH')`. A file scan
prints at most 8 file names. An `EXPLAIN` of an `EXPLAIN` is allowed; each one is a level of nesting, and the parser
refuses a statement nested too deep.

### 2.7 Threads

Plans and expressions are records that nobody changes after the planner built them. Every thread of a query may read
them without a lock. `ColumnUse` is made and filled by the thread that opens the query, and only read afterwards.

### 2.8 What must stay true

- A column index is a position in the child's output. Put a node between two others, and the indexes above it must be
  computed again.
- `fields()` has one entry per column the node gives, in order. `ColumnUse` and the join take their widths from it.
- The terms of a scan never remove a row that the condition keeps. A condition that is in no `Filter` is enforced by
  the scan alone, so there the terms also leave no row that it drops.
- A node that reads a new column must say so in `ColumnUse.visit`. If it does not, the scan leaves the column empty
  and the query gives a wrong answer without an error.
- `ColumnUse` compares plans by identity. The executor therefore analyses the plan it runs, after the subqueries were
  replaced, and not the one from the planner.

## 3. The classes

| Class | Role |
|---|---|
| `Plan` | The steps of a statement, one record each. `Plan.Change` is the family of statements that change the store. Small helpers live inside: `Plan.ScanTerm`, `Plan.SortKey`, `Plan.AsOfKey`, `Plan.TimeRanges`. |
| `Bound` | An expression with positions and types: `Bound.Column`, `Bound.Constant`, `Bound.Call`, `Bound.Agg`, `Bound.WindowCall`; and the two kinds of query a constant can hold, `Bound.Subquery` and `Bound.EachQuery`. |
| `ColumnUse` | One walk from the root to the scans: which columns of each scan are read, and which outputs of an ASOF join are used. |
| `PlanText` | A plan or an expression as text, with an optional note per node. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| add a step | a record in `Plan`; the compiler then leads you to `ColumnUse.visit`, `PlanText` and `Executor` | `PlannerTest`, `ExecutorExplainTest` |
| let a scan skip more | `Plan.ScanTerm`, and the planner that makes the terms | `ScanTermsTest`, `ScanTermKeptTest`, `ScanDifferentialTest` |
| read fewer columns | `ColumnUse.visit` | `CdbExplainTest`, `JoinPushdownTest` |
| change what `EXPLAIN` prints | `PlanText` for the node, `Executor.explain` for the note | `ExecutorExplainTest`, `CdbExplainTest` |
| change how an `IN` subquery is carried | `Bound.Subquery`, `Subqueries` in `internal.exec` | `BinderInSubqueryTest`, `InSubqueryTest` |
| add a kind of change | a record in `Plan.Change`, then `Executor.execute` | `DestructivePlanTest`, `AlterTest` |

## Where next

- [The package `internal.sql`](sql.md): the tree before names and types are known.
- [cdb SQL, EXPLAIN](../cdb-sql.md#132-explain-see-the-plan): how to read a plan as a user.
- [cdb internals](../modules/cdb.md): how the executor runs these nodes.
- [The package `internal.exec.pool`](exec-pool.md): what "per frame on the pool" means.
