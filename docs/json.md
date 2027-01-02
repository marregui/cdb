# JSON in cdb

![A document keeps its original text through validation and storage. Queries extract values or test array elements.](images/json-flow.svg)

## In one paragraph

Use a JSON column when an event carries a document alongside its timestamp. cdb checks the JSON syntax on write
and keeps the original text, including whitespace, member order and number spelling. You can enforce a schema
on the column, build documents from SQL values, extract fields and filter rows by conditions on array elements.

**Ways in.** To learn: [section 1](#1-create-a-column-and-write-a-document), then on in order. To look up: the
[schema rules](#4-schema-rules-precision-and-errors) and the [limits](#8-limits-and-known-behaviour). Common tasks:
[find matching array elements](#21-find-matching-array-elements), [read a violation](#42-read-a-violation),
[change a schema](#5-change-a-schema-on-an-existing-column).

## 1. Create a column and write a document

A JSON value can be an object, array, string, number, boolean or JSON `null`. SQL `NULL` means the column holds no
document. JSON `null` is a document, so it must pass the schema if the column has one. `=` compares two documents
by value ([section 2.6](#26-compare-documents)); ordering and grouping use their stored text. Cast to `VARCHAR` to read
that text.

> **Learn: a schema.** A schema sets rules for the documents you accept. One rule can require a device name.
> Another can set a lower bound for a reading. In cdb these rules belong to a column and are checked when you
> write a value. A document that passes keeps the text you sent.

Run the examples in order on a disposable [local server](cdb.md#2-run-it). The shell examples use its HTTP port
`9100` with no authentication. If you enabled authentication, use the owner credentials for the write requests.

### 1.1 SQL

The parentheses after `SCHEMA` hold a JSON object directly. Write a document as `{...}` or `[...]` wherever
SQL takes a value, including in `SELECT`, `INSERT`, `UPDATE` and function arguments. For a top-level scalar,
write `JSON: "motor-7"`, `JSON: -1.50e3`, `JSON: true`, `JSON: false` or `JSON: null`. `JSON:` also accepts an
object or array, `JSON: [1, 2]` being the same as `[1, 2]`. Use lowercase for the JSON words. Inside an object or
array, write standard JSON, with double quotes for member names and strings.

`DESIGNATED PARTITION BY DAY` makes `ts` the timestamp for partitioning and line protocol. The table-level spelling
`TIMESTAMP(ts) PARTITION BY DAY` also works.

```sql
CREATE TABLE motor_events (
    ts TIMESTAMP DESIGNATED PARTITION BY DAY,
    payload JSON SCHEMA ({
        "type": "object",
        "required": ["device", "samples"],
        "properties": {
            "device": {"type": "string"},
            "samples": {
                "type": "array",
                "items": {
                    "type": "object",
                    "properties": {"rpm": {"type": "number", "minimum": 0}}
                }
            }
        }
    })
);

INSERT INTO motor_events VALUES (
    '2026-06-01T10:00:00Z',
    { "device": "motor-7", "samples": [{"rpm":1800.00},{}] }
);

ALTER TABLE motor_events ADD COLUMN labels JSON SCHEMA ({"type":"array","items":{"type":"string"}});

SELECT payload::VARCHAR AS original_text, labels FROM motor_events;
```

The result keeps the spaces and `1800.00` in `payload`. The existing row reads its new `labels` column as SQL
`NULL`. You can also supply JSON text in a SQL string. Double any single quote in the document when using
that form.
If you repeat `ADD COLUMN IF NOT EXISTS` with an explicit schema, its text and validation state must match
the existing column.

### 1.2 HTTP and line protocol

Use `GET /exec` to send a SQL statement over HTTP. URL-encode the whole statement with `--data-urlencode`.

```sh
curl -fsS -G http://127.0.0.1:9100/exec \
  --data-urlencode "query=INSERT INTO motor_events VALUES ('2026-06-02T10:00:00Z', \
  '{\"device\":\"motor-8\",\"samples\":[{\"rpm\":1200}]}', '[\"indoor\"]')"
```

For line protocol, write JSON as a quoted string field and escape the JSON quotes with backslashes. Escape any
backslash in the JSON text as well. Create the JSON column first. When line protocol creates a column from a
string field, its type is `VARCHAR`.

```sh
curl -fsS 'http://127.0.0.1:9100/write?precision=s&durable=true' \
  --data-binary 'motor_events payload="{\"device\":\"motor-9\",\"samples\":[{\"rpm\":1900}]}",labels="[\"outdoor\"]" 1780480800'
```

The SQL request reports one updated row. The line-protocol request returns HTTP 204. Both write paths check the
same column schema. Omitting `SCHEMA` on a JSON column leaves syntax checking in place.

`POST /query` takes the statement in the body, so inline JSON needs no URL encoding, and it answers a `JSON` column
as the JSON it holds rather than as a string. A document can travel as a parameter:

```sh
curl -fsS -X POST http://127.0.0.1:9100/query --data-binary \
  '{"sql": "SELECT $1 -> '\''device'\'' AS device", "params": [{"device": "motor-8"}]}'
```

`POST /ingest/<table>?doc=<column>` stores each line of the body whole in a `JSON` column, which cdb makes, with
the table, when missing. The row's time comes from the member `ts`, in milliseconds or as text:

```sh
curl -fsS -X POST 'http://127.0.0.1:9100/ingest/motor_docs?doc=payload' --data-binary \
  '{"ts": "2026-06-02T10:00:00Z", "device": "motor-8", "samples": [{"rpm": 1200}]}'
```

Without `doc=`, each member becomes a column of its own. [The guide](cdb.md#35-post-ingesttable-json-lines-in) lists
the parameters and how members map to columns.

### 1.3 PostgreSQL JDBC

pgjdbc 42.7.13 can refuse inline JSON containing the JSON escape `\"` during client-side SQL parsing.
Use `\u0022` for the same double quote inside the JSON string. JDBC parameters can bind the whole document
in statements such as `INSERT … VALUES (?)`. Build a document with dynamic values using `json_array(?, 2)`
or `json_object('reading', ?)`. Raw JSON literals follow JSON syntax throughout, so placeholders go in SQL
expressions outside those literals. In a constructor, bind text with `?::JSON` to embed it as JSON. An ordinary
text parameter becomes a JSON string.

```sql
CREATE TABLE jdbc_example (payload JSON SCHEMA ({"description":"a\u0022; -- $1"}));
```

In a `PreparedStatement`, write `??.` to send the `?.` operator to cdb. A single `?` denotes a JDBC parameter.
With an open JDBC `Connection` named `connection`, this example returns `true`. See
[matching array elements](#21-find-matching-array-elements) for the operator's meaning.

```java
try (final PreparedStatement query =
        connection.prepareStatement("SELECT json_any(?, x => x??.rpm >= 1700)")) {
    query.setString(1, "[{}, {\"rpm\":1800}]");
    try (final ResultSet rows = query.executeQuery()) {
        rows.next();
        System.out.println(rows.getBoolean(1));
    }
}
```

cdb refuses a raw unpaired UTF-16 surrogate in a write to `JSON`, `VARCHAR` or `SYMBOL`. It also refuses
malformed UTF-8 in an HTTP SQL query, a line-protocol body or a PostgreSQL wire request. When a Java string
passed to pgjdbc contains an unpaired surrogate, the driver sends `?` in its place. cdb receives the replacement.

When you cast text to `BOOLEAN` or `BOOL`, PostgreSQL's words count, in any case: `yes` is true and `off` is false, for
example ([the words](cdb-sql.md#144-types-and-casts)). Any other text gives `NULL`. SQL `NULL` stays `NULL`. pgjdbc's
`setBoolean` binds both Java boolean values. In simple mode the driver sends `'TRUE'` or `'FALSE'`.

## 2. Read fields and test arrays

| Expression | Result |
|---|---|
| `doc -> key` | One member or array element as JSON, including quotes on a JSON string and the text `null` on JSON null |
| `doc ->> key` | One member or array element as `VARCHAR`, with strings decoded and JSON null returned as SQL `NULL` |
| `json_extract(doc, path)` | The same `VARCHAR` result at a path that can have several steps |
| `json_extract_json(doc, path)` | The value at that path as `JSON`, preserving quotes, number spelling and JSON null |
| `json_exists(doc, path)` | True if the path selects a value, including JSON null |

Use a string constant for an arrow member name or an integer constant for a zero-based array index. A constant
path can use `.name`, `["member.name"]` and `[0]` after an optional `$`. You can use these lookups on JSON or
text columns. A missing path gives SQL `NULL` for extraction and `false` for existence. Text that is not one
complete JSON document, such as `'{"a":1'` or `'{"a":1} x'`, gives SQL `NULL` and `false` too: a text argument is
checked whole before the lookup, as a `JSON` value was checked when it was written.

```sql
SELECT payload ->> 'device' AS device,
       payload -> 'samples' -> 0 AS first_sample,
       json_extract(payload, '$.samples[0].rpm') AS rpm,
       json_exists(payload, '$.samples[0].rpm') AS has_rpm
FROM motor_events
ORDER BY ts;
```

### 2.1 Find matching array elements

`json_any(array, x => test)` is true when at least one element matches. `json_all(array, x => test)` is true when
every element matches. `json_filter(array, x => test)` gives the matching elements as an array, each as the document
spells it. Use an extraction expression such as `payload -> 'samples'` or
`json_extract_json(payload, '$.samples')` to pass a nested array. The variable before `=>` names the current element.

```sql
SELECT payload ->> 'device' AS device
FROM motor_events
WHERE json_any(payload -> 'samples', s => s.rpm >= 1700 and s.rpm < 5000)
ORDER BY ts;

SELECT json_all('[{"tags":["run"]},{"tags":["run","warm"]}]', s => s['tags'][0] = 'run') AS all_running,
       json_filter('[{"rpm":900},{"rpm":1800}]', s => s.rpm > 1000) AS fast;
```

The second query returns `true` and `[{"rpm":1800}]`. Use `.rpm` or `['rpm']` for an object member and `[0]` for an
array index.

A test is written as in SQL or as in JavaScript, and the two mix.

| Syntax | Meaning |
|---|---|
| `=`, `===` | Equality by value. A string never equals a number or a boolean: `"1800"` is not `1800` |
| `<>`, `!=`, `!==` | Inequality |
| `<`, `<=`, `>`, `>=` | Two numbers ordered exactly, or two strings by their characters |
| `x.a IN (1, 2)`, `NOT IN` | Equal to one of the values |
| `x.a LIKE 'run%'`, `ILIKE`, `NOT LIKE` | A string matched against a constant pattern, with SQL's `%` and `_` |
| `+`, `-`, `*` | Exact decimal arithmetic: `x.qty * x.price > 100`. Anything but numbers makes the test unknown |
| `and`, `&&` / `or`, `||` | `and` binds more tightly than `or` |
| `not` | Negates the comparison after it: `not x.rpm > 5` |
| `!` | Negates the operand after it: `!x.ok`, `!(x.rpm > 5)` |
| `x.ok` | A path alone is true unless it is JSON `null`, `false`, zero or the empty string |
| `json_any(x.tags, t => …)`, `json_all(…)` | A test inside a test. The inner one may name the outer element |

Values are numbers, strings in SQL single quotes, `true`, `false`, `null`, paths, and columns of the row. A name that is
no lambda parameter is a column: `s => s.rpm > limit_rpm`. A column of type `TIMESTAMP`, `TIMESTAMP_NS` or `BINARY` is refused.

```sql
SELECT json_any('[{"tags":["hot","new"],"qty":2}]', i => json_any(i.tags, t => t = 'hot') and i.qty in (1, 2)) AS found,
       json_filter('[{"n":1},{"n":2},{"n":3}]', i => i.n = x) AS mine
FROM long_sequence(2);
```

A field that an element lacks, a SQL `NULL` column and an order between two values of different kinds make a test
unknown. Only true matches, and `not` and `!` keep unknown, so neither `x.rpm > 5` nor `not x.rpm > 5` matches an
element without `rpm`. An inner `json_any` or `json_all` over a missing array is `false`, as over `NULL` outside a
lambda, so `not json_any(x.tags, …)` matches an element without `tags`. `and` is false if either side is false, and `or`
is true if either side is true. A misspelt field name therefore matches nothing. A path that goes on past a missing step
fails: `x.engine.rpm` fails on an element without `engine`. Write `x?.engine.rpm` where the step can be absent.

```sql
SELECT json_any('[{}]', x => x.rpm >= 1700) AS missing_field,
       json_any('[{}]', x => x?.engine.rpm >= 1700) AS missing_step;
```

Both are `false`. The same query without the `?` fails at `engine`.

`!` before a path does not reach past a comparison: the parser refuses `!x.rpm >= 1700` and points to `!(…)`. Use
`(x.rpm >= 1700) = true` to compare a grouped test to a boolean. A number so large or so precise that writing it out
takes more than 1,000 digits still compares exactly, and arithmetic on it is refused.

In PostgreSQL extended query mode, bind a comparison value as in `x => x = $1`. In a JDBC `PreparedStatement`,
write `x => x = ?`. SQL `NULL` and
numeric `NaN` bindings give unknown. `(null)` has the same meaning when written directly. Bare `null` matches
JSON null.

| Input | `json_any` | `json_all` | `json_filter` |
|---|---|---|---|
| SQL `NULL`, a non-array including JSON `null`, or malformed array text | `false` | `false` | `NULL` |
| `[]` | `false` | `true` | `[]` |
| At least one unknown element and all other elements true | True if there is at least one true element | `false` | the true elements |

```sql
SELECT json_any('[]', x => x > 0) AS any_empty,
       json_all('[]', x => x > 0) AS all_empty,
       json_all(NULL, x => x > 0) AS all_missing,
       json_all('null', x => x > 0) AS all_json_null,
       json_all('[1,]', x => x > 0) AS all_malformed,
       json_any('[{},{"rpm":null}]', x => x.rpm = null) AS any_explicit_null;
```

The result is `false`, `true`, `false`, `false`, `false`, `true`, in that order. The explicit JSON null matches.
The missing member gives unknown.

### 2.2 Build and inspect documents

`json_object(key, value, ...)` takes alternating text keys and values. `json_array(value, ...)` takes values
in array order. Both return `JSON`. Calls without arguments produce `{}` or `[]`. A key must be non-NULL.
If a key repeats, the constructor keeps both members. A schema-bound column refuses repeated names on write.

A JSON value goes into the result as JSON. SQL text and timestamps become JSON strings, numbers and booleans
keep their kinds, and SQL `NULL` becomes JSON `null`. JSON has no infinity, so an infinite floating-point value
also becomes JSON `null`, as NaN does. JSON has no bytes either: every function that builds JSON refuses a `BINARY`, so
give it `encode(payload, 'base64')`.
`ABSENT ON NULL` after the last pair of `json_object` leaves out every member whose value is SQL `NULL`. A field the
document lacks reads as SQL `NULL`, so its member goes; a field that holds JSON `null` keeps its member.
A `BOOLEAN` that is `NULL` follows the same rules: `json_object('ok', NULL::BOOLEAN)` gives `{"ok":null}`.

```sql
SELECT json_object('device', payload ->> 'device', 'samples', payload -> 'samples') AS event
FROM motor_events
ORDER BY ts;

SELECT json_object('rpm', 1800, 'temp', {} -> 'temp' ABSENT ON NULL) AS missing_left_out,
       json_object('temp', {"temp":null} -> 'temp' ABSENT ON NULL) AS json_null_kept;

SELECT json_array('motor-7', 1800, NULL, {"running":true}) AS sample,
       json_type(JSON: null) AS null_type,
       json_array_length([1, [2, 3], null]) AS length;
```

The second query gives `{"rpm":1800}` and `{"temp":null}`.

`json_type(doc)` returns `object`, `array`, `string`, `number`, `boolean` or `null` as `VARCHAR`.
`json_array_length(doc)` returns a `LONG` counting the top-level elements, including JSON nulls. Both
inspect the whole document and accept JSON or text. SQL `NULL` and malformed text give SQL `NULL`.
`json_array_length` also gives SQL `NULL` for a valid non-array.

### 2.3 Turn arrays into rows and rows into arrays

`json_each(doc)` in a join gives one row per element of an array, or per member of an object, with three columns:
`pos`, the position from 0; `key`, the member's name, `NULL` in an array; and `value`, as JSON. Its argument reads the
columns of the tables to its left.

```sql
SELECT e.payload ->> 'device' AS device, s.pos, (s.value ->> 'rpm')::DOUBLE AS rpm
FROM motor_events e
CROSS JOIN json_each(e.payload -> 'samples') s
ORDER BY e.ts, s.pos;
```

`CROSS JOIN` and `JOIN … ON condition` drop a row whose document has no children: an empty array, a scalar, `NULL` or
malformed text. `LEFT JOIN json_each(…) ON true` keeps it, with `NULL` in the three columns. A second `json_each` can
read the `value` of the first.

`COLUMNS(name TYPE, …)` after the document names the members to read and their types, once, instead of an expression
over `value` at every use:

```sql
SELECT e.payload ->> 'device' AS device, s.pos, s.rpm
FROM motor_events e
CROSS JOIN json_each(e.payload -> 'samples' COLUMNS(rpm DOUBLE, at TIMESTAMP)) s
WHERE s.rpm > 1000
ORDER BY e.ts, s.pos;
```

| Part | Rule |
|---|---|
| a name | the member's key, matched with its case: `qty` does not read `Qty`. As a column's name its case does not count, so `n` and `N` in one list are one name twice. In double quotes it may hold any character: `"ship.to"` is the member `ship.to`, not a path |
| a type | any type of a table's column but `BINARY`. `JSON` is `value -> 'name'`, `VARCHAR` is `value ->> 'name'`, another type is `(value ->> 'name')::TYPE`. The query gives what it gives with these written out |
| a missing member, a JSON `null`, a value that does not convert | `NULL`: `1.5` and `"x"` as `LONG` are `NULL`, `"4"` is 4. As `BOOLEAN`, `"yes"` is true and `"x"` is `NULL`: [the words](cdb-sql.md#144-types-and-casts). As `JSON`, a `null` stays a JSON `null`, which `IS NULL` does not match |
| one column only | an element that is no object is taken itself: `json_each([1, 2, 3] COLUMNS(n LONG))` gives three numbers |
| `*` and `s.*` | the named columns, in the order written |
| `pos`, `key`, `value` | still there by name; a named column called like one of them hides it |
| refused | a name given twice, whatever its case; `LATEST ON` and the `ORDER BY` of a window on a named column: select it in a subquery first |

`json_array_agg(x)` is the way back: the values of a group as one array, in the order of the rows, which is time order
for a table. SQL `NULL` becomes JSON `null`, and a group without rows gives `NULL`. `json_object_agg(name, x)` makes one
object of a group: a member per row, in the same order, its name a text that is not `NULL`. A name that repeats is kept
each time, as in `json_object`.

```sql
SELECT payload ->> 'device' AS device,
       json_array_agg(json_object('at', ts, 'samples', payload -> 'samples')) AS history
FROM motor_events
GROUP BY device
ORDER BY device;

SELECT json_object_agg(payload ->> 'device', json_array_length(payload -> 'samples')) AS samples_by_device
FROM motor_events;
```

### 2.4 Compute over the array of each row

To rebuild, filter or fold an array and keep one row per document, put the query over `json_each` in round brackets and
use it as a value. It runs for each row and reads that row's columns:

```sql
SELECT payload ->> 'device' AS device,
       (SELECT json_array_agg(json_object('at', s.pos, 'rpm', s.value -> 'rpm'))
        FROM json_each(payload -> 'samples') s
        WHERE s.value -> 'rpm' > 1000) AS fast,
       (SELECT max((s.value ->> 'rpm')::DOUBLE) FROM json_each(payload -> 'samples') s) AS top_rpm
FROM motor_events
ORDER BY ts;
```

The subquery goes wherever an expression goes: `SELECT`, `WHERE`, `GROUP BY`, `ORDER BY`, inside an aggregate, in the
`SET` and `WHERE` of an `UPDATE`, in an `INSERT`. This `UPDATE` adds a member to every element of an array:

```sql
UPDATE motor_events
SET payload = json_set(payload, '$.samples',
        (SELECT json_array_agg(json_set(s.value, '$.unit', 'rpm')) FROM json_each(payload -> 'samples') s))
WHERE json_array_length(payload -> 'samples') > 0;
```

| Part | Rule |
|---|---|
| `SELECT` | one expression with at least one [aggregate](cdb-sql.md#146-functions): `sum(…)`, `max(…) - min(…)`. For the first element's value write `first(s.value)` |
| `FROM` | `json_each(…)`, and more of them with `CROSS JOIN`, `JOIN … ON` or `LEFT JOIN … ON true`. No table |
| `WHERE` | a condition on the elements and the row |
| a row without elements | the aggregate of no rows: `count` and `count_if` are 0, the others `NULL`: `coalesce((SELECT json_array_agg(…) …), [])` gives an empty array |
| a name | first a column of `json_each` (`pos`, `key`, `value` and those of its `COLUMNS`), then a column of the row. Write the table's alias where both have it |
| refused | `GROUP BY`, `HAVING`, `ORDER BY`, `LIMIT`, `DISTINCT` after `SELECT`, `WITH`, `UNION`, window functions, `IN (SELECT …)`, random values, an aggregate of the query around it |

A subquery can hold another one, over an array inside its element. The elements keep the order of the document.

### 2.5 Change a document

| Expression | Result |
|---|---|
| `json_set(doc, path, value)` | The document with `value` at `path`: replaced where there is one, else added as the last member of its object or the element after its array's last. The objects on the way that are missing are made |
| `json_remove(doc, path)` | The document without the value at `path`, unchanged when there is none |

`path` is a constant, as in `json_extract`. A SQL value becomes JSON as in `json_array`, so text becomes a JSON string
and `JSON: [1,2]` goes in as an array. `json_set` fails where the path meets a value of another kind, JSON `null`
included, where an array on the path is missing, and on an array position past the end. A misspelt member name therefore
makes a new object. `WHERE json_type(doc -> 'pay') = 'object'` changes only the documents that have the object. The rest
of the document keeps its spelling. If an object repeats the name the path ends in, one member is left after a set and
none after a removal; a name repeated on the way is followed to its first member. A SQL `NULL` document stays `NULL`,
and malformed text fails.

```sql
SELECT json_set('{"a":1}', '$.gift', true) AS added,
       json_set('{"a":[1,2]}', '$.a[2]', 3) AS appended,
       json_set('{"a":1}', '$.pay.method', 'card') AS nested,
       json_remove('{"a":1,"b":2}', '$.b') AS removed;
```

The result is `{"a":1,"gift":true}`, `{"a":[1,2,3]}`, `{"a":1,"pay":{"method":"card"}}` and `{"a":1}`. Use them in an
`UPDATE`. Its `SET` is computed only for the rows its `WHERE` keeps, so a condition can exclude the documents an edit
would fail on:

```sql
UPDATE motor_events SET payload = json_set(payload, '$.checked', true) WHERE payload ->> 'device' = 'motor-7';
UPDATE motor_events SET payload = json_remove(payload, '$.checked') WHERE json_exists(payload, '$.checked');
```

`json_project` builds a new object from parts of a document rather than editing it:

| Expression | Result |
|---|---|
| `json_project(doc, from, to)` | A new object holding only the value at `from`, placed at `to` |
| `json_project(doc, mappings)` | A new object built by the mappings, a JSON array of `{"from": path, "to": path}` objects applied in order |

`from` takes members and array positions, as `json_extract` does (`$.a.b[2].c`). `to` takes object members only, and
the objects on the way are made. A `from` that names nothing writes nothing, so the member is left out; JSON `null`
is copied as `null`. When two mappings write the same member, the last one that finds its value wins; a mapping to
`$.a` after one to `$.a.b` replaces the whole member. A mapping below a member that already holds a value other
than an object fails, naming both paths: `cannot project below a value [path=$.a.b, under=$.a]`. A path that breaks
the grammar, a `to` with an array position and a `to` of the whole document fail, naming the path. A SQL `NULL`
document, a document that is not an object, and `NULL` mappings give `NULL`. Mappings that are not an array of such
objects, each with a string `from`, a string `to` and nothing else, fail, naming the element. In the first form
`from` and `to` are constants. A call takes at most 1,024 mappings, destinations at most 256 steps deep, and gives a
result of at most 16 MiB; past a bound it fails, naming it. Each mapping reads its source from the document's start,
so a call costs its mappings times its document.

Mappings that differ per source live in a table with one `JSON` column, joined to the documents:

```sql
CREATE TABLE events (source SYMBOL, id VARCHAR, payload JSON, ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY;
INSERT INTO events VALUES
  ('motor', 'motor-7', '{"id":"motor-7","rpm":1800,"temp":71}', '2026-06-01T10:00:00Z'),
  ('pump', 'pump-1', '{"id":"pump-1","stats":[7,42]}', '2026-06-01T10:00:01Z');
CREATE TABLE mappings (source SYMBOL, mapping JSON, ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY;
INSERT INTO mappings VALUES
  ('motor', '[{"from":"$.id","to":"$.device"},{"from":"$.rpm","to":"$.reading.rpm"}]', '2026-06-01T00:00:00Z'),
  ('pump', '[{"from":"$.id","to":"$.device"},{"from":"$.stats[1]","to":"$.reading.rpm"}]', '2026-06-01T00:00:00Z');

SELECT e.id, json_project(e.payload, m.mapping) AS reading
FROM events e JOIN mappings m ON e.source = m.source;
```

A motor's `{"id":"motor-7","rpm":1800,"temp":71}` becomes `{"device":"motor-7","reading":{"rpm":1800}}`, and a
pump's `{"id":"pump-1","stats":[7,42]}` becomes `{"device":"pump-1","reading":{"rpm":42}}`. A source with no row in
`mappings` drops out of the join; write `LEFT JOIN` to keep it, with a `NULL` result. The same call goes in
`UPDATE … SET payload = json_project(…)` and in `INSERT INTO … SELECT`.

### 2.6 Compare documents

`=`, `!=`, `<>` and `IN` compare two `JSON` values by value, as PostgreSQL compares `jsonb`. Numbers compare by
numeric value, so `1`, `1.0` and `1e0` are equal. Strings compare after decoding escapes. Object members can be in
any order, and array elements must match in order. A repeated member name counts once, with its last value, as
`jsonb` keeps it; the lookups `->`, `->>` and `json_extract` read its first value. Numbers of any length and
exponent compare by value.

```sql
SELECT {"a":1,"b":[1,2]} = {"b":[1.0,2],"a":1e0};   -- true
SELECT count() FROM motor_events WHERE payload = {"device":"motor-7","samples":[]};
```

A SQL number, boolean or text on the other side compares as the JSON value it spells, without a cast. A text is a JSON
string, so it never equals a number or a boolean.

```sql
SELECT payload ->> 'device' AS device
FROM motor_events
WHERE payload -> 'samples' -> 0 -> 'rpm' > 1000 AND payload -> 'device' IN ('motor-7', 'motor-9');

SELECT JSON: 5 = 5.0 AS number, JSON: "5" = 5 AS text_and_number, JSON: true = 'true' AS boolean_and_text;
```

The second query gives `true`, `false`, `false`. `<`, `<=`, `>`, `>=` and `BETWEEN` order two numbers by value and two
strings by their characters. Any other pair, such as a string and a number, has no order and gives `false`. With a SQL
`NULL` on either side every comparison is `NULL`, as [for every type](cdb-sql.md#42-null-the-missing-value).

A text that itself holds an object or an array is refused in a comparison, as in `payload = '{"a":1}'`: as a string it
would equal no document. Write the document inline or with `JSON:`, cast the text with `::JSON`, or compare the text
as written with `payload::VARCHAR = '{"a":1}'`.

`json_contains(doc, part)` is true when `doc` has everything in `part`, as PostgreSQL's `@>`: every member of an object,
at any depth `part` names, and every element of an array, in any order. An array also contains a scalar that is one of
its elements. Of a repeated member name the last counts, as in `=`. `NULL` and a malformed document give `false`. `part`
may nest 256 levels.

```sql
SELECT json_contains({"pay":{"method":"card","fee":1},"gift":true}, {"pay":{"method":"card"}}) AS card,
       json_contains([1, 2, 3], [3, 1]) AS both,
       json_contains(["hot", "new"], 'hot') AS hot;
```

All three are `true`.

`ORDER BY`, `GROUP BY`, `DISTINCT`, `UNION`, `INTERSECT` and `EXCEPT` use the text as written, so `{"a":1}` and
`{"a": 1}` form two groups.
A join `ON` an equality between two JSON values compares by value, without a hash join.

## 3. Keep a value of a document in its own column

A **generated column** holds the result of one lookup in a JSON column. You write the document; cdb computes the
column as it stores the row. A query that reads the column does not open the document.

```sql
CREATE TABLE machine_events (
    ts TIMESTAMP,
    doc JSON,
    device SYMBOL GENERATED ALWAYS AS (doc ->> 'device') STORED,
    rpm DOUBLE GENERATED ALWAYS AS (json_extract(doc, '$.samples[0].rpm')) STORED
) TIMESTAMP(ts) PARTITION BY DAY;

INSERT INTO machine_events VALUES
    ('2026-06-01T10:00:00Z', {"device":"motor-7","samples":[{"rpm":1800.5}]}),
    ('2026-06-01T10:01:00Z', {"device":"motor-8","samples":[]});

SELECT ts, device, rpm FROM machine_events WHERE device = 'motor-7';
```

```text
ts                           device   rpm
2026-06-01T10:00:00.000000Z  motor-7  1800.5
```

The `INSERT` gives no value for `device` and `rpm`. The second row's `rpm` is `NULL`, because its document has no
sample.

> **Learn: work once, read often.** If a hundred people ask what page 40 of a book says, you can open the book a
> hundred times, or copy the page once and hand out the copy. The copy costs a little paper and a little time on the
> first day. A generated column is such a copy: cdb reads the document once, when the row is written, and every
> later query reads the short column.

Use one for a member you filter, group or join by, or read in many queries. Leave the lookup in the query for a
member you read now and then: the column takes disk space and time on each write.

| Question | Answer |
|---|---|
| What may stand in the parentheses | one lookup in a JSON column of the same table: `->`, `->>`, `json_extract` or `json_extract_json`, with constant names, indexes and path. A chain such as `doc -> 'samples' -> 0 ->> 'rpm'` is one lookup. It may stand in a `CAST` to the column's own type |
| Which value the column gets | what `CAST(lookup AS type)` gives in a query on the same document |
| When the value is `NULL` | a missing path, JSON `null`, a document that is `NULL`, and a value that is no value of the column's type, such as `"fast"` for a `DOUBLE` or a `BOOLEAN`. The row is stored. A `BOOLEAN` column [made before 1.17.0](upgrading.md#32-a-boolean-made-before-1170) has `false` for a missing value and for any but `true` |
| Which types | every column type except the arrays, `DOUBLE[]` and `LONG[]`, and `BINARY`. The designated timestamp cannot be generated; a `DEDUP` key can |
| Can you write one | no: `INSERT` with its name in the column list, `UPDATE … SET`, HTTP, line protocol and the embedded appender refuse it by name. An `INSERT` without a column list takes the other columns |
| What an `UPDATE` of the document does | computes the columns again. A document that a `DEDUP` key is generated from cannot be updated |
| What a lookup in a query does | reads the document. Name the column to use it |

`->` and `json_extract_json` give JSON, so JSON `null` in a `JSON` or `VARCHAR` column is the text `null`, as in a
query. `->>` and `json_extract` give text, which becomes a `JSON` value only if it is a JSON document.

`ADD COLUMN` computes the column for the rows already stored, in one transaction:

```sql
ALTER TABLE machine_events
    ADD COLUMN amps DOUBLE GENERATED ALWAYS AS (json_extract(doc, '$.samples[0].amps')) STORED;
SHOW CREATE TABLE machine_events;
```

It reads every document of the table and writes the new column's files, as an `UPDATE` of every row does, so it
needs disk space and holds up other writes to the table while it runs. Until it commits, memory holds the new
column's values for the whole table and the documents of one partition. It is refused while a partition is
detached. `SHOW CREATE TABLE` prints every lookup as `json_extract` or `json_extract_json` with a path.

| Change of the table | Effect |
|---|---|
| `DROP COLUMN doc` | refused while a generated column reads it; drop that column first |
| `RENAME COLUMN doc TO event` | the generated columns read `event` from then on |
| `DROP COLUMN device` | the document stays as it is |

What it saves and what it costs, on a million documents of 285 bytes on average:

| Median of five | Time |
|---|---|
| `count()` and `avg(rpm)` where `device = 'motor-7'`, over the generated columns | 1.4 ms |
| the same over `doc ->> 'device'` and `json_extract(doc, '$.samples[0].rpm')` | 22 ms |
| writing the rows with no generated column | 3.1 s |
| with one, a `SYMBOL` | 3.3 s |
| with four: a `SYMBOL`, two `DOUBLE` and a `VARCHAR` | 4.4 s |

The rows span ten days and one in a hundred matches, spread over every block, so neither query skips a block. The
queries run in the process that holds the table, after five runs that are not counted. The writes go through the
embedded appender, 10,000 rows to a commit, until the column files are written and the table is closed. An Apple
M2 Max with 32 GB and JDK 25 (`-Xmx4g`) ran the cases in turn. Other work was running on the machine, a load average
of 13 to 17 on 12 cores, so read the times as ratios.

Each column searches the document again, up to the end when its member stands there, so the cost grows with the
document. With documents of 19 KB and the members at their end, a row took 184 µs to write with no generated column,
250 µs with one and 406 µs with four, on the same machine at a load average of 7 to 10.

Why values are computed on write: [generated columns](adr/0027-cdb-generated-columns.md).

## 4. Schema rules, precision and errors

A schema uses the following subset of Draft 2020-12. The root is an object. Use `true` or `false` as a
subschema where the keyword accepts one.

| Keywords | What they check |
|---|---|
| `type` | One type or a non-empty array of distinct types. Use `object`, `array`, `string`, `number`, `integer`, `boolean` and `null` |
| `properties`, `required` | Rules for named object members and a list of members that must exist |
| `additionalProperties` | Whether unlisted members are allowed. Use `true`, `false` or a schema that each unlisted member must pass |
| `minProperties`, `maxProperties` | Object member count |
| `items`, `minItems`, `maxItems` | A schema for all array elements, and array length bounds |
| `minLength`, `maxLength` | String length in Unicode code points |
| `minimum`, `maximum`, `exclusiveMinimum`, `exclusiveMaximum` | Inclusive or exclusive numeric bounds |
| `enum`, `const` | Match one value from a list, or match a single value |
| `allOf`, `anyOf`, `oneOf`, `not` | Require all, at least one, or exactly one of the subschemas, or require the subschema to fail |
| `title`, `description`, `$comment`, `default` | Annotations. A `default` leaves a missing member missing |
| `$schema` | Optional dialect declaration. Use `https://json-schema.org/draft/2020-12/schema` |

cdb refuses unsupported keywords, invalid keyword values and unsupported dialects at declaration.
Schemas are self-contained. References such as `$ref` are refused.

Numeric bounds and lambda comparisons use exact decimal values from the original JSON tokens, including
exponents. A number such as `1.0` qualifies as an `integer`. Casting extracted text to `DOUBLE` uses
floating-point precision.

```sql
SELECT json_any('[9007199254740992.9]', x => x === 9007199254740993) AS rounded_match,
       json_all('[1e3,1000.00]', x => x === 1000) AS equal_numbers;
```

The result is `false`, `true`.

### 4.1 Match a fixed value or a list of values

`enum` takes an array and accepts a value equal to any of its entries. An empty array matches nothing.
`const` accepts a value equal to its one argument. Both compare JSON values by structure. Objects can match
in any member order, and array elements must match in order. Strings compare after decoding. Numbers compare
by exact value, so `1` and `1.0` match. JSON `null` matches only an explicit JSON `null`. The document you send
keeps its original text.

```sql
CREATE TABLE motor_config (
    state JSON SCHEMA ({"enum":["active","standby"]}),
    profile JSON SCHEMA ({"const":{"rate":1,"channels":["left","right"]}})
);

INSERT INTO motor_config VALUES ('"active"', '{"channels":["left","right"],"rate":1.0}');

SELECT profile::VARCHAR AS original_profile FROM motor_config;
```

Changing the state to `"offline"` fails the `enum` rule. Reversing the channel list fails the `const` rule.

```sql
INSERT INTO motor_config VALUES ('"offline"', '{"rate":1,"channels":["left","right"]}');
INSERT INTO motor_config VALUES ('"active"', '{"rate":1,"channels":["right","left"]}');
```

Drop this example table before continuing.

```sql
DROP TABLE motor_config;
```

These declarations are refused. `enum` requires an array, and a `const` object cannot repeat a member name.

```sql
CREATE TABLE invalid_enum (payload JSON SCHEMA ({"enum":1}));
CREATE TABLE invalid_const (payload JSON SCHEMA ({"const":{"rate":1,"rate":2}}));
```

### 4.2 Read a violation

This write is refused because the first sample falls below `minimum`.

```sql
INSERT INTO motor_events (ts, payload) VALUES (
    '2026-06-03T11:00:00Z',
    '{"device":"motor-9","samples":[{"rpm":-1}]}'
);
```

The error includes the table, column and `$/samples/0/rpm: fails minimum`. `$` is the document root, and `0` is
the first array element. Path components escape `~` as `~0` and `/` as `~1`. A schema declaration error locates
the problem in the schema. HTTP returns status 400 with the [SQL error response](cdb.md#31-get-exec-sql-in-json-out).
Line-protocol writes report the same violation in `message` and identify the input line in `line`.

A write stops at the first violation. `json_schema_errors(document, schema)` finds them all without writing
anything. It answers a JSON array with one object for each rule the document breaks:

```sql
SELECT json_schema_errors(
    {"device":7,"samples":[{"rpm":1800},{"rpm":-1}]},
    {"required": ["site"], "properties": {
        "device": {"type": "string"},
        "samples": {"items": {"properties": {"rpm": {"minimum": 0}}}}
    }}
) AS errors;
```

```text
[{"path":"$/device","rule":"type"},{"path":"$/samples/1/rpm","rule":"minimum"},{"path":"$/site","rule":"required"}]
```

| Question | Answer |
|---|---|
| The first entry | the violation a write into a column with this schema reports, with the same path and rule |
| The order | the document's, then the schema's |
| A document that passes, SQL `NULL` | `[]`, SQL `NULL` |
| `anyOf`, `oneOf`, `not` | one entry with that rule; `allOf` gives the entries of its parts |
| Entries that are no schema keyword | `duplicate key` for a repeated member name, `invalid JSON` at `$` for an unpaired surrogate escape, `false schema` where the schema is `false` |
| How many | 100 at most, fewer once the array has 16,384 characters, so that one bad document cannot fill the memory; the rest is left out |
| `document` | a JSON value or JSON text; text that is not JSON is refused |
| `schema` | a constant, checked before the first row is read, with the errors a declaration gives |

[Section 6.2](#62-count-failures-by-version-and-field) counts the entries of a whole table by field.

### 4.3 Repeated member names

A column with a schema refuses a document that repeats a member name at any depth. cdb checks for repeated
names before applying schema rules. Schema declarations also refuse repeats at any depth, including inside
`default`, `enum` and `const`. In a JSON column without a schema, cdb stores repeated members as written,
and a lookup returns the first match.

### 4.4 Unpaired surrogate escapes

An unpaired JSON escape such as `\ud83d` is refused in a schema declaration and in a document written to a
column with a schema. The diagnostic includes `invalid JSON at byte N`. A JSON column without a schema keeps
the escape as written, and `->>` and `json_extract` return `?` in its place.

## 5. Change a schema on an existing column

This example adds a rule to the existing `labels` column and repairs old rows before checking the whole table.
New writes check the active schema throughout the change.

| Statement after `ALTER TABLE … ALTER COLUMN …` | Effect |
|---|---|
| `SET SCHEMA ({…})` | Check existing documents and activate the schema if every row passes. If a row fails, the previous schema stays in effect |
| `SET SCHEMA ({…}) FOR NEW WRITES` | Check new documents and assignments now. Existing documents stay readable and await validation |
| `VALIDATE SCHEMA` | Check existing rows and clear the pending state if every row passes |
| `DROP SCHEMA` | Remove the schema. JSON syntax checking continues |

A checked `SET SCHEMA` or `VALIDATE SCHEMA` holds the table's writer and pauses WAL apply for that table through
the scan and checkpoint. Other writes to the table wait. An HTTP, PostgreSQL wire, line-protocol or embedded
write that waits 30 seconds for the writer fails. The same wait applies to a second schema change. Writes and
WAL apply on other tables continue.

On an Apple M2 Max with 32 GiB of RAM and cdb running under JDK 25 with a 256 MiB heap, a million 73-byte
documents took 0.62–0.68 s for checked `SET SCHEMA` and 0.61–0.62 s for `VALIDATE SCHEMA`.
These are elapsed times for five localhost HTTP requests per operation with no concurrent writers. The
schema checks an object with four required fields, including a two-string array.

First try a checked change. Both `indoor` and `outdoor` are shorter than eight code points, so the change fails.

```sql
ALTER TABLE motor_events ALTER COLUMN labels
    SET SCHEMA ({"type":"array","items":{"type":"string","minLength":8}});
```

Stage the rule with `FOR NEW WRITES`. The `labels` declaration in `SHOW CREATE TABLE` now ends in `FOR NEW WRITES`.
Update the rows that need repair, then validate. The marker disappears from the second listing.

```sql
ALTER TABLE motor_events ALTER COLUMN labels
    SET SCHEMA ({"type":"array","items":{"type":"string","minLength":8}}) FOR NEW WRITES;

SHOW CREATE TABLE motor_events;

UPDATE motor_events SET labels = '["inside-room"]' WHERE labels ->> 0 = 'indoor';
UPDATE motor_events SET labels = '["outside-yard"]' WHERE labels ->> 0 = 'outdoor';
ALTER TABLE motor_events ALTER COLUMN labels VALIDATE SCHEMA;

SHOW CREATE TABLE motor_events;
```

Each repair `UPDATE` writes only the `labels` column of the days that hold a matching row; the other columns and
days keep their files ([cdb §5.3](cdb.md#53-partitions)). The first day's `labels` is SQL `NULL`, so it passes both
rules. To return to syntax checks for that column,
drop its schema.

```sql
ALTER TABLE motor_events ALTER COLUMN labels DROP SCHEMA;
```

## 6. Keep several document versions and rebuild derived rows

Devices do not all change on the same day, so documents of an old and a new form arrive side by side. Keep every
document as it came, in a raw table. Fill a second table from it with a query, the transform. When the transform
changes, or late documents arrive, run it again over the days it concerns.

> **Learn: a derived table.** Think of a recipe and the raw ingredients. As long as you keep the ingredients, you can
> cook the dish again, today or after you improve the recipe. The raw table holds the ingredients, the query is the
> recipe, and the derived table is the dish. In cdb, `INSERT … REPLACE WHERE` clears one day's dish and serves the new
> one in the same instant, so nobody finds an empty plate.

### 6.1 Keep each document with its version

The `doc` column has no schema, so it takes every JSON document. The version is a member of the document, and a
[generated column](#3-keep-a-value-of-a-document-in-its-own-column) keeps it beside the document. In version 2 the
member `rpm` is called `speed`, and the temperature is in Celsius instead of Fahrenheit.

```sql
CREATE TABLE motor_raw (
    ts TIMESTAMP,
    doc JSON,
    v LONG GENERATED ALWAYS AS (doc ->> 'v') STORED
) TIMESTAMP(ts) PARTITION BY DAY;

INSERT INTO motor_raw VALUES
    ('2026-06-01T10:05:00Z', {"v":1,"device":"motor-7","rpm":1800,"temp_f":176}),
    ('2026-06-01T10:20:00Z', {"v":1,"device":"motor-7","rpm":0,"temp_f":176}),
    ('2026-06-01T10:35:00Z', {"v":1,"device":"motor-7","rpm":-5,"temp_f":"hot"}),
    ('2026-06-01T11:05:00Z', {"v":2,"device":"motor-7","speed":1840,"temp_c":82}),
    ('2026-06-01T11:20:00Z', {"v":2,"device":"motor-9","speed":1500,"temp_c":70}),
    ('2026-06-01T11:35:00Z', {"v":2,"device":"motor-9","rpm":1510,"temp_c":71}),
    ('2026-06-02T09:00:00Z', {"v":2,"device":"motor-9","speed":1520,"temp_c":72});

SELECT v, count() AS documents FROM motor_raw GROUP BY v ORDER BY v;
```

```text
v | documents
1 | 3
2 | 4
```

### 6.2 Count failures by version and field

Each version has its own schema. `CASE` picks the one for the row, [`json_schema_errors`](#42-read-a-violation) lists
the rules the document breaks, and `json_each` makes a row of each entry, ready for `GROUP BY`.

```sql
SELECT r.v, e.value ->> 'path' AS field, e.value ->> 'rule' AS rule, count() AS failures
FROM motor_raw r
CROSS JOIN json_each(CASE r.v
    WHEN 1 THEN json_schema_errors(r.doc, {
        "required": ["device", "rpm", "temp_f"],
        "properties": {"rpm": {"type": "number", "minimum": 0}, "temp_f": {"type": "number"}}
    })
    WHEN 2 THEN json_schema_errors(r.doc, {
        "required": ["device", "speed", "temp_c"],
        "properties": {"speed": {"type": "number", "minimum": 0}, "temp_c": {"type": "number"}}
    })
    END) e
GROUP BY r.v, field, rule
ORDER BY r.v, field;
```

```text
v | field    | rule     | failures
1 | $/rpm    | minimum  | 1
1 | $/temp_f | type     | 1
2 | $/speed  | required | 1
```

One device sent a reading below zero and a temperature that is text. Another says version 2 and still sends `rpm`.
A document of a version the `CASE` does not name gives no entry; the query of section 6.1 shows such versions.
The path of a value in an array holds its position, as in `$/samples/0/rpm`, so each position counts apart.

### 6.3 Fill the derived table for a day

The derived table has the transform's own version in a column, so that each row says which transform made it. `CASE`
on the document's version gives both forms the same columns and units. A value that is missing or is no number reads
`NULL`, and `avg` skips it.

```sql
CREATE TABLE motor_hourly (
    ts TIMESTAMP, device SYMBOL, rpm DOUBLE, temp_c DOUBLE, transform LONG
) TIMESTAMP(ts) PARTITION BY DAY;

INSERT INTO motor_hourly REPLACE WHERE ts IN '2026-06-01'
SELECT ts, device, avg(rpm), avg(temp_c), 1
FROM (
    SELECT ts, doc ->> 'device' AS device,
           CASE v WHEN 1 THEN (doc ->> 'rpm')::DOUBLE WHEN 2 THEN (doc ->> 'speed')::DOUBLE END AS rpm,
           CASE v WHEN 1 THEN ((doc ->> 'temp_f')::DOUBLE - 32) / 1.8
                  WHEN 2 THEN (doc ->> 'temp_c')::DOUBLE END AS temp_c
    FROM motor_raw
    WHERE ts IN '2026-06-01'
)
SAMPLE BY 1h;

SELECT * FROM motor_hourly ORDER BY ts, device;
```

The `INSERT` answers 3, the rows it wrote.

```text
ts                          | device  | rpm               | temp_c | transform
2026-06-01T10:00:00.000000Z | motor-7 | 598.3333333333334 | 80.0   | 1
2026-06-01T11:00:00.000000Z | motor-7 | 1840.0            | 82.0   | 1
2026-06-01T11:00:00.000000Z | motor-9 | 1500.0            | 70.5   | 1
```

Give the same range twice: after `REPLACE WHERE` for the rows that go, and in the query for the rows it reads. A row
the query makes outside the range refuses the whole statement. The rules are in
[cdb SQL §12.1](cdb-sql.md#121-replace-the-rows-of-a-time-range).

### 6.4 Run it again and prove the rows are the same

Copy the rows of the first run, then send the same statement again.

```sql
CREATE TABLE motor_hourly_before (
    ts TIMESTAMP, device SYMBOL, rpm DOUBLE, temp_c DOUBLE, transform LONG
) TIMESTAMP(ts) PARTITION BY DAY;

INSERT INTO motor_hourly_before SELECT * FROM motor_hourly;

INSERT INTO motor_hourly REPLACE WHERE ts IN '2026-06-01'
SELECT ts, device, avg(rpm), avg(temp_c), 1
FROM (
    SELECT ts, doc ->> 'device' AS device,
           CASE v WHEN 1 THEN (doc ->> 'rpm')::DOUBLE WHEN 2 THEN (doc ->> 'speed')::DOUBLE END AS rpm,
           CASE v WHEN 1 THEN ((doc ->> 'temp_f')::DOUBLE - 32) / 1.8
                  WHEN 2 THEN (doc ->> 'temp_c')::DOUBLE END AS temp_c
    FROM motor_raw
    WHERE ts IN '2026-06-01'
)
SAMPLE BY 1h;
```

Both `INSERT` statements answer 3. `EXCEPT` gives the rows of its left side that the right side does not have. Asked
in both directions, it finds every row that differs:

```sql
SELECT 'only before' AS side, * FROM (SELECT * FROM motor_hourly_before EXCEPT SELECT * FROM motor_hourly)
UNION ALL
SELECT 'only after', * FROM (SELECT * FROM motor_hourly EXCEPT SELECT * FROM motor_hourly_before);
```

The answer has no rows, so both runs left the same ones. `EXCEPT` compares different rows and does not count
repeats; the equal answers of the two `INSERT` statements do that.

The same statement gives the same rows as long as the raw rows of the range stay the same and the query calls nothing
that changes from run to run, such as `now()` in a column or `rnd_double()`. The order of the raw rows matters to
`first` and `last`, and to the last digits of a sum of `DOUBLE` values; it is the table's order in each run.

### 6.5 Change the transform

Version 2 of the transform leaves out the readings of a motor that stands still or sends a value below zero. Run it
over the same day.

```sql
INSERT INTO motor_hourly REPLACE WHERE ts IN '2026-06-01'
SELECT ts, device, avg(rpm), avg(temp_c), 2
FROM (
    SELECT ts, doc ->> 'device' AS device,
           CASE v WHEN 1 THEN (doc ->> 'rpm')::DOUBLE WHEN 2 THEN (doc ->> 'speed')::DOUBLE END AS rpm,
           CASE v WHEN 1 THEN ((doc ->> 'temp_f')::DOUBLE - 32) / 1.8
                  WHEN 2 THEN (doc ->> 'temp_c')::DOUBLE END AS temp_c
    FROM motor_raw
    WHERE ts IN '2026-06-01'
)
WHERE rpm > 0
SAMPLE BY 1h;

SELECT * FROM motor_hourly ORDER BY ts, device;
```

```text
ts                          | device  | rpm    | temp_c | transform
2026-06-01T10:00:00.000000Z | motor-7 | 1800.0 | 80.0   | 2
2026-06-01T11:00:00.000000Z | motor-7 | 1840.0 | 82.0   | 2
2026-06-01T11:00:00.000000Z | motor-9 | 1500.0 | 70.0   | 2
```

A reader sees the rows of transform 1 or those of transform 2, never a mix and never an empty day. To rebuild a long
history, send one statement for each day or month: each is a transaction of its own, and
`SELECT transform, min(ts), max(ts) FROM motor_hourly` with `GROUP BY transform` shows how far you are.

## 7. Archive and back up JSON

A detached partition is absent from ordinary queries. Schema changes on an existing column require every
partition to be attached. Reattach or drop detached partitions before using `SET SCHEMA`, including
`FOR NEW WRITES`, `VALIDATE SCHEMA` or `DROP SCHEMA`. The next checked `SET SCHEMA` or `VALIDATE SCHEMA`
checks reattached rows along with the rest of the table. You can add a new JSON column with a schema while a
partition is detached. Its old rows read SQL `NULL` for that column after attach. A
[generated column](#3-keep-a-value-of-a-document-in-its-own-column) cannot be added then, since its old rows need a
value.

Detaching to Parquet preserves the original JSON text. A Parquet file imported from outside the table, as a
backup restore does, is checked for JSON syntax and against schemas whose existing rows have been validated. A
pending schema permits historical documents through that check so you can repair them after reattaching. Attaching
a partition the table detached itself, and copying it into a backup, do not check its JSON again: the table checked
those documents against the same schema, or held them under a pending one, and its schemas cannot change while the
partition is detached. Backups preserve the column schema, pending state, partition membership and
format. Use a cdb version that supports these schemas to open the backup. See [back up and restore](cdb.md#74-backup).

```sql
ALTER TABLE motor_events DETACH PARTITION LIST '2026-06-01' TO PARQUET;
SHOW PARTITIONS FROM motor_events;
```

The first day is `detached` / `parquet`. For an isolated example, take a backup to a fresh absolute folder outside
the data root. The command copies every table on that server. Keep the printed folder path if you plan to restore it.

```sh
backup_parent=$(mktemp -d "${TMPDIR:-/tmp}/cdb-json-guide.XXXXXXXX")
curl -fsS -G http://127.0.0.1:9100/exec \
  --data-urlencode "query=BACKUP TO '$backup_parent/backup'"
printf '\nBackup folder: %s\n' "$backup_parent/backup"
```

The backup keeps the first day detached. Attach the partition on your example server and check that all three
documents are visible.

```sql
ALTER TABLE motor_events ATTACH PARTITION LIST '2026-06-01';
SELECT count() FROM motor_events;
```

## 8. Limits and known behaviour

Schema subschemas can nest 64 levels below the root. Schema counts and lengths range from zero to 2,147,483,647.
The ordinary [server and storage limits](cdb.md#9-limits) also apply. The schema checks shape and values on writes.
Use SQL expressions and predicates to query the stored documents. What a value taken from a document becomes in a cast,
`yes` to `BOOLEAN` for example, is in [cdb SQL §14.4](cdb-sql.md#144-types-and-casts).

| Situation | Behaviour | What to do |
|---|---|---|
| pgjdbc and `\"` inside inline JSON | pgjdbc 42.7.13 can refuse the statement while it parses it on the client | Write `\u0022` instead ([1.3](#13-postgresql-jdbc)) |
| pgjdbc and `?.` in a `PreparedStatement` | pgjdbc reads `?` as a parameter marker | Write `??.`; the driver sends `?.` ([1.3](#13-postgresql-jdbc)) |
| An unpaired surrogate in a Java string sent through pgjdbc | The driver replaces it with `?` before cdb sees it, so cdb cannot refuse it | Check strings on the client if the difference matters |
| A raw unpaired surrogate or malformed UTF-8 | Refused on every write path: SQL, HTTP, line protocol and PostgreSQL wire | Send well-formed UTF-8 |
| An escaped unpaired surrogate such as `\ud83d` | Refused in a schema and in a column with a schema; kept as written in a column without one ([4.4](#44-unpaired-surrogate-escapes)) | Escape both halves of the pair |
| Schema changes on an existing column with a detached partition | Refused; adding a new JSON column is allowed ([7](#7-archive-and-back-up-json)) | Attach or drop the partition first |
| A schema change while writes continue | The change holds the table's writer; a write that waits 30 seconds fails ([5](#5-change-a-schema-on-an-existing-column)) | Run large checks when the table is quiet |

## Where next

- [cdb SQL](cdb-sql.md) for statement syntax and the function reference.
- [Write with HTTP or line protocol](cdb.md#3-the-three-doors) for authentication and ingest options.
- [Backup and restore](cdb.md#74-backup) for backup paths and how to open a restored store.
