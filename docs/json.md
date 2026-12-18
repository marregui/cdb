# JSON in cdb

![A document keeps its original text through validation and storage. Queries extract values or test array elements.](images/json-flow.svg)

## In one paragraph

Use a JSON column when an event carries a document alongside its timestamp. cdb checks the JSON syntax on write
and keeps the original text, including whitespace, member order and number spelling. You can enforce a schema
on the column, build documents from SQL values, extract fields and filter rows by conditions on array elements.

## 1. Create a column and write a document

A JSON value can be an object, array, string, number, boolean or JSON `null`. SQL `NULL` means the column holds no
document. JSON `null` is a document, so it must pass the schema if the column has one. Equality, ordering and
grouping of whole documents use their stored text. Cast to `VARCHAR` to read that text.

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

When you cast text to `BOOLEAN` or `BOOL`, `true` in any case gives true and all other text gives false.
pgjdbc's `setBoolean` binds both Java boolean values. In simple mode the driver sends `'TRUE'` or `'FALSE'`.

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

`json_any(array, x => predicate)` is true when at least one element matches.
`json_all(array, x => predicate)` is true when every element matches. Use an extraction expression such as
`payload -> 'samples'` or `json_extract_json(payload, '$.samples')` to pass a nested array. The variable before
`=>` names the current element.

```sql
SELECT payload ->> 'device' AS device
FROM motor_events
WHERE json_any(payload -> 'samples', sample => sample?.rpm >= 1700)
ORDER BY ts;

SELECT json_all('[{"tags":["run"]},{"tags":["run","warm"]}]',
                sample => sample['tags'][0] === 'run') AS all_running,
       json_any('[{"tags":[]}]', sample => !(sample.tags?.[0] === 'run')) AS unknown_match;
```

The first query returns `motor-7` and `motor-9`. The second returns `true` and `false`. Use `.rpm` or `['rpm']`
for an object member and `[0]` for an array index. A missing required step raises an error when evaluated.
Use `?.rpm`, `?.['rpm']` or `?.[0]` at a step that can be absent.

| Predicate syntax | Meaning |
|---|---|
| `===`, `!==` | Strict equality and inequality. `=` and `!=` also work |
| `<`, `<=`, `>`, `>=` | Exact numeric ordering, with a numeric literal on the right |
| `!`, `&&`, `||` | Negation, conjunction and disjunction. `!` binds to the operand after it, and `&&` binds more tightly than `||` |

`!x.flag` tests the truthiness of the field and negates it. JSON `null`, `false`, zero and the empty string
are false in a truthiness test. Write `!(x.rpm >= 1700)` to negate the whole test. The parser refuses
`!x.rpm >= 1700` and points to `!(…)`. Use `(x.rpm >= 1700) === true` to compare a grouped test to a boolean.

Compare with string, number, boolean or `null` literals. Write strings with SQL single quotes. Numeric strings
such as `"1800"` are distinct from numbers. A missing optional step or a numeric comparison on a non-number
gives unknown. Only true matches. `!` preserves unknown. `&&` returns false if either side is false, and `||`
returns true if either side is true. Otherwise an unknown operand leaves the result unknown. `&&` skips its
right side when the left is false, and `||` skips it when the left is true.

Over the PostgreSQL wire a comparison literal can be a bound parameter, as in `x => x === ?`. SQL `NULL` and
numeric `NaN` bindings give unknown. `(null)` has the same meaning when written directly. Bare `null` matches
JSON null. A numeric literal can also be grouped, as in `x => x === (-5)`.

| Input | `json_any` | `json_all` |
|---|---|---|
| SQL `NULL`, a non-array including JSON `null`, or malformed array text | `false` | `false` |
| `[]` | `false` | `true` |
| At least one unknown element and all other elements true | True if there is at least one true element | `false` |

```sql
SELECT json_any('[]', x => x > 0) AS any_empty,
       json_all('[]', x => x > 0) AS all_empty,
       json_all(NULL, x => x > 0) AS all_missing,
       json_all('null', x => x > 0) AS all_json_null,
       json_all('[1,]', x => x > 0) AS all_malformed,
       json_any('[{},{"rpm":null}]', x => x?.rpm === null) AS any_explicit_null;
```

The result is `false`, `true`, `false`, `false`, `false`, `true`, in that order. The explicit JSON null matches.
The missing member gives unknown.

Removing the `?` from a path makes that step required. This query fails at `rpm`.

```sql
SELECT json_any('[{}]', x => x.rpm >= 1700);
```

### 2.2 Build and inspect documents

`json_object(key, value, ...)` takes alternating text keys and values. `json_array(value, ...)` takes values
in array order. Both return `JSON`. Calls without arguments produce `{}` or `[]`. A key must be non-NULL.
If a key repeats, the constructor keeps both members. A schema-bound column refuses repeated names on write.

A JSON value goes into the result as JSON. SQL text and timestamps become JSON strings, numbers and booleans
keep their kinds, and SQL `NULL` becomes JSON `null`. JSON has no infinity, so an infinite floating-point value
also becomes JSON `null`, as NaN does.
A value already converted to cdb's `BOOLEAN` follows that type's two-valued rules, so `NULL::BOOLEAN` is `false`.

```sql
SELECT json_object('device', payload ->> 'device', 'samples', payload -> 'samples') AS event
FROM motor_events
ORDER BY ts;

SELECT json_array('motor-7', 1800, NULL, {"running":true}) AS sample,
       json_type(JSON: null) AS null_type,
       json_array_length([1, [2, 3], null]) AS length;
```

