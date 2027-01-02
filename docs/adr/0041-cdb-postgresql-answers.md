# 41. cdb answers as PostgreSQL does

| Date | Status | Decided by |
|---|---|---|
| 2027-01-01 | accepted | Miguel |

It replaces one line of [record 37](0037-cdb-null-boolean.md): that a comparison is never `NULL`.

## 1. Context

cdb speaks PostgreSQL's wire protocol and most of its SQL, so a statement is often written for one and run on the other.
1,418 statements were run on cdb and on PostgreSQL 18.6:

| Outcome | Statements |
|---|--:|
| The same answer | 434 |
| Another answer | 675 |
| Refused by cdb alone | 276 |
| Accepted by cdb alone | 33 |

An answer that differs without an error is the worst of these, since nobody sees it. Most came from a few rules: cdb took
`NULL` as equal to `NULL` and different from every value, sorted it first, let a sum of `LONG` values come round past the
range, and cut off the fraction of a `DOUBLE` cast to `LONG`.

## 2. Decision

PostgreSQL's answer is the right one. Where cdb keeps another, this record or the
[SQL guide](../cdb-sql.md) says so.

| # | Question | Decision |
|--:|---|---|
| 1 | `=` `!=` `<` `<=` `>` `>=` | `NULL` when an operand is `NULL`. So are `LIKE`, `ILIKE`, and `BETWEEN` unless the other bound already makes it false |
| 2 | `x IN (a, b, NULL)` | True when one is equal. Else `NULL` when `x` is `NULL` or the list holds a `NULL`, else false. An empty subquery gives false, also for a `NULL` `x`. `NOT IN` is its negation |
| 3 | `IS DISTINCT FROM`, `IS NOT DISTINCT FROM` | Never `NULL`. `NULL` is not distinct from `NULL` |
| 4 | `BETWEEN` with its bounds the wrong way round | Holds for nothing. `BETWEEN SYMMETRIC` swaps them |
| 5 | `LIKE ''` | Matches the empty text |
| 6 | A join key that is `NULL` | Matches nothing under `=`, and another `NULL` under `IS NOT DISTINCT FROM`. The keys of an `ASOF JOIN` go on matching `NULL` with `NULL` |
| 7 | The order of `NULL` | Larger than every value of every type: last ascending, first descending. `NULLS FIRST` and `NULLS LAST` choose. `GROUP BY`, `DISTINCT` and the set operations keep `NULL` as one value |
| 8 | `+` `-` `*`, negation and `abs` of a `LONG`, and sums of timestamps, past the range | An error, `value out of range for LONG [...]`, or with the timestamp's type. Only a row whose value is asked for can raise it, not one that a `CASE`, `COALESCE`, `AND` or `OR` has settled, left to right |
| 9 | Texts and `NULL` | <code>a &#124;&#124; NULL</code> is `NULL`, and so is `length(NULL)`. `concat` leaves a `NULL` out, as before |
| 10 | A `DOUBLE` made a `LONG`, and `round(x)` | Rounded, a tie to the even number. A number written in the statement rounds a tie away from zero, as PostgreSQL reads it as `numeric`, unless a cast or a parameter gives it the type `DOUBLE` |
| 11 | A cast of a text that is no number or boolean, and a division by zero | `NULL`, where PostgreSQL gives an error. These two differences stay |
| 12 | An aggregate with `OVER (ORDER BY …)` | Takes the rows that tie together, each gets the value after the last of them. No view has a window function, so none keeps the older way |
| 13 | `ts::DATE` | The day in UTC, at midnight, as a `TIMESTAMP`. A column declared `DATE` stays a `TIMESTAMP` with its time, as its stored values are |

**What exists already.** An upgrade changes the answers of queries, and not the rows that are stored:

| What | Decision |
|---|---|
| A materialised view made by 1.16.0 or earlier | Its query keeps the old rules. Its stored rows were computed by them, and those whose input is gone cannot be computed again. Under one set of rules for old rows and another for new ones, the view would contradict itself |
| How it keeps them | The planner writes the old meaning in today's operators: `a = b` becomes `a IS NOT DISTINCT FROM b`, and `a < b` becomes `coalesce(a < b, false)`. Where no operand can be `NULL` the plain operator stays |
| How the two are told apart | By the mark of record 37, `nullBooleans=true`, now for every view whose query the old rules would answer otherwise. A view without it is planned by the old rules |
| A generated column | No change. Its expression is one lookup in a document, without a comparison or a sum, and the log holds the computed values. A `LONG` column goes on giving `NULL` for a text with a blank or a `+` at an end, new columns too, as nothing tells them apart; a cast in a query reads such a text. A `DOUBLE` column goes on reading `1f`, which a cast does not, and one with a cast to `DATE` keeps the time of day |

**What an older cdb does.** A view with the mark has format 11, and a cdb that does not know the format stops its start
before it changes a file. A new view that both sets of rules answer alike has no mark and format 10, so 1.16.0 opens it.
Tables need no new format, as nothing that is stored changes.

## 3. Consequences

- `WHERE v != 5` no longer finds the rows where `v` is `NULL`, and `WHERE v = NULL` finds none.
  `v IS DISTINCT FROM 5` and `v IS NULL` find them.
- A sum that came round without a word is now an error, in a query that ran before too.
- A condition drops a row for `NULL` as for false. So in an old view's `WHERE`, `HAVING` and `ON` the planner takes the
  outer `coalesce` off again, and the view goes on skipping partitions and blocks by `=`, `<` and the like. A `!=` of a
  column that can be `NULL` is the exception: it reads more rows, for the same answer.
- A new view gets the mark when it compares a value that can be `NULL` outside a condition, below `NOT`, by `!=` or with
  another such value, and when it adds or multiplies `LONG` values. Each closes the data root to older releases. A
  condition such as `WHERE v > 5` drops a row for `NULL` as it did for false, so it alone gives no mark.
- On the PostgreSQL wire a number past its range has SQLSTATE `22003` and a time `22008`, as there.
  `CdbException.isOutOfRange()` and `isTimeOutOfRange()` tell it to an embedding program.
- An operator computes a page of rows at once. When one of them leaves its range, the operator hands on the rows before
  it and raises the error when the next row is asked for (`RangeStop`, and `RangedInput` in the operators that gather
  rows: a filter, a limit, the joins, `json_each`). So `LIMIT 1` answers when only a later row fails. A sort, a
  total, a window, `DISTINCT`, `UNION`, `EXCEPT` and `INTERSECT` fail for any row of their input.
- To move an old view to the new rules, drop it and create it again. That computes every row from what the tables still
  hold.

## 4. Alternatives not taken

| Alternative | Why not |
|---|---|
| The old rules as a switch for a session | One statement would have two answers, by who asks. Every test and every page would need both, and the switch could never go |
| A second set of operators in the engine, for old views | Each loop over rows would exist twice, for views that become fewer. The planner can say the old meaning with the operators there are |
| Computing the old views again at the upgrade | The rows of a view outlive those of its table. Where a TTL has dropped the input, the answer would be lost |
