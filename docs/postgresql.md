# cdb and PostgreSQL

![Three readings meet the condition v is not 5: 7 is kept, 5 is dropped, and the missing one is unknown and dropped too, in cdb as in PostgreSQL](images/postgresql-null.svg)

## In one paragraph

A query that both cdb and PostgreSQL run gives the same rows in both, but for the differences found so far, which are on
this page. Since 1.17.0 that holds for `NULL` in a condition, for the order of `NULL`, for rounding and for numbers past
their range. Each build compares cdb with answers of PostgreSQL 18.6, and every difference it meets is on a list in the
repository. How to connect a PostgreSQL client is in [the wire guide](cdb.md#33-the-postgresql-wire). What changed for
queries written before 1.17.0 is in [Upgrading cdb](upgrading.md#33-query-answers-that-change-at-1170).

## 1. What is the same

| Topic | The rule in both | In full |
|---|---|---|
| A comparison with `NULL` | is `NULL`; `WHERE`, `HAVING` and `ON` keep a row only when the condition is true | [cdb SQL §4.2](cdb-sql.md#42-null-the-missing-value) |
| `IS DISTINCT FROM`, `IS TRUE`, `IS UNKNOWN` | answer true or false, never `NULL` | [§4.2](cdb-sql.md#42-null-the-missing-value) |
| `IN` and `NOT IN` with a `NULL` in the list | true when one is equal, else `NULL` | [§4.2](cdb-sql.md#42-null-the-missing-value) |
| `BETWEEN` | finds nothing with the larger bound first; `BETWEEN SYMMETRIC` takes either order | [§4](cdb-sql.md#4-where-choose-rows) |
| A join on `=` | a key that is `NULL` has no partner | [§7](cdb-sql.md#7-join-read-two-tables-at-once) |
| Order | `NULL` after every value, first with `DESC`; `NULLS FIRST` and `NULLS LAST` choose | [§5](cdb-sql.md#5-order-by-and-limit-sort-and-cut) |
| `LIMIT`, `OFFSET`, `LIMIT ALL` | the same rows; a row past the limit raises no error | [§5](cdb-sql.md#5-order-by-and-limit-sort-and-cut) |
| `GROUP BY`, `DISTINCT`, `UNION` | all `NULL`s are one value | [§6](cdb-sql.md#6-aggregates-and-group-by-fold-many-rows-into-one) |
| `\|\|`, `concat`, `length` | `\|\|` with a `NULL` is `NULL`, `concat` leaves it out, `length(NULL)` is `NULL` | [§4.2](cdb-sql.md#42-null-the-missing-value) |
| Whole numbers | `7 / 2` is 3, `-7 % 3` is -1, and a result past the range is an error | [§14.5](cdb-sql.md#145-operators) |
| A `DOUBLE` made a whole number | rounds, halfway to the even number: `2.5::DOUBLE::BIGINT` is 2, and so is a parameter sent as a double. A number written in the statement without that type rounds away from zero: `2.5::BIGINT` is 3 | [§14.4](cdb-sql.md#144-types-and-casts) |
| Text read as a `BOOLEAN` | `yes`, `on`, `t`, `1` and their opposites | [§14.4](cdb-sql.md#144-types-and-casts) |
| Rows that tie in the order of a window | are added together: `sum(v) OVER (ORDER BY day)` gives all rows of a day the total after the last of them | [§9](cdb-sql.md#9-window-functions-compute-without-folding) |
| Type names | `BIGINT`, `INTEGER`, `DOUBLE PRECISION`, `TEXT` and more stand for a cdb type | [types §5](types.md#5-other-names-for-the-types) |

These statements run in both and give the same rows:

```sql
CREATE TABLE readings (sensor VARCHAR, v BIGINT);
INSERT INTO readings VALUES ('a', 5), ('b', 7), ('c', NULL);
SELECT sensor, v != 5 AS other, v IN (5, NULL) AS listed, v::VARCHAR || ' rpm' AS label
FROM readings ORDER BY v DESC;
```

```text
sensor  other  listed  label
c       NULL   NULL    NULL
b       true   NULL    7 rpm
a       false  true    5 rpm
```

## 2. What differs, and why

These differences are meant to stay.

| What | cdb | PostgreSQL | Why |
|---|---|---|---|
| Division by zero: `1 / 0`, `1 % 0`, `1.0 / 0` | `NULL` | an error | one bad reading must not stop a report over millions of rows |
| A cast of a text that is no number, time or `BOOLEAN`: `'abc'::BIGINT` | `NULL`; a time written in the statement itself, `'abc'::TIMESTAMP`, is an error here too | an error | the same |
| A cast of a number past the range: `1e19::BIGINT` | `NULL` | an error | the same |
| NaN | is `NULL`, and so are the texts `NaN`, `inf` and `infinity` in a cast; `Infinity` and `-Infinity`, written exactly so, give infinity | values of their own | it is how a missing `DOUBLE` is [stored](types.md#3-null-how-each-type-keeps-a-missing-value) |
| The smallest whole number, -9223372036854775808 | written in a statement it is `NULL`; computed, it is out of range | a value | it is how a missing `LONG` is stored |
| Keys of an [`ASOF JOIN`](cdb-sql.md#71-asof-join-the-state-at-each-rows-time) | `NULL` matches `NULL` | has no such join | a row without a key finds the last row without one |
| `sum` of a `LONG` | a `LONG`; past the range it is an error | a `numeric` | cdb has no `numeric`. So `sum(v) / count(*)` is a whole division: write `sum(v)::DOUBLE / count(*)`, or `avg(v)` |
| `sum` of a `LONG` over a [window](cdb-sql.md#9-window-functions-compute-without-folding) | a `DOUBLE` | a `numeric` | cdb has no `numeric`. A total that leaves the range of a `LONG`, on its way too, is an error: write `sum(v::DOUBLE)` |
| Which rows can raise an error past the range, in `SELECT x FROM (SELECT id, v * 2 AS x FROM t) q WHERE id = 1` | every row of the subquery, also when `x` is not used | the rows the filter keeps | cdb computes the columns of a subquery before the filter around it |
| The same under a `LIMIT`, for a window: `SELECT x, row_number() OVER (ORDER BY id) FROM (SELECT id, v * 2 AS x FROM t) q LIMIT 2` | every row of the subquery | the rows that are returned | a [window](cdb-sql.md#9-window-functions-compute-without-folding) reads all its rows first, as a sort does. Put the `LIMIT` in the subquery |
| The same in a join on a key and a span of time: `ON b.k = a.k AND b.ts BETWEEN a.ts - a.v * 2 AND a.ts` | every row of `a` can, also one whose key `b` has not | only the rows whose keys match | the span is computed for a whole page of `a`, before its keys are looked up |
| The same for a client that fetches a few rows at a time over the PostgreSQL protocol | every row of the query, at the first fetch | the rows fetched so far | cdb computes the whole answer, then hands it out in parts. Use a `LIMIT` |
| The same in `a IN (b, c * 2)` and `a BETWEEN b AND c * 2` | `c * 2` is computed for every row | only where `b` has not settled the answer | the list is read whole. `CASE`, `COALESCE`, `AND` and `OR` do stop early, unless the part behind them calls a `rnd_` function |
| The same for two conditions joined by `AND` in `WHERE` | from left to right, but a bound on the designated timestamp, and a test of one `SYMBOL` column of a table, can run first | in an order PostgreSQL chooses | they are the cheapest. Use `CASE` where the order matters |
| `ts2 - ts1`, `ts + 1000000` | a `LONG` of microseconds, and the time one second later | an `interval`; an error | cdb has no `interval`; [time functions](cdb-sql.md#103-time-functions) take units |
| A time as text: `ts::VARCHAR` | `2026-06-01T06:00:00.000000Z` | `2026-06-01 06:00:00` | the text says it is UTC |
| A `DOUBLE` as text: `2.0::DOUBLE::VARCHAR` | `2.0` | `2` | the text says it is a `DOUBLE` |
| `DATE` | `ts::DATE` is the day `ts` falls on in UTC, as a `TIMESTAMP` at midnight; a column declared `DATE` is a `TIMESTAMP` and keeps the time of day. A text with a time and a zone gives its day in UTC, not the one it names, and a parameter beside the day of a subquery's column needs its own cast, `$1::DATE` | a type of its own | cdb has no type for a day |
| A `LONG` beside a number with a decimal point: `v = 9007199254740992.0`, and `0.1 + 0.2 = 0.3` | compared as `DOUBLE`, so close numbers can be equal, and the sum is not `0.3` | compared as `numeric` | cdb has no `numeric`. Write the whole number without the point |
| A `DOUBLE` past its range: `1e308::DOUBLE * 10` | infinity | an error | infinity is a [value](types.md#12-ranges) |
| A number with a fraction from a subquery or an aggregate: `SELECT x::BIGINT FROM (SELECT 2.5 AS x) q` | 2, as a `DOUBLE` | 3, as a `numeric` | cdb has no `numeric`, so a column is a `DOUBLE` |
| A text in another notation: `'0x10'::BIGINT` | `NULL` | 16 | a text is read as decimal digits. In a statement `0x10`, `0o20` and `0b10000` are 16 in both |
| Characters past the 65,536 of the first plane, such as 😀 | count as two: `length('😀')` is 2, `LIKE '_'` does not match one, and they sort before some others | count as one | cdb keeps a text in units of 16 bits |
| `lower('İ')` | `i` | `İ` | cdb changes each letter by itself, by Unicode's table of single letters, so a text never grows. PostgreSQL's answer depends on the locale of its database |
| `concat(true)` | `true` | `t` | the text of a `BOOLEAN` is the word |
| A chain of comparisons: `1 < 2 = true` | is read from left to right | an error | no answer is wrong |
| A [generated](cdb-sql.md#generated-columns) `LONG` column from a text with a blank or a `+` at an end: `" 12 "` | `NULL`, where the same cast in a query gives 12 | 12 | the rows a table already has were computed so. A `DOUBLE` column reads `1f` as 1, and one with a cast to `DATE` keeps the time of day, for the same reason |
| `true::BIGINT` | 1 | an error | a `BOOLEAN` can be summed: `sum(running::BIGINT)` |

## 3. What cdb does not have

cdb refuses these with an error, so none of them gives a wrong answer.
[cdb SQL §14.7](cdb-sql.md#147-what-cdb-does-not-run) says what to write instead of the common ones.

| Group | Not in cdb |
|---|---|
| Types | `numeric`, `interval`, `time`, a length as in `varchar(10)`, a literal with its type as in `DATE '2026-06-01'` |
| Functions of numbers | `sqrt`, `power`, `ln`, `exp`, `sign`, `trunc`, `mod`, `greatest`, `least` |
| Functions of texts | `trim`, `left`, `right`, `substr`, `substring` with two arguments, `strpos`, `position`, `reverse`, `lpad`, `repeat`, `initcap`, `concat_ws`, `md5`, `regexp_replace` |
| Other functions | `nullif`, `extract`, `date_part`, `to_char`, `generate_series` |
| Aggregates | `DISTINCT` but in `count`, `FILTER`, `string_agg`, `bool_and`, `bool_or`, `corr` |
| Windows | `rank`, `dense_rank`, `ntile`, `percent_rank`, a frame such as `ROWS BETWEEN …`, `WINDOW` |
| Subqueries | `EXISTS`, `ANY`, `IN (SELECT …)` outside `WHERE`, one value from a table |
| Joins | `RIGHT JOIN`, `FULL JOIN`, `USING`, a comma between tables |
| Operators | `~`, `&`, `\|`, `<<`, `>>`, `^`, `COLLATE`, `ESCAPE`, a `+` before a number, `true = 1 IN (1, 2)` without parentheses, `1 IN ('1')`, `'yes' IS TRUE` |
| Values | `2.5` written to a `LONG` column: `INSERT INTO t VALUES (2.5::BIGINT)` rounds it. A `BINARY` in `IN` |
| Statements | `FETCH FIRST`, `DISTINCT ON`, `INTERSECT ALL`, `EXCEPT ALL`, `VALUES` as a query, `TABLE t`, `LIMIT 1 + 1`, `LIMIT 2.5`, `OFFSET 1 ROWS`, rows as in `(a, b) = (1, 2)` |

## 4. How the answers are compared

| Step | What runs | When |
|---|---|---|
| Ask PostgreSQL | `tools/postgres/answers.py write` sends some 2,400 statements to PostgreSQL 18.6 in Docker and keeps the answers in [`answers.tsv`](../engine/src/test/resources/postgres/answers.tsv) | when a statement is added |
| Compare | `PostgresAnswersTest` runs each statement in cdb and compares | in every build, without Docker |
| Ask again | the `postgres` job checks the kept answers against PostgreSQL, and compares both on 4,000 statements made at random | each night |

A statement that cdb answers otherwise must stand in
[`differences.txt`](../engine/src/test/resources/postgres/differences.txt), under a line that gives the reason, with
what cdb answers behind it. One that is missing there fails the build. So does one that is listed and no longer
differs, or differs in another way, and the list stays true.

To add a statement, put it in [`statements.py`](../tools/postgres/statements.py), then:

```bash
python3 tools/postgres/answers.py write
./gradlew :engine:test --tests '*PostgresAnswersTest'
```

## Where next

- [cdb SQL](cdb-sql.md): the language from the first query on.
- [Record 41](adr/0041-cdb-postgresql-answers.md): why cdb took PostgreSQL's rules, and how older views keep theirs.
- [Upgrading cdb](upgrading.md#33-query-answers-that-change-at-1170): what to change in a query from before 1.17.0.