`json_type(doc)` returns `object`, `array`, `string`, `number`, `boolean` or `null` as `VARCHAR`.
`json_array_length(doc)` returns a `LONG` counting the top-level elements, including JSON nulls. Both
inspect the whole document and accept JSON or text. SQL `NULL` and malformed text give SQL `NULL`.
`json_array_length` also gives SQL `NULL` for a valid non-array.

### 2.3 Compare documents

`=`, `!=`, `<>` and `IN` compare two `JSON` values by value, as PostgreSQL compares `jsonb`. Numbers compare by
numeric value, so `1`, `1.0` and `1e0` are equal. Strings compare after decoding escapes. Object members can be in
any order, and array elements must match in order. A repeated member name counts once, with its last value, as
`jsonb` keeps it; the lookups `->`, `->>` and `json_extract` read its first value. Numbers of any length and
exponent compare by value.

```sql
SELECT {"a":1,"b":[1,2]} = {"b":[1.0,2],"a":1e0};   -- true
SELECT count() FROM motor_events WHERE payload = {"device":"motor-7","samples":[]};
```

Both sides must be `JSON`. A JSON column compared with a SQL string, as in `payload = '{"a":1}'`, compares the text
as written. Cast the string with `::JSON` or write the document inline to compare by value. `<`, `<=`, `>` and `>=`,
`ORDER BY`, `GROUP BY`, `DISTINCT`, `UNION`, `INTERSECT` and `EXCEPT` compare the text as written, so `{"a":1}`
and `{"a": 1}` form two groups.
A join `ON` an equality between two JSON columns compares by value, without a hash join.

## 3. Schema rules, precision and errors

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

### 3.1 Match a fixed value or a list of values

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

### 3.2 Read a violation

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

### 3.3 Repeated member names

A column with a schema refuses a document that repeats a member name at any depth. cdb checks for repeated
names before applying schema rules. Schema declarations also refuse repeats at any depth, including inside
`default`, `enum` and `const`. In a JSON column without a schema, cdb stores repeated members as written,
and a lookup returns the first match.

### 3.4 Unpaired surrogate escapes

An unpaired JSON escape such as `\ud83d` is refused in a schema declaration and in a document written to a
column with a schema. The diagnostic includes `invalid JSON at byte N`. A JSON column without a schema keeps
the escape as written, and `->>` and `json_extract` return `?` in its place.

## 4. Change a schema on an existing column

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

The first day's `labels` is SQL `NULL`, so it passes both rules. To return to syntax checks for that column,
drop its schema.

```sql
ALTER TABLE motor_events ALTER COLUMN labels DROP SCHEMA;
```

## 5. Archive and back up JSON

A detached partition is absent from ordinary queries. Schema changes on an existing column require every
partition to be attached. Reattach or drop detached partitions before using `SET SCHEMA`, including
`FOR NEW WRITES`, `VALIDATE SCHEMA` or `DROP SCHEMA`. The next checked `SET SCHEMA` or `VALIDATE SCHEMA`
checks reattached rows along with the rest of the table. You can add a new JSON column with a schema while a
partition is detached. Its old rows read SQL `NULL` for that column after attach.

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

## 6. Limits and known behaviour

Schema subschemas can nest 64 levels below the root. Schema counts and lengths range from zero to 2,147,483,647.
The ordinary [server and storage limits](cdb.md#9-limits) also apply. The schema checks shape and values on writes.
Use SQL expressions and predicates to query the stored documents.

| Situation | Behaviour | What to do |
|---|---|---|
| pgjdbc and `\"` inside inline JSON | pgjdbc 42.7.13 can refuse the statement while it parses it on the client | Write `\u0022` instead ([1.3](#13-postgresql-jdbc)) |
| pgjdbc and `?.` in a `PreparedStatement` | pgjdbc reads `?` as a parameter marker | Write `??.`; the driver sends `?.` ([1.3](#13-postgresql-jdbc)) |
| An unpaired surrogate in a Java string sent through pgjdbc | The driver replaces it with `?` before cdb sees it, so cdb cannot refuse it | Check strings on the client if the difference matters |
| A raw unpaired surrogate or malformed UTF-8 | Refused on every write path: SQL, HTTP, line protocol and PostgreSQL wire | Send well-formed UTF-8 |
| An escaped unpaired surrogate such as `\ud83d` | Refused in a schema and in a column with a schema; kept as written in a column without one ([3.4](#34-unpaired-surrogate-escapes)) | Escape both halves of the pair |
| Text cast to `BOOLEAN` | Only `true`, in any case, gives true; `yes`, `on`, `1` and `t` give false, as in QuestDB | Compare the text yourself for other spellings |
| PostgreSQL casts in simple-mode queries | `INT2`/`INT4`/`INT8`, `FLOAT4`/`FLOAT8`, `REAL`, `DOUBLE PRECISION`, `BOOL` and `TIMESTAMP`/`TIMESTAMPTZ` map to cdb types. `NUMERIC`, `UUID`, `TIME` and `INTERVAL` are refused with `cannot map unsupported type` | Cast to a supported type |
| Schema changes on an existing column with a detached partition | Refused; adding a new JSON column is allowed ([5](#5-archive-and-back-up-json)) | Attach or drop the partition first |
| A schema change while writes continue | The change holds the table's writer; a write that waits 30 seconds fails ([4](#4-change-a-schema-on-an-existing-column)) | Run large checks when the table is quiet |

## Where next

- [cdb SQL](cdb-sql.md) for statement syntax and the function reference.
- [Write with HTTP or line protocol](cdb.md#3-the-three-doors) for authentication and ingest options.
- [Backup and restore](cdb.md#74-backup) for backup paths and how to open a restored store.
