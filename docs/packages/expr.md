# The package `internal.expr`

![The planner asks Signatures for types; the operators ask Functions to compile; one class per family does the work](../images/pkg-expr-map.svg)

**In one paragraph.** This package computes the expressions of a statement: `price * size > 100`, `upper(sym)`,
`doc ->> 'name'`. It *compiles* a bound expression into a `VectorFn`, an object that takes a page of rows and gives one
vector of answers. The planner calls it for the type a function returns and for what it may do with an expression. The
operators of `internal.exec` and the accumulators of `internal.agg` call it for the values. It reads the bound tree of
`internal.plan`, fills vectors of `internal.vector`, and leaves JSON text to `internal.json`.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| says which arguments a function takes and what type it returns | finding the columns a name means: `Binder` in `internal.planner` |
| compiles an expression and evaluates it a page at a time | choosing which pages: the operators of `internal.exec` |
| converts a value from one type to another | how each type is stored: [vector](vector.md) |
| compares values, NULL included, for `WHERE`, `ON`, `CASE` and `IN` | comparing keys of `GROUP BY` and `DISTINCT`: `Values` in [agg](agg.md) |
| tells which expressions may run on several threads, and which cannot fail | using the answer: `Executor` and `Pushdown` |
| names the types of aggregates and window functions | computing them: [agg](agg.md) and `WindowCursor` |
| the JSON functions as calls over vectors | parsing, paths and edits of JSON text: `internal.json` |

> **Learn: compile once, run often.** A recipe read aloud for every pancake makes slow breakfast. Better read it once,
> put the tools in order, and then cook a hundred. An expression is a recipe, and rows are the pancakes. cdb walks the
> expression once, when an operator starts, and looks up each function by name there. What is left runs over 1,024 rows
> per call, in a plain loop over arrays.

## 2. How it works

### 2.1 Before it runs: the types

While the planner binds a statement it calls `Signatures.returnType(function, types)`. A function of the
`ScalarFunctions` registry has its rule in its entry there, and an aggregate in its entry of `Aggregate`; operators,
`case` and `like` have theirs in `Signatures`. A call that makes no sense fails here, before a row is read, with a message that lists the types:

```
cannot apply function to argument types [function==, args=[LONG, UUID]]
```

`Signatures` also answers for the branches of a `CASE` and the sides of a `UNION` (`unify`), for a `CAST` (`castable`),
and for aggregates and window functions, though others compute those. `sum` shows why windows have a rule of their own:
over a LONG it returns LONG in a `GROUP BY` and DOUBLE in a window.

### 2.2 Compiling a tree into functions

![price times size over 100 as a tree of three VectorFns, and the vectors each gives for four rows](../images/pkg-expr-tree.svg)

`Functions.compile(expr, nowMicros)` looks at the node:

- A **column** becomes a function that returns the page's own vector. Nothing is copied.
- A **constant** becomes one vector, filled for 1,024 rows at compile time and returned for every page. A text constant
  is stored once, and all rows point at it.
- A **call** is looked up in `ScalarFunctions`. An entry says how many arguments the function takes and holds the
  factory that builds it. What is not in the registry is found by a `switch`: the operators, and forms with a syntax of
  their own such as `case`, `cast`, `like` and `json_any`.
- An **aggregate** or a **window call** is refused. Their operators compute them and pass the result on as a column.

The factory compiles the arguments first, so the whole tree is ready at the end. `eval(page)` then runs from the leaves
up: each function evaluates its arguments, loops over `page.size` rows and fills its own output vector.

That output vector is made once and filled again for the next page. So whoever wants to keep a value beyond the next
`eval` must copy it, and a compiled function belongs to one thread. Operators that work on frames compile the
expression again for each frame.

`nowMicros` is the statement's start. `now()` is therefore one constant for the whole statement.

### 2.3 NULL goes through

A NULL argument gives a NULL answer. The main exceptions are `coalesce`, `is null`, `is distinct from`, and `concat`,
which leaves a NULL out. `||` gives NULL.

