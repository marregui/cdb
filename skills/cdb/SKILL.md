---
name: cdb
description: >
  Use this skill to work with cdb, the time-series database at github.com/marregui/cdb: to write or fix SQL for it, make
  a table, load rows, read results over HTTP, the PostgreSQL wire or Python, or start a server. cdb's SQL looks like
  PostgreSQL's and QuestDB's and is neither: statements that both would run are refused, so read this before the first query.
metadata:
  version: "1.17"
---

# cdb

cdb is a time-series database in one Java 25 jar. It keeps each table in time order, cut into partitions. Its SQL has
`SAMPLE BY`, `LATEST ON` and `ASOF JOIN`, and a `JSON` type with its own functions.

**This page describes cdb 1.17.** `SELECT version()` over the PostgreSQL wire names the server's release. When it is
newer, tell the user once that this skill is older than their server, and read the
[release notes](https://github.com/marregui/cdb/releases) for what is new. When it is older, a statement here can be
refused or, with `NULL` and rounding, answer otherwise: [what each release changed](https://github.com/marregui/cdb/blob/main/docs/upgrading.md).

**When a statement is refused,** the error names the word and its position, or the function it does not know. Look for
the form in [section 2](#2-what-cdb-refuses) before you try another spelling. `EXPLAIN <statement>` checks a statement
without running it.

## 1. The example

The statements on this page run in this order on an empty server.

```sql
CREATE TABLE rooms (ts TIMESTAMP, room SYMBOL, temp DOUBLE, people LONG)
    TIMESTAMP(ts) PARTITION BY DAY DEDUP UPSERT KEYS(ts, room);
INSERT INTO rooms VALUES
    ('2026-06-01T08:00:00Z', 'attic', 18.0, 0), ('2026-06-01T08:00:00Z', 'hall', 20.0, 3),
    ('2026-06-01T09:00:00Z', 'attic', 21.5, 1), ('2026-06-01T09:00:00Z', 'hall', 21.0, 8),
    ('2026-06-01T11:00:00Z', 'attic', 26.0, 2), ('2026-06-01T11:00:00Z', 'hall', NULL, 5);
CREATE TABLE settings (ts TIMESTAMP, room SYMBOL, target DOUBLE) TIMESTAMP(ts) PARTITION BY MONTH;
INSERT INTO settings VALUES ('2026-06-01T00:00:00Z', 'attic', 19.0), ('2026-06-01T10:00:00Z', 'attic', 22.0);
CREATE TABLE alarms (ts TIMESTAMP, room SYMBOL, doc JSON) TIMESTAMP(ts) PARTITION BY DAY;
INSERT INTO alarms VALUES ('2026-06-01T11:00:01Z', 'attic',
    '{"level":"high","probe":{"temp":26.0,"unit":"C"},"tags":["heat","roof"],"steps":[{"n":1,"ok":true},{"n":2,"ok":false}]}');
```

- **Order of the clauses:** `TIMESTAMP(ts) PARTITION BY DAY TTL 30 DAYS COMPRESSION ON DEDUP UPSERT KEYS(ts, room)`, each after the
  first one optional. Partitions are `HOUR`, `DAY`, `WEEK`, `MONTH` or `YEAR`.
- **A TTL deletes data.** Partitions older than it, counted back from the newest row, go at the next write, and an `INSERT` of
  older rows answers success and keeps nothing. Set one only when the user wants old rows gone, and never before loading history.
- **`COMPRESSION ON`** makes closed partitions about a quarter of their size. A cdb before 1.15 cannot open the data after that.
- **`DEDUP UPSERT KEYS`** makes a new row replace the whole row with the same keys: a column you leave out becomes `NULL`. The
  time column must be a key. Without it, a load that runs twice stores its rows twice.
- **Types:** `BOOLEAN`, `LONG`, `DOUBLE`, `TIMESTAMP` (UTC, microseconds), `TIMESTAMP_NS`, `SYMBOL` (text with few
  different values), `VARCHAR`, `JSON`, `UUID`, `DOUBLE[]`, `LONG[]`, `BINARY`.

## 2. What cdb refuses

| Refused | Write |
|---|---|
| window frames: `ROWS BETWEEN …`, `RANGE …` | [section 5](#5-windows): `OVER (ORDER BY ts)` already runs from the first row to this one; for the last `n` rows use `lag` or a join |
| `rank()`, `dense_rank()`, `ntile()` | `row_number()`, which gives equal values different numbers; for `dense_rank`, number the `SELECT DISTINCT` values in a subquery and join |
| `QUALIFY`, `DISTINCT ON (k)` | `row_number()` in a subquery and `WHERE n = 1` outside; for the newest row, `LATEST ON` |
| a window function beside a plain aggregate, or over one | fold in a subquery, then the window around it |
| an expression in a window's `ORDER BY` or `LATEST ON` | compute it in a subquery first |
| `count(*) FILTER (WHERE c)` | `count_if(c)`; `avg(CASE WHEN c THEN x END)` |
| `HAVING n > 1` with the name of an aggregate | `HAVING count() > 1`, or a subquery with `WHERE n > 1` |
| `(SELECT avg(x) FROM t)` as a value | `CROSS JOIN (SELECT avg(x) AS a FROM t) m`, then `m.a` |
| `EXISTS (…)`, any subquery that names an outer column | `k IN (SELECT k FROM …)`; `NOT IN` with `WHERE k IS NOT NULL` inside, as one `NULL` there leaves no row; or a join |
| `IN (SELECT …)` outside `WHERE`, or of two columns | a join |
| `RIGHT JOIN`, `FROM a, b`, `USING (k)`, `LATERAL` | `LEFT JOIN` the other way round, `CROSS JOIN`, `ON a.k = b.k` |
| `FULL JOIN` | `a LEFT JOIN b …` `UNION ALL` the rows of `b LEFT JOIN a ON a.k = b.k WHERE a.k IS NULL` |
| `INTERVAL '1 hour'`, `CURRENT_TIMESTAMP`, `TIMESTAMP '…'` | `dateadd('h', -1, now())`, `now()`, a plain `'2026-06-01T08:00:00Z'` or `'…'::TIMESTAMP` |
| `extract(hour FROM ts)`, `date_part`, `day(ts)`, `minute(ts)`, `time_bucket` | `hour(ts)`, `to_str(ts, 'dd')::LONG`, `timestamp_floor('15m', ts)` |
| `AT TIME ZONE`, `to_timezone` | all times are UTC and no function knows a zone: `dateadd('h', 2, ts)` for a fixed offset, or convert in your program |
| `ON CONFLICT`, `UPDATE … FROM` | a table with `DEDUP UPSERT KEYS`; an `INSERT … SELECT` of the joined rows into it |
| `generate_series` | `long_sequence(n)`: one column, `x`, from 1 to `n` |
| `corr(a, b)` | `(avg(a * b) - avg(a) * avg(b)) / (stddev_pop(a) * stddev_pop(b))` over `WHERE a IS NOT NULL AND b IS NOT NULL` |
| `median(x)`, `percentile_cont(p) WITHIN GROUP (…)` | `percentile_cont(x, 0.5)`: the column first, then the share |
| `greatest`, `least`, `nullif`, `if` | `CASE WHEN … THEN … ELSE … END`, with `coalesce` around a value that can be `NULL` |
| `sqrt`, `power`, `ln`, `exp`, `trim`, `position`, `string_agg` | no such function: compute them in your program; `stddev_pop`, `split_part`, `LIKE` and `json_array_agg` cover some uses |
| `sum(DISTINCT x)` | `count(DISTINCT x)` works; for others `SELECT DISTINCT` in a subquery |
| `SAMPLE BY 1w`, `ALIGN TO FIRST OBSERVATION` | `GROUP BY` on `timestamp_floor('w', ts)`; buckets sit on the calendar, and `7d` starts on Thursdays |
| `CREATE TABLE … AS SELECT`, `CREATE VIEW`, `COPY`, `RETURNING` | `CREATE TABLE`, then `INSERT INTO … SELECT …`; a `WITH`; `read_csv` in [section 7](#7-rows-in) |
| two statements in one HTTP request | one request each; the PostgreSQL wire takes several with `;` |
| `WITH RECURSIVE`, `CREATE INDEX` | not in cdb |

## 3. Filter, group, order

```sql
SELECT room, avg(temp) AS mean, count_if(people > 2) AS busy
FROM rooms WHERE ts IN '2026-06-01' GROUP BY room ORDER BY mean DESC;
```

```text
attic | 21.833333333333332 | 0
hall | 20.5 | 3
```

- **Time.** `ts IN '2026-06-01'` is the whole day, `'2026-06'` the month and `'2026-06-01T08'` the hour. `ts = '2026-06-01'`
  is midnight only. `ts::DATE` is the day at midnight, in UTC, as `timestamp_floor('d', ts)` is.
  `BETWEEN` includes both ends, so write `ts >= a AND ts < b` for a span without its end.
  A filter on the table's time column reads only the partitions it needs: give one whenever you can.
- **`NULL`.** As in PostgreSQL, a comparison with `NULL` is `NULL`, and `WHERE` drops the row: `temp != 20` and
  `NOT (temp > 20)` leave out the rows without a `temp`. To keep them write `temp IS DISTINCT FROM 20`. `NULL = NULL` is
  `NULL`, and in a join a `NULL` key matches nothing. Aggregates skip `NULL`.
- **A `BOOLEAN` that is `NULL`.** `WHERE NOT alarm` and `alarm != true` find only the rows that said `false`;
  `alarm IS NOT TRUE` finds those and the ones that said nothing. `count(alarm)` counts the rows that have a value. A
  column made by a cdb before 1.17 has `false` where the value was missing.
- **Whole numbers.** `7 / 2` is `3`. Write `sum(people)::DOUBLE / count()` for a fraction. `x::LONG` rounds: `2.7`
  becomes `3`; to round down write `floor(x)::LONG`. A `LONG` result out of range is an error.
- **Grouping.** `GROUP BY` and `ORDER BY` take the names given in `SELECT`; `WHERE` and `HAVING` do not.
- **Order.** `NULL` sorts after every value, so with `ORDER BY x DESC` it comes first: write `DESC NULLS LAST` to take
  the top. Without `ORDER BY`, the order of groups is not fixed. `LIMIT 5 OFFSET 10` is rows 11 to 15, `LIMIT -5` the
  last five.
- **Text.** `LIKE 'a%'`, `ILIKE` without regard to case, `||` to join (`NULL` if a part is; `concat(a, b)` skips it),
  `split_part(s, '/', -1)` for the last part.

## 4. Time

**A bucket of time** is `SAMPLE BY` and a unit (`s`, `m` minute, `h`, `d`, `M` month, `y`). `ts` in the answer is the start of the
bucket. Other columns in `SELECT` are keys, and there is no `GROUP BY`. `FILL(NULL | PREV | LINEAR | 0)` goes right after it:

```sql
SELECT ts, sum(people) AS people FROM rooms WHERE ts IN '2026-06-01' SAMPLE BY 1h FILL(0) ORDER BY ts;
```

```text
2026-06-01T08:00:00.000000Z | 3
2026-06-01T09:00:00.000000Z | 9
2026-06-01T10:00:00.000000Z | 0
2026-06-01T11:00:00.000000Z | 7
```

`FILL` works between the first and the last bucket that hold rows, and `WHERE` runs before it. For every bucket of a span,
its empty ends too, make the buckets and join:

```sql
SELECT h.t, coalesce(r.n, 0) AS n
FROM (SELECT dateadd('h', x - 1, '2026-06-01T10:00:00Z') AS t FROM long_sequence(3)) h
LEFT JOIN (SELECT timestamp_floor('h', ts) AS t, count() AS n FROM rooms GROUP BY t) r ON h.t = r.t
ORDER BY h.t;
```

```text
2026-06-01T10:00:00.000000Z | 0
2026-06-01T11:00:00.000000Z | 2
2026-06-01T12:00:00.000000Z | 0
```

**The newest row of each key** is `LATEST ON`, after `WHERE` and before any `ORDER BY`:

```sql
SELECT ts, room, temp FROM rooms WHERE temp IS NOT NULL LATEST ON ts PARTITION BY room ORDER BY room;
```

```text
2026-06-01T11:00:00.000000Z | attic | 26.0
2026-06-01T09:00:00.000000Z | hall | 21.0
```

**The state at each row's time** is `ASOF JOIN`: the last row of the right table at or before the left row's time, `NULL` when
there is none. Name the key alone, `ON room` or `ON (room, floor)`; no condition on time. A longest age goes last: `TOLERANCE 1h`.

```sql
SELECT r.ts, r.temp - s.target AS off FROM rooms r ASOF JOIN settings s ON room WHERE r.room = 'attic' ORDER BY r.ts;
```

```text
2026-06-01T08:00:00.000000Z | -1.0
2026-06-01T09:00:00.000000Z | 2.5
2026-06-01T11:00:00.000000Z | 4.0
```

**Functions.** `dateadd('h', -1, ts)`, `datediff('m', a, b)` (whole units), `timestamp_floor('15m', ts)`,
`date_trunc('month', ts)`, `hour(ts)`, `to_str(ts, 'yyyy-MM-dd HH:mm')`. Units are `s`, `m`, `h`, `d`, `w`, `M`, `y`, but
`date_trunc` takes words. `a - b` of two timestamps is a `LONG` of microseconds: `1000000` is a second.

## 5. Windows

`row_number`, `lag(x, n, default)`, `lead`, `first_value`, `last_value`, `sum`, `avg`, `count`, `min`, `max`. With
`ORDER BY` inside `OVER`, an aggregate runs from the first row to this one; without it, it covers the whole partition.

```sql
SELECT room, ts, temp FROM (
    SELECT room, ts, temp, row_number() OVER (PARTITION BY room ORDER BY temp DESC, ts) AS n
    FROM rooms WHERE temp IS NOT NULL
) WHERE n = 1 ORDER BY room;
```

```text
attic | 2026-06-01T11:00:00.000000Z | 26.0
hall | 2026-06-01T09:00:00.000000Z | 21.0
```

**A moving sum or average** is a running sum minus the running sum `n` rows back. It counts rows, so give it one row a bucket:

```sql
SELECT ts, total - lag(total, 2, 0) OVER (ORDER BY ts) AS last_two
FROM (SELECT ts, sum(n) OVER (ORDER BY ts) AS total
      FROM (SELECT ts, sum(people) AS n FROM rooms SAMPLE BY 1h FILL(0)))
ORDER BY ts;
```

```text
2026-06-01T08:00:00.000000Z | 3.0
2026-06-01T09:00:00.000000Z | 12.0
2026-06-01T10:00:00.000000Z | 9.0
2026-06-01T11:00:00.000000Z | 7.0
```

**A moving `max` or `min`** is a join of the buckets with the earlier ones, for a few thousand buckets of each key at most:

```sql
WITH hours AS (SELECT ts, sum(people) AS n FROM rooms SAMPLE BY 1h)
SELECT a.ts, max(b.n) AS top FROM hours a JOIN hours b ON b.ts <= a.ts AND b.ts > dateadd('h', -2, a.ts)
GROUP BY a.ts ORDER BY a.ts;
```

```text
2026-06-01T08:00:00.000000Z | 3
2026-06-01T09:00:00.000000Z | 9
2026-06-01T11:00:00.000000Z | 7
```

**A join on a key and a span of time** is fast when the right table's own time column stands alone in the condition, as
in `ON b.room = a.room AND b.ts <= a.ts AND b.ts > dateadd('m', -10, a.ts)`: cdb finds the span by binary search, in a
`JOIN` and in a `LEFT JOIN`. With that column inside a function, as in `dateadd('m', 10, b.ts) > a.ts`, or with a view
or a grouped subquery on the right, it compares every pair of rows with the same key. Against a large table that can
take a minute, the most a query may run. A cdb before 1.17 always compares every pair.

## 6. JSON

`doc ->> 'key'` is text, `doc -> 'key'` is JSON, one step each. Cast text before you compute: `(doc ->> 'n')::DOUBLE`.

```sql
SELECT doc ->> 'level' AS level, (doc -> 'probe' ->> 'temp')::DOUBLE AS temp, json_extract(doc, '$.steps[1].n') AS second
FROM alarms WHERE json_any(doc -> 'tags', t => t = 'heat') AND json_exists(doc, '$.probe.unit');
```

```text
high | 26.0 | 2
```

- `json_any(array, x => test)`, `json_all`, `json_filter` test elements: `s => s.n > 1 and s.ok = true`. `IN` does not look inside an array.
- One row for each element: `CROSS JOIN json_each(doc -> 'steps' COLUMNS(n LONG, ok BOOLEAN)) s`, then `s.n`.
- Build with `json_object('k', v)`, `json_array(v)`, `json_array_agg(v)`; change with `json_set(doc, '$.a.b', v)`.

```sql
SELECT a.room, s.n FROM alarms a CROSS JOIN json_each(a.doc -> 'steps' COLUMNS(n LONG, ok BOOLEAN)) s WHERE NOT s.ok;
```

```text
attic | 2
```

More, such as schemas, generated columns and changing documents: [JSON in cdb](https://github.com/marregui/cdb/blob/main/docs/json.md).

## 7. Rows in

| From | Use |
|---|---|
| a program, many rows | `POST /ingest/<table>`: one JSON object a line, the time in `ts` (ISO text or milliseconds), a whole body or nothing. A line without `ts` gets the time of arrival: name another member with `?ts=time` |
| a line-protocol client | `POST /write?precision=s`: `rooms,room=attic temp=21.5,people=3i 1795036000`; the default precision is nanoseconds |
| Parquet or CSV files | `INSERT INTO rooms SELECT * FROM read_parquet('rooms-*.parquet')`, `read_csv('rooms.csv', 'ts TIMESTAMP, temp DOUBLE')`; paths are relative to the folder the server got with `--files-dir` |
| another query | `INSERT INTO t SELECT …`; to compute a span again, `INSERT INTO t REPLACE WHERE ts IN '2026-06-01' SELECT …`, which deletes the span first, also when the query gives no rows |

Both `/ingest` and `/write` make a missing table, with a time column named `timestamp`, by day and with no TTL. Create the table
yourself first, and add `?create=false` to be told when it is missing. Send hundreds of rows or more in a body. `UPDATE` and
`DELETE` exist; to drop old days use a TTL or `ALTER TABLE rooms DROP PARTITION WHERE ts < '2026-05-01'`.

**A stored answer** is a materialised view, for a query with a time bucket that is asked again and again:
`CREATE MATERIALIZED VIEW rooms_hourly REFRESH ON COMMIT AS SELECT ts, room, max(temp) AS top FROM rooms SAMPLE BY 1h`.

- Read it like a table. A read is always up to date: cdb computes the buckets whose rows changed. The clause only says when
  they are stored: `REFRESH ON READ` (the default), `ON COMMIT`, `ON CLOSE DELAY 5m`, `EVERY 10m`.
- Put `EXPLAIN` before `CREATE MATERIALIZED VIEW` to check a query first. One that cdb cannot follow, such as a window function,
  is refused with the reason; `FULL REFRESH` before `AS` takes most of them and computes the whole view after any change.
  `FILL` and `now()` are always refused: put them in the read.
- The view keeps its rows when a TTL or `DROP PARTITION` removes the ones they came from, unless it is `FULL REFRESH`. A
  row written later into a dropped range makes its buckets live again: what was kept there is lost.
- Write each value in the view's query: a parameter in it is refused. In a join, name every column with its table, or a
  column added later can make the view `invalid`.
- `SELECT * FROM materialized_views()` lists the views with their state. `DROP MATERIALIZED VIEW rooms_hourly` removes one,
  and a table that a view reads cannot be dropped before it.
- A cdb before 1.16 cannot open a data folder that holds a view. 1.16 cannot open one with a `BOOLEAN` column made by
  1.17, nor one with some of the views made by 1.17, and it cannot use a table in which a late row cut a day. [Upgrading
  cdb](https://github.com/marregui/cdb/blob/main/docs/upgrading.md) has the way back.

## 8. Rows out

| Door | Use |
|---|---|
| `POST /query` | the SQL as the body, or `{"sql": "… WHERE room = $1", "params": ["attic"]}`. Always pass a user's values as `params` |
| `GET /exec?query=` | the same for a URL-encoded statement, with a `JSON` column as text. Both answer `{"columns": […], "dataset": [[…]], "count": n}`, or an error status with `{"error"}`: 400 refused, 401 or 403 the secret, 408 too slow |
| the PostgreSQL wire | psql, pgjdbc, Grafana, only when the server has `--pg-port`; any user and database, the secret as password |
| Python | `pip install "cdb-client @ git+https://github.com/marregui/cdb.git#subdirectory=python"`; `cdb_client.connect(url, secret).table(sql)` gives a `pyarrow.Table`, `.reader(sql)` one batch at a time; [it only reads](https://github.com/marregui/cdb/blob/main/docs/python.md) |

An answer holds 1,000,000 rows at most and a query runs 60 s at most; `/arrow` and the Python client have no limit on rows.
HTTP takes `Authorization: Bearer <secret>`. The folder of `--auth-dir` holds `secret` (everything) and `secret.readonly`
(queries only): use the second when you only read. Never print either one.

```sh
java --enable-native-access=ALL-UNNAMED -cp cdb-1.17.0.jar dev.marregui.cdb.CdbServe ~/data/lab 9000 --pg-port 8812 --auth-dir ~/data/lab-secrets
```

Look around with `SHOW TABLES`, `SHOW COLUMNS FROM rooms`, `SHOW CREATE TABLE rooms`, `SHOW PARTITIONS FROM rooms` and `EXPLAIN`.

**Before you change data:** `DELETE FROM rooms` without `WHERE` empties the table, and there is no transaction to roll back. Run
the same `WHERE` in a `SELECT count()` first, and ask the user before `DROP`, `TRUNCATE`, `DELETE`,
`UPDATE`, `REPLACE WHERE` or `SET TTL`.

## 9. The full pages

[cdb SQL](https://github.com/marregui/cdb/blob/main/docs/cdb-sql.md) (its section 14 is the reference: grammar, types, functions),
[the guide](https://github.com/marregui/cdb/blob/main/docs/cdb.md) (server, access, durability, backup, limits),
[JSON](https://github.com/marregui/cdb/blob/main/docs/json.md), [Python](https://github.com/marregui/cdb/blob/main/docs/python.md),
[wind farm example](https://github.com/marregui/cdb/blob/main/examples/analytics/README.md) (a live Grafana dashboard).
