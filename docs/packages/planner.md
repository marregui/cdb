# The package `internal.planner`

![Planner takes a statement's syntax tree from Cdb and answers a plan, with the classes that help it](../images/pkg-planner-map.svg)

**In one paragraph.** This package turns a parsed statement into a plan. The parser knows only the words of a
statement; the planner knows the tables, so it resolves names to column numbers, works out types, refuses what cannot
run, and decides what each table scan has to read. `Cdb` calls it once per statement, with the table definitions and
one value of `now()`. It answers a `Plan` of `internal.plan`, a tree of nodes that `internal.exec` runs. It uses
`internal.expr` for the types of functions and `internal.json` for paths, schemas and the compiled rules of lambdas.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| resolves every name to a column number, and every expression to a typed `Bound` | reading the SQL text into an `Ast`: `Parser` in `internal.sql` |
| builds the tree of plan nodes for a query, in the order the clauses mean | running the tree: `Executor` in `internal.exec` |
| checks a changing statement against the table's definition | making the change: `internal.store` |
| narrows a scan: a time range, simple tests on columns, the direction | skipping partitions and blocks with them: the scan in `internal.exec` and `internal.store` |
| knows which names can be called where: aggregates, windows, lambdas | what a function returns and computes: `Signatures` and the functions of `internal.expr` |
| opens the files of `read_parquet` and `read_csv` to learn their columns | reading their rows: `internal.catalog` and the Parquet module |

> **Learn: a plan.** To bake a cake you first read the recipe, look in the cupboard, and write down the steps: "take the
> flour from the second shelf, weigh it, mix it". The list is not a cake, but everything that can be known beforehand
> is settled in it. If there are no eggs you find out now, not with your hands in the bowl. Whoever bakes only follows
> the steps. cdb's planner writes that list: a statement with a wrong column name or type fails before a row is read.

## 2. How it works

### 2.1 One statement

`Cdb` calls one of three methods of `Planner`:

- `planned` for a statement that will run. It answers the plan, and the position of the designated timestamp in the
  output, or -1.
- `describe` for the names and types of a statement's columns alone. While parameters still have no value, nothing is
  moved into scans and `LIMIT` is not looked at. A changing statement has no columns.
- `plan` for the tree itself, which `EXPLAIN` prints.

`Planner.plan` looks at the kind of statement. `Planner` plans queries, `INSERT`, `UPDATE`, `DELETE` and `SHOW`
itself. The statements that define tables, and `BACKUP`, go to `Ddl`, those of materialised views to `ViewPlanner`.
`EXPLAIN` plans the statement inside and wraps it.

The tables come in as a function from a name to a `TableDef`. `Cdb` reads the definitions once for a statement. When a
column is changed by another connection between the plan and the run, `Cdb` plans the statement again, up to eight times
(`PLAN_ATTEMPTS`). `now()` keeps its first value through all attempts.

> **Learn: a tree of operations.** Think of an office where each desk does one thing: one fetches files, the next throws
> out those that do not matter, the next counts what is left. Each desk asks only the desk before it for more. A plan is
> such a row of desks, and it is called a tree because a join asks two desks at once. In cdb a `Scan` sits at the
> bottom, and the node at the top hands out the answer.

### 2.2 FROM: what a query reads

`Planner.from` answers a `Rel`: a plan, and the names under which its columns can be used. A `Rel` is what every later
step looks names up in. `Rel.find` ignores case and refuses a name that two columns share.

| In FROM | What `from` makes |
|---|---|
| the name of a `WITH` query | that query, planned at its first use; every use has the same plan |
| a table | a `Scan` of every column and all of time; the `WHERE` narrows it later |
| a materialised view | a `ViewScan`: the `Scan` of its table beside the plan of its query. A time range in the `WHERE` narrows both |
| a subquery | the plan of the subquery |
| `json_each(…)` | a `JsonEach` node: one row per element or member |
| `read_parquet`, `read_csv` | a `FileScan`, by `FileSources` |
| `information_schema.columns`, a table function | a `Source`, whose rows the catalog makes |
| a join | a `Join` or an `AsOfJoin` over two such inputs |

A `WITH` query sees the ones before it and never itself. When the whole query is planned, `Sharing` looks for the plans
of `WITH` queries that it still holds more than once, and puts each under a `Shared` node, which runs once. A use whose
own filter moved into the query has a plan of its own by then and stays apart. So does a query that only scans, filters
and projects, and one that calls a function such as `rnd_double()`. An `IN` subquery is a whole query here: a `WITH`
query is shared inside it, not between it and the query around it.

A join puts the columns of the right after those of the left. The designated timestamp of the left stays the result's.
An `ASOF` join needs more: a designated timestamp on both sides, in ascending order, and keys that are equalities of
one column from each side. It refuses anything else.

`FileSources` opens every file while planning, because only the file knows its columns. All files must have the same
ones. The timestamp column counts as designated only when the files, in name order, form one ascending table.

### 2.3 The clauses of a SELECT

![Six stages of one SELECT, from the Scan at the bottom to the Limit at the root, with the method that makes each](../images/pkg-planner-select.svg)

`SelectPlanner` takes the clauses in the order they mean, which is not the order they are written: `FROM`, `WHERE`,
`LATEST ON`, `GROUP BY` or `SAMPLE BY` or the window functions, `HAVING`, the `SELECT` list, `DISTINCT`, `ORDER BY`,
`LIMIT`. Each one wraps the plan so far in one more node, and some leave none:

- **LATEST ON** by the designated timestamp turns a scan beneath it around, newest rows first.
- **GROUP BY** computes the keys and then every different aggregate of the whole statement, those of `HAVING` and
  `ORDER BY` included, once each. A `SELECT` list with an aggregate and plain columns groups by the plain columns.
- **The SELECT list** makes a `Project`. It makes none when the columns are already the right ones, and it only renames
  the columns of an aggregate directly beneath.
- **ORDER BY** takes an output name, a position, or an expression. An expression that is not in the output is computed
  as a hidden column `$order<n>`, and one more `Project` drops it after the sort.
- **ORDER BY ts DESC** on a plain scan needs no sort: the scan reads backwards.
- **LIMIT** tells the `Sort` beneath how many rows will be read, so the sort need not keep the others. A negative limit
  means the last rows.

Window functions beside aggregates in one `SELECT` are refused, and so is `HAVING` without a group.

### 2.4 An expression becomes a `Bound`

`Binder` walks an expression of the `Ast` and answers a `Bound`: columns by number, constants by value, calls with a
return type. It works over one `Rel`. What it settles:

- **Types.** `Signatures` answers the return type of a call or refuses the argument types, and the binder adds the
  position in the SQL. A bare `NULL` takes the type its place asks for.
- **Texts that stand for something else.** `ts >= '2026-12-14'` compares a timestamp with a text. The binder turns
  the text into a timestamp here, once, and not for each row. The same holds for numbers, UUIDs, arrays and JSON.
  `Times` reads the timestamps.
- **IN with an interval.** A timestamp `IN '2026-12'` becomes a range from the first to the last moment of the month.
- **What may stand where.** An aggregate in a `WHERE`, or a window function in an argument, is refused.
- **Lambdas.** The parser has compiled the rule of `json_any(tags, t => t = 'x')` into a `JsonPredicate` of
  `internal.json`. The binder binds the array and the columns the rule reads.

A subquery in `IN (SELECT …)` is planned with the planner and becomes the call `in_query`, which holds a whole plan.
It cannot use a column of the statement around it; the binder notices such a name and says so.

### 2.5 Above a GROUP BY

![A key and an aggregate are found by their text among the aggregate's columns; the binder does the rest](../images/pkg-planner-group.svg)

After a `GROUP BY` the rows of the table are gone. Only the keys and the aggregates are left, so `price` means nothing
any more, while `avg(price)` is column 1. The expressions above are bound with a *hook*: a function that the binder asks
first, at every node of the expression. `SelectPlanner.aggregate` makes it from two maps, from the text of a key or an
aggregate to its column.

The text is the canonical one of `Names.text`: identifiers in lower case and in double quotes, always the same spaces.
`AVG( price )` and `avg(price)` give the same text, so they are one aggregate, computed once. The quotes keep a column
named `"x + 1"` apart from the sum `x + 1`. They are not in the names a user sees. A column that is neither a key nor inside an
aggregate is refused with "cannot select column outside GROUP BY".

Window functions use the same way: the `Window` node adds a column for each, and a hook finds it by its text.

### 2.6 Moving the WHERE down

![Three terms of a WHERE over a join: one stays above it, one narrows the left scan's time, one becomes a test of the right scan](../images/pkg-planner-where.svg)

A row that will be dropped costs least when it is never read. `Pushdown.filter` cuts the condition at its `AND`s into
*terms* and puts each as low as it can run:

1. **Over a scan**, `Pruning.narrow` turns bounds on the designated timestamp into the scan's time range. The scan then
   skips whole partitions. This happens even when no other term can move. A term that allows several stretches of time,
   `ts < a OR ts >= b` or `ts IN (…)`, gives the scan a list of *spans* inside that range (`Pruning.spans`), and the
   scan reads the rows of those only. The term stays in the filter. Above 64 spans the scan keeps the range from the
   first to the last. No term may be one that can fail on a row, as for the scan terms below.
2. **Over a scan**, `ScanTerms.of` turns comparisons of a column with a constant into *scan terms*, which the scan
   tests against the lowest and highest value of a block, or against its stored texts.
3. **Over a join**, a term that reads only the left side goes to the left. One that reads only the right goes to the
   right, except in a left join, where a left row without a partner must still appear.
4. **Over `json_each` and an `ASOF` join**, only terms on the left input move.

Over a table scan, the filter keeps each term the scan cannot decide exactly. Three kinds can leave it:

- **A bound on the designated timestamp that the range holds exactly** (`Pruning.held`): a comparison other than `!=`,
  or a `BETWEEN`, with constants of the column's own type.
- **A comparison of a column with a constant, or a `BETWEEN` with two**, that became scan terms (`ScanTerms.exact`).
  The column can be a `LONG`, a `DOUBLE` or a time; a text only with `=` and `!=`, a `UUID` only with `=`. A
  `TIMESTAMP` constant must meet a `TIMESTAMP` column: in the unit of another type it may be past the range.
- **A `SYMBOL IN` with a single non-NULL text constant** that can use the same equality test.

Any other bound on the timestamp narrows the range where it can and stays in the filter too. Such a bound is a computed
value, as in `ts < now()`, a constant of another type, or one of the last two instants a timestamp can hold. A range
that should end there gets the open end, `Long.MAX_VALUE`, which lets the last instant in. The whole condition stays
when one of its terms can fail, and over a view or a file.

A LONG column ordered against a DOUBLE constant gets a whole number as its scan bound where rounding is safe, below
2^53. The same values pass both, so that comparison leaves the filter as well.

> **Learn: why a term must be safe to move.** A guard at the door checks tickets, and a second one inside checks bags.
> If you swap them, other people reach each guard. Nobody minds, unless a check can end the show: a guard who
> shouts "fire" at a strange bag now meets a bag that the ticket check would have turned away. In cdb, comparing a
> text column with a time ends the whole query at a text that is no time. cdb therefore moves a term only when it
> cannot fail.

`Pushdown.safe` decides that for a term. It judges a comparison, `between` and `in` by the types of their operands, asks
`Functions.cannotFail` about every other call, and takes a call unknown there for one that can fail. Over `json_each`
and an `ASOF` join each term is judged alone. For scan terms and for a join, one term that can fail keeps the whole
condition where it is. A join is stricter still: `Pushdown.cannotFail` also looks at the plan beneath it, and nothing
moves when something there can fail. The one exception is a side that is read whatever the term leaves: its group limit
and its `sum` of LONGs then fail or not all the same.

### 2.7 A subquery for each row

![A subquery over json_each becomes one call: its arguments are the plan and the values captured from the outer row](../images/pkg-planner-each.svg)

`(SELECT sum(i.qty) FROM json_each(doc->'items') AS i)` computes one value from the document of each row. This is the
one kind of subquery that may read columns of the row around it. `EachQueryBinder` binds it to the call `each_query`:

1. It collects the outer columns that the subquery names, the *captures*, and passes them as arguments.
2. It builds a small plan over a `Source` called `each_rows`: a row number, the captures, and then the `JsonEach` and
   `Filter` nodes. So the subquery runs over a whole page of outer rows at once, not once per row.
3. It adds the aggregates, and the expression that makes the answer out of them.

It needs at least one aggregate, so that there is one value per row. It refuses clauses that have no meaning for one
value, sources other than `json_each`, and functions that make a new value at each call.

### 2.8 Statements that change something

- **INSERT** becomes one source plan for each row of `VALUES`, or the plan of its query, with the columns cast to the
  table's types. It needs the designated timestamp and refuses a generated column.
- **INSERT … REPLACE WHERE** turns the condition into time ranges with `Pruning.ranges`. A condition that is not made
  of time ranges alone is refused. The ranges are in order and apart after each `AND` and `OR`, so there are never
  more of them than the condition has bounds, plus one.
- **UPDATE** refuses to set the designated timestamp, a key of deduplication or a generated column: the place of the
  row, or the value, depends on them.
- **CREATE and ALTER** are checked by `Ddl` as far as the definition allows: types, keys, partitions, time to live. A
  JSON schema is compiled here, and `GeneratedColumn` reduces the expression of a generated column to a source column
  and a path.
- **CREATE MATERIALIZED VIEW** plans its query, and `ViewPlanner` walks that plan to find what one changed row can reach.
  It looks for the time bucket and follows the designated timestamp of each table up to it. Where that works, the table
  is `EXACT` or `BOUNDED`; where it does not, the statement is refused with the reason, or made `FULL` if it says
  `FULL REFRESH`. The output columns of the query become the columns of the view's table.
- **DROP PARTITION WHERE** uses `Pruning.exact`, which answers nothing unless the condition is exactly a time range. A
  range that is too wide is right for a scan with the condition still in the filter above it, and wrong for a deletion.

### 2.9 Threads and locks

The package starts no thread and has no lock. A `Planner` is made for one statement and used by the thread that runs
it. The plan it answers does not change afterwards, so the frames of a query can read it from many threads.

| State | Guarded by |
|---|---|
| the table definitions | read once by `Cdb` before planning, and checked again as the readers are taken |
| the scope around an `IN` subquery | `Binder.OUTER`, a `ScopedValue` bound for the call that plans it |

### 2.10 What must stay true

- Moving a term never changes an answer or an error. `Planner.Mode.PLAIN` plans without scan terms, without reading
  backwards and without shared queries, and tests compare the two. One error may go: that of a sum or product past the
  range, for a row that another term of the same `WHERE` drops first.
- A time range is never too narrow for a scan: nothing brings back a row that was not read. It may be too wide only for
  a condition that is still in the filter above, which drops the extra rows. Where the filter left a condition out, the
  range alone decides it, so a later step may narrow that range and never widen it. A scan's spans may be left out
  anywhere, since their condition is always in the filter; an empty list of them is a scan of no row.
- The canonical text of two expressions is the same only when they mean the same, since equal texts share one column.
- A refusal that comes from the text carries its position wherever the syntax tree has one, so a user sees where.
- `now()` has one value in a statement. With two, a time range and the filter above it could disagree.
- All select lists, keys and joins of a statement together have a limit of columns (`Planner.MAX_COLUMNS`), so a small
  statement cannot ask for a huge plan.

## 3. The classes

| Class | Role |
|---|---|
| `Planner` | The only door of the package. Picks the way for each statement; plans `FROM`, joins, `UNION`, `WITH`, `LIMIT`, `INSERT`, `UPDATE`, `DELETE`, `SHOW`. `Planner.Planned` is a plan with its timestamp column, `Planner.Mode` says whether to run, describe, or plan without shortcuts. |
| `SelectPlanner` | One `SELECT`, clause by clause. Owns grouping, windows, the select list, `DISTINCT` and the order. |
| `Binder` | One expression to a typed `Bound` over the columns of a `Rel`. Everything about types, constants and what may be called where. |
| `EachQueryBinder` | The subquery over `json_each` that reads its outer row, to one `each_query` call. |
| `Rel` | A plan with the names of its columns: lookup, `*`, qualifiers. Holds no planning decision. |
| `Names` | Expressions back to text: the name of an output column, and the canonical text that tells whether two are the same. |
| `Sharing` | Finds the `WITH` queries a finished plan holds more than once and marks them to run once. |
| `Pushdown` | Decides where each `AND` term of a `WHERE` runs, and whether it is safe to move. |
| `Pruning` | A condition on the designated timestamp to time ranges: wide enough for a scan, exact for a deletion. Finds the spans of an `OR` or an `IN` list. Tells which conditions a scan's range holds exactly, so that the filter can leave them out. Computes constant times. |
| `ScanTerms` | A comparison of a column with a constant to a test the scan does by itself. |
| `Times` | Timestamp texts, intervals such as `2026-12`, `dateadd` and times to live. Knows no plan. |
| `Ddl` | The statements that define: `CREATE`, `ALTER`, `DROP`, `TRUNCATE`, `BACKUP`. Checks them against the definition. |
| `ViewPlanner` | The statements of materialised views: which queries can be one, and how a changed row maps to buckets. |
| `NullAsFalse` | The rules of the releases up to 1.16 for `NULL`, for the query of a view that one of them made. `ViewPlanner` binds it; `Binder` and `Rel` ask it. |
| `GeneratedColumn` | The expression of a generated column to its source column and JSON path. |
| `FileSources` | `read_parquet` and `read_csv`: arguments, the list of files, one schema for all. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| plan a new statement | `Planner.plan`; for one that defines, a method in `Ddl` | `PlannerTest`, `DestructivePlanTest` |
| add a clause to `SELECT` | `SelectPlanner.plan`, at the place where the clause has its meaning | `PlannerTest` |
| let a function take a new type | `Signatures` in `internal.expr`; `Binder.call` for texts that convert | `SignaturesTest`, `BinderQuestDbParityTest` |
| let a comparison skip blocks | `ScanTerms.of` | `ScanTermsTest`, `ScanDifferentialTest`: the same answer with and without |
| move more terms below a join | `Pushdown.join`, `Pushdown.safe`, `Pushdown.cannotFail` | `JoinPushdownTest`, `JoinPushdownErrorTest`, `CannotFailTest` |
| share more, or fewer, `WITH` queries | `Sharing.isWorth`, `Sharing.repeats` | `SharedWithTest` |
| recognise a new way to write a time range | `Pruning.narrow`; `Pruning.held` if the filter can leave it out; `Pruning.exact` if a deletion or an `OR` may use it | `PlannerTest`, `ScanSpansTest`, `ScanDifferentialTest`, `DestructivePlanTest`, `ReplaceWhereTest` |
| read a new timestamp format | `Times.parse` | `TimesTest` |
| allow more in a subquery per row | `EachQueryBinder.supported` | `JsonSubqueryTest` |
| allow another expression in a generated column | `GeneratedColumn.lookup` | `GeneratedColumnDdlTest`, `GeneratedColumnTest` |
| change what a table definition may say | `Ddl.createTable`, `Ddl.alterTable` | `DdlTtlTest`, `GeneratedColumnDdlTest` |
| let another query be a materialised view | `ViewPlanner` | `ViewMappingTest`, `ViewExplainTest` |

## Where next

- [cdb internals](../modules/cdb.md#3-how-a-query-runs): the path of a whole query, before and after the plan.
- [The package `internal.json`](json.md): the paths, schemas and lambdas a statement uses.
- [The package `internal.exec.pool`](exec-pool.md): how a plan's scans use several cores.
- [cdb SQL](../cdb-sql.md): every statement as a user writes it.
- [ADR 0029](../adr/0029-cdb-replace-where.md): why `REPLACE WHERE` takes time ranges only.
- [ADR 0035](../adr/0035-cdb-materialised-views.md): why some queries are refused as a view.