A division by zero gives NULL. Arithmetic on LONGs and times fails on a result past the type's range, with an error
that names the operation and its operands. `Arithmetic` adds a page in one short loop that also gathers whether any
operand was NULL or large. Only such a page is computed again with a test on each row.

`and`, `or` and `not` know three values. `not` of NULL is NULL. `and` is false when one side is false, `or` is true when
one side is true, whatever the other is; otherwise a NULL on either side makes the answer NULL. `Logic` works on the two
bits of a BOOLEAN's byte ([vector](vector.md), 2.1). A filter, a join's `ON` and a `case` take a row only when the
condition is true.

A comparison with a NULL gives NULL, as the next section says. So `alarm != true` is NULL where `alarm` is NULL, and so
is `not alarm`.

`case`, `coalesce`, `and` and `or` evaluate every operand for the whole page and then pick one per row. When an operand
fails, as by a number past its range or a text that is no JSON, `LazyRows` computes the page again row by row and asks
only for what each row needs, from left to right. So a `case` protects a branch from an error in a row it does not
choose. A constant that cannot be read fails the statement wherever it stands, as it is read before the first row.

### 2.4 Comparing

![Six comparisons against NULL as a truth table, and sym = 'ETH' answered by comparing dictionary keys](../images/pkg-expr-compare.svg)

