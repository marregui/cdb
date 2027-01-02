# cdb's column types

![cdb's twelve column types, grouped by what they hold, with a value of each and the bytes one row takes](images/types-overview.svg)

## In one paragraph

Every column of a cdb table has one of twelve types. The type says what the column can hold, how much room a row
takes and how a missing value is kept. This page is for anyone about to write a `CREATE TABLE`: it lists the types with
their sizes and ranges, helps you choose between the ones that look alike, and says what happens at the edges. The SQL
that works on them is in [cdb SQL](cdb-sql.md).

## 1. The twelve types

| Type | Holds | Write a value as | Bytes per row |
|---|---|---|---|
| `BOOLEAN` | true or false; `NULL` for not known | `true`, `false` | 1 |
| `LONG` | a whole number, 64 bits | `42`, `-7` | 8 |
| `DOUBLE` | a number with a fraction, 64 bits | `3.5`, `1e3`, `.5` | 8 |
| `TIMESTAMP` | an instant, to the microsecond, in UTC | `'2026-06-01T06:00:00Z'`, or a `LONG` of microseconds since 1970 | 8 |
| `TIMESTAMP_NS` | an instant, to the nanosecond, in UTC | `'2026-06-01T06:00:00.123456789Z'`, or a `LONG` of nanoseconds since 1970 | 8 |
| `SYMBOL` | a text that repeats: a room, a device, a status | `'motor-7'` | 4, and each different text once per column |
| `VARCHAR` | any text | `'It''s fine'` | 8, and the text in UTF-8 |
| `JSON` | one JSON text: an object, an array, a string, a number, `true`, `false` or `null`; a [schema](json.md) can check its content | `'{"status":"ok","busy":true}'` | 8, and the text in UTF-8 |
| `UUID` | a 128-bit identifier ([in SQL](cdb-sql.md#uuid-columns)) | `'0193a1c2-7b1e-7c44-9f10-3d5e8a6b2c01'` | 16 |
| `DOUBLE[]` | many numbers with a fraction in one value: a waveform, a spectrum ([in SQL](cdb-sql.md#array-columns)) | `ARRAY[1.5, 2.5]` | 8, and 8 per element |
| `LONG[]` | many whole numbers in one value ([in SQL](cdb-sql.md#array-columns)) | `ARRAY[1, 2]` | 8, and 8 per element |
| `BINARY` | any bytes: a payload, an image ([in SQL](cdb-sql.md#binary-columns)) | `'\x01ff'::BINARY` | 8, and the bytes |

Where a size has two parts, the first 8 bytes say where in the file the value is. A `NULL` takes the fixed part too.
Rows are stored in [partitions](cdb.md#53-partitions), one for each hour, day or longer period of the table. The
sizes are those of a partition as cdb first writes it; a [compressed one](cdb.md#55-compressed-partitions) usually takes
less.

A text written to a `JSON` column is refused if it is not valid JSON, with or without a schema: `refuse invalid JSON`.
cdb keeps the text as you wrote it.

### 1.1 Instants

cdb keeps every instant in UTC. A text with an offset is moved to UTC, so `'2026-06-01T06:00:00+02:00'` is stored as
`2026-06-01T04:00:00Z`; keep the offset in a column of its own if you need it. A text without a zone is read as UTC, and
a text without a time, `'2026-06-01'`, is the start of that day.

A `LONG` written to a time column carries no unit, so cdb cannot tell when it is the wrong one. Milliseconds written to
a `TIMESTAMP` give a day in January 1970. Multiply them by 1,000 for a `TIMESTAMP` and by 1,000,000 for a `TIMESTAMP_NS`.

A `TIMESTAMP` cuts further digits of the second to the microsecond, without rounding. A `TIMESTAMP_NS` takes up to nine
digits and refuses a text with more.

### 1.2 Ranges

| Type | Smallest | Largest | Outside the range |
|---|---|---|---|
| `LONG` | `-9223372036854775807` | `9223372036854775807` | a number written in a statement is refused: `number out of range`; `-9223372036854775808` is `NULL`. `+`, `-` and `*` fail: `value out of range for LONG […]`, and so does `sum`: `cannot sum past the range of a LONG […]`. A cast gives `NULL`: `1e19::LONG` |
| `DOUBLE` | about `-1.8e308` | about `1.8e308` | a number written in a statement or calculated becomes infinity. A cast of text gives `NULL`: `'1e400'::DOUBLE` |
| `TIMESTAMP`, written as text | `0000-01-01T00:00:00Z` | `9999-12-31T23:59:59.999999Z` | the text is refused |
| `TIMESTAMP`, written as a `LONG` | in the year -290308 | in the year 294247 | the number is refused, as it is no `LONG` |
| `TIMESTAMP_NS`, written either way | `1677-09-21T00:12:43.145224193Z` | `2262-04-11T23:47:16.854775807Z` | the text or the number is refused |

A `DOUBLE` keeps 15 to 17 significant digits. It holds every whole number up to 9,007,199,254,740,992 exactly. Above
that it holds only some, and takes the nearest: `9007199254740993` is stored as `9007199254740992`.

Infinity is a value, not `NULL`: `IS NULL` is false for it. JSON has no word for infinity, so the endpoints that answer
JSON show it as `null`, as they show `NULL`. A division by zero gives `NULL`, not infinity.

## 2. Choose a type

| Your value | Take | Because |
|---|---|---|
| a text from a set that stops growing: a status, a city, a device, even with many thousands of them | `SYMBOL` | a row takes 4 bytes, and comparing two is comparing numbers |
| a text of which new ones keep coming: a note, a message, an id | `VARCHAR` | cdb keeps each different text of a `SYMBOL` in memory. Those of all tables may take a quarter of the heap, about 4 million ids of 36 characters with a heap of 2 GB; then a row with a new one [is refused](cdb.md#52-column-types) |
| an id of the form `8-4-4-4-12` | `UUID` | 16 bytes, where a `VARCHAR` takes 44: 8, and 36 characters |
| a count or a whole number | `LONG` | it is exact |
| a measurement | `DOUBLE` | it holds fractions, and very large and very small numbers |
| money | `LONG`, in the smallest unit, such as cents | a `DOUBLE` cannot hold `0.1` exactly, so sums drift |
| the time of an event | `TIMESTAMP` | microseconds are enough for most sources, and it reaches further than 2262 |
| the time of an event from a source that counts nanoseconds | `TIMESTAMP_NS` | it keeps all nine digits of the second |
| yes or no, also when it may be not known | `BOOLEAN` | one byte, and `NULL` says "not known" |
| a document whose fields change from row to row | `JSON` | you can query inside it; a field you filter by often can have [its own column](json.md#3-keep-a-value-of-a-document-in-its-own-column) |
| many readings taken at one time | `DOUBLE[]` or `LONG[]` | one row holds them all, in order. Long arrays fill a partition sooner: see [section 4](#4-how-large-a-value-can-be) |
| a payload that is not text | `BINARY` | cdb keeps the bytes as they are |

A table's [designated timestamp](cdb.md#51-tables-and-their-time-column), the column its rows are ordered and
partitioned by, is a `TIMESTAMP` or a `TIMESTAMP_NS`, and never `NULL`.

A column keeps its type: no statement changes it. To have another type,
[add a column](cdb-sql.md#113-alter-truncate-drop) and fill it with an `UPDATE` that [casts](cdb-sql.md#144-types-and-casts) the old one, or copy the rows to a new table.

## 3. NULL: how each type keeps a missing value

`NULL` means "no value here". [NULL in SQL](cdb-sql.md#42-null-the-missing-value) says how tests and calculations treat
it. How it is kept depends on the type:

| Type | `NULL` is kept as | So |
|---|---|---|
| `BOOLEAN` | the byte 3; `false` is 0 and `true` is 1 | `NULL` and `false` are different, and no value is lost to it. A column [made before 1.17.0](upgrading.md#32-a-boolean-made-before-1170) keeps `false` in place of `NULL` |
| `LONG`, `TIMESTAMP`, `TIMESTAMP_NS` | the smallest 64-bit number, `-9223372036854775808` | that number reads back as `NULL` |
| `DOUBLE` | NaN, "not a number" | cdb has no NaN beside `NULL`: `0.0 / 0` is `NULL` |
| `UUID` | `80000000-0000-0000-8000-000000000000` | that identifier reads back as `NULL` |
| `SYMBOL`, `VARCHAR`, `JSON`, arrays, `BINARY` | a mark beside the values | `NULL` and an empty value are different, and no value is lost to it |
| an element of a `DOUBLE[]` or `LONG[]` | as in a `DOUBLE` or a `LONG` | an array can hold `NULL` elements and not be `NULL` itself |

Here the first row gives only the time and the motor, and the second also an empty note:

```sql
CREATE TABLE motors (
    ts TIMESTAMP, motor SYMBOL, running BOOLEAN, starts LONG, temp DOUBLE, note VARCHAR
) TIMESTAMP(ts) PARTITION BY DAY;
INSERT INTO motors (ts, motor) VALUES ('2026-06-01T06:00:00Z', 'motor-7');
INSERT INTO motors (ts, motor, note) VALUES ('2026-06-01T06:01:00Z', 'motor-7', '');
SELECT motor, running, starts, temp, note IS NULL AS no_note FROM motors;
```

```text
motor    running  starts  temp  no_note
motor-7  NULL     NULL    NULL  true
motor-7  NULL     NULL    NULL  false
```

A motor that did not say whether it runs is not a motor that stands still. `WHERE NOT running` finds neither row, and
`WHERE running IS NOT TRUE` finds both: [cdb SQL §4.2](cdb-sql.md#a-boolean-that-is-null) says why.

A `JSON` column has two kinds of nothing. SQL `NULL` means that the row has no document. JSON `null` is a document, so
`IS NULL` is false for it.

> **Learn: a reserved value.** A column of numbers is a row of boxes, all of one size. To say "this box is empty" you
> can keep a second list of which boxes are empty, or agree on one number that means "empty" and never use it for
> anything else. The second way needs no extra list, so reading is quicker, and it costs one number out of all those
> the box could hold. cdb does this for its numbers, instants and identifiers. A `BOOLEAN` pays nothing for it: its box
> is a byte, which could hold 256 values, and true and false need only two.

## 4. How large a value can be

A type sets no limit of its own for one text, document, array or `BINARY` value. The way the value comes in does, and so
does what it is stored in.

| A value comes in by | It fits in |
|---|---|
| a statement, with its parameters | 16,777,216 characters over the PostgreSQL wire; less over HTTP, where `/query` takes a body of 1 MiB |
| `/write` or `/ingest` | a body of 16 MiB |
| `read_csv` | a record of 1 MiB |

All limits of this kind are in [cdb's limits](cdb.md#9-limits). What the value is stored in has the limits below. A
commit is a batch of rows that cdb stores together, such as those of one `INSERT`:

| What | Limit | Past it |
|---|---|---|
| all values of one `VARCHAR`, `JSON`, array or `BINARY` column in one partition, without the 8 bytes per row | 2,147,483,646 bytes, about 2 GB | the commit is refused: `refuse commit over a partition's text capacity [table=…, column=…, bytes=…, limit=…]`, or `array` or `binary` in place of `text` |
| the rows of one partition | 2,147,483,647 | the commit is refused: `refuse commit over a partition's row capacity [table=…, rows=…, limit=…]` |
| the rows of one commit, together | about 2 GB | the commit is refused: `refuse log record over 2 GB [...]` |

An array of 10,000 numbers is 80,000 bytes, so one partition holds about 26,800 of them: one every 4 seconds fills most
of a day. If your data comes near a limit, choose a shorter [partition](cdb.md#53-partitions), such as `HOUR`.

cdb checks a partition's limits before it answers a commit, and it errs on the safe side. It takes the fullest partition
of the table and counts the new commit, and those not yet written to the table's files, as if all their rows went there,
and it counts text at the most bytes it could take. So a commit can be refused somewhat below the limit.

A value also has to fit in memory while a query reads it: see [query memory](cdb.md#91-query-memory).

## 5. Other names for the types

Names from other databases work in column declarations and in [casts](cdb-sql.md#144-types-and-casts). Each one is
another name for a cdb type, with that type's size and range: a `BYTE` column is a `LONG`, takes 8 bytes and holds
`100000`, and a `DATE` column keeps the time of day, where the cast `ts::DATE` cuts it off. Upper and lower case are the same.

| You write | cdb stores |
|---|---|
| `BIGINT`, `INT`, `INTEGER`, `SMALLINT`, `SHORT`, `BYTE`, `INT8`, `INT4`, `INT2` | `LONG` |
| `FLOAT`, `FLOAT8`, `FLOAT4`, `REAL`, `DOUBLE PRECISION` | `DOUBLE` |
| `BOOL` | `BOOLEAN` |
| `DATE`, `TIMESTAMPTZ`, `TIMESTAMP WITH TIME ZONE`, `TIMESTAMP WITHOUT TIME ZONE` | `TIMESTAMP` |
| `TEXT`, `STRING`, `CHAR` | `VARCHAR` |
| `BYTEA`, `BLOB`, `VARBINARY` | `BINARY` |
| `FLOAT8[]`, `DOUBLE PRECISION[]` | `DOUBLE[]` |
| `INT8[]` | `LONG[]` |

Any other name is refused: `cannot map unsupported type [type=IPV4]`. For the names people try most often, write:

| Instead of | Write |
|---|---|
| `VARCHAR(10)` | `VARCHAR`; a type takes no length |
| `JSONB` | `JSON` |
| `NUMERIC`, `DECIMAL` | `DOUBLE`, or a `LONG` in the smallest unit |
| `INTERVAL` | a `LONG` of microseconds |
| `TIME` | a `LONG` of microseconds since midnight, or a `VARCHAR` such as `'06:00:00'` |
| `IPV4` | `VARCHAR`, or `SYMBOL` when the same addresses come back in many rows |
| `INT[]`, `REAL[]` | `LONG[]`, `DOUBLE[]` |
| `DOUBLE[][]` | `DOUBLE[]`; an array has one dimension |

## Where next

- [CREATE TABLE](cdb-sql.md#111-create-table): use the types in a table.
- [Casts](cdb-sql.md#144-types-and-casts): change a value from one type to another.
- [JSON in cdb](json.md): documents, their schemas and their fields.
- [cdb from Python](python.md#7-types): what each type becomes in Arrow and in Python.
