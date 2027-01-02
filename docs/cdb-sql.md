# cdb SQL: from the first query to the whole language

![SQL on cdb in one picture: a table of rows and columns, a query, and the table that answers it](images/sql-overview.svg)

## In one paragraph

SQL is the language you use to ask a database questions. This page teaches it from zero on cdb, a small
time-series database, and then lists its SQL statements and functions. cdb supports `SELECT`, grouping, joins and
other general SQL features, plus `SAMPLE BY` and `LATEST ON` for time-series data. The examples build on a small
weather dataset.

**Ways in.** To learn: [section 1](#1-the-example-two-days-of-weather), then on in order. To look up, in section 14:
[the statements](#141-statements), [the functions](#146-functions) and
[what cdb does not run](#147-what-cdb-does-not-run). Common tasks: [filter by time](#41-filter-by-time),
[average per hour](#101-sample-by-one-row-per-stretch-of-time),
[the newest row of each device](#102-latest-on-the-newest-row-of-each-group), [make a table](#111-create-table).

## 1. The example: two days of weather

The main examples on this page read the two tables below. Create them once and you can run those statements
yourself. A few later sections create their own tables or data first, and say so.
[cdb](cdb.md) shows how to start cdb and how to reach it. Any client works: an HTTP `GET /exec?query=…`, or `psql`
on the PostgreSQL port.

```sql
CREATE TABLE weather (
    ts TIMESTAMP,
    city SYMBOL,
    temp DOUBLE,
    rain LONG,
    sunny BOOLEAN,
    note VARCHAR
) TIMESTAMP(ts) PARTITION BY DAY;

INSERT INTO weather (ts, city, temp, rain, sunny, note) VALUES
    ('2026-06-01T06:00:00Z', 'Madrid', 18.0, 0, true, 'clear'),
    ('2026-06-01T06:00:00Z', 'Oslo', 9.5, 2, false, 'drizzle'),
    ('2026-06-01T12:00:00Z', 'Madrid', 29.5, 0, true, 'hot'),
    ('2026-06-01T12:00:00Z', 'Oslo', 14.0, 5, false, 'rain'),
    ('2026-06-01T12:30:00Z', 'Lima', 19.0, 0, false, 'fog'),
    ('2026-06-01T18:00:00Z', 'Madrid', 27.0, 0, true, NULL),
    ('2026-06-01T18:00:00Z', 'Oslo', 12.5, 1, false, 'drizzle'),
    ('2026-06-02T06:00:00Z', 'Madrid', 19.5, 0, true, 'clear'),
    ('2026-06-02T06:00:00Z', 'Oslo', 8.0, 0, true, 'clear'),
    ('2026-06-02T12:00:00Z', 'Madrid', 31.0, 0, true, 'hot'),
    ('2026-06-02T12:00:00Z', 'Oslo', NULL, 3, false, 'sensor fault'),
    ('2026-06-02T12:00:00Z', 'Lima', 18.5, 0, false, 'fog');

CREATE TABLE cities (city SYMBOL, country VARCHAR, population LONG);

INSERT INTO cities VALUES
    ('Madrid', 'Spain', 3300000), ('Oslo', 'Norway', 700000), ('Tokyo', 'Japan', 14000000);
```

cdb's parser takes **one statement per request**, so over `/exec` send the four statements one at a time. A `;` at
the end is allowed. Over the PostgreSQL wire, a simple query that holds several statements is split on `;` and each
part runs in turn, so `psql` takes the block as it is.
`temp` is in degrees Celsius and `rain` in millimetres. Two details are deliberate: one `temp` and one `note` are
`NULL`, and `cities` has a Tokyo that `weather` lacks and no Lima. They make the later sections honest.

This page writes a timestamp as `2026-06-01T06:00:00Z`. Your client may print more digits of the same instant.

## 2. Tables, rows, columns and queries

A **table** is a grid with a name. A **column** holds one kind of fact and has one type, so `temp` is a number in
every row. A **row** is one thing that happened: here, one reading in one city at one moment. A **query** is a
sentence that describes the rows and columns you want. The answer is a table again.

> **Learn: a table.** A table is a list of records that all have the same shape. Think of a class register: one line
> per pupil, the same boxes on every line. Because every row has the same columns, a program can answer questions
> about a million rows the same way it answers them about ten. The fixed shape is called the *schema*.
> cdb keeps a table's schema beside its data, and `SHOW COLUMNS FROM weather` prints it.

> **Learn: a declarative language.** Most programming languages are recipes: do this, then that. SQL is a wish: you
> describe the answer and the database works out the steps. You never write a loop over rows. That freedom lets the
> database pick a fast route, such as reading one column instead of six, or using several processor cores.
> cdb turns each query into a small tree of steps, and `EXPLAIN` shows you that tree ([section 13](#13-inspect)).

A query is written in one order and run in another. Knowing the run order explains most surprises in SQL.

![The order cdb runs the clauses of a query: FROM, WHERE, GROUP BY, SELECT, ORDER BY, LIMIT](images/sql-clauses.svg)

```sql
SELECT city, avg(temp) AS avg_temp
FROM weather
WHERE temp > 10
GROUP BY city
ORDER BY avg_temp DESC
LIMIT 2;
```

```text
city    avg_temp
Madrid  25.0
Lima    18.75
```

## 3. SELECT: choose columns

`SELECT` names the columns of the answer, `FROM` names the table.

```sql
SELECT ts, city, temp FROM weather;
```

| You write | You get |
|---|---|
| `SELECT * FROM weather` | every column, all 12 rows, in time order |
| `weather` | the same: a table name alone is a query |
| `SELECT city, temp FROM weather` | two columns |
| `SELECT city, temp * 9 / 5 + 32 AS fahrenheit FROM weather` | a computed column with a name of your choice |
| `SELECT DISTINCT city FROM weather` | each different value once: Madrid, Oslo, Lima |
| `SELECT 7 / 2 AS c, 'hi' AS greeting` | no table at all: one row of computed values |

`AS` gives a column a name, called an *alias*. A column can hold any expression. `ORDER BY` says in which order the
rows come ([section 5](#5-order-by-and-limit-sort-and-cut)):

```sql
SELECT city, temp, temp * 9 / 5 + 32 AS fahrenheit FROM weather ORDER BY ts, city LIMIT 3;
```

```text
city    temp  fahrenheit
Madrid  18.0  64.4
Oslo    9.5   49.1
Madrid  29.5  85.1
```

`CASE` picks a value by a test, top to bottom. The first test that holds wins:

```sql
SELECT city, temp,
       CASE WHEN temp >= 25 THEN 'hot' WHEN temp >= 15 THEN 'mild' ELSE 'cold' END AS feel
FROM weather WHERE ts IN '2026-06-02' ORDER BY ts, city;
```

```text
city    temp  feel
Madrid  19.5  mild
Oslo    8.0   cold
Lima    18.5  mild
Madrid  31.0  hot
Oslo    NULL  cold
```

Text joins with `||`: `city || ', ' || note` gives `Madrid, clear`. The functions for numbers, text and time are in
[section 14.6](#146-functions).

> **Learn: whole numbers and floating-point numbers.** A computer stores a whole number exactly. It stores a number
> with a fraction in binary, and most decimal fractions have no exact binary form, just as 1/3 has no exact decimal
> form. So `0.1 + 0.2` answers `0.30000000000000004`. In cdb, `LONG` is the whole number and `DOUBLE` the
> floating-point one. Two `LONG`s divide as whole numbers: `7 / 2` is `3`, and `7 / 2.0` is `3.5`. Use
> `round(x, 2)` to show a value, and count money in whole cents.

## 4. WHERE: choose rows

`WHERE` keeps the rows for which a test is true.

```sql
SELECT ts, city, temp FROM weather WHERE temp > 25 ORDER BY ts;
```

```text
ts                    city    temp
2026-06-01T12:00:00Z  Madrid  29.5
2026-06-01T18:00:00Z  Madrid  27.0
2026-06-02T12:00:00Z  Madrid  31.0
```

| Test | Meaning | On the example |
|---|---|---|
| `=` `!=` `<>` `<` `<=` `>` `>=` | compare two values | `temp > 25`: 3 rows |
| `AND`, `OR`, `NOT` | combine tests | `city = 'Oslo' AND rain > 0`: 4 rows |
| a `BOOLEAN` column alone | keeps the rows where the column is true; `NOT` keeps those where it is false | `WHERE NOT sunny`: 6 rows |
| `IN (a, b, …)` | equal to one of a list | `city IN ('Lima', 'Oslo')`: 7 rows |
| `BETWEEN a AND b` | from a to b, both included; no row when a is larger than b | `temp BETWEEN 18 AND 19.5`: 4 rows |
| `BETWEEN SYMMETRIC a AND b` | the same with the bounds in either order | `temp BETWEEN SYMMETRIC 19.5 AND 18`: 4 rows |
| `LIKE` | text pattern: `%` any run, `_` one character, `\` escapes; an empty pattern matches only the empty text | `note LIKE 'dr%'`: the two drizzles |
| `ILIKE` | `LIKE` that ignores upper and lower case | `note ILIKE 'CLEAR'`: 3 rows |
| `IS NULL`, `IS NOT NULL` | the value is missing, or present | `temp IS NULL`: the Oslo fault |
| `IS DISTINCT FROM`, `IS NOT DISTINCT FROM` | `!=` and `=` that take `NULL` as a value, so they always answer true or false | `temp IS DISTINCT FROM 31.0`: 11 rows |
| `IS TRUE`, `IS FALSE`, `IS UNKNOWN`, each with `NOT` | what a condition answers; `UNKNOWN` is a `NULL` | `sunny IS NOT TRUE`: 6 rows |

`AND` binds tighter than `OR`. Use brackets when you mix them.

### 4.1 Filter by time

Time is the most common filter, so it has a short form. `ts IN '<a date or part of one>'` means the whole interval.

| Test | Rows it keeps |
|---|---|
| `ts IN '2026-06'` | the whole month |
| `ts IN '2026-06-01'` | the whole day: 7 rows |
| `ts IN '2026-06-01T12:30'` | that minute: the Lima row |
| `ts IN ('2026-06-01T06', '2026-06-02T06')` | two separate hours: 4 rows |
| `ts < '2026-06-02'` | before that instant: 7 rows |
| `ts BETWEEN '2026-06-01T12:00:00Z' AND '2026-06-01T12:30:00Z'` | both ends included: 3 rows |
| `ts > dateadd('d', -7, now())` | the last seven days |
| `ts = '2026-06-02'` | the instant of midnight only: 0 rows |

The last line is the trap: `=` compares with one instant, `IN` with an interval. A time of day may carry an offset
such as `+02:00`. Without one it is UTC. A `TIMESTAMP` also compares with a `LONG`, read as microseconds since 1970.

`TIMESTAMP_NS` reads a `LONG` as nanoseconds since 1970 and accepts up to nine fractional digits in text.
Comparisons between the two timestamp types scale the microsecond value to nanoseconds. An instant outside the
nanosecond range compares equal to its nearest endpoint. Either timestamp type compares with a `LONG` in its own
unit or with `VARCHAR` or `SYMBOL` text. The planner refuses comparisons with `DOUBLE`, `BOOLEAN` or `JSON`:
`cannot apply function to argument types […]`.

Subtracting timestamps of different precision returns the exact difference in nanoseconds. A difference past the
range of a `LONG` fails: `value out of range for LONG […]`.

A time filter is cheap on the *designated timestamp*, the column named in `TIMESTAMP(ts)` by which cdb sorts the table
([section 11.1](#111-create-table)): cdb opens only the *partitions*, stretches of time, inside it
([section 11.2](#112-partitions-and-ttl)).

### 4.2 NULL: the missing value

`NULL` means "no value here". It is not zero and not an empty text.

| Rule | Example |
|---|---|
| A calculation with `NULL` gives `NULL` | `1 + NULL` is `NULL` |
| A comparison with `NULL` gives `NULL`; so do `LIKE` and `ILIKE` | `temp > 10` is `NULL` where `temp` is `NULL` |
| `WHERE`, `HAVING` and `ON` keep a row only when the condition is true | `temp != 31.0` and `NOT (temp > 10)` leave the `NULL` row out |
| `NULL` does not equal `NULL` | `note = NULL` finds no row; write `note IS NULL` |
| `IS DISTINCT FROM` and `IS NOT DISTINCT FROM` take `NULL` as a value | `temp IS DISTINCT FROM 31.0` keeps the `NULL` row |
| A `BETWEEN` with a `NULL` bound is `NULL`, unless the other bound makes it false | `5 BETWEEN NULL AND 3` is false |
| `x IN (…)` with a `NULL` in the list is true or `NULL`, never false | `1 IN (2, NULL)` is `NULL`, so `1 NOT IN (2, NULL)` keeps nothing |
| `NOT`, `AND` and `OR` can give `NULL` | `NOT alarm` is `NULL` where `alarm` is `NULL`: [below](#a-boolean-that-is-null) |
| `coalesce(a, b, …)` gives the first value that is present | `coalesce(note, 'none')` |
| `\|\|` with a `NULL` gives `NULL`; `concat` leaves the `NULL` out | `'a' \|\| NULL` is `NULL`, `concat('a', NULL, 'b')` is `ab` |
| `NULL` sorts after every value | last with `ASC`, first with `DESC`: [section 5](#5-order-by-and-limit-sort-and-cut) |
| `GROUP BY`, `DISTINCT` and `UNION` take all `NULL`s as one value | one group for the rows without a note |
| Division by zero gives `NULL` | `1 / 0` is `NULL` |

These are PostgreSQL's rules, but for the last one. [cdb and PostgreSQL](postgresql.md) lists what differs.
Before 1.17.0 a comparison was always true or false:
[what to write instead](upgrading.md#33-query-answers-that-change-at-1170).

#### A BOOLEAN that is NULL

A pump that sent no `alarm` has not said "no alarm". Its `alarm` is `NULL`:

```sql
CREATE TABLE pumps (pump SYMBOL, alarm BOOLEAN);
INSERT INTO pumps VALUES ('p1', true), ('p2', false), ('p3', NULL);
SELECT pump, alarm, NOT alarm AS negated, alarm IS DISTINCT FROM true AS differs FROM pumps;
```

```text
pump  alarm  negated  differs
p1    true   false    false
p2    false  true     true
p3    NULL   NULL     true
```

`WHERE` keeps a row only when its condition is true, so `NULL` drops it. `NOT alarm`, `alarm = false` and
`alarm != true` say the same: each is `NULL` for `p3`. `alarm IS DISTINCT FROM true` is true there.

| You want | Write | Finds |
|---|---|---|
| the pumps with an alarm | `WHERE alarm` | `p1` |
| the pumps that said "no alarm" | `WHERE NOT alarm`, or `alarm = false` | `p2` |
| every pump without an alarm, the silent ones too | `WHERE alarm IS NOT TRUE` | `p2`, `p3` |
| the silent pumps | `WHERE alarm IS NULL` | `p3` |

`AND` and `OR` give `NULL` only when the `NULL` decides the answer:

| `alarm` is `NULL` | Answer |
|---|---|
| `alarm AND false` | `false` |
| `alarm AND true` | `NULL` |
| `alarm OR true` | `true` |
| `alarm OR false` | `NULL` |

`count(alarm)` leaves the silent pump out, as it does for every type, and so does an average:

```sql
SELECT count(*) AS pumps, count(alarm) AS answered, count_if(alarm) AS alarms, avg(alarm::LONG) AS share FROM pumps;
```

```text
pumps  answered  alarms  share
3      2         1       0.5
```

`GROUP BY` and `DISTINCT` take `NULL` as a value of its own. `ORDER BY alarm` gives `false`, `true`, `NULL`. A `CASE`
takes a branch only when its condition is true.

In a column [made before 1.17.0](upgrading.md#32-a-boolean-made-before-1170) a missing value is `false`. A query can
still make a `NULL` from it: a `LEFT JOIN` gives one to a row without a partner.

## 5. ORDER BY and LIMIT: sort and cut

`ORDER BY` sorts the answer, `LIMIT` cuts it. Without `ORDER BY`, a table with a designated timestamp, such as
`weather`, answers in time order. A table without one, such as `cities`, has no promised order, and neither have
groups and joined rows. Write `ORDER BY` whenever the order matters to you, and always with `LIMIT`.

```sql
SELECT ts, city, temp FROM weather ORDER BY city, temp DESC LIMIT 4;
```

```text
ts                    city    temp
2026-06-01T12:30:00Z  Lima    19.0
2026-06-02T12:00:00Z  Lima    18.5
2026-06-02T12:00:00Z  Madrid  31.0
2026-06-01T12:00:00Z  Madrid  29.5
```

| Form | Meaning |
|---|---|
| `ORDER BY temp` | smallest first (`ASC`, the default) |
| `ORDER BY temp DESC` | largest first |
| `ORDER BY city, temp DESC` | by city, and within one city by temperature |
| `ORDER BY 2` | by the second column of the answer |
| `ORDER BY avg_temp`, `ORDER BY count(*) DESC` | by an alias or by an expression |
| `ORDER BY temp DESC NULLS LAST` | largest first, and the rows without a temperature after them; `NULLS FIRST` puts them before |
| `LIMIT 3` | the first 3 rows |
| `LIMIT 3 OFFSET 2`, `OFFSET 2` | skip 2 rows, then the next 3, or all that follow |
| `LIMIT ALL`, `LIMIT NULL` | no limit |
| `LIMIT -3` | the last 3 rows |
| `LIMIT 2, 4` | rows 3 and 4: skip 2, stop after the 4th |
| `LIMIT 2, -3` | skip 2 and leave out the last 3 |

A `NULL` sorts last ascending and first descending, for every type. So `ORDER BY temp DESC LIMIT 1` answers the
Oslo fault, not the hottest reading. Add `NULLS LAST` when you rank, or `WHERE temp IS NOT NULL`.

`OFFSET` goes with a `LIMIT` of one number that is not negative. `LIMIT 2, 4` and `LIMIT -3` skip rows themselves, and
cdb refuses an `OFFSET` beside them.

`ORDER BY ts DESC LIMIT 10` is the fast way to the newest rows when `ts` is the designated timestamp: cdb reads the
table newest first and sorts nothing.

## 6. Aggregates and GROUP BY: fold many rows into one

An **aggregate** folds many values into one: a count, a sum, an average.

```sql
SELECT count(*), count(temp), avg(temp), min(temp), max(temp), sum(rain) FROM weather;
```

```text
count()  count(temp)  avg(temp)           min(temp)  max(temp)  sum(rain)
12       11           18.772727272727273  8.0        31.0       11
```

`count(*)` counts rows. `count(temp)` counts the rows where `temp` is present. `avg`, `sum`, `min` and `max` skip
`NULL` too. `first` and `last` do not skip it: they answer the first and last row in time, whatever it holds. They
need a table with a designated timestamp for that; in any other, which row is first is not promised.

`GROUP BY` makes one fold per group instead of one for the whole table.

![How GROUP BY folds rows: one bucket per city, and each bucket becomes one result row](images/sql-group-by.svg)

```sql
SELECT city, count(*) AS readings, avg(temp) AS avg_temp, sum(rain) AS rain
FROM weather
GROUP BY city ORDER BY city;
```

```text
city    readings  avg_temp  rain
Lima    2         18.75     0
Madrid  5         25.0      0
Oslo    5         11.0      11
```

| You can | Example |
|---|---|
| group by several columns | `GROUP BY city, sunny`: 4 groups |
| group by an expression, an alias or a position | `GROUP BY hour(ts)`, `GROUP BY 1` |
| leave `GROUP BY` out | cdb groups by every selected column that is not an aggregate |
| compute with aggregates | `max(temp) - min(temp) AS swing` |
| count different values | `count(DISTINCT city)` or `count_distinct(city)`: 3 |
| sort by an aggregate | `ORDER BY count(*) DESC` |

Every selected column must be a group key or sit inside an aggregate. Otherwise cdb answers
`cannot select column outside GROUP BY [column=rain]`.

`WHERE` runs before the fold, so it cannot test an aggregate. `HAVING` filters the grouped result:

```sql
SELECT city, avg(temp) AS avg_temp FROM weather
GROUP BY city HAVING avg(temp) > 15 ORDER BY city;
```

```text
city    avg_temp
Lima    18.75
Madrid  25.0
```

`HAVING` reads group keys and aggregate expressions before output aliases are assigned. It works with
`GROUP BY`, `SAMPLE BY` and queries with an aggregate, including aggregates used only in the condition.

> **Learn: a hash table.** To group a million rows by city, you could sort them first, which is slow. A hash table
> is faster. It turns each key, such as `Oslo`, into a number with a fixed formula, and uses that number as a shelf
> address. Every `Oslo` row lands on the same shelf, so finding its group takes one step, however many groups exist.
> The cost per row stays the same as the table grows. cdb groups this way, keeps every group in memory, and stops at
> 1,000,000 groups with `cannot hold more groups in memory [limit=1000000]`.

## 7. JOIN: read two tables at once

A join pairs each row of one table with the rows of another that pass a test, usually "the same key".

![How a join matches rows: JOIN keeps the pairs, LEFT JOIN keeps every left row](images/sql-join.svg)

```sql
SELECT w.ts, w.city, w.temp, c.country
FROM weather w JOIN cities c ON w.city = c.city
WHERE w.ts IN '2026-06-02' ORDER BY w.ts, w.city;
```

```text
ts                    city    temp  country
2026-06-02T06:00:00Z  Madrid  19.5  Spain
2026-06-02T06:00:00Z  Oslo    8.0   Norway
2026-06-02T12:00:00Z  Madrid  31.0  Spain
2026-06-02T12:00:00Z  Oslo    NULL  Norway
```

`w` and `c` are short names for the tables, and `w.city` says which table a column comes from. Lima is missing: it
has no partner in `cities`. Write `LEFT JOIN` and the answer gains `… Lima 18.5 NULL`.

| Join | Keeps |
|---|---|
| `JOIN`, `INNER JOIN` | only the pairs that pass `ON` |
| `LEFT JOIN`, `LEFT OUTER JOIN` | the pairs, plus every left row without a partner, its right side `NULL` |
| `CROSS JOIN` | every left row with every right row; it takes no `ON` |

More that works:

- **Find what is missing.** `FROM cities c LEFT JOIN weather w ON w.city = c.city WHERE w.ts IS NULL` answers Tokyo.
- **Any test in `ON`.** `ON w.city = c.city AND w.temp > 28`, or a comparison such as `<`.
- **A table with itself.** `FROM weather a JOIN weather b ON a.city = b.city AND b.ts = dateadd('d', 1, a.ts)` pairs
  each reading with the one a day later.
- **Three tables or more**, and a subquery or a table function in place of a table.
- **Joins feed everything else.** Group the pairs by `c.country` and Spain answers 5 readings, hottest 31.0.

A `TIMESTAMP` key joins a `TIMESTAMP_NS` key on equal instants. `ASOF JOIN` keys must have one type
([section 7.1](#71-asof-join-the-state-at-each-rows-time)).

Two columns with the same name get a suffix in the answer: `ts` and `ts_2`. cdb runs no `RIGHT JOIN`, no
`FULL JOIN` and no comma join (`FROM a, b`). Swap the tables and use `LEFT JOIN`.

> **Learn: a hash join.** The slow way to join compares every left row with every right row: a million times a
> million steps. The fast way has two phases. *Build*: read one table whole and file its rows in a hash table by the
> join key. *Probe*: stream the other table and look each row's key up in one step. The work grows with the sum of
> the two sizes, not their product. cdb uses a hash join when `ON` is one `=` or `IS NOT DISTINCT FROM` with one table
> on each side: two columns of one type other than `JSON`, or expressions such as `round(r.wind, 0) = c.band`.
> An expression that can fail on a row, such as a cast of text from a document, compares pair by pair. Arithmetic on a
> `LONG` or a time keeps the hash, and fails the statement when it leaves the range. Texts count as one type,
> `SYMBOL` or `VARCHAR`. A `LONG` with a `DOUBLE` does not: write `k * 1.0 = d`. cdb compares pair by pair otherwise,
> for a second condition after `AND` too, unless that bounds the right table's time
> ([section 7.2](#72-rows-within-a-span-of-time)). `EXPLAIN` says which: `by hash` or `every pair tested`, and which
> side it builds: `build side right: read whole first, the left streams`. That side is held in memory, with its keys when they
> are computed, so put the smaller table on the right.

### 7.1 ASOF JOIN: the state at each row's time

Some tables record a state that holds until the next row changes it: a calibration, a recipe, a firmware version.
`ASOF JOIN` gives each left row the latest right row at or before its timestamp. This section creates a table of
sensor calibrations first:

```sql
CREATE TABLE calibrations (ts TIMESTAMP, city SYMBOL, bias DOUBLE) TIMESTAMP(ts) PARTITION BY DAY;

INSERT INTO calibrations VALUES
    ('2026-06-01T00:00:00Z', 'Madrid', -0.5), ('2026-06-01T00:00:00Z', 'Oslo', 0.2),
    ('2026-06-02T09:00:00Z', 'Madrid', -0.8);
```

```sql
SELECT w.ts, w.city, w.temp, c.bias, w.temp + c.bias AS corrected
FROM weather w ASOF JOIN calibrations c ON city
WHERE w.ts IN '2026-06-02' ORDER BY w.ts, w.city;
```

```text
ts                    city    temp  bias  corrected
2026-06-02T06:00:00Z  Madrid  19.5  -0.5  19.0
2026-06-02T06:00:00Z  Oslo    8.0   0.2   8.2
2026-06-02T12:00:00Z  Lima    18.5  NULL  NULL
2026-06-02T12:00:00Z  Madrid  31.0  -0.8  30.2
2026-06-02T12:00:00Z  Oslo    NULL  0.2   NULL
```

Madrid's morning reading takes the calibration of June 1, its noon reading the one of 09:00. Every left row stays,
once: Lima has no calibration, so its right side is `NULL`, as in a `LEFT JOIN`.

| You write | It matches |
|---|---|
| `ASOF JOIN c` | the latest right row of all, whatever its key |
| `ASOF JOIN c ON city`, `ON (city, line)` | the latest right row with the same values in the columns of those names |
| `ASOF JOIN c ON w.city = c.city AND w.line = c.line` | the same, for columns whose names differ; only `=` between a left and a right column, joined by `AND` |
| `… TOLERANCE 1d` | only a right row at most that old: `ON city TOLERANCE 1d` leaves the two morning readings `NULL`, as their calibrations are 30 hours old |

- **Keys** compare as `IS NOT DISTINCT FROM` does: `NULL` matches `NULL`. Both columns have one type, or both are text:
  a `SYMBOL` matches a `VARCHAR` of the same value. A `JSON` key is refused.
- **`TOLERANCE`** takes a positive whole number and a fixed unit: `n` (nanoseconds), `U` (microseconds), `T`
  (milliseconds), `s`, `m`, `h`, `d` or `w`. A row exactly that old still matches. The tolerance is expressed
  at whole-microsecond resolution, so `1500n` allows 1 µs, and a tolerance under `1000n` matches only equal
  instants. With a `TIMESTAMP_NS` on either side, cdb compares the
  instants and checks their age in nanoseconds.
- **Both inputs ascend by a timestamp.** A table uses its designated timestamp. A subquery does too when it keeps
  that column in time order, or when it ends in `ORDER BY` on a timestamp, ascending. To name the column, write
  `TIMESTAMP(col)` after the subquery: `ASOF JOIN (SELECT ts AS at, bias FROM calibrations ORDER BY at)
  TIMESTAMP(at) c`. An input in any other order is refused. A left row whose timestamp is `NULL` matches no right
  row.
- **Equal timestamps.** Of several right rows at the same time, the last one stored wins: a calibration inserted
  later replaces one at the same instant.
- **`WHERE` and the right table.** A `WHERE` term on left columns runs before the join, so `w.ts IN '2026-06-02'`
  reads one partition of `weather`. A term on right columns runs after the match: `AND c.bias < 0` keeps the two
  Madrid rows only, as Oslo matched a bias of 0.2 and Lima none. To match only some right rows, filter them in a
  subquery: `ASOF JOIN (SELECT * FROM calibrations WHERE bias < 0) c ON city` keeps all five readings, Oslo's and
  Lima's with a `NULL` bias.

The word `asof` before `JOIN` starts an ASOF join. A table alias `asof` must therefore be written `AS asof`.

> **Learn: a merge join.** Two lists in time order can be joined by walking them side by side, like merging two
> sorted decks of cards. The join reads each left row, then moves the right list forward up to that row's time,
> keeping the latest right row of each key. Neither list is read twice and nothing is sorted. The memory is one row
> per key, and cdb stops at 1,000,000 keys. When the left starts late, cdb can skip the older right rows. With a
> `TOLERANCE` it starts that much before the first left row. Without one, and with no key or one `SYMBOL`, it looks
> through the newest quarter of a million rows before that time for the last row of each key. If a key is missing
> there, as that of a machine long gone, it reads the right table from its start. When the left side is a table,
> filtered or not, and the right side has at most 65,536 rows and fits in memory, cdb is faster another way: it reads
> the right side first, sorts it by key, and lets every core look up its own part of the left. The answer is the same.
> The plan says `AsOfJoin … -- parallel over frames, right read first` or `-- serial timestamp merge`; why it works
> this way is in [ADR 0019](adr/0019-cdb-asof-join.md).

### 7.2 Rows within a span of time

"The hottest reading in the day before each calibration" needs every reading of a city between two times that change
with each calibration. Join on the city and bound the time of the right table by the left row's:

```sql
SELECT c.ts, c.city, max(w.temp) AS hottest
FROM calibrations c JOIN weather w ON w.city = c.city AND w.ts BETWEEN dateadd('d', -1, c.ts) AND c.ts
GROUP BY c.ts, c.city
ORDER BY c.ts, c.city;
```

```text
ts                    city    hottest
2026-06-02T09:00:00Z  Madrid  29.5
```

cdb holds the right rows by key in time order, so each calibration finds its readings without a look at the others. When
the left is much smaller, cdb reads it first and then only the right rows in one of its spans: 215 events find their
rows among 6.2 million readings in some 20 ms. It does so when all of this holds; `EXPLAIN` then says `by key and time
span`:

| What | Must be |
|---|---|
| The join | `JOIN` or `LEFT JOIN`, all its terms joined by `AND` |
| The keys | at least one `=` or `IS NOT DISTINCT FROM` between a column of each side, of one type or both text; not `JSON` |
| The time | the right table's designated timestamp, by itself on one side of `BETWEEN`, `=`, `<`, `<=`, `>` or `>=`; on the other, values of its type computed from the left row. One end is enough |
| The right side | a table, or a subquery that filters and picks its columns |

- **Put the events on the left** and the many readings on the right. A left of up to 65,536 rows that has at most an eighth
  of the right's is read first; in a streamed query it must also fit in 2 MiB. Any other right is held whole in memory.
- **The span may stand in `WHERE`** for an inner join. In a `LEFT JOIN` it belongs in `ON`: in `WHERE` it drops the rows
  without a partner.
- **Write the time alone.** `w.ts >= dateadd('d', -1, c.ts)` is a span, `dateadd('d', 1, w.ts) >= c.ts` is not.
- A `TIMESTAMP_NS` column takes `c.ts - 86400000000000` for the day before; `dateadd` on it can fail, and a condition
  that can fail is tested pair by pair.

## 8. Queries inside queries

An answer is a table, so a query can stand wherever a table or a list can.

**In `FROM`.** The inner query runs first, and the outer one reads its answer. Use this to filter on an output
name defined by the inner query.

**With a name: `WITH`.** A common table expression (CTE) names a query so that the main query reads cleanly. A later
CTE can read an earlier one.

```sql
WITH daily AS (
    SELECT city, max(temp) AS hottest FROM weather GROUP BY city
)
SELECT * FROM daily WHERE hottest > 15 ORDER BY hottest;
```

```text
city    hottest
Lima    19.0
Madrid  31.0
```

A `WITH` query that a statement reads twice runs once: its rows are kept in memory for the second use. `EXPLAIN` shows
it as `Shared daily` at each use. It runs at each use, as if written out there, when one of these holds:

- it only reads, filters and computes columns of one table, which costs no more than keeping its rows;
- it calls a function that gives new values each time, such as `rnd_double()`;
- a filter of one use went into it, so that use reads fewer rows;
- one use is inside an `IN (SELECT …)`, and the other is not;
- its rows find no room in the [query memory](cdb.md#91-query-memory).

**In `WHERE`, as a list.** `IN (SELECT …)` tests a value against the one column another query answers.

```sql
SELECT ts, city, temp FROM weather
WHERE city IN (SELECT city FROM cities WHERE population > 1000000);
```

This answers the five Madrid rows. `NOT IN (SELECT city FROM cities)` answers the two Lima rows. The subquery runs
once, answers one column and at most 1,000,000 rows, and cannot name a column of the outer query.

**`NOT IN` and `NULL`.** One `NULL` in the answer of the subquery and `NOT IN` keeps no row, as the value could be equal
to it. Leave it out: `NOT IN (SELECT city FROM cities WHERE city IS NOT NULL)`.

**As sets.** Two queries with the same number of columns combine as sets of rows:

| Operator | Keeps | `SELECT city FROM weather` … `SELECT city FROM cities` |
|---|---|---|
| `UNION` | rows of either, each once | Madrid, Oslo, Lima, Tokyo |
| `UNION ALL` | rows of both, repeats kept | 15 rows |
| `INTERSECT` | rows found in both | Madrid, Oslo |
| `EXCEPT` | rows of the first that the second lacks | Lima |

`INTERSECT` binds tighter than `UNION` and `EXCEPT`. A final `ORDER BY` and `LIMIT` apply to the combined answer.
Put a part in brackets to sort or cut it alone.

> **Learn: composition.** Lego works because every brick has the same studs. SQL works the same way: every query
> takes tables in and gives a table out, so queries plug into each other without limit. A hard question becomes a
> chain of easy ones, each named with `WITH`. In cdb a subquery is one more node in the plan tree. The parser stops
> at 256 levels of nesting, and a `WITH` query that reads another is one level above it.

## 9. Window functions: compute without folding

`GROUP BY` answers one row per group and the single rows are gone. A **window function** keeps every row and adds a
value computed from the row's neighbours. `OVER (…)` marks it and describes the neighbourhood.

![How a window function works: every row stays and reads the temperature of the row before it](images/sql-window.svg)

```sql
SELECT ts, city, temp,
       temp - lag(temp) OVER (PARTITION BY city ORDER BY ts) AS change
FROM weather WHERE city = 'Madrid' ORDER BY ts;
```

```text
ts                    city    temp  change
2026-06-01T06:00:00Z  Madrid  18.0  NULL
2026-06-01T12:00:00Z  Madrid  29.5  11.5
2026-06-01T18:00:00Z  Madrid  27.0  -2.5
2026-06-02T06:00:00Z  Madrid  19.5  -7.5
2026-06-02T12:00:00Z  Madrid  31.0  11.5
```

| Part of `OVER` | Meaning | Left out |
|---|---|---|
| `PARTITION BY city` | each city is its own window | the whole answer is one window |
| `ORDER BY ts` | the order inside a window | the function sees its whole window at once |

| Function | Answers |
|---|---|
| `row_number()` | 1, 2, 3… inside the window |
| `lag(x)`, `lag(x, n)`, `lag(x, n, default)` | `x` of the row `n` places before; `n` is 1 unless given |
| `lead(x)`, `lead(x, n)`, `lead(x, n, default)` | `x` of the row `n` places after; `x` and the default take one type: beside a default of 1.5 a `LONG` answers as a `DOUBLE` |
| `first_value(x)`, `last_value(x)` | `x` of the window's first row, or of its last; with `ORDER BY` the last so far, of rows that tie the last of them |
| `sum`, `avg`, `count`, `min`, `max`, `first`, `last` | the aggregate over the window; `sum` is always a `DOUBLE` here, exact for whole numbers up to 2^53 |

With `ORDER BY`, an aggregate runs along the window. `sum(rain) OVER (PARTITION BY city ORDER BY ts)` gives Oslo
2.0, 7.0, 8.0, 8.0, 11.0: the rain so far. Rows with the same `ts` are added together and get the same total; add a
column to the `ORDER BY` that tells them apart to have them added one by one. Without `ORDER BY` every row gets the
total of its window.

The classic use is "the top row of each group". Number the rows, then keep number 1:

```sql
SELECT * FROM (
    SELECT city, ts, temp,
           row_number() OVER (PARTITION BY city ORDER BY temp DESC) AS place
    FROM weather WHERE temp IS NOT NULL
) WHERE place = 1 ORDER BY city;
```

This answers each city's hottest reading: Lima 19.0, Madrid 31.0, Oslo 14.0.

cdb's windows have limits. There are no frames (`ROWS BETWEEN …`) and no `rank()`. A window's `ORDER BY` takes
columns, not expressions. A query cannot mix window functions with plain aggregates: fold in a subquery first.

## 10. Time: SAMPLE BY, LATEST ON and time functions

Data with a timestamp has two questions of its own: "how did it change over time?" and "what is the state now?".
cdb uses `SAMPLE BY` for the first question and `LATEST ON` for the second. `SAMPLE BY` needs a designated
timestamp ([section 11.1](#111-create-table)). `LATEST ON` takes a `TIMESTAMP` or `TIMESTAMP_NS` column.
To use a timestamp exposed by `json_each(... COLUMNS(...))`, select it in a subquery first.

### 10.1 SAMPLE BY: one row per stretch of time

![How SAMPLE BY buckets time: six-hour buckets, the average of each, the empty bucket and what FILL puts there](images/sql-sample-by.svg)

```sql
SELECT ts, count(*) AS readings, avg(temp) AS avg_temp FROM weather SAMPLE BY 6h ORDER BY ts;
```

```text
ts                    readings  avg_temp
2026-06-01T06:00:00Z  2         13.75
2026-06-01T12:00:00Z  3         20.833333333333332
2026-06-01T18:00:00Z  2         19.75
2026-06-02T06:00:00Z  2         13.75
2026-06-02T12:00:00Z  3         24.75
```

`SAMPLE BY 6h` is `GROUP BY` with time buckets as the groups. `ts` in the answer is the start of each bucket. A
bucket includes its start and excludes its end, and buckets sit on round clock times.

| Part | What you write |
|---|---|
| Bucket size | a whole number and a unit: `n` nanosecond (requires `TIMESTAMP_NS`), `U` microsecond, `T` millisecond, `s`, `m` minute, `h`, `d`, `M` month, `y` |
| More keys | select another column: `SELECT ts, city, avg(temp) … SAMPLE BY 1d` answers one row per day and city |
| Empty buckets | `FILL(…)`, below |
| Sorting | `ORDER BY` and `LIMIT` after it, as usual |

The units are case-sensitive: `m` is a minute, `M` a month. There is no week unit, and `7d` buckets start on
Thursdays, counted from 1970-01-01. For weeks from Monday, write `GROUP BY timestamp_floor('w', ts)`.
The bucket start in the result has the type of the designated timestamp.

The bucket from midnight to 06:00 on 2026-06-02 has no reading. `FILL` says what the answer shows there:

| `FILL` | The empty bucket | `avg_temp` at `2026-06-02T00:00:00Z` |
|---|---|---|
| `FILL(NONE)`, or no `FILL` | no row | |
| `FILL(NULL)` | a row with `NULL` | `NULL` |
| `FILL(PREV)` | the value of the bucket before | 19.75 |
| `FILL(LINEAR)` | a straight line between its neighbours | 16.75 |
| `FILL(0)` | the constant you give | 0.0 |

`FILL` fills between the first and the last bucket that hold data, never outside them. In a query with keys,
`FILL(LINEAR)` continues a key's line before its first value and after its last; a key with a single value has no line,
and its other buckets stay `NULL`. Give one value per distinct aggregate call to fill each differently, in the order the
calls first appear in `SELECT`, `HAVING` and `ORDER BY`. This includes calls used only by `HAVING` or `ORDER BY`.

For an aggregate that answers a timestamp, such as `max(ts)`, a constant counts the aggregate's unit since 1970:
microseconds, or nanoseconds for `TIMESTAMP_NS`. A fraction is truncated toward zero, so `FILL(1.5)` gives 1, as it
does for `TIMESTAMP`. A value outside the type is clamped to its nearest valid instant, never to `NULL`. For a `LONG`
aggregate a constant outside the type is refused.

Without `SAMPLE BY`, a function does the same job: `GROUP BY timestamp_floor('d', ts)`.

> **Learn: a time series.** A time series is the same measurement taken again and again: a temperature each hour, a
> price each second. Nobody reads a million points one by one. You shrink them: cut time into equal buckets and
> keep one number per bucket. That is called *downsampling*, and it is how a year of readings fits on one chart.
> cdb stores rows in time order, so one bucket is one neighbouring run of rows, cheap to fold.

### 10.2 LATEST ON: the newest row of each group

![How LATEST ON works: one time line per city, and the newest reading of each line is the answer](images/sql-latest-on.svg)

```sql
SELECT ts, city, temp FROM weather LATEST ON ts PARTITION BY city ORDER BY city;
```

```text
ts                    city    temp
2026-06-02T12:00:00Z  Lima    18.5
2026-06-02T12:00:00Z  Madrid  31.0
2026-06-02T12:00:00Z  Oslo    NULL
```

It answers "what is the state now?": the last reading of each sensor, the last status of each job. `WHERE` runs
first, so `WHERE temp IS NOT NULL` gives Oslo its 06:00 reading of 8.0. `PARTITION BY` takes several columns.

### 10.3 Time functions

All examples use the instant `2026-06-01T06:00:00Z`, a Monday, as `ts`.

| Function | Answers | Example |
|---|---|---|
| `now()` | the current instant | `ts > dateadd('h', -1, now())` |
| `hour(ts)` | the hour of the day, 0 to 23 | `6` |
| `date_trunc('unit', ts)` | `ts` cut down to the start of its unit | `date_trunc('month', ts)`: `2026-06-01T00:00:00Z` |
| `timestamp_floor('unit', ts)` | the same with short units and a count | `timestamp_floor('15m', ts)` |
| `dateadd('unit', n, ts)` | `ts` moved by `n` units; `n` may be negative | `dateadd('h', 2, ts)`: `08:00` |
| `datediff('unit', a, b)` | the whole units between two instants | `datediff('h', ts, '2026-06-03')`: `42` |
| `to_str(ts, 'pattern')` | the instant as text | `to_str(ts, 'yyyy-MM-dd HH:mm')`: `2026-06-01 06:00` |

| Function | Units |
|---|---|
| `date_trunc` | `microsecond`, `millisecond`, `second`, `minute`, `hour`, `day`, `week`, `month`, `quarter`, `year` |
| `timestamp_floor` | `U`, `T`, `s`, `m`, `h`, `d`, `w`, `M`, `y`, with an optional count in front: `'12h'` |
| `dateadd`, `datediff` | `u`, `T`, `s`, `m`, `h`, `d`, `w`, `M`, `y` |

A week starts on Monday. `dateadd('M', 1, '2026-01-31')` answers `2026-02-28`: a month added never spills over.

With `TIMESTAMP_NS`, `dateadd`, `datediff` and `timestamp_floor` also accept `n`, and `date_trunc` accepts
`'nanosecond'`. Functions that return the adjusted or bucketed timestamp preserve its type. `now()` returns
`TIMESTAMP`. Adding or subtracting a `LONG` uses the timestamp's unit. Subtracting two timestamps gives the
difference in nanoseconds if either operand is `TIMESTAMP_NS`.

`+`, `-` and `dateadd` fail when the result leaves the range of its type: `value out of range for TIMESTAMP_NS […]`.
A stride too large for the timestamp type is refused: `timestamp_floor` answers
`cannot calculate timestamp_floor [stride=200000000d]`, `SAMPLE BY` answers
`cannot calculate sample bucket [stride=200000000d]`.

`to_str` patterns are built from these letters; any other character is copied:

| Letters | Mean | Letters | Mean |
|---|---|---|---|
| `yyyy`, `yyy`, `yy`, `y` | year: `2026`, `026`, `26`, `2026` | `HH`, `H` | hour 0 to 23: `06`, `6` |
| `MM`, `M` | month: `06`, `6` | `hh`, `h` | hour 1 to 12 |
| `MMMM`, `MMM` | month name: `June`, `Jun` | `KK`, `K` | hour 0 to 11 |
| `dd`, `d` | day: `01`, `1` | `a` | `AM` or `PM` |
| `EE`, `E` | weekday: `Monday`, `Mon` | `mm`, `m`, `ss`, `s` | minutes, seconds |
| | | `SSS`, `S` | milliseconds |
| | | `UUU`, `U` | microseconds past the millisecond |

Timestamps do arithmetic too. `max(ts) - min(ts)` is a `LONG` of microseconds, and `ts + 3600000000` is the instant
one hour later.

## 11. Make and change tables

### 11.1 CREATE TABLE

This is how [section 1](#1-the-example-two-days-of-weather) made its table. Running it again is refused, as the table
exists.

```sql
CREATE TABLE weather (
    ts TIMESTAMP, city SYMBOL, temp DOUBLE, rain LONG, sunny BOOLEAN, note VARCHAR
) TIMESTAMP(ts) PARTITION BY DAY;
```

A column is a name and a type. [cdb's column types](types.md) lists the twelve types, how to write a value of each, and
which one to choose.

#### JSON columns with a schema

Declare a schema with `payload JSON SCHEMA ({…})`. A timestamp column can be marked inline as
`ts TIMESTAMP DESIGNATED PARTITION BY DAY` or `ts TIMESTAMP_NS DESIGNATED PARTITION BY DAY`.
Follow the [JSON guide](json.md#1-create-a-column-and-write-a-document)
to create and write a table.

#### UUID columns

A `UUID` takes 16 bytes a row, where the same value as text takes 36 bytes and an offset. It is written as text of
the form `8-4-4-4-12`, in upper or lower case, and answered in lower case.

```sql
CREATE TABLE requests (ts TIMESTAMP, id UUID, status LONG) TIMESTAMP(ts) PARTITION BY DAY;
INSERT INTO requests VALUES ('2026-06-01T06:00:00Z', '0193A1C2-7B1E-7C44-9F10-3D5E8A6B2C01', 200);
SELECT id, status FROM requests WHERE id = '0193a1c2-7b1e-7c44-9f10-3d5e8a6b2c01';
```

```text
id                                    status
0193a1c2-7b1e-7c44-9f10-3d5e8a6b2c01  200
```

| Question | Answer |
|---|---|
| Text beside a `UUID` | a text compared with a `UUID`, or written to a `UUID` column, is read as a `UUID`; in `coalesce`, `CASE` and the default of `lag` and `lead`, cast it: `'…'::UUID`. `NULL` needs no cast |
| Text that is no `UUID` | an `INSERT`, an `UPDATE` or a comparison fails and names the text. A cast of a constant, `'abc'::UUID`, fails too; a cast of a column's text gives `NULL` ([section 14.4](#144-types-and-casts)) |
| A `UUID` into a `VARCHAR` column | needs a cast: `id::VARCHAR` |
| `NULL` | cdb reserves `80000000-0000-0000-8000-000000000000` for it. That value reads back as `NULL`. The nil UUID (all `0`) and the max UUID (all `f`) are ordinary values |
| Order | the order of the text, for `<`, `BETWEEN`, `ORDER BY`, `min` and `max`; `NULL` comes after every value |
| Works as | a key of `GROUP BY`, `DISTINCT`, a join, `ASOF JOIN`, `LATEST ON`, `PARTITION BY` in a window, a set operator and `DEDUP UPSERT KEYS`; an argument of `count`, `min`, `max`, `first`, `last`, `lag`, `lead`, `first_value` and `last_value` |
| Refused | arithmetic, `LIKE`, `sum`, `avg`, a cast to or from a type other than text, and a `UUID` as the designated timestamp |
| `rnd_uuid4()` | a random `UUID` of version 4, a new one each row. It is practice data, not a secret: the generator can be predicted |

`SAMPLE BY` fills a `UUID` with `PREV` or `NULL`. `LINEAR` or a constant leaves it `NULL`.

#### Array columns

A `DOUBLE[]` or `LONG[]` column holds one array of numbers per row, of any length. An array takes 8 bytes per element
and 8 per row. It suits a value that is many numbers measured at one time. Here each row is a short vibration sample
of a motor:

```sql
CREATE TABLE vibration (ts TIMESTAMP, motor SYMBOL, wave DOUBLE[]) TIMESTAMP(ts) PARTITION BY DAY;
INSERT INTO vibration VALUES
  ('2026-06-01T06:00:00Z', 'motor-7', ARRAY[0.5, -1.5, 2.0, -1.0]),
  ('2026-06-01T06:10:00Z', 'motor-7', ARRAY[1.5, -2.5, 3.0, -2.0]),
  ('2026-06-01T06:20:00Z', 'motor-9', ARRAY[0.25, NULL, 0.75]);
```

The peak of each sample, its power (the mean of the squares) and its first two readings:

```sql
SELECT ts, motor, array_max(wave) AS peak, array_avg(wave * wave) AS power, wave[1:3] AS head
FROM vibration ORDER BY ts;
```

```text
ts                    motor    peak  power   head
2026-06-01T06:00:00Z  motor-7  2.0   1.875   [0.5,-1.5]
2026-06-01T06:10:00Z  motor-7  3.0   5.375   [1.5,-2.5]
2026-06-01T06:20:00Z  motor-9  0.75  0.3125  [0.25,null]
```

The mean wave of each motor, position by position:

```sql
SELECT motor, array_elem_avg(wave) AS mean_wave, count(wave) AS samples
FROM vibration GROUP BY motor ORDER BY motor;
```

```text
motor    mean_wave            samples
motor-7  [1.0,-2.0,2.5,-1.5]  2
motor-9  [0.25,null,0.75]     1
```

**Write and read arrays.** These work on any expression that gives an array, a column or another:

| You write | Answers |
|---|---|
| `ARRAY[1, 2]`, `ARRAY[temp, temp + 0.5]` | an array of the elements: a `LONG[]` when all are `LONG`, a `DOUBLE[]` when one is a `DOUBLE`. An element is any expression that gives a number, or `NULL` |
| `ARRAY[]::DOUBLE[]` | an empty array. It needs the cast, which says its type |
| `a[i]` | element `i`, counted from 1; `NULL` when there is none at `i`, or when `i` is `NULL`. `i` is any expression that gives a `LONG` |
| `a[low:high]` | the elements from `low` up to, but not including, `high`: `ARRAY[7, 8, 9][1:3]` is `[7,8]`. Bounds outside the array are cut to it, so the answer can be empty. A `NULL` bound gives `NULL` |
| `a[low:]` | the elements from `low` to the end; `ARRAY[7, 8, 9][2:][1]` is `8` |
| `a = b`, `a <> b` | two arrays are equal with the same length and equal elements, NULL equal to NULL and 0.0 to -0.0 |
| `a + b`, `a - b`, `a * b`, `a / b` | element by element: `ARRAY[1, 2] + ARRAY[10, 20]` is `[11,22]`. Two arrays of different lengths fail: `cannot combine arrays of different lengths [left=3, right=2]` |
| `a * 0.5`, `10 / a` | the number with every element: `10 / ARRAY[2, 4]` is `[5,2]`. The rules for `LONG`, `DOUBLE` and division by zero are those of two numbers |

A bracket after an expression reads an element. A bracket where a value starts is a [JSON array](json.md#11-sql).

Arrays of different lengths fail the statement for any row that needs the value. Test the lengths first, in the `WHERE`,
to the left in an `AND`, or in a `CASE`: the rows left out do not fail. A subquery can leave them out too:

```sql
SELECT dot_product(a, b) p
FROM (SELECT ARRAY[1, 2] a, ARRAY[3, 4] b UNION ALL SELECT ARRAY[1], ARRAY[3, 4])
WHERE dim_length(a, 1) = dim_length(b, 1)
```

**Functions.** In all of them a `NULL` array gives `NULL`. Over a `LONG[]`, `array_sum`, `array_cum_sum` and
`dot_product` fail for a result past the range of a `LONG`. A total counts at its end, as that of `sum` does:
`array_sum(ARRAY[9223372036854775807, 1, -5])` is 9223372036854775803.

| Function | Answers | Example |
|---|---|---|
| `dim_length(a, 1)` | the number of elements. An array has one dimension, so any other than 1 fails | `dim_length(ARRAY[1, 2], 1)`: `2` |
| `array_count(a)` | the number of elements that are not `NULL` | `array_count(ARRAY[1, NULL])`: `1` |
| `array_sum(a)` | the total, in the type of the elements; a NULL element adds nothing, and the sum of none is 0 | `array_sum(ARRAY[1, 2])`: `3` |
| `array_avg(a)` | the mean of the elements that are not `NULL`, a `DOUBLE`; `NULL` when there are none | `array_avg(ARRAY[1, 2])`: `1.5` |
| `array_min(a)`, `array_max(a)` | the smallest and the largest element that is not `NULL`; `NULL` when there are none | `array_max(ARRAY[3, 2])`: `3` |
| `dot_product(a, b)` | the sum of the products of the elements at the same position; a pair with a NULL adds nothing. Different lengths fail | `dot_product(ARRAY[1, 2], ARRAY[3, 4])`: `11` |
| `array_cum_sum(a)` | the running total as an array of the same length; a NULL element adds nothing | `array_cum_sum(ARRAY[1, 2, NULL, 3])`: `[1,3,3,6]` |
| `array_position(a, x)` | the position of the first element equal to `x`, counted from 1; `NULL` when there is none. A `NULL` finds the first `NULL` | `array_position(ARRAY[5, 6], 6)`: `2` |

**Aggregates.** `array_elem_sum(a)`, `array_elem_avg(a)`, `array_elem_min(a)` and `array_elem_max(a)` fold the arrays of
a group position by position, in `GROUP BY` and `SAMPLE BY`. The answer is as long as the longest array. A `NULL`
array, a `NULL` element and a position past an array's end are skipped, and a position with nothing else is `NULL`.
`array_elem_avg` answers a `DOUBLE[]` and the others the type of `a`. `first(a)` and `last(a)` give the array of the
first and last row, and `count(a)` the number of arrays that are not `NULL`. The arrays a query keeps count as its
[memory](cdb.md#91-query-memory).

**Casts.** A cast to an array or from one changes the whole value:

| Cast | Answers |
|---|---|
| `LONG[]` to `DOUBLE[]` | every element as a `DOUBLE`. It needs no `::` where the two meet: in `=`, arithmetic, `CASE`, `coalesce`, and when a `LONG[]` is written to a `DOUBLE[]` column |
| `DOUBLE[]` to `LONG[]` | each element as the cast of a `DOUBLE`: rounded, and `NULL` where a `LONG` cannot hold it. `ARRAY[1.9, -1.9, 1e300]::LONG[]` is `[2,-2,null]` |
| to `VARCHAR` | the text `[1.0,2.0]`, a `NULL` element as `null` |
| from text | the same form read back: `'[1.0, 2, null]'::DOUBLE[]`. Text with any other element gives `NULL`, and is refused as a constant, except `null` |
| to `JSON` | a JSON array of numbers; a `NULL` element, and an infinity, become `null` |
| from `JSON` | an array of numbers and nulls: `(JSON: [1, 2.5, null])::DOUBLE[]`. In a `LONG[]` a number with a fraction or an exponent, `1.0` and `1e2` too, or outside the range of `LONG` is a `NULL` element, as in the cast of one number. Any other JSON gives `NULL`, and is refused as a constant, except `null` |

A text is no array by itself: write `'[1.0]'::DOUBLE[]` in an `INSERT`, an `UPDATE` or a comparison. An array
parameter of a PostgreSQL client needs no cast in `VALUES` and in `SET`
([cdb §3.3](cdb.md#33-the-postgresql-wire)). Elsewhere, as in `INSERT … SELECT ?` and `array_sum(?)`, write
`?::DOUBLE[]`: many clients send a parameter without its type.

| Question | Answer |
|---|---|
| Written by | `INSERT` and `UPDATE` with any array expression, `read_csv` and `read_parquet`, [`/write`](cdb.md#32-post-write-rows-in-as-line-protocol), [`/ingest`](cdb.md#35-post-ingesttable-json-lines-in) into a declared column, a parameter of a [PostgreSQL client](cdb.md#33-the-postgresql-wire), and the [embedded API](cdb.md#23-inside-your-program)'s `doubleArrayColumn` and `longArrayColumn` |
| Read by | a query through [each door](cdb.md#3-the-three-doors) and the embedded API |
| `NULL` | a `NULL` array and an empty array are different values. A NULL element is NaN in a `DOUBLE[]`, and the smallest whole number in a `LONG[]` |
| Works with | `WHERE`, `IS NULL`, `CASE`, `coalesce`, `UPDATE`, `DELETE`, backups and archived partitions, and a join, `ORDER BY`, `LATEST ON` or `UNION ALL` by other columns |
| `SAMPLE BY` | fills an array with `PREV` or `NULL`. `LINEAR` or a constant leaves it `NULL` |
| Refused | `<`, `<=`, `>`, `>=`, `BETWEEN`, `IN`, `ORDER BY`, `GROUP BY`, `DISTINCT`, `min`, `max`, a key of `SAMPLE BY`, `PARTITION BY` in `LATEST ON` and in a window, a key of `DEDUP UPSERT KEYS`, the designated timestamp, `%` and `-a`. An array is no join key. The message names the type |

Why arrays work this way: [ADR 0026](adr/0026-cdb-arrays.md).

#### Binary columns

A `BINARY` column holds bytes as they are: a message's payload, an image, a certificate. cdb never reads them as text,
so any byte may stand anywhere. A value takes its own bytes plus an 8-byte offset. `BYTEA`, `BLOB` and `VARBINARY` are
other names of the type.

```sql
CREATE TABLE frames (ts TIMESTAMP, device SYMBOL, payload BINARY) TIMESTAMP(ts) PARTITION BY DAY;
INSERT INTO frames VALUES
    ('2026-06-02T06:00:00Z', 'plc-1', '\x01ff00'::BINARY),
    ('2026-06-02T06:00:01Z', 'plc-1', decode('SGVsbG8=', 'base64'));

SELECT ts, length(payload) AS bytes, encode(payload, 'hex') AS hex FROM frames;
```

```text
ts                    bytes  hex
2026-06-02T06:00:00Z  3      01ff00
2026-06-02T06:00:01Z  5      48656c6c6f
```

| Expression | Answer |
|---|---|
| `'\x01ff'::BINARY` | the bytes the hex digits write, as in PostgreSQL. The `\x` is needed. A text in any other form gives `NULL`, and is refused as a constant |
| `payload::VARCHAR` | the same form back: `\x01ff` |
| `length(payload)` | the number of bytes |
| `encode(payload, 'hex')`, `encode(payload, 'base64')` | the bytes as text, without a prefix |
| `decode(text, 'hex')`, `decode(text, 'base64')` | the bytes a text writes; `NULL` for a text that is not in that form. Base64 needs its padding |
| `convert_from(payload, 'UTF8')` | the text the bytes hold; `NULL` when they are not UTF-8 |
| `convert_to(text, 'UTF8')` | the bytes of a text |
| `a = b`, `a <> b` | whether the bytes are the same |
| `a \|\| b`, `concat(a, b, …)` | the bytes of one after the other. With a `NULL`, `\|\|` gives `NULL` and `concat` leaves it out. Every value must be a `BINARY` |

A text is no `BINARY` by itself: write the cast or `decode` in an `INSERT`, an `UPDATE` or a comparison. On the
[PostgreSQL wire](cdb.md#33-the-postgresql-wire) the `\x` form needs no cast there, and any other text is refused. JSON
has no bytes either, so a cast between `JSON` and `BINARY` is refused, and so is a `BINARY` column of `json_each`:
`encode` and `decode` say which text form you want.

| Question | Answer |
|---|---|
| Written by | `INSERT` and `UPDATE`, `read_csv` (the `\x` form, up to about 512 KiB of bytes, as a record holds 1 MiB) and `read_parquet`, [`/write`](cdb.md#32-post-write-rows-in-as-line-protocol) and [`/ingest`](cdb.md#35-post-ingesttable-json-lines-in) as base64 into a declared column, a `bytea` parameter of a [PostgreSQL client](cdb.md#33-the-postgresql-wire), and the [embedded API](cdb.md#23-inside-your-program)'s `binaryColumn` |
| Read by | a query through [each door](cdb.md#3-the-three-doors) and the embedded API's `getBinary` |
| `NULL` | a `NULL` value and an empty one are different values |
| Works with | `WHERE`, `IS NULL`, `CASE`, `coalesce`, `count`, `first`, `last`, `UPDATE`, `DELETE`, backups and archived partitions, and a join, `ORDER BY`, `LATEST ON` or `UNION ALL` by other columns |
| Refused | `<`, `<=`, `>`, `>=`, `BETWEEN`, `IN`, `ORDER BY`, `GROUP BY`, `DISTINCT`, `count(DISTINCT …)`, `UNION`, `EXCEPT`, `INTERSECT`, `min`, `max`, the functions that build JSON, a key of `SAMPLE BY`, `PARTITION BY` in `LATEST ON` and in a window, a key of `DEDUP UPSERT KEYS`, and the designated timestamp. A `BINARY` is no join key. The message names the type |

To find equal payloads, group by their text: `GROUP BY encode(payload, 'hex')`.
[ADR 0031](adr/0031-cdb-binary.md) says why the type is as it is.

#### Generated columns

`device SYMBOL GENERATED ALWAYS AS (doc ->> 'device') STORED` declares a column whose value cdb reads from a JSON
column of the same row when the row is written. You never write it yourself.
[Keep a value of a document in its own column](json.md#3-keep-a-value-of-a-document-in-its-own-column) has an example,
the rules and what it saves.

The clauses after the columns:

| Clause | What it does |
|---|---|
| `TIMESTAMP(ts)` | names a `TIMESTAMP` or `TIMESTAMP_NS` column as the **designated timestamp** |
| `PARTITION BY HOUR` \| `DAY` \| `WEEK` \| `MONTH` \| `YEAR` | cuts the table by time; needs a designated timestamp; `PARTITION BY NONE` is the same as leaving it out |
| `TTL 3 DAYS` | drops old partitions by itself; needs partitions |
| `COMPRESSION ON` | compresses closed partitions by itself; needs partitions ([section 11.2](#112-partitions-and-ttl)) |
| `DEDUP UPSERT KEYS(ts, city)` | a row with the same keys replaces the stored one; the keys include the timestamp |
| `IF NOT EXISTS` | after `CREATE TABLE`: no error when the table exists |

A table with a designated timestamp keeps its rows in time order, whatever order they arrive in. `SAMPLE BY` needs
it, and every `INSERT` must give it a value. A table without one, like `cities`, is a plain list.

`DEDUP` turns "add" into "add or replace". With `KEYS(ts, city)`, a second Madrid row for 06:00 replaces the first.
Without `DEDUP`, both rows stay.

cdb accepts `WAL` and `BYPASS WAL` after `TTL` and `COMPRESSION` and before `DEDUP`. Both use cdb's normal commit path.
A `SYMBOL` column accepts `CAPACITY n`, `CACHE` or `NOCACHE`, and `INDEX [CAPACITY n]` in that order.
The symbol capacity goes from 2 to 1,073,741,824, and to 33,554,432 without `NOCACHE`. The index capacity goes from 2
to 8,388,608. cdb rounds both up to a power of two.

### 11.2 Partitions and TTL

![Partitions and TTL: one partition per day; TTL 3 DAYS drops the three oldest, and a query for one day reads one partition](images/sql-partitions.svg)

A partition holds the rows of one stretch of time and has a name:

| `PARTITION BY` | A partition's name |
|---|---|
| `HOUR` | `2026-11-14T10` |
| `DAY` | `2026-06-01` |
| `WEEK` | `2026-W46` |
| `MONTH` | `2026-11` |
| `YEAR` | `2026` |

Partitions pay twice. A query with a time filter opens only the partitions inside it. And old data leaves by
dropping a whole partition, which is far cheaper than deleting row by row.

**TTL** (time to live) does the dropping for you. A partition goes once all of it is older than the TTL, counted
back from the newest row. In the picture, seven days of rows with `TTL 3 DAYS` keep four partitions. The check runs
each time rows are written. A newest row in the future does not hurry it: cdb then counts from the present.

| TTL | Rule |
|---|---|
| Units | `HOURS`, `DAYS`, `WEEKS`, `MONTHS`, `YEARS`, singular too, or the letters `H`, `D`, `W`, `M`, `Y` as in `2w` |
| Size | a whole number of partitions: `36 HOURS` on a `DAY` table is refused |
| Change it | `ALTER TABLE weather SET TTL 2 WEEKS` |
| Remove it | `ALTER TABLE weather SET TTL 0 DAYS` |

**Compression** makes partitions smaller and changes nothing about what a query answers. With `COMPRESSION ON`, cdb
compresses each partition by itself once a newer one follows it and no row has reached it for a minute. The newest
partition stays as it is, so saving a row costs the same.

| Compression | Statement |
|---|---|
| For a new table | `CREATE TABLE … PARTITION BY DAY TTL 30 DAYS COMPRESSION ON` |
| For a table there is | `ALTER TABLE weather SET COMPRESSION ON`, which also compresses its older partitions |
| Stop | `ALTER TABLE weather SET COMPRESSION OFF`; compressed partitions stay so |
| By hand, by name | `ALTER TABLE weather COMPRESS PARTITION LIST '2026-06-01'` |
| Back to plain files | `ALTER TABLE weather DECOMPRESS PARTITION LIST '2026-06-01'` |

What it saves, what it costs and what an older cdb says to it: [cdb §5.5](cdb.md#55-compressed-partitions).

### 11.3 ALTER, TRUNCATE, DROP

| Statement | Effect |
|---|---|
| `ALTER TABLE weather ADD COLUMN wind DOUBLE` | a new column; old rows read `NULL` |
| `ALTER TABLE weather ADD humidity LONG, station SYMBOL` | several columns; `COLUMN` is optional |
| `ALTER TABLE machine_events ADD COLUMN site SYMBOL GENERATED ALWAYS AS (doc ->> 'site') STORED` | a [generated column](json.md#3-keep-a-value-of-a-document-in-its-own-column), computed for the old rows too |
| `ALTER TABLE weather RENAME COLUMN wind TO gust` | a new name |
| `ALTER TABLE weather DROP COLUMN gust` | the column and its data go |
| `ALTER TABLE weather DROP PARTITION LIST '2026-06-01'` | whole partitions go, by name |
| `ALTER TABLE weather DROP PARTITION WHERE ts < '2026-06-02'` | every partition that lies wholly in the range |
| `ALTER TABLE weather DETACH PARTITION LIST '2026-06-01'` | hide the partition from new queries and keep its column files |
| `ALTER TABLE weather DETACH PARTITION LIST '2026-06-01' TO PARQUET` | store the partition as one detached Parquet file, including if it is already detached in column files |
| `ALTER TABLE weather ATTACH PARTITION LIST '2026-06-01'` | make the detached partition visible to new queries, rebuilding column files from Parquet as needed |
| `ALTER TABLE weather DROP DETACHED PARTITION LIST '2026-06-01'` | delete the detached partition, in any format |
| `ALTER TABLE weather COMPRESS PARTITION LIST '2026-06-01'` | write the partition's files compressed, attached or detached |
| `ALTER TABLE weather DECOMPRESS PARTITION LIST '2026-06-01'` | write them plain again |
| `ALTER TABLE weather SET COMPRESSION ON` | have cdb compress closed partitions by itself; `OFF` stops it |
| `TRUNCATE TABLE weather` | every attached row goes, the table stays |
| `DROP TABLE weather` | the table goes; refused while a [materialised view](#114-materialised-views) reads it |

What each statement answers is in [section 14.1](#141-statements). A materialised view takes
[some of them](#statements-on-the-views-own-table).

`ADD COLUMN IF NOT EXISTS`, `DROP COLUMN IF EXISTS` and `DROP TABLE IF EXISTS` turn the error into a no-op. The
designated timestamp can be neither renamed nor dropped. A `DEDUP` key, a JSON column that a generated column reads and
a table's last column cannot be dropped; the first two can be renamed.
`DROP PARTITION WHERE` takes a test on the designated timestamp only.

`DETACH`, `ATTACH`, `DROP DETACHED`, `COMPRESS` and `DECOMPRESS` apply to partitioned tables; a table with
`PARTITION BY NONE` refuses them, and `SET COMPRESSION ON` too.
Each applies its whole list in one transaction. A name that is not a partition name of the table's unit is refused.
A valid name is skipped and not counted when no partition of that name is in the state the statement needs: attached
for `DETACH`, attached or detached in column files for `DETACH … TO PARQUET`, detached in any format for `ATTACH`
and `DROP DETACHED`, in plain column files for `COMPRESS`, compressed for `DECOMPRESS`. A partition that does not exist is skipped the same way, and the statement does not fail.
`TO PARQUET` follows `DETACH` only. What a detached partition means for writes, backups, open queries, TTL, row changes
and column changes is in [cdb §7.2](cdb.md#72-remove-data-yourself). To query an archived file without attaching it, use
[`read_parquet`](#134-read-files-read_parquet-and-read_csv).

cdb has no `CREATE TABLE … AS SELECT`. Create the table, then fill it with `INSERT INTO … SELECT`. For rows that follow
the tables they come from, create a [materialised view](#114-materialised-views).

#### Change a JSON schema

After `ALTER TABLE table ALTER COLUMN column` use one of `SET SCHEMA ({…}) [FOR NEW WRITES]`,
`VALIDATE SCHEMA` or `DROP SCHEMA`. `ADD COLUMN` accepts `JSON SCHEMA ({…})`.
See [the JSON schema lifecycle](json.md#5-change-a-schema-on-an-existing-column) for when each form applies.

Why these statements have this shape:
[destructive SQL, EXPLAIN and access](adr/0012-cdb-destructive-sql-explain-and-access.md) and
[column changes, backup and IN subqueries](adr/0013-cdb-column-changes-backup-and-in-subqueries.md).

### 11.4 Materialised views

![A late row marks one day of a materialised view; the read takes the other days from the stored rows and computes the
marked one from the table](images/sql-materialized-view.svg)

A **materialised view** is a query with a name and a table of its own. The table stores the query's rows, so a read
does not compute them again. You read it like any table:

```sql
CREATE MATERIALIZED VIEW daily_high AS
SELECT ts, city, max(temp) AS high, sum(rain) AS rain FROM weather SAMPLE BY 1d;

SELECT * FROM daily_high ORDER BY ts, city;
```

```text
ts                    city    high  rain
2026-06-01T00:00:00Z  Lima    19.0  0
2026-06-01T00:00:00Z  Madrid  29.5  0
2026-06-01T00:00:00Z  Oslo    14.0  8
2026-06-02T00:00:00Z  Lima    18.5  0
2026-06-02T00:00:00Z  Madrid  31.0  0
2026-06-02T00:00:00Z  Oslo    8.0   3
```

**A read of a view answers what its query answers on the tables as they are now.** The stored rows are a cache. When a
row of `weather` is written, changed or deleted, cdb marks the days it touches. A read takes the unmarked days from the
store and computes the marked ones from `weather`, so an old answer is never handed out, whatever the refresh clause.
There are two exceptions, and they are deliberate:

- A view keeps its rows when the partitions they came from are dropped, unless its mapping is `FULL`
  ([below](#when-the-tables-under-a-view-change)).
- A view made before 1.17.0 keeps the older rules for `NULL` and for numbers, everywhere in its query
  ([upgrading §3.4](upgrading.md#34-views-made-before-1170)). Drop it and create it again to get today's.

> **Learn: a materialised view.** A plain view is a saved query: every read computes it again. A materialised view
> also saves the answer. The hard part is to notice when the answer is out of date. Many rows arrive in time order, so
> most changes touch only the newest buckets, and only those need computing again. cdb marks changes as time ranges and
> maps each one to the buckets of the view it can reach. That is why a view needs a time column.

#### The statements

| Statement | Effect |
|---|---|
| `CREATE MATERIALIZED VIEW daily_high AS SELECT …` | makes the view; `IF NOT EXISTS` before the name skips a view that exists, not a table |
| `ALTER MATERIALIZED VIEW daily_high SET REFRESH ON COMMIT` | changes when it is refreshed |
| `REFRESH MATERIALIZED VIEW daily_high` | computes and stores what is marked, now |
| `REFRESH MATERIALIZED VIEW daily_high RANGE '2026-06-01' TO '2026-06-02'` | computes and stores the buckets of that range, marked or not; both ends are included; each is a constant or `now()` |
| `REFRESH MATERIALIZED VIEW daily_high FULL` | computes and stores everything, except what is [kept](#when-the-tables-under-a-view-change); it also repairs a view whose [stored state cannot be read](#see-the-state-of-a-view) |
| `DROP MATERIALIZED VIEW daily_high` | the view and its rows go, the tables it reads stay; `IF EXISTS` skips one that is absent |

A `REFRESH` stores one partition of the view after the other, the newest first, and commits each. A partition that
cannot be stored stays marked and holds back no older one: the refresh goes on, and the statement fails once, at the
end, with the first reason. What it stored until then stays. A cancelled refresh, or one of a view that became
`invalid`, ends at once.

`CREATE` waits when a commit is being written to a table the query reads, such as that of a long `UPDATE`. It waits
for ten seconds at most and is then refused: `cannot create materialized view while apply is running`. Meanwhile the
other tables of the query are read and written as usual.

`CREATE` takes its clauses between the name and `AS`, in this order. Each is optional:

```sql
CREATE MATERIALIZED VIEW IF NOT EXISTS hourly_temp
REFRESH ON CLOSE DELAY 5m
PARTITION BY MONTH AS
SELECT ts, city, avg(temp) AS avg_temp FROM weather SAMPLE BY 1h;
```

| Clause | Means | Without it |
|---|---|---|
| `REFRESH …` | when the marked buckets are computed and stored | `REFRESH ON READ` |
| `FULL REFRESH` | lets a view hold a query whose changes cannot be mapped: such a query gets the mapping `FULL`, and any change of a table computes the whole view again. A query that can be mapped keeps its mapping and is refreshed by its ranges, with the clause or without | the query must be one that can be mapped |
| `PARTITION BY unit` | the [partitions](#112-partitions-and-ttl) of the view's own table | the unit of the first table the query reads |

The columns of the view are those of the query. Its designated timestamp is the time bucket. A view has no TTL until
you set one, and no `DEDUP` key.

#### When a view is refreshed

The clause decides who waits for the work. It does not decide whether an answer is right.

| Clause | A marked bucket is computed | Fits |
|---|---|---|
| `REFRESH ON READ` | by the first query that needs it, within the time range that query asks for; the server then stores it in the background | a view read now and then, or only in its newest part |
| `REFRESH ON COMMIT` | in the background, soon after the commit; a burst of commits counts as one | a dashboard read all the time |
| `REFRESH ON CLOSE [DELAY 5m]` | in the background, once the bucket has ended and the delay has passed | rows that arrive in time order, at most the delay late |
| `REFRESH EVERY 10m` | in the background, on a timer | many small writes, few reads |

A write never computes a view, it only marks a time range. An interval is a whole number and one of the units `n`,
`U` (microseconds), `T` (milliseconds), `s`, `m`, `h`, `d` and `w`. Months and years are refused, and so are zero and
a length below one microsecond.

A new view holds nothing yet. `ON READ` leaves it so until a query comes. The other clauses fill it in the background,
one partition after the other. A read during the fill computes what is missing. Whatever the clause, the server
stores in the background the buckets that a read had to compute.

A query with a condition on the view's time column computes only marked buckets inside that range:
`SELECT * FROM daily_high WHERE ts >= '2026-06-02'` never touches the first day. A condition on another column, such as
`city = 'Oslo'`, filters the answer and saves no computing.

#### Which queries can be a view

cdb must know which buckets a changed row can reach. It works that out from the query and calls it the **mapping**:

| Mapping | Query | A changed row marks |
|---|---|---|
| `EXACT` | one table with `SAMPLE BY`, or with `GROUP BY` a bucket of the designated timestamp: `timestamp_floor('1h', ts)`, `date_trunc('month', ts)` | its own bucket |
| `EXACT` | two such subqueries joined on the equal bucket | its own bucket |
| `BOUNDED` | `ASOF JOIN … TOLERANCE 10s`, with or without a time bucket over it | a left row its own bucket; a right row every bucket from its time to 10 seconds later |
| `FULL` | any other query with a timestamp column, under `FULL REFRESH` | the whole view |

`WHERE`, `HAVING`, computed columns, a subquery, `ORDER BY` and a `WITH` query read once are fine on top. `EXPLAIN`
answers the mapping before you create anything:

```sql
EXPLAIN CREATE MATERIALIZED VIEW daily_top AS
SELECT ts, city, max(temp) AS high, sum(rain) AS rain FROM weather SAMPLE BY 1d;
```

```text
CreateView daily_top (ts:TIMESTAMP, city:SYMBOL, high:DOUBLE, rain:LONG) timestamp=0 partition=DAY dedup=[] ttlMicros=0 REFRESH ON READ
  Input weather EXACT bucket=1d before=0us after=0us
```

The plan of the query follows these lines. `before` and `after` are how far a changed row reaches past its own time.

A query that cannot be mapped is refused, and the message says why:
`cannot create a materialized view over <reason> [view=…]`. `FULL REFRESH` accepts these:

| Query | Reason in the message |
|---|---|
| `ASOF JOIN` alone | `ASOF JOIN without TOLERANCE: a row of the right table can change any later left row` |
| no time bucket | `a query without a time bucket: it needs SAMPLE BY, or GROUP BY a bucket of the designated timestamp` |
| a `GROUP BY` without a bucket, as in `SELECT max(ts), max(temp) FROM weather` | `GROUP BY without a time key: a change moves the whole group` |
| a table without a designated timestamp | `JOIN with a table without designated timestamp: cities`, or `a table without designated timestamp: cities` where it is read alone |
| any other join | `JOIN whose sides are not matched on the same time bucket`, `CROSS JOIN: a row meets every row of the other side` |
| a window function | `a window function: a change moves the rows of other buckets` |
| `LIMIT`, `LATEST ON` | `LIMIT: a change moves which rows it keeps`, `LATEST ON: a change moves which rows it keeps` |
| `DISTINCT` | `SELECT DISTINCT: use GROUP BY with a time bucket` |
| `UNION` and the other set operations | `UNION: a row can come from either side` |
| `json_each` | `json_each: its rows have no time of their own` |
| a bucket over a bucket | `a time bucket of another time bucket: 1d of 1h` |

These are refused with `FULL REFRESH` too:

| Query | Reason in the message | Instead |
|---|---|---|
| `SAMPLE BY … FILL` | `SAMPLE BY with FILL: a bucket would depend on the ones before it` | fill when you read the view: `SELECT ts, max(high) FROM daily_high SAMPLE BY 1d FILL(PREV)` |
| `now()`, `rnd_double()` and their like | `now(): it answers otherwise each time it runs` | put the condition on the read |
| `IN (SELECT …)` | `an IN subquery: a change of its answer can change every row` | a join under `FULL REFRESH` |
| a table function | `table function read_csv: it does not tell when its rows change` | a table |
| another view | `another materialized view: daily_high` | the tables that view reads |
| a `WITH` query read twice | `a WITH query read more than once: d` | write it out twice |
| no timestamp in the answer, as in `SELECT city, max(temp) … GROUP BY city` | `a query that returns no time column`; without `FULL REFRESH` this query is refused for its `GROUP BY` first, with `GROUP BY without a time key: a change moves the whole group` | a time bucket, or `max(ts)` with `FULL REFRESH` |
| a time unit `timestamp_floor` or `date_trunc` does not take | `date_trunc(): unknown date_trunc unit [unit=HOUR]` | a unit of [section 10.3](#103-time-functions) |
| a parameter, `$1`, from any client | `cannot create a materialized view with a parameter: write its value` | the value itself |

`SCHEMA` after the name and `AS OF NOW` in the query are refused with `not supported yet`.

A view with the mapping `FULL` is stored as a whole or not at all, and a row without a time cannot be stored. `max(ts)` over an
empty table is such a row: its time is `NULL`. While the answer holds one, a refresh stores nothing, every read
computes the view and stays right, and `materialized_views()` gives the reason.

#### When the tables under a view change

| Change of a table the query reads | The view |
|---|---|
| `INSERT`, line protocol, `/ingest`, late rows, `UPDATE`, `DELETE`, `INSERT … REPLACE WHERE`, `TRUNCATE` | the buckets it reaches are marked |
| `DROP PARTITION`, `DETACH PARTITION`, a partition that TTL drops | **keeps** the stored buckets of that range as they are: the rows they came from are gone. A `FULL` view is marked whole instead |
| `ATTACH PARTITION` | its buckets are marked and follow the table again |
| a column the query reads is dropped or renamed | is `invalid`: it answers what it stored, `materialized_views()` says why, and it is not refreshed until its query runs again |
| a column is added | is marked whole, with two exceptions that make it `invalid`: the query is `SELECT *`, so its columns would change; or the query joins tables and writes a column of the same name without its table, so the name now means two columns. Write `c.w`, not `w`, in a join |
| a column the query does not read is dropped or renamed, or a `JSON` column's schema changes | is marked whole: it is computed once more, and a `*` inside the query no longer reads a dropped column. Buckets whose rows are gone are kept, except in a `FULL` view |
| `SET TTL`, compression | nothing |
| `DROP TABLE` | is refused: `refuse to drop table that materialized views read [table=weather, views=daily_high]`; drop the view first |

After a column change the query is checked again before the view answers: a read, `EXPLAIN`, `materialized_views()` and
`REFRESH` check it at once. The background refresh of an `ON COMMIT` view checks it too; when that check fails for
another reason than the query itself, it is tried again after 1 s, 2 s and so on up to 60 s, until the cause is gone.
Such a view is stored late, while a read of it stays right. A view is checked once at a time, by a statement or in the
background, and these four wait for a check under way. After 30 seconds a waiting one is refused: `cannot read a
materialized view another thread still plans [view=daily_high, waitMillis=30000]`. Send it again.

A view can be dropped while a statement that reads it starts. The statement then ends with an error, or reads the new
one if a view or a table of the same name was made meanwhile. A statement that has begun to read finishes with the rows
it began with.

One transaction marks one time range, from its first row to its last. A batch with one row of last year in it marks
everything in between.

Keeping the buckets of dropped partitions is what lets you hold raw rows for a week and their averages for years: put
a TTL on the table and a longer one, or none, on the view. Three rules come with it. A bucket that lost only some of
its rows is kept whole. A bucket is kept only if it was stored: refresh a view before you drop the rows under it. And
a row written later into a dropped partition makes all buckets of that partition live again: they are computed from the
rows the table has now, and what was kept of them is lost. So do not send late rows for days you have dropped. A `FULL`
view keeps nothing: it is computed again from the rows that are left.

A TTL on the view limits what is stored, not what a read answers. While the table still has the rows of an older
bucket, a read computes that bucket from them. It is gone from the answers once both limits have passed.

> **Learn: retention and roll-ups.** Raw readings are large and lose their value fast. Their averages are small and
> keep it. So a time-series system often stores both, each with its own age limit, and calls the averages a roll-up.
> In cdb the roll-up is a view, and the age limits are the TTL of the table and the TTL of the view.

#### Statements on the view's own table

A view is stored in a table, and some table statements work on it:

| Works on a view | Refused, as the rows are the query's |
|---|---|
| `SELECT`, in any place a table can stand | `INSERT`, `UPDATE`, `DELETE`, line protocol and `/ingest` |
| `ALTER TABLE daily_high SET TTL 5 YEARS`, `SET COMPRESSION ON`, `COMPRESS` and `DECOMPRESS PARTITION` | `TRUNCATE TABLE`, `ADD COLUMN`, `DROP COLUMN`, `RENAME COLUMN`, `ALTER COLUMN` |
| `DROP PARTITION`, `DETACH PARTITION [TO PARQUET]`, `DROP DETACHED PARTITION` | `DROP TABLE`: use `DROP MATERIALIZED VIEW` |
| `ATTACH PARTITION` of a partition detached from this view | `ATTACH PARTITION` of any other |

In SQL the refusals read `cannot insert into a materialized view [view=daily_high]`. Line protocol and `/ingest` answer
`refuse to write rows of a materialized view, its query gives them [view=daily_high]`. Dropping or detaching a partition
of the view marks its buckets, and the next read computes them again from the table. Buckets whose rows are gone from
the table cannot be computed again, so they are lost. `EXPLAIN ALTER TABLE daily_high DROP PARTITION LIST '2026-06-01'`
names them before you drop.

#### See the state of a view

Three table functions list the views. They take no argument:

```sql
SELECT view_name, refresh, state, dirty_ranges FROM materialized_views();
SELECT * FROM materialized_view_inputs() WHERE view_name = 'daily_high';
SELECT * FROM materialized_view_stats() WHERE view_name = 'daily_high' ORDER BY minute;
```

`materialized_views()` answers one row per view:

| Column | Type | Holds |
|---|---|---|
| `view_name`, `query` | `VARCHAR` | the name, and the query as it was written |
| `refresh` | `VARCHAR` | the refresh clause |
| `state` | `VARCHAR` | `valid`; `filling` while a part of the view's time that can be stored never was; `invalid` when the query no longer runs or the view's stored state cannot be read |
| `reason` | `VARCHAR` | why the view is `invalid`, or why a `FULL` view cannot be stored; else `NULL` |
| `inputs` | `VARCHAR` | the tables it reads, separated by commas |
| `dirty_ranges` | `LONG` | how many time ranges are marked |
| `dirty_since` | `TIMESTAMP` | since when; `NULL` when nothing is marked |
| `last_refresh`, `last_refresh_us` | `TIMESTAMP`, `LONG` | when the last refresh ran and how many microseconds it took; `NULL` before the first |
| `stored_rows` | `LONG` | the rows in the view's table |

Marked ranges are normal, with `ON READ` above all: they say what the next read or refresh computes, not that an
answer is wrong. `filling` is normal too. An `ON READ` view stays so until all of it was asked for, and an `ON CLOSE`
view because the time still to come is not stored. A `REFRESH MATERIALIZED VIEW` without a range makes either `valid`.
Three kinds of buckets do not count, as no refresh can store them: those whose rows were dropped before they were
stored, those in a detached partition of the view, and those older than the view's TTL. One view stays `filling` after
a refresh: a `FULL` view whose answer holds a row without a time, and `reason` says so.

An `invalid` view answers what it stored, but for the last reason below. How it becomes `valid` again depends on the
reason:

| Reason starts with | Do |
|---|---|
| `query no longer plans` | undo the change of the table: rename the column back, or drop the one that was added. Else drop the view and create it again |
| `cannot read its state` | `REFRESH MATERIALIZED VIEW daily_high FULL`: it computes everything again and keeps the buckets whose rows are gone. A restart alone helps only when the file can be read again and no table of the view changed meanwhile, in its rows, partitions or columns |
| `its bucket has no unit of time` | drop the view and create it again with a unit, such as `'1h'`. Release 1.16.0 took a bucket such as `'1-'`; from 1.17.0 on such a view is neither read nor refreshed |

`materialized_view_inputs()` answers one row per view and table it reads: `view_name`, `table_name`, `mapping`,
`input_txn` (the table's last transaction) and `reflected_txn` (the last one the stored rows include, `NULL` if none).

`materialized_view_stats()` answers one row per view and minute in which it was refreshed or a read had to compute. It
covers the 60 minutes up to the last such minute of the view, so quiet minutes in between count and have no row. The
numbers live in memory and start again with the server.

| Column | Type | Holds |
|---|---|---|
| `view_name`, `minute` | `VARCHAR`, `TIMESTAMP` | the view and the start of the minute |
| `refreshes`, `refreshed_buckets`, `replaced_rows`, `refresh_us` | `LONG` | the refreshes, the buckets they computed, the rows they wrote and the microseconds they took |
| `reads`, `read_buckets`, `read_rows`, `read_us` | `LONG` | the same of reads that had to compute: how many, their buckets, their rows and their time |

If `read_us` grows, readers pay for the view: `ON COMMIT` or `ON CLOSE` moves that work to the background.

`EXPLAIN SELECT * FROM daily_high` shows what a read does: a `ViewScan` line, the tables with their mapping, the scan of
the stored rows and the plan that computes the marked ones.

#### Limits of a view

| Limit | What it means for you |
|---|---|
| 1,024 time ranges to compute for each table a view reads | past it the two nearest join, and more is computed again than changed. Ranges of dropped rows have no bound and never join: a view never freezes a day whose rows are still there |
| a view counts as a table | toward the [1,000 tables](cdb.md#9-limits) of a database |
| a view reads tables only | not another view |
| each table is read at its own instant | a view over two tables, like any query over two, does not see both at one instant while they are written |

Drop the views of this section before you go on; `weather` stays:

```sql
DROP MATERIALIZED VIEW IF EXISTS daily_high;
DROP MATERIALIZED VIEW IF EXISTS hourly_temp;
```

How it works inside: [the cdb module](modules/cdb.md). Why it has this shape:
[ADR 0035](adr/0035-cdb-materialised-views.md).

## 12. Change rows: INSERT, UPDATE, DELETE

Work on a copy, so that the earlier examples keep their answers:

```sql
CREATE TABLE lab (
    ts TIMESTAMP, city SYMBOL, temp DOUBLE, rain LONG, sunny BOOLEAN, note VARCHAR
) TIMESTAMP(ts) PARTITION BY DAY;

INSERT INTO lab SELECT * FROM weather;
```

The copy answers 12, the rows written. Run the statements below in this order to get the answers shown:

| Statement | Effect | Answer |
|---|---|---|
| `INSERT INTO lab (ts, city, temp) VALUES ('2026-06-03T06:00:00Z', 'Lima', 21)` | names the columns; the others read `NULL` | 1 |
| `UPDATE lab SET note = 'storm', rain = rain + 10 WHERE city = 'Oslo' AND ts = '2026-06-01T12:00:00Z'` | changes columns of the rows that pass | 1 |
| `DELETE FROM lab WHERE city = 'Lima'` | removes the rows that pass | 3 |

Every statement answers the number of rows it wrote, changed or removed. An `INSERT` without a column list takes
one value per column, in the table's order, a generated column left out.

The rules that save you from surprises:

- **Types must fit.** A `LONG` goes into a `DOUBLE` column. A text does not go into a number column:
  `cannot insert value of other type [column=temp, type=VARCHAR, target=DOUBLE]`.
- **A timestamp** can be ISO text such as `'2026-06-03T06:00:00Z'` or a value from `now()`. A numeric timestamp
  uses the target column's unit, microseconds for `TIMESTAMP` and nanoseconds for `TIMESTAMP_NS`.
- **`UPDATE` cannot move a row in time**, nor change a `DEDUP` key. It sets each column once.
- **No `WHERE` means every row.** `DELETE FROM lab` empties the table.
- **Mind `NULL` in `DELETE`.** `DELETE FROM lab WHERE temp != 31.0` keeps the row whose `temp` is `NULL`.
  `WHERE temp IS DISTINCT FROM 31.0` removes it too ([section 4.2](#42-null-the-missing-value)).
- **Each statement publishes one snapshot.** A query that started earlier still sees the table as it stood.
  An `UPDATE`, `DELETE` or another direct commit that reports `commit in doubt` after writing its checkpoint
  can leave the change visible. After a power loss, either checkpoint may survive.
- **A write can finish with durability unconfirmed.** A durable `INSERT` whose wait fails or runs out, or a
  rewrite whose checkpoint folder force fails after publication, raises `CommitInDoubtException` from
  `Cdb.run`. It extends `CdbException` and its `written()` method returns `true`. PostgreSQL wire clients
  receive SQLSTATE `40003` and the same message. Check the state with a fresh read before retrying.
- **A write can fail and come back.** When the force of the log fails, or the log cannot be cut back after a failed
  write, the same exception says so with `written()` `false`: no read sees the rows, and the table refuses writes until
  cdb is restarted, which brings the rows back if their record is whole. Look for them after the restart, before you
  send them again.
  See [write durability](cdb.md#6-how-a-write-becomes-durable).

To remove a whole day, `DROP PARTITION` is cheaper than `DELETE`. For high-volume writes, cdb has a second door
that needs no SQL: line protocol, in [cdb](cdb.md).

### 12.1 Replace the rows of a time range

`INSERT INTO table REPLACE WHERE range query` takes the rows of a time range out and puts the query's rows in, as one
change. Use it to compute a day again: a second run leaves the same rows instead of adding them twice.

```sql
INSERT INTO lab REPLACE WHERE ts IN '2026-06-02'
SELECT * FROM weather WHERE ts IN '2026-06-02';
```

This gives `lab` the second day as `weather` has it. It answers 5, the rows written; the rows that went are not counted.

| Question | Answer |
|---|---|
| What the range can be | `IN` with one interval or a list, `BETWEEN`, `=`, `<`, `<=`, `>` and `>=` between the designated timestamp and constants or `now()`, joined by `AND` and `OR`: `ts >= '2026-06-01' AND ts < '2026-07-01'`. One end may be open: `ts >= '2026-06-01'` |
| Where the new rows come from | a query, or `VALUES`. A column list goes before `REPLACE`: `INSERT INTO lab (ts, city) REPLACE WHERE …` |
| What the query sees | the table as it stood before the statement, so it may read the table it writes |
| A query with no rows | empties the range |
| What a reader sees | the rows from before or those from after, also when it opens the table after a crash |
| Other writers | wait. The statement takes the table's writer first and reads after, so it misses no commit answered before |
| Which files change | a partition wholly in the range is dropped, one the range cuts is written anew, the others keep their files |
| Memory | the new rows, and the rows that stay in a partition the range cuts, wait in memory for the commit, within the [query memory](cdb.md#91-query-memory), half the Java heap by default. An `INSERT … SELECT` of as many rows needs the same. Split a longer range into several statements |

Everything an `INSERT` does to a row holds here too: generated columns, `DEDUP`, JSON schemas, the TTL, the storage
limit and the disk check. A statement whose query has no rows only frees space, so the storage limit does not refuse it.

cdb refuses the statement, and nothing changes, in these cases:

| Refused | The message begins |
|---|---|
| a new row outside the range | `cannot replace rows by a row outside the range` |
| a new row whose timestamp is `NULL` | from a query `cannot replace rows by a row with a NULL timestamp`, in `VALUES` `cannot insert NULL designated timestamp` |
| any other condition, such as one on another column | `cannot replace rows by this condition` |
| a table without a designated timestamp | `cannot replace rows of a table without designated timestamp` |
| a range that touches a detached partition | `refuse change of rows in detached partition` |

`REPLACE` is no reserved word: `replace(s, old, new)` is a function and `replace` can name a column.
[Rebuild derived rows](json.md#6-keep-several-document-versions-and-rebuild-derived-rows) uses the statement from raw
documents to a proven second run. Why it has this shape: [ADR 0029](adr/0029-cdb-replace-where.md).

## 13. Inspect

### 13.1 SHOW and the catalogue functions

| Statement | Answers |
|---|---|
| `SHOW TABLES` | the table names |
| `SHOW COLUMNS FROM weather` | one row per column: name, type, whether it is the designated timestamp or a `DEDUP` key |
| `SHOW CREATE TABLE weather` | the `CREATE TABLE` statement that rebuilds the table, or the `CREATE MATERIALIZED VIEW` statement of a view, followed by an `ALTER TABLE` for its TTL and one for its compression if it has them; run them one after the other |
| `SHOW PARTITIONS FROM weather` | one row per partition, attached and detached, oldest first; its columns are below |
| `SHOW WAL`, `SHOW WAL FROM weather` | the state of each table's write log |
| `SHOW STORAGE` | the bytes each table takes on disk, then the whole data root's, with the storage limit and free space. A table whose startup recovery failed is `degraded`, with the cause in `error` ([cdb guide](cdb.md#76-disk-space)) |

`SHOW PARTITIONS` and `table_partitions` answer these columns:

| Column | Type | Holds |
|---|---|---|
| `index` | `LONG` | the row's position in the list, from 0 |
| `partitionBy` | `SYMBOL` | the table's `PARTITION BY` unit, as `DAY` |
| `name` | `VARCHAR` | the partition's name, as in [section 11.2](#112-partitions-and-ttl) |
| `minTimestamp`, `maxTimestamp` | `TIMESTAMP` | the first and last designated timestamp of its rows, floored to whole microseconds |
| `numRows` | `LONG` | its rows |
| `diskSize` | `LONG` | the size in bytes of the column files or the `data.parquet` file |
| `active` | `BOOLEAN` | `true` for the newest attached partition only; a detached partition is never active |
| `tableName` | `VARCHAR` | the table's name |
| `state` | `SYMBOL` | `attached`, or `detached` for a partition hidden from new queries |
| `format` | `SYMBOL` | `native` for plain column files, or for a mix of plain and compressed parts, `compressed` for compressed ones, or `parquet` for a partition detached `TO PARQUET` |

The same facts come as table functions, which you can filter, join and sort like any table:

```sql
SELECT table_name, designatedTimestamp, partitionBy FROM tables()
WHERE table_name IN ('cities', 'weather') ORDER BY table_name;
```

```text
table_name  designatedTimestamp  partitionBy
cities      NULL                 NONE
weather     ts                   DAY
```

| Table function | Answers |
|---|---|
| `tables()`, `show_tables()` | one row per table. In `tables()`, `table_suspended` is true if the table failed to recover at startup. Find the cause in `wal_tables()` or `SHOW STORAGE`. `matView` is true and `table_type` is `M` for a [materialised view](#114-materialised-views) |
| `materialized_views()` | one row per materialised view: its query, refresh clause, state and what it has yet to store ([section 11.4](#see-the-state-of-a-view)) |
| `materialized_view_inputs()` | one row per view and table it reads, with the mapping and how far the stored rows follow the table |
| `materialized_view_stats()` | one row per view and minute: what refreshes and reads computed, and the time it took |
| `table_columns('weather')`, `show_columns('weather')` | the columns of a table |
| `show_create_table('weather')` | the row of `SHOW CREATE TABLE weather` |
| `table_partitions('weather')` | the rows of `SHOW PARTITIONS FROM weather` |
| `wal_tables()`, `show_wal()`, `show_wal('weather')`, `wal_apply_stats()` | the write log's state and counters |
| `storage()` | the rows of `SHOW STORAGE` |
| `long_sequence(n)` | the numbers 1 to `n` in a column `x` |
| `json_each(doc)`, `json_each(doc COLUMNS(name TYPE, …))` | one row per element or member of a JSON value, its members as typed columns with `COLUMNS`, its argument a column of a table to the left, or of the row around a [subquery over one row's array](json.md#24-compute-over-the-array-of-each-row) ([JSON guide](json.md#23-turn-arrays-into-rows-and-rows-into-arrays)) |
| `read_parquet('path')`, `read_csv('path')`, `read_csv('path', 'name TYPE, …')` | the rows of files in the server's files folder ([section 13.4](#134-read-files-read_parquet-and-read_csv)) |

The WAL listings include tables whose recovery failed at startup. These rows have `suspended` set and report the
cause in `errorMessage` or `last_error`, with NULL for unavailable runtime statistics.

A PostgreSQL client learns a schema from `information_schema.columns`, and cdb answers it: one row per column of
every table, with `table_catalog` (`cdb`), `table_schema` (`public`), `table_name`, `column_name`, `ordinal_position`
(from 1), `column_default` (NULL), `is_nullable` (`YES`) and `data_type`, PostgreSQL's name for the type the wire sends
the column as (`bigint`, `double precision`, `boolean`, `timestamp without time zone`, `character varying`, `json`,
`uuid`, `bytea`; an array is `ARRAY`).
It is the only schema-qualified name a `FROM` reads:

```sql
SELECT table_name, column_name, data_type FROM information_schema.columns
WHERE table_schema NOT IN ('pg_catalog', 'information_schema') ORDER BY table_name, ordinal_position;
```

`long_sequence` makes practice data together with four generators:

```sql
SELECT timestamp_sequence('2026-06-01', 3600000000) AS ts, rnd_symbol('a', 'b') AS tag, rnd_double() AS v
FROM long_sequence(1000);
```

`timestamp_sequence(start, step)` counts up in microseconds, here one hour a row. `rnd_symbol` picks one of its
texts and `rnd_double` a number between 0 and 1. The fourth, `rnd_uuid4()`, makes a
[`UUID`](#uuid-columns).

### 13.2 EXPLAIN: see the plan

Put `EXPLAIN` before any statement. cdb answers the plan and runs nothing, so it is safe before a `DELETE`.

```sql
EXPLAIN SELECT city, avg(temp) AS avg_temp FROM weather
WHERE temp > 10 GROUP BY city ORDER BY avg_temp DESC LIMIT 2;
```

```text
Limit 0, 2 -- serial
  Sort [$1 desc] -- serial
    Aggregate keys=[city:SYMBOL=$1] aggs=[avg_temp:DOUBLE=avg($2)] -- parallel over frames
      Scan weather [0, 1, 2, 3, 4, 5] [-inf, +inf) terms [$2 > 10.0] -- reads [city, temp], selects on [temp], frames on the pool
```

Read it from the bottom up. It is the picture of section 2, drawn by cdb. The scan drops the rows that fail
`temp > 10` itself, so the plan has no step for the `WHERE`. A condition the scan cannot test, such as
`temp > rain`, gets a step of its own, `Filter`.

| In the plan | Means |
|---|---|
| indentation | each step reads the rows of the step below it |
| `$2` | column number 2 of the step below, counted from 0 |
| `Scan weather … reads [city, temp]` | of six columns, cdb opens the two the query names |
| `[-inf, +inf)` | the time range the scan covers: here, all of it |
| `spans [a, b), [c, d)` | the stretches of time inside that range that the scan reads, for a condition such as `ts < a OR ts >= b` |
| `terms [$2 > 10.0]` | a test the scan applies while it reads; a row that fails goes no further |
| `-- parallel over frames`, `-- serial` | whether the step runs on several cores or one |

Add `ts IN '2026-06-02'` to the query and the scan's range becomes `[2026-06-02T00:00:00Z, 2026-06-03T00:00:00Z)`:
proof that the time filter skips the other partitions. A change explains itself too:
`EXPLAIN DELETE FROM weather WHERE city = 'Lima'` answers `Delete weather where =($1, 'Lima')`. Before
`CREATE MATERIALIZED VIEW` it says which changes of a table reach which buckets of the view
([section 11.4](#which-queries-can-be-a-view)).

> **Learn: a query plan.** A plan is a tree of small machines, each doing one job: read, filter, fold, sort, cut.
> Rows flow from the leaves to the root, and each machine asks the one below for its next rows. This design, called
> the *iterator model*, lets a database build any query from a dozen parts. It also explains speed: a machine low in
> the tree that drops rows early saves work for all the machines above. When a cdb query is slow, read its plan and
> ask which step sees more rows than it needs.

### 13.3 BACKUP

`BACKUP TO '/absolute/folder'` copies every table into a new folder and answers the number of tables copied. The
folder must not exist yet. Restoring is a server task, in [cdb](cdb.md). What a backup keeps of detached partitions
and of materialised views is in [cdb §7.4](cdb.md#74-backup).

### 13.4 Read files: read_parquet and read_csv

Two table functions read files instead of tables. A query can use them wherever a table can stand: in `FROM`, in any
join, in a subquery, in `WITH`, and as the source of `INSERT INTO … SELECT`. They only read.

| Call | Reads |
|---|---|
| `read_parquet('path')` | Parquet files, uncompressed or compressed with GZIP, Snappy or Zstandard |
| `read_csv('path')` | CSV files with a header line; every column is `VARCHAR` |
| `read_csv('path', 'name TYPE, …')` | the same, with a type for each column listed; the others stay `VARCHAR` |

Every argument is a text constant. The path is relative to the server's files folder, which the server's owner names
with `--files-dir`. Without that option both functions are refused. A path that leaves the folder is refused too:
[cdb §4.2](cdb.md#42-the-files-folder) has the rules.

To run the examples, stop cdb, make the folder with `mkdir -p files/weather`, and start cdb with the command you used
before and `--files-dir files` at its end.

**Join an archived day to live rows.** Archive June 1 from `weather` as Parquet:

```sql
ALTER TABLE weather DETACH PARTITION LIST '2026-06-01' TO PARQUET;
```

Its file is `weather/2026-06-01.<number>/data.parquet` in the data root. Copy it into the files folder:

```sh
cp cdb-data/db/weather/2026-06-01.*/data.parquet files/weather/2026-06-01.parquet
```

`weather` now answers June 2 only. This query compares each of its readings with the one a day earlier, from the file:

```sql
SELECT w.city, w.ts, w.temp, d.temp AS day_before, w.temp - d.temp AS change
FROM weather w JOIN read_parquet('weather/2026-06-01.parquet') d
    ON w.city = d.city AND w.ts = dateadd('d', 1, d.ts)
ORDER BY w.ts, w.city;
```

```text
city    ts                    temp  day_before  change
Madrid  2026-06-02T06:00:00Z  19.5  18.0        1.5
Oslo    2026-06-02T06:00:00Z  8.0   9.5         -1.5
Madrid  2026-06-02T12:00:00Z  31.0  29.5        1.5
Oslo    2026-06-02T12:00:00Z  NULL  14.0        NULL
```

To follow the rest of this page, bring the day back with
`ALTER TABLE weather ATTACH PARTITION LIST '2026-06-01'`.

**Several files.** A `*` in the last part of the path stands for any characters, so
`read_parquet('weather/*.parquet')` reads every day in that folder as one table, in the order of the names. All files
must have the same column names and types; otherwise the error names the file and the column. A pattern that matches
no file is refused. As in a shell, `*` skips names that start with a dot. No other pattern character exists.

**A Parquet column** gets the type that holds its values:

| In the file | In cdb |
|---|---|
| `BOOLEAN` | `BOOLEAN` |
| `INT32`, `INT64` and the integer types on them, except unsigned 64-bit | `LONG` |
| `FLOAT`, `DOUBLE`, `DECIMAL` | `DOUBLE` |
| `STRING` | `VARCHAR`, which must be UTF-8 |
| `BINARY` without a type | `BINARY`; where it holds text, `convert_from(column, 'UTF8')` reads it |
| `JSON` | `JSON` |
| `TIMESTAMP` in milliseconds or microseconds, `DATE` | `TIMESTAMP`; a date is its midnight |
| `TIMESTAMP` in nanoseconds | `TIMESTAMP_NS` |
| `UUID` | `UUID` |
| `LIST` of `DOUBLE` | `DOUBLE[]` |
| `LIST` of signed 64-bit whole numbers | `LONG[]` |

A time without a zone is read as UTC. An absent value is `NULL`. cdb cannot read any other column: a nested one, a
`LIST` of another type, a `MAP` or an `INT96`, for example. A query that does not name such a column runs; one that
names it, or says `SELECT *`, is refused with the column's name. A file that cdb archived keeps cdb's own column types.

**A CSV file** follows RFC 4180. A comma ends a field and a line break ends a record. A field in double quotes can hold
both, and a doubled quote for one quote. The text is UTF-8; a byte order mark at the start is skipped. An empty field
is `NULL`, and `""` is an empty text. A listed type converts its field as `CAST` does, except that text that does not
convert ends the statement. An array type reads the text form of an array, in double quotes for its commas:
`"[1.0,2.0]"`. The error gives the file, the line and the column. Make a file of two lines to see one:

```sh
printf 'city,population\nMadrid,many\n' > files/cities.csv
```

```sql
SELECT city, population FROM read_csv('cities.csv', 'population LONG');
```

```text
cannot convert CSV value [file=cities.csv, line=2, column=population, type=LONG, value=many]
```

The same holds for a quote in the wrong place and for a record with too few or too many fields. In the list of types, a
name that holds a space or a comma goes in double quotes.

**Time.** The rows of a Parquet file that cdb archived keep their designated timestamp, so `SAMPLE BY` and `ASOF JOIN`
work on them directly. So do the rows of a pattern when each file starts where the one before it ended. For any other
file, sort in a subquery first:
`ASOF JOIN (SELECT * FROM read_csv('cal.csv', 'ts TIMESTAMP, bias DOUBLE') ORDER BY ts) c`.

**What it costs.** cdb reads only the columns the query uses, a part at a time, so a file can be larger than the
memory. A Parquet file also stores the smallest and largest value of each part, called a row group, and cdb skips the
groups that a `WHERE` on a column and a constant rules out (on a `UUID` column, only with `=`). A CSV file is always
read whole, on one thread; the row groups of a Parquet file are read on several cores.
[`EXPLAIN`](#132-explain-see-the-plan) shows the files, the test and the columns:

```sql
EXPLAIN SELECT city, ts, temp FROM read_parquet('weather/2026-06-01.parquet') WHERE ts >= '2026-06-01T12:00:00Z';
```

```text
Project [city:SYMBOL=$1, ts:TIMESTAMP=$0, temp:DOUBLE=$2] -- serial
  Filter >=($0, 2026-06-01T12:00:00Z) -- serial
    FileScan read_parquet[weather/2026-06-01.parquet] terms [$0 >= 1780315200000000] -- reads [ts, city, temp], row groups on the pool
```

A row that the `WHERE` skips is not always converted, so an error in it can go unreported. A file that is changed,
replaced or removed while a statement reads it ends the statement with an error that names the file.

**Import a file.** cdb has no `COPY`. To import a CSV file, write
`INSERT INTO cities SELECT city, country, population FROM read_csv('cities.csv', 'population LONG')`.

Why files are read this way: [ADR 0024](adr/0024-cdb-external-files.md).

## 14. Reference

### 14.1 Statements

| Statement | Answers |
|---|---|
| `SELECT …`, `WITH …`, a set operation, a bare table name | rows |
| `CREATE TABLE` | zero |
| `ALTER TABLE … ADD COLUMN` \| `DROP COLUMN` \| `RENAME COLUMN` \| `SET TTL` \| `SET COMPRESSION` \| `ALTER COLUMN … SET SCHEMA` \| `VALIDATE SCHEMA` \| `DROP SCHEMA` | zero |
| `ALTER TABLE … DROP PARTITION LIST` \| `WHERE` | the partitions dropped |
| `ALTER TABLE … DETACH PARTITION LIST [TO PARQUET]` \| `ATTACH PARTITION LIST` \| `DROP DETACHED PARTITION LIST` | the partitions detached, converted, attached or dropped; skipped names are not counted |
| `ALTER TABLE … COMPRESS PARTITION LIST` \| `DECOMPRESS PARTITION LIST` | the partitions changed; skipped names are not counted |
| `DROP TABLE` | zero |
| [`CREATE MATERIALIZED VIEW`](#114-materialised-views), `ALTER MATERIALIZED VIEW … SET REFRESH`, `DROP MATERIALIZED VIEW` | zero |
| `REFRESH MATERIALIZED VIEW` | the rows it stored |
| `TRUNCATE TABLE` | the attached rows removed |
| `INSERT`, with [`REPLACE WHERE`](#121-replace-the-rows-of-a-time-range) or without | the rows written; the rows replaced are not counted |
| `UPDATE`, `DELETE` | the rows changed or removed |
| `SHOW TABLES` \| `COLUMNS` \| `CREATE TABLE` \| `PARTITIONS` \| `WAL` \| `STORAGE` | rows |
| `BACKUP [DATABASE] TO 'folder'` | the tables copied |
| `EXPLAIN <statement>` | one `QUERY PLAN` row per line of the plan; the statement does not run |

The embedded API answers each count above. HTTP answers the same counts as `{"dml":"OK","updated":n}`, with one
exception: `CREATE TABLE` answers `{"ddl":"OK"}`. On the PostgreSQL wire only `INSERT`, `UPDATE` and `DELETE`
carry their count in the command tag. `CREATE`, `ALTER`, `DROP` and `TRUNCATE` answer a tag such as `ALTER TABLE`, for
a materialised view too, and `BACKUP` and `REFRESH` answer that word alone.

For prepared statements, PostgreSQL Describe reports parameterized cast result types, one text column for
`EXPLAIN` and no result columns for writes. Execute evaluates the bound values and can reject them even if
Describe succeeded. See [the PostgreSQL wire guide](cdb.md#33-the-postgresql-wire).

Each request takes one statement. The PostgreSQL wire splits a simple query on `;` first. The PostgreSQL wire also
answers a few statements itself, before cdb's SQL sees them, so they work only there: `SELECT version()` answers
`PostgreSQL 12.3, compiled by cdb <version>, 64-bit`, `SELECT current_schema()` answers `public`, and `SET`,
`RESET`, `SHOW <setting>`, `BEGIN`, `COMMIT` and `ROLLBACK` are accepted for drivers. A refusal reads
`cannot <do something> [name=value, …]`, and a parse error gives the position:
`unexpected token [expected=BY, found=city, position=…]`.

### 14.2 Grammar

> **Learn: a grammar.** A grammar is the complete rule book of a language, short enough to read. Each line names a
> part and says what it is made of. The notation below is EBNF: `[ ]` means optional, `{ }` means "repeat as often as
> you like", `|` means "or", and quoted words are keywords. cdb's parser has one function per line of this grammar,
> a design called *recursive descent*. If your statement cannot be built from these rules, cdb refuses it.

Keywords are accepted in any case.

```
statement      ::= ( query | create_table | alter_table | drop_table | truncate | insert | update | delete | show
                   | create_view | alter_view | refresh_view | drop_view | backup | "EXPLAIN" statement ) [ ";" ]
query          ::= [ "WITH" cte { "," cte } ] set_expr [ "ORDER BY" order_item { "," order_item } ] [ rows ]
rows           ::= "LIMIT" limit [ "OFFSET" expr ] | "OFFSET" expr [ "LIMIT" limit ]
                   -- beside OFFSET, one limit that is not negative
cte            ::= name "AS" "(" query ")"                       -- non-recursive: sees only the CTEs before it
set_expr       ::= intersect_expr { ( "UNION" [ "ALL" ] | "EXCEPT" ) intersect_expr }
intersect_expr ::= operand { "INTERSECT" operand }
operand        ::= "(" query ")" | select | from select_tail     -- a FROM clause alone is SELECT * FROM it
select         ::= "SELECT" [ "ALL" | "DISTINCT" ] expr [ alias ] { "," expr [ alias ] } [ "FROM" from ] select_tail
select_tail    ::= [ "WHERE" expr ]
                   [ "LATEST" "ON" name "PARTITION" "BY" name { "," name } ]
                   [ "SAMPLE" "BY" integer unit [ "FILL" "(" fill { "," fill } ")" ]
                                         [ "ALIGN" "TO" "CALENDAR" ] ]  -- ALIGN TO FIRST OBSERVATION is refused
                   [ "GROUP BY" expr { "," expr } ] [ "HAVING" expr ]
unit           ::= "n" | "U" | "T" | "s" | "m" | "h" | "d" | "M" | "y"   -- case-sensitive, n requires TIMESTAMP_NS
fill           ::= word | [ "-" ] number                            -- NONE, NULL, PREV, LINEAR or a constant
from           ::= from_item { join_kind from_item [ "ON" expr ] -- ON required except for CROSS
                             | "ASOF" "JOIN" from_item [ "ON" asof_keys ] [ tolerance ] }
join_kind      ::= "JOIN" | "INNER" "JOIN" | "LEFT" [ "OUTER" ] "JOIN" | "CROSS" "JOIN"
asof_keys      ::= name | "(" name { "," name } ")" | expr      -- expr: "=" between columns, joined by AND
tolerance      ::= "TOLERANCE" integer ( "n" | "U" | "T" | "s" | "m" | "h" | "d" | "w" )
from_item      ::= ( "(" query ")" | string | name "(" [ expr { "," expr } ] ")" | name "." name | name ) from_suffix
                   -- name "." name: only information_schema.columns
                   -- name "(" … ")": a table function; read_parquet "(" string ")"
                   -- and read_csv "(" string [ "," string ] ")" read files
from_suffix    ::= [ "TIMESTAMP" "(" name ")" ] [ alias ] [ "TIMESTAMP" "(" name ")" ]
                   -- names an ASOF input's timestamp; read and ignored elsewhere
alias          ::= "AS" any_name | name
order_item     ::= expr [ "ASC" | "DESC" ] [ "NULLS" ( "FIRST" | "LAST" ) ]
limit          ::= "ALL" | expr [ "," expr ]                       -- n, -n (the last n), lo, hi; NULL is no limit

create_table   ::= "CREATE" "TABLE" [ "IF" "NOT" "EXISTS" ] name "(" create_column { "," create_column } ")"
                   [ "TIMESTAMP" "(" name ")" ] [ "PARTITION" "BY" word ] [ "TTL" number word ]
                   [ "COMPRESSION" ( "ON" | "OFF" ) ]
                   [ "BYPASS" "WAL" | "WAL" ] [ "DEDUP" "UPSERT" "KEYS" "(" name { "," name } ")" ]
create_column  ::= column_spec [ "DESIGNATED" [ "PARTITION" "BY" word ] ]  -- TIMESTAMP or TIMESTAMP_NS
column_spec    ::= name type ( [ symbol_options ] [ generated ] | json_schema [ "FOR" "NEW" "WRITES" ] )
generated      ::= "GENERATED" "ALWAYS" "AS" "(" expr ")" "STORED"   -- one lookup in a JSON column
symbol_options ::= [ "CAPACITY" integer ] [ "CACHE" | "NOCACHE" ] [ "INDEX" [ "CAPACITY" integer ] ]
                                                   -- only for SYMBOL
json_schema    ::= "SCHEMA" "(" json_object ")"   -- only for JSON, raw object text
alter_table    ::= "ALTER" "TABLE" name ( "SET" "TTL" number word
                                        | "SET" "COMPRESSION" ( "ON" | "OFF" )
                                        | "ADD" [ "COLUMN" ] [ "IF" "NOT" "EXISTS" ] column_spec
                                                   { "," [ "IF" "NOT" "EXISTS" ] column_spec }
                                        | "DROP" "PARTITION" ( "LIST" string { "," string } | "WHERE" expr )
                                        | "DETACH" "PARTITION" "LIST" string { "," string } [ "TO" "PARQUET" ]
                                        | ( "ATTACH" | "DROP" "DETACHED" | "COMPRESS" | "DECOMPRESS" ) "PARTITION"
                                                   "LIST" string { "," string }
                                        | "DROP" "COLUMN" [ "IF" "EXISTS" ] name
                                        | "RENAME" "COLUMN" name "TO" name
                                        | "ALTER" "COLUMN" name ( json_set_schema | "VALIDATE" "SCHEMA" | "DROP" "SCHEMA" ) )
json_set_schema ::= "SET" json_schema [ "FOR" "NEW" "WRITES" ]
drop_table     ::= "DROP" "TABLE" [ "IF" "EXISTS" ] name
create_view    ::= "CREATE" "MATERIALIZED" "VIEW" [ "IF" "NOT" "EXISTS" ] name [ refresh ] [ "FULL" "REFRESH" ]
                   [ "PARTITION" "BY" word ] "AS" query
refresh        ::= "REFRESH" ( "ON" "READ" | "ON" "COMMIT" | "ON" "CLOSE" [ "DELAY" interval ] | "EVERY" interval )
interval       ::= integer ( "n" | "U" | "T" | "s" | "m" | "h" | "d" | "w" )   -- as in 5m, at least one microsecond
alter_view     ::= "ALTER" "MATERIALIZED" "VIEW" name "SET" refresh
refresh_view   ::= "REFRESH" "MATERIALIZED" "VIEW" name [ "RANGE" expr "TO" expr | "FULL" ]
drop_view      ::= "DROP" "MATERIALIZED" "VIEW" [ "IF" "EXISTS" ] name
truncate       ::= "TRUNCATE" "TABLE" name
backup         ::= "BACKUP" [ "DATABASE" ] "TO" string
insert         ::= "INSERT" "INTO" name [ "(" name { "," name } ")" ] [ "REPLACE" "WHERE" expr ]
                   ( "VALUES" "(" expr { "," expr } ")" { "," "(" expr { "," expr } ")" } | query )
update         ::= "UPDATE" name "SET" name "=" expr { "," name "=" expr } [ "WHERE" expr ]
delete         ::= "DELETE" "FROM" name [ "WHERE" expr ]
show           ::= "SHOW" ( "TABLES" | "COLUMNS" "FROM" name | "CREATE" "TABLE" name | "PARTITIONS" "FROM" name
                          | "WAL" [ "FROM" name ] | "STORAGE" )

expr           ::= and_expr { "OR" and_expr }
and_expr       ::= not_expr { "AND" not_expr }
not_expr       ::= "NOT" not_expr | predicate
predicate      ::= concat { comp_op concat | "IS" [ "NOT" ] ( "NULL" | "TRUE" | "FALSE" | "UNKNOWN" )
                          | "IS" [ "NOT" ] "DISTINCT" "FROM" predicate
                          | [ "NOT" ] "IN" ( "(" ( query | expr { "," expr } ) ")" | concat )
                                                   -- a query when SELECT or WITH follows the bracket
                          | [ "NOT" ] "BETWEEN" [ "SYMMETRIC" ] concat "AND" concat
                          | [ "NOT" ] ( "LIKE" | "ILIKE" ) concat }
comp_op        ::= "=" | "!=" | "<>" | "<" | "<=" | ">" | ">="
concat         ::= additive { ( "||" | "->" | "->>" ) additive }
additive       ::= multiplicative { ( "+" | "-" ) multiplicative }
multiplicative ::= unary { ( "*" | "/" | "%" ) unary }
unary          ::= "-" unary | cast
cast           ::= primary { "::" type | "[" expr [ ":" [ expr ] ] "]" }
primary        ::= number | string | "NULL" | "TRUE" | "FALSE" | "*" | "(" query ")" | "(" expr ")"
                 | "CASE" [ expr ] "WHEN" expr "THEN" expr { "WHEN" expr "THEN" expr } [ "ELSE" expr ] "END"
                 | "CAST" "(" expr "AS" type ")"
                 | "ARRAY" "[" [ expr { "," expr } ] "]"
                 | "JSON_OBJECT" "(" [ expr "," expr { "," expr "," expr } ] [ "ABSENT" "ON" "NULL" ] ")"
                 | word "(" [ "*" | [ "DISTINCT" ] expr { "," expr } ] ")"
                   [ "OVER" "(" [ "PARTITION" "BY" expr { "," expr } ] [ "ORDER BY" order_item { "," order_item } ] ")" ]
                 | name { "." any_name } [ "." "*" ]
                 | json_object | json_array | "JSON:" json_scalar | json_array_test
json_array_test ::= ( "JSON_ANY" | "JSON_ALL" | "JSON_FILTER" ) "(" expr "," word "=>" json_or ")"
json_or        ::= json_and { ( "||" | "OR" ) json_and }
json_and       ::= json_not { ( "&&" | "AND" ) json_not }
json_not       ::= { "NOT" } json_test
json_test      ::= json_sum json_comparison json_sum | json_reference
                 | json_sum [ "NOT" ] ( "IN" "(" json_sum { "," json_sum } ")" | ( "LIKE" | "ILIKE" ) string )
                 | json_boolean [ json_comparison json_literal ]
json_boolean   ::= "!" { "!" } json_reference | { "!" } ( "(" json_or ")" | json_inner )
json_inner     ::= ( "JSON_ANY" | "JSON_ALL" ) "(" json_reference "," word "=>" json_or ")"
json_sum       ::= json_product { ( "+" | "-" ) json_product }
json_product   ::= json_value { "*" json_value }
json_value     ::= json_literal | json_reference | "-" json_value | "(" json_sum ")"
json_reference ::= json_path | name { "." any_name }       -- the second, a column of the row
json_path      ::= word { json_step }                      -- the word a lambda's parameter
json_step      ::= ( "." | "?." ) word | [ "?." ] "[" ( integer | string | quoted_name ) "]"
json_comparison ::= "===" | "!==" | "=" | "!=" | "<>" | "<" | "<=" | ">" | ">="
json_literal   ::= [ "-" ] number | "(" ( [ "-" ] number | "NULL" ) ")" | string | "TRUE" | "FALSE" | "NULL"
```

Only one `DESIGNATED` or `TIMESTAMP(…)` clause and one `PARTITION BY` clause may name the time column and unit.
In a lambda test, a word named before a `=>` around it is that element and any other name is a column of the row.
Ordering takes no boolean or `NULL` literal. Write `not x.rpm >= 1700` or `!(x.rpm >= 1700)` to negate an ordering
test. In PostgreSQL extended query mode, a comparison literal can
be a bound parameter. `(NULL)` represents SQL NULL, which makes the comparison unknown. Bare `NULL` represents JSON
null.

A statement that parses can still be refused later: for an unknown table, column or function, or for a form in
[section 14.7](#147-what-cdb-does-not-run).

### 14.3 Lexical rules

| Element | Rule |
|---|---|
| Names | a letter or `_`, then letters, digits, `_` or `$`; or `"double quoted"`, which allows spaces and reserved words |
| Reserved words | `all and as between by case cross distinct else end except false from full group having ilike in inner intersect is join latest left like limit not null on or order outer over right sample select then true union when where with` |
| Reserved words as names | allowed after `AS` and after a dot, or in double quotes; a table cannot be named `latest` bare |
| Text | `'single quoted'`; write `''` for a quote inside |
| Numbers | digits are a `LONG` (`1L` is accepted too); a decimal point or an exponent makes a `DOUBLE`; `_` may group digits: `1_000`; `0x1F`, `0o37` and `0b11111` are the `LONG` 31 |
| JSON | bare objects and arrays use standard JSON. Prefix a JSON scalar with `JSON:`, for example `JSON: "motor-7"` or `JSON: null`; the prefix is optional before an object or array. JSON compares by value in `=`, `!=`, `IN` and `IN (subquery)`, with JSON or with a SQL value ([JSON guide](json.md#26-compare-documents)). The grammar's `json_literal` is a separate rule for lambda comparisons |
| Brackets | `[` where a value starts opens a JSON array, after `ARRAY` an array of numbers, and after an expression an element or a slice of it |
| Comments | `-- to the end of the line` and `/* between the marks */` |
| Case | keywords and names ignore case; text values do not |

### 14.4 Types and casts

A cast changes a value's type. Write `x::TYPE` or `CAST(x AS TYPE)`, with one of [cdb's types](types.md) or
[another name for it](types.md#5-other-names-for-the-types).

| Cast | Answers |
|---|---|
| `'42'::LONG`, `'3.5'::DOUBLE` | `42`, `3.5` |
| `'abc'::LONG` | `NULL`: a text that is no number |
| `'3.9'::LONG`, `1e19::LONG` | `NULL`: a text with a fraction, and a number past the range |
| `3.9::LONG`, `2.5::LONG` | `4`, `3`: rounded. A number written in the statement rounds away from zero halfway, unless it has the type: `2.5::DOUBLE::LONG` is `2` |
| `d::LONG`, with `d` a `DOUBLE` column | rounded, halfway to the even number: 2.5 is `2`, 3.5 is `4`. `floor(d)::LONG` and `ceil(d)::LONG` choose the side |
| `1::BOOLEAN`, `'true'::BOOLEAN`, `'yes'::BOOL` | `true` |
| `'false'::BOOLEAN`, `'n'::BOOL` | `false` |
| `'x'::BOOLEAN` | `NULL`: no word for true or false |
| `42::VARCHAR` | `'42'` |
| `'[1, 2]'::JSON`, `42::JSON` | the JSON text `[1, 2]`, `42` |
| `'{oops'::JSON` | an error: `cannot cast value to JSON [type=VARCHAR, at=1]`, the byte where the text stops being JSON |
| `payload::VARCHAR` | the JSON text as a `VARCHAR` |
| `'2026-06-01'::TIMESTAMP` | the instant |
| `'2026-06-01T06:00:00.123456789Z'::TIMESTAMP_NS` | the instant with all nine fractional digits |
| `'0193A1C2-7B1E-7C44-9F10-3D5E8A6B2C01'::UUID` | the `UUID` |
| `id::VARCHAR` | the 36 characters of a `UUID`, in lower case |
| `ts::LONG` | microseconds since 1970: `1780293600000000` |
| `sum(rain)::DOUBLE / count(*)` | a division with a fraction: `0.9166666666666666` |

The casts of [arrays](#array-columns) and of [bytes](#binary-columns) are in section 11.1.

A text that is no `UUID`, array or `BINARY` is treated by where it stands. As a value of a row it becomes `NULL`.
Written in the statement as a constant, or sent as a parameter, it fails the statement:
`cannot read text as UUID [text=typo]`. So a slip in `WHERE id = 'typo'::UUID` is an error, not an empty answer.

A cast from text to `BOOLEAN` reads PostgreSQL's words in any case, each also cut short as long as it stays clear which
one is meant: `true`, `yes`, `on`, `1` and `false`, `no`, `off`, `0`. Any other text is `NULL`, an empty one too.
A cast to a number or a `BOOLEAN` leaves out blanks around the text: `' 12 '::LONG` is `12`.

Casting or inserting a `TIMESTAMP` into `TIMESTAMP_NS` scales exactly and rejects overflow. Converting
`TIMESTAMP_NS` to `TIMESTAMP` floors to the preceding whole microsecond, including before 1970.
For `TIMESTAMP_NS`, `::LONG` returns the raw nanoseconds and `::VARCHAR` returns ISO text with nine fractional
digits.

In pgjdbc simple query mode, a timestamp binding uses cdb's `TIMESTAMP` type. If pgjdbc emits a `NUMERIC`,
`TIME` or `INTERVAL` cast, cdb refuses it and names a supported setter. For example, use `setDouble` or
`setLong` for a `NUMERIC` binding that fits the chosen type.

### 14.5 Operators

From tightest to loosest. Brackets override the order. `+`, `-`, `*`, `/`, `=` and `<>` also take
[arrays](#array-columns), and `=` and `<>` take [`BINARY`](#binary-columns).

| Operators | Notes |
|---|---|
| `::`, `[i]`, `[low:high]` | cast; an element and a slice of an array |
| `-x` | negation |
| `*` `/` `%` | `LONG` with `LONG` stays `LONG`: `7 / 2` is `3`; `%` is the remainder, signed like its left side |
| `+` `-` | a `DOUBLE` on either side makes the answer a `DOUBLE` |
| `\|\|`, `->`, `->>` | `\|\|` joins texts, or `BINARY` values, and is `NULL` with a `NULL`; `->` and `->>` read inside JSON, left to right: `p -> 'a' ->> 'b'` |
| `=` `!=` `<>` `<` `<=` `>` `>=`, `IS [NOT] NULL`, `IS [NOT] TRUE` \| `FALSE` \| `UNKNOWN`, `IS [NOT] DISTINCT FROM`, `[NOT] IN`, `[NOT] BETWEEN [SYMMETRIC]`, `[NOT] LIKE`, `[NOT] ILIKE` | `1 = 1.0` is true, and so is `0.0 = -0.0`, though `DISTINCT`, `count(DISTINCT)`, `GROUP BY`, `PARTITION BY` and the set operators keep those two apart; with a `NULL`: [section 4.2](#42-null-the-missing-value) |
| `NOT` | |
| `AND` | |
| `OR` | |

`+`, `-`, `*`, negation and `abs` of a `LONG` fail past its range, -9223372036854775807 to 9223372036854775807:
`value out of range for LONG [operation=+, left=9223372036854775807, right=1]`. Write `n * 1.0` to count in `DOUBLE`.
A row that does not need the value does not fail: `CASE`, `coalesce`, `AND` and `OR` settle from left to right.

### 14.6 Functions

**Scalar functions** answer one value per row. JSON objects and arrays can be written directly in expressions.
See [write a document in SQL](json.md#11-sql) for scalar literals and examples.

| Function | Answers | Example |
|---|---|---|
| `abs(x)` | the distance from zero, in the type of `x` | `abs(-2.5)`: `2.5` |
| `round(x)`, `round(x, n)` | a `DOUBLE` rounded to `n` decimals; negative `n` rounds tens. Halfway, `round(x)` rounds as [a cast to `LONG`](#144-types-and-casts) does and `round(x, n)` away from zero: for a column that holds 2.5, `round(d)` is `2.0`, `round(d, 0)` is `3.0` | `round(3.14159, 2)`: `3.14`; `round(1234.5, -2)`: `1200.0` |
| `floor(x)`, `ceil(x)` | the nearest whole number down, or up, as a `DOUBLE`; `ceiling` is `ceil` | `floor(-2.5)`: `-3.0`; `ceil(2.1)`: `3.0` |
| `coalesce(a, b, …)` | the first argument that is not `NULL`; two arguments or more | `coalesce(NULL, NULL, 3)`: `3` |
| `length(s)` | the number of characters, or of bytes for a `BINARY` | `length('Madrid')`: `6` |
| `upper(s)`, `lower(s)` | the text in capitals, or in small letters | `upper('Oslo')`: `OSLO` |
| `substring(s, start, n)` | `n` characters from position `start`, counted from 1 | `substring('weather', 2, 3)`: `eat` |
| `replace(s, old, new)` | every `old` swapped for `new` | `replace('aaa', 'a', 'bb')`: `bbbbbb` |
| `split_part(s, sep, n)` | part `n` of `s` cut at every `sep`, counted from 1, or from the end with `-1`, `-2`, …; an empty text past either end; `0` fails | `split_part('plant/line4/rpm', '/', -1)`: `rpm` |
| `concat(a, b, …)` | all arguments as one text, of any type, without those that are `NULL`; `BINARY` values alone give a `BINARY`, and mixed with another type they are refused | `concat('x', 1, 2.5, true)`: `x12.5true` |
| `json_extract(j, path)` | the value at `path` as `VARCHAR`, decoded for strings and as JSON text for other values. Returns SQL `NULL` for JSON `null`, a missing path, or input text that is not one complete valid JSON document | `json_extract('{"a":{"b":[1,"x"]}}', '.a.b[1]')`: `x` |
| `json_scalar(x)` | converts a SQL value to JSON, quoting SQL text and preserving SQL `NULL` | `json_scalar('true')`: the JSON string `"true"` |
| `json_extract_json(j, path)` | the value at `path` as JSON | `json_extract_json({"a":[1,2]}, '.a')`: `[1,2]` |
| `json_object(k, v, …)`, `json_array(v, …)` | a JSON object or array from SQL values | `json_object('rpm', 1800)`: `{"rpm":1800}` |
| `json_object(k, v, … ABSENT ON NULL)` | the same without the members whose value is `NULL` | `json_object('a', 1, 'b', NULL ABSENT ON NULL)`: `{"a":1}` |
| `json_type(j)` | the root JSON kind as `VARCHAR` | `json_type(JSON: null)`: `null` |
| `json_schema_errors(j, schema)` | a JSON array with the path and the rule of the first violations, 100 at most; `schema` is a constant ([details](json.md#42-read-a-violation)) | `json_schema_errors('5', {"maximum":3})`: `[{"path":"$","rule":"maximum"}]` |
| `json_array_length(j)` | the number of top-level array elements as `LONG` | `json_array_length([1,2])`: `2` |
| `j ->> key` | `json_extract` of one step: `key` a member's name, or a whole number for an array's element | `'{"s":"ok"}' ->> 's'`: `ok` |
| `j -> key` | the value at one step as `JSON`, a string with its quotes | `'{"s":"ok"}' -> 's'`: `"ok"` |
| `json_exists(j, path)` | `true` when `path` names a value, JSON `null` included | `json_exists('{"n":null}', '.n')`: `true` |
| `json_any(array, x => test)`, `json_all(array, x => test)` | whether any or all array elements satisfy the test | `json_any('[1,2]', x => x >= 2)`: `true` |
| `json_filter(array, x => test)` | the array of the elements that satisfy the test | `json_filter('[1,2]', x => x >= 2)`: `[2]` |
| `json_contains(j, part)` | whether `j` has every member and element of `part` | `json_contains([1,2], [2])`: `true` |
| `json_set(j, path, value)`, `json_remove(j, path)` | `j` with the value at `path` set, the missing objects on the way made, or taken out | `json_set({"a":1}, '.b', 2)`: `{"a":1,"b":2}` |
| `json_project(j, from, to)`, `json_project(j, mappings)` | a new object with the value at `from` placed at `to`, or built by a JSON array of `{"from": path, "to": path}` mappings in order; a missing `from` is left out, the last mapping to a member wins; `NULL` for a `NULL` or non-object `j` ([details](json.md#25-change-a-document)) | `json_project({"a":{"b":1}}, '$.a.b', '$.x.y')`: `{"x":{"y":1}}` |
| `dim_length`, `array_count`, `array_sum`, `array_avg`, `array_min`, `array_max`, `dot_product`, `array_cum_sum`, `array_position` | arrays: [section 11.1](#array-columns) | |
| `encode`, `decode`, `convert_from`, `convert_to` | bytes: [section 11.1](#binary-columns) | |
| `now()`, `hour`, `date_trunc`, `timestamp_floor`, `dateadd`, `datediff`, `to_str` | time: [section 10.3](#103-time-functions) | |
| `rnd_double()`, `rnd_symbol(a, b, …)`, `rnd_uuid4()`, `timestamp_sequence(start, step)` | practice data: [section 13.1](#131-show-and-the-catalogue-functions) | |

For JSON paths, lambda operators, optional steps and how the functions handle missing values, see
[Read fields and test arrays](json.md#2-read-fields-and-test-arrays).

**Aggregate functions** answer one value per group.

| Function | Answers |
|---|---|
| `count(*)`, `count()` | the rows |
| `count(x)` | the rows where `x` is not `NULL` |
| `count_if(condition)` | the rows where the boolean condition is true, or zero when none match |
| `count(DISTINCT x)`, `count_distinct(x)` | the different values of `x` |
| `sum(x)`, `avg(x)` | the total (in the type of `x`) and the mean (a `DOUBLE`). A total past the range of a `LONG` fails: write `sum(x::double)` |
| `min(x)`, `max(x)` | the smallest and largest: numbers, texts, timestamps and UUIDs |
| `first(x)`, `last(x)` | `x` of the first and of the last row in time, in a table with a designated timestamp |
| `array_elem_sum(a)`, `array_elem_avg(a)`, `array_elem_min(a)`, `array_elem_max(a)` | the arrays of the group folded position by position: [section 11.1](#array-columns) |
| `json_array_agg(x)` | every `x` of the group as one JSON array, in time order, `NULL` as JSON `null` |
| `json_object_agg(name, x)` | the group as one JSON object, a member per row in time order; a `NULL` name fails |
| `percentile_cont(x, p)` | the value below which the share `p` (0 to 1) of the values lies, interpolated |
| `percentile_disc(x, p)` | the same, answered with a value that occurs |
| `approx_percentile(x, p)`, `approx_percentile(x, p, precision)` | a percentile; exact over a `DOUBLE` column. Over a `LONG` it is right to `precision` significant digits, 0 to 5, 1 when left out, and a negative value fails |
| `approx_median(x)` | the middle value |
| `stddev(x)`, `stddev_samp(x)` | sample standard deviation |
| `stddev_pop(x)` | population standard deviation |
| `variance(x)`, `var_samp(x)` | sample variance |
| `var_pop(x)` | population variance |

Variance and standard deviation take `LONG` or `DOUBLE` and return `DOUBLE`. They skip `NULL` inputs. Sample
statistics return `NULL` below two values. Population statistics return `NULL` for no values and zero for one finite
value.

`DISTINCT` inside an aggregate works for `count` only. Inside any other function, window functions included, it is
refused.

An aggregate also answers for the JSON array of a single row, in a subquery over `json_each`:
[compute over the array of each row](json.md#24-compute-over-the-array-of-each-row).

**Window functions**: `row_number`, `lag`, `lead`, `first_value`, `last_value`, and the aggregates `sum`, `avg`,
`count`, `min`, `max`, `first`, `last` with `OVER` ([section 9](#9-window-functions-compute-without-folding)).

**Table functions**: `tables`, `show_tables`, `table_columns`, `show_columns`, `show_create_table`,
`table_partitions`, `materialized_views`, `materialized_view_inputs`, `materialized_view_stats`, `wal_tables`, `show_wal`,
`wal_apply_stats`, `storage`, `long_sequence`
([section 13.1](#131-show-and-the-catalogue-functions)), `read_parquet`, `read_csv`
([section 13.4](#134-read-files-read_parquet-and-read_csv)), `json_each`
([JSON §2.3](json.md#23-turn-arrays-into-rows-and-rows-into-arrays)). Their arguments are constants, but `json_each`'s.
PostgreSQL's `information_schema.columns` is read as a table (same section).

### 14.7 What cdb does not run

cdb refuses these with a clear error. Each has a way round.

| Not in cdb | Write instead |
|---|---|
| `RIGHT JOIN`, `FULL JOIN`, `FROM a, b` | swap the tables and use `LEFT JOIN`; `CROSS JOIN` |
| a subquery over a table that answers one value, as in `WHERE temp > (SELECT avg(temp) …)` | join with the one-row subquery: `CROSS JOIN (SELECT avg(temp) AS a FROM weather)` |
| a subquery over a table that names a column of the outer query | a join; over the row's own JSON, [`(SELECT … FROM json_each(doc))`](json.md#24-compute-over-the-array-of-each-row) |
| `IN (SELECT …)` outside `WHERE`, or with several columns | a join |
| window frames, `rank()`, `dense_rank()` | `row_number()` |
| window functions beside plain aggregates in one `SELECT` | fold in a subquery, then apply the window |
| `sum(DISTINCT x)` and other `DISTINCT` aggregates | `count(DISTINCT x)`, or `SELECT DISTINCT` in a subquery |
| `SAMPLE BY 1w`, `ALIGN TO FIRST OBSERVATION` | `GROUP BY timestamp_floor('w', ts)`; buckets align to the calendar |
| `CREATE TABLE … AS SELECT` | `CREATE TABLE`, then `INSERT INTO … SELECT` |
| `COPY` | `INSERT INTO … SELECT … FROM read_csv(…)` ([section 13.4](#134-read-files-read_parquet-and-read_csv)) |
| `CREATE VIEW` | a `WITH` query, or a [materialised view](#114-materialised-views) |
| a materialised view over another one | a view over the tables that one reads |
| a materialised view of totals without a time, as in `SELECT city, max(temp) …` | a view with a time bucket, folded when you read it: `SELECT city, max(high) FROM daily_high GROUP BY city` |
| `AS OF NOW` and `SCHEMA` in `CREATE MATERIALIZED VIEW` | nothing yet: both are refused with `not supported yet` |
| several statements in one `/exec` request | one request each, or the PostgreSQL wire |
| types beyond the twelve and their aliases | the nearest supported type |
| nanosecond timestamp sequences, nanosecond precision in `ASOF JOIN TOLERANCE`, or changing a column's timestamp type | `TIMESTAMP_NS` columns, whole-microsecond tolerances and explicit casts when writing to a new column |

### 14.8 Limits and access

| Limit of the language | Value |
|---|---|
| Nesting of expressions, operator chains, subqueries and `WITH` queries that read one another | 256 levels |
| Rows an `IN (SELECT …)` subquery answers | 1,000,000 |
| Groups of one `GROUP BY`, `DISTINCT` or set operation | 1,000,000 |
| Keys an `ASOF JOIN` holds from its right side | 1,000,000 |
| Buckets a `SAMPLE BY … FILL` lays out, times its keys | 10,000,000 |
| Entries `json_schema_errors` answers for one document | 100, or as many as reach 16,384 characters |
| Time ranges to compute that a materialised view keeps for each table it reads | 1,024; past it the two nearest join, nothing is refused. Ranges of dropped rows have no bound |
| Minutes `materialized_view_stats()` covers for each view | the 60 up to its last refresh or computing read, in memory |

A server adds limits of its own, on the rows and the time of a statement: [cdb §9](cdb.md#9-limits) has them, and says
when they stop a change.

A server started with secrets has two roles. The reader's secret runs queries, `SHOW` and `EXPLAIN`. Every other
statement needs the owner's secret, the four statements of a materialised view among them; reading a view is a query. The secrets, the server's limits and the answer for each are in [cdb](cdb.md).

## Where next

- [cdb](cdb.md): start the database, reach it over HTTP or `psql`, back it up, and see how it stores a table.
- [The cdb module](modules/cdb.md): the engine behind this page, from parser to column files.
- [Column changes, BACKUP and IN subqueries](adr/0013-cdb-column-changes-backup-and-in-subqueries.md): why these
  statements have their shape.