`Comparison` finds for each row an order, −1, 0 or 1, or a code for NULL, and a table turns it into true, false or NULL.
A NULL on either side makes the answer NULL. `is distinct from` and `is not distinct from` have tables without a NULL:
two NULLs are not distinct, a NULL and a value are. `between` is `>=` the first bound `and` `<=` the second, so bounds
in the wrong order hold nothing; `between symmetric` swaps them. The rules as SQL sees them are in [the SQL
guide](../cdb-sql.md#42-null-the-missing-value).

Most filters compare a column with a constant, and four shortcuts serve them:

- **A SYMBOL against a text.** `KeyedConstant` looks up the text's key in the column's dictionary, and the loop compares
  `int`s. It looks again only when a page brings another dictionary, or when the text was missing and the dictionary has
  grown.
- **`IN` over many numbers or times.** `LongSet` sorts the constants once and does one binary search per row.
- **`IN` over many UUIDs.** `UuidSet`, a hash table in one array, does one probe per row.
- **`IN` over 8 or more texts or DOUBLEs.** `TextSet` looks a `SYMBOL` row up by its key among the constants' keys, and
  any other row by its bytes in a hash table. `DoubleSet` does one binary search. A shorter list is compared constant
  by constant. Both ways give the same answer, NULL, NaN and −0.0 included.

JSON values are equal when they mean the same: `{"a":1,"b":2}` equals `{"b":2,"a":1}`. `JsonKeys` gives both the same
key text, and keys are compared.

### 2.5 Two types in one comparison

![The type two operands meet in: text gives way, DOUBLE or a time wins over LONG; and what happens to a text that cannot be read](../images/pkg-expr-types.svg)

When the two sides differ, `Cast.common` picks the type they meet in, and both are read as that type. Text gives way to
the other side. DOUBLE wins over a LONG, and a time wins over a LONG. Of the two time types the one in nanoseconds wins,
and two kinds of array meet as DOUBLE arrays. Other pairs, such as a DOUBLE and a time, are refused by `Signatures`
before they get here.

A text that cannot be read is treated in two ways, on purpose:

- `CAST(note AS UUID)` asks for a conversion. A note `'abc'` becomes NULL. Only a constant is refused:
  `Binder` asks `Cast.reads` before it plans `'abc'::UUID`, and the same for an array type and BINARY.
- `note = id` asks a question. If `'abc'` became NULL, the query would answer with rows missing and say nothing. So
  `Cast.operand` fails: `cannot read text as UUID [text=abc]`. A text compared with a time fails the same way.

`Cast.coerce` avoids work where it can. A TIMESTAMP and a LONG are both `long`s, so one is used as the other without a
copy. `Cast.exact` always gives a vector of the type asked for. A text of up to 18 digits, with or without a minus,
becomes a LONG straight from its bytes, without a `String`.

### 2.6 Functions by family

One class per family holds the loops. A few rules are worth knowing before you read them:

- **Texts** (`TextFns`, `Like`, `DateFormat`): a constant pattern or format is prepared once, at compile time.
  `like` looks for a cancel of the query after every 65,536 characters it compares, also within one text.
- **Times** (`TimeFns`): `date_trunc`, `dateadd` and the others work on `long`s through `Civil`, in UTC. A unit must be
  a constant.
- **Arrays** (`ArrayFns`): positions start at 1, and one outside the array gives NULL. `a + b` needs two arrays of one
  length and fails otherwise. `Folds` holds the rules for sums, averages and extremes. [agg](agg.md) uses it for
  averages and extremes, so `array_max` and `max` agree on what counts as a value and which one is larger.
- **Bytes** (`BinaryFns`): `encode` and `decode` take `'hex'` or `'base64'`. A text that is not in that form decodes to
  NULL. `concat` over BINARY joins bytes, and mixed with another type it is refused.
- **JSON** (`JsonFns`): a lookup such as `doc ->> 'name'` finds the value in the row's bytes without building a tree.
  `Utf8Span` points at those bytes. A text that is not of type JSON is checked whole first, as it may be no JSON.
  A chain such as `doc -> 'site' ->> 'name'` is compiled as one path of two steps, so the object in the middle is never
  copied out.
- **Generators** (`GeneratorFns`): `rnd_double` and its relatives give a new value per row, and `timestamp_sequence`
  counts the rows it has seen.

### 2.7 Subqueries

`x in (select …)` is a call named `in_query`. Before the operators are opened, `Executor` runs the subquery, and
`InSet.read` puts its values in a set, counted in the query's memory. The set takes the place of the subquery in the
expression, as a constant. More rows than the subquery limit are refused. A set is never changed once read, so all
threads share it, while each compiles its own `membership`.

A subquery that depends on the row around it, `each_query`, needs an operator to run it. This package lies below the
operators, so it only knows the interface `RowQuery`, and `EachRows` in `internal.exec` implements it.

### 2.8 Two promises the planner trusts

Every entry of the registry carries two flags. The planner believes them without checking:

| Flag | It promises | If it is wrongly true |
|---|---|---|
| `rowLocal` | the answer depends only on the row and the statement, not on other rows or on chance | the rows are split into frames, and a `timestamp_sequence` starts again in each |
| `cannotFail` | no row can make the function fail | a filter is moved below a join and fails on a row the query would never have reached |

Arithmetic on LONGs and timestamps counts as `cannotFail`, although it fails out of range. So an overflow may be raised
for a row that another condition would have dropped in a join or below it.

A wrongly false `cannotFail` costs only speed. A wrongly false `rowLocal` also has the function refused in a subquery
per row. `Functions.splittable` applies the first flag to a whole expression, and an aggregate counts as splittable,
because its operator merges the parts.

### 2.9 Threads and locks

| State | Guarded by |
|---|---|
| a `VectorFn` with its output vector, its `KeyedConstant`, its `JsonKeys` | nothing: one thread uses it, and each frame compiles its own |
| an `InSet` | nothing: it does not change once read |
| the registry in `ScalarFunctions` | nothing: a constant map |

There is no lock in this package.

### 2.10 What must stay true

- `eval` fills rows 0 to `page.size − 1` and no more is read.
- A vector from `eval` may be the page's own column or a constant. Nobody but the function that owns it writes to it.
- A comparison in `WHERE`, in `IN` with a list and in `IN` with a subquery gives the same answer for the same values.
- −0.0 and 0.0 are equal in a comparison and in `IN`. `GROUP BY` keeps them apart, by the rules of `Values`.
- Every name in the registry is listed for both flags in a test, so a new one cannot be forgotten.

## 3. The classes

| Class | Role |
|---|---|
| `Functions` | The entry: `compile`, and the questions `rowLocal`, `splittable` and `cannotFail`. |
| `VectorFn` | A compiled expression: `eval(page)` gives one vector. |
| `ScalarFunctions` | The registry of named functions. A nested `Definition` holds arity, type rule, factory and the two flags. |
| `Aggregate` | The aggregates: each entry holds the name, the type rule and when the aggregate can fail. |
| `Signatures` | The type rules: operators, window functions, casts, and the common type of branches. |
| `Cast` | Conversion between types: `exact`, `coerce`, `operand`, and `common`, the type two operands meet in. |
| `Comparison` | `=`, `!=`, `<`, `<=`, `>`, `>=`, `is distinct from`, `between` and `in` with a list, NULL included. |
| `Logic` | `and`, `or`, `not`, `is null`, `case`, `coalesce`. |
| `LazyRows` | Computes a page row by row after an error, asking only for the operands a row needs. |
| `OutOfRange` | The error of a result past the range of its type. |
| `Arithmetic` | `+ - * / %`, negation, `abs`, `round`, `floor`, `ceil`. |
| `Like` | `like` and `ilike`. |
| `TextFns` | `concat`, `substring`, `split_part`, `length`, `upper`, `lower`, `to_str` and their relatives. |
| `DateFormat` | A `to_str` format, prepared once. |
| `TimeFns` | `now`, `dateadd`, `datediff`, `date_trunc`, `timestamp_floor`, `hour`. |
| `ArrayFns` | Functions and arithmetic over arrays. |
| `BinaryFns` | `encode`, `decode`, `convert_from`, `convert_to`, the `\x` form, and `concat` over BINARY. |
| `Folds` | The rules for sums, averages and extremes of array functions. Aggregates share the last two. |
| `GeneratorFns` | Random values and `timestamp_sequence`. |
| `JsonFns` | The JSON operators and functions, over the readers and writers of `internal.json`. |
| `JsonKeys` | A JSON value's key: two values are equal exactly when their keys are. |
| `Utf8Span` | The bytes of one text value, pointed at row after row. |
| `InSet` | The values of an `IN` subquery as a set. |
| `UuidSet` | A hash set of UUIDs in one array of `long`s. |
| `RowQuery` | The interface of a subquery that runs once per row around it. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| add a function | an entry in `ScalarFunctions`, its loop in the class of its family | `FunctionsTest`, `ScalarFunctionsFlagsTest`, `FunctionsCannotFailTest` |
| change what types a function or operator takes | its `TypeRule` in `ScalarFunctions`, or `Signatures` for an operator | `SignaturesTest`, `SignaturesTextAndWindowValueTest` |
| change how two types are compared | `Cast.common`, `Cast.operand` | `TextConstantComparisonTest`, `TimestampNsCompareTest`, `SymbolEqualityTest` |
| make `IN` faster | `Comparison.in`, `InSet.membership` | `LongInListTest`, `ConstantInListTest`, `InSubqueryTest`, `InSubqueryDifferentialTest` |
| change arithmetic or its limits | `Arithmetic` | `FunctionsTest`, `OutOfRangeNumbersTest`, `FunctionsQuestDbParityTest` |
| change an array function | `ArrayFns`, and `Folds` where an aggregate shares the rule | `ArrayDifferentialTest` |
| change a JSON function | `JsonFns`, then `internal.json` for the text itself | `JsonSqlTest`, `JsonLambdaTest`, `JsonProjectTest` |

## Where next

- [vector](vector.md): the pages and vectors a function reads and fills.
- [agg](agg.md): what turns many rows into one.
- [SQL §14.6](../cdb-sql.md#146-functions): every function, as a user sees it.
- [ADR 0014](../adr/0014-cdb-json-type.md) and [ADR 0025](../adr/0025-cdb-uuid.md): how JSON and UUID compare, and why.
