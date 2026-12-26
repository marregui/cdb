# The package `internal.json`

![Json scans bytes; four groups of classes use it to check a schema, find and change values, compare them, and test elements](../images/pkg-json-map.svg)

**In one paragraph.** This package reads JSON as cdb stores it: a text in UTF-8 bytes. It never builds a tree of
objects. One class, `Json`, walks the bytes once and answers where a value starts and ends, and everything else stands
on it: paths, schemas, comparison, edits and the lambdas of `json_any`. The functions of `internal.expr` call it for
each row, `internal.exec` for `json_each`, `internal.store` for each document it writes, and `internal.sql` and
`internal.planner` to compile paths, schemas and lambdas once per statement. It uses nothing else of cdb but the
exception `CdbException`.

## 1. What it does

| Its duty | What it leaves to others |
|---|---|
| checks that bytes are one JSON value, and says at which byte they stop being one | storing the bytes: a JSON column is a text column to `internal.store` |
| finds, changes and removes the value at a path | the SQL functions and operators around them: `JsonFns` in `internal.expr` |
| checks a document against a schema, and names the broken rules | when to check, and refusing the write: `internal.store` |
| compares two values by what they mean | choosing when `=` means that: `Comparison` in `internal.expr` |
| tests the elements of an array with a compiled lambda | parsing the lambda: `Parser` in `internal.sql`; its rules on names: `Binder` in `internal.planner` |
| makes a new object out of values at paths | the SQL function `json_project`: `JsonFns` in `internal.expr` |

> **Learn: reading without building.** To find the phone number on page 40 of a form, you leaf to page 40. You do not
> first copy the whole form into a new notebook. Many JSON libraries do copy: they make an object for every name, number
> and list, and then look at one of them. For one form that is fine; for ten million rows the copies cost more than the
> question. cdb leafs. It counts brackets and quotes as it goes, and answers "from byte 36 to byte 39".

## 2. How it works

### 2.1 The scanner

`Json` works on a `byte[]` and a range in it, `from` and `to`. Its core is `value`, which starts at a value and answers
the offset after it, or a negative number that holds the byte where the text breaks. From it come

- `invalidAt`: the byte at which a text stops being JSON, or `VALID`,
- `find`: the place of the value at a path,
- `typeOf` and `arrayLength`: what kind of value it is, how many elements it has,
- `unescape`: the characters of a string with its `\n` and `\u0041` decoded.

`value` does not call itself for a nested array. It keeps the open brackets on a stack of its own, an array that
grows. A document with a million nested brackets therefore costs memory, and cannot overflow the thread's stack.

A `Json` keeps that stack and its decode buffer for the next call. So a scan of a million rows allocates only while
these two still grow. This is also why one `Json` belongs to one thread.

### 2.2 Finding a value

![A path to the sku of the second item walks a document of 42 bytes in three steps and answers start 36, end 39](../images/pkg-json-find.svg)

`JsonPath.parse` compiles the text `$.items[1].sku` once into steps: a member's name as bytes, or an element's number.
`Json.find` takes one step after the other. A step into an object reads names and skips the values that do not match;
a step into an array counts elements. Both only move forward.

The answer is one `long`: the start in the upper half and the end in the lower. A `long` needs no object, and the caller
copies the bytes only if it wants them. `ABSENT` means that the path names nothing.

`find` stops at the value. It does not read what follows, so it does not notice when the text breaks later. When a
name occurs twice in an object, it takes the first.

`JsonLookup` adds the step from a value to a text, as `->>` wants it: a string without its quotes and with its escapes
decoded, JSON `null` as no value. The SQL functions and the generated columns of a table both use it, so a value stored
at write time and the same path asked in a query agree.

### 2.3 Checking a schema

![The schema is compiled to a tree of rules; a document is scanned first and then checked, up to the first failure or for all of them](../images/pkg-json-schema.svg)

`JsonSchema.compile` reads the schema's text once and makes a tree of `Rule`, one for each place in the schema that
says something. It refuses a keyword it does not know. To ignore it would accept documents that the author meant to
forbid. Schemas nest at most 64 deep (`MAX_SCHEMA_DEPTH`), so `Rule.validate` may call itself.

A document is then checked in two steps:

1. `Json.schemaViolation` reads it whole: grammar, correct UTF-8, and no name twice in one object. `JsonNameScope`
   collects the decoded names of each open object, and when the object closes it sorts them and compares neighbours.
2. `Rule.validate` walks the document beside the tree: the type, `const` and `enum`, the rules for that kind of value,
   then `allOf`, `anyOf`, `oneOf` and `not`. Members come in the order of the document, and names that are missing after
   them.

`violation` answers the first broken rule, such as `$/rpm: fails maximum`, or null. The writer of a table uses it.
`errors` gathers broken rules in a `JsonSchemaErrors`, up to 100 of them or 16,384 characters, for the SQL function
`json_schema_errors`. Both run the same code, so the first entry of the second is the answer of the first.

> **Learn: a schema.** A form at the doctor's has boxes: name, date of birth, weight in kilograms. If you write "heavy"
> in the last box, the nurse hands the form back, and says which box. She does not need to know you to see that it is
> wrong. A schema is such a form for JSON documents, and the check happens before the document goes into the drawer.
> cdb checks each document of a column that has a schema, and refuses a wrong one with the reason.

### 2.4 Comparing values

![Two spellings of one object give the same canonical text; an object contains a smaller one; scalars compare by value](../images/pkg-json-equal.svg)

`1.50` and `15e-1` are one number, and `{"a":1,"b":2}` is the same object as `{"b":2,"a":1}`. Three classes know that:

- `JsonEquality.canonical` writes a value in one fixed spelling: members in the order of their names, strings escaped
  one way, numbers as digits and a power of ten. Two values are equal when these texts are. `=` and `IN` use it. Of a
  name that occurs twice, the last counts.
- `JsonContainment.contains` asks whether one value has everything of another, as `json_contains` does. Lists may have
  more elements and in another order.
- `JsonValue` holds one value that has been read, and compares it with another. Only two numbers, or two strings, have
  an order.

Numbers go through `JsonNumber`, which keeps the decimal digits as written. A Java `double` would make
`9007199254740993` and `9007199254740992` the same number.

`GROUP BY` and `DISTINCT` do not come here. They compare JSON by its text as written.

### 2.5 Lambdas

![A predicate over the elements of an array: each comparison answers true, false or unknown, and json_any stops at the first true](../images/pkg-json-lambda.svg)

`json_any(items, i => i.qty > 2)` asks a question of each element. The parser makes two kinds of nodes from it. A
`JsonPredicate` is a yes-or-no part: a comparison, `LIKE`, `AND`, `OR`, `NOT`, or a question to an array
within the element. A `JsonOperand` is a value in it: a path, a constant, a column of the row, or arithmetic on them.

These trees never change after they are made, so all threads of a query share one. What does change while a row is
tested is in `JsonEvaluator`: the element being read, the columns' values, the numbers. Each evaluating function has
its own. It also counts the characters that `LIKE` compares and runs the check its maker gave it as they add up, so a
cancelled query stops inside one long text.

An answer is true, false or *unknown*. A path that finds nothing makes a comparison unknown, and so do two values
without an order, such as a number and a string under `<`. Only true counts as a match. `NOT` of unknown stays unknown,
so an element without a `qty` matches neither `i.qty > 2` nor `NOT (i.qty > 2)`.

One mistake is reported and not taken as unknown: a path that goes on *through* a member that is not there. The author
writes `?.` where that is expected.

### 2.6 New documents out of old ones

- `JsonEdit` sets or removes the value at one path. The rest of the document keeps its spelling, except the spaces
  between the children of the edited object or array. If that object repeats the name, `set` leaves one member of it,
  and a removal none. `set` makes objects that are missing on the way, and it may add one element at the end of an
  array. It refuses an index past that, and it never makes a missing array.
- `JsonProjection` fills a new object from several paths of a document: `add` names one source and one target, `map`
  reads all of them from a JSON text, and `project` does the work for one document. A missing source writes nothing. The
  size of the result has a limit, because a few mappings can copy one large value many times.

### 2.7 Threads and locks

The package starts no thread and has no lock. Its classes are of two kinds:

| Kind | Classes | Rule |
|---|---|---|
| compiled once, never changed | `JsonPath`, `JsonSchema`, `JsonPredicate`, `JsonOperand`, `JsonLiteral`, `JsonNumber`; a `TextPattern` that nobody points at another pattern | share between threads |
| holds a place in a document or a buffer | `Json`, `JsonChildren`, `JsonLookup`, `JsonEdit`, `JsonProjection`, `JsonEvaluator`, `JsonValue`, `JsonNumber.Cursor`, `JsonInput`, `JsonNameScope`, `JsonSchemaErrors`, `JsonEquality`, `JsonContainment`, `TextPattern.Work` | one for each thread, used again for the next row |

### 2.8 What must stay true

- The walk of a document has no unbounded recursion. Documents come from outside, and one of deep brackets must not end
  the thread. Where a class does call itself, it has a limit: 256 levels for `JsonContainment` and `JsonProjection`.
- A string is compared by its decoded characters, never by its bytes as written: `"\u0041"` is `"A"`. This holds for
  names, too.
- A buffer that a method hands out is good until the next call. Copy what you keep.
- The first entry of `errors` is what `violation` says. A user who asks for the errors of a refused document finds the
  reason of the refusal there.
- A number is never turned into a `double` to be compared.

## 3. The classes

| Class | Role |
|---|---|
| `Json` | The scanner. Grammar, offsets, paths, decoding. All others read bytes through it. |
| `JsonChildren` | Walks the members or elements of one container, one `next` at a time, for a caller that wants each of them. |
| `JsonPath` | A path, compiled. Knows how to join and print itself, reads no document. |
| `JsonLookup` | The value at a path as JSON or as text, for a query and for a generated column alike. |
| `JsonEdit` | Changes one place of a document and keeps the rest as it is. |
| `JsonProjection` | Makes a new object from many places of a document. |
| `JsonSchema` | A schema, compiled to its nested `Rule`s; the check of a document. |
| `JsonNameScope` | Finds a name written twice in one object, during the first scan. |
| `JsonSchemaErrors` | The list of broken rules with their paths; full at 100 entries or 16,384 characters. |
| `JsonInput` | What the rules see of a document: start, end, decoded text and number of the value at an offset. |
| `JsonLiteral` | A value of `const` or `enum`, compiled so that it can be compared with a document's. |
| `JsonNumber` | A number as exact decimal digits; `JsonNumber.Cursor` reads the next one into the same memory. |
| `JsonValue` | One value read from a document, of any kind, to compare or to ask for its truth. |
| `JsonEquality` | The canonical text of a value; equal texts mean equal values. |
| `JsonContainment` | Whether one value has all that another has. |
| `JsonPredicate` | The yes-or-no parts of a lambda, and the rule for true, false and unknown. |
| `JsonOperand` | The values within a lambda: a path, a constant, a column, or `+`, `-` and `*` over them. |
| `JsonEvaluator` | Runs a lambda over an array: `test` for `json_any` and `json_all`, `filter` for `json_filter`. |
| `TextPattern` | A `LIKE` or `ILIKE` pattern, compiled; `internal.expr` uses it for plain text as well. A piece between two `%` is found in time that follows the text's length, unless it has a `_`. Its `Work` counts the characters compared. |

## 4. Where to change what

| To do this | Start here | The tests that hold it |
|---|---|---|
| change what counts as JSON, or make the scan faster | `Json.value` | `JsonTest` |
| allow a new form of path | `JsonPath.parse`, then `Json.find` | `JsonPathTest`, `JsonTest` |
| add a keyword to schemas | the keyword sets and `Rule` in `JsonSchema` | `JsonSchemaTest`, `JsonSchemaErrorsTest`, `JsonSchemaDifferentialTest`: the same verdict as a second validator |
| change what an error of a schema says | `JsonSchema.Rule.fail`, `JsonSchemaErrors.add` | `JsonSchemaErrorsTest` |
| change which values are equal | `JsonEquality.canonical` and `JsonValue.compare` together | `JsonEqualityTest`, `JsonValuesTest` |
| change what contains what | `JsonContainment.within` | `JsonValuesTest` |
| add an operator to lambdas | a new `Test` in `JsonPredicate`, and the `Parser` in `internal.sql` | `JsonLambdaTest` |
| add a function that edits a document | `JsonEdit`, then `JsonFns` in `internal.expr` | `JsonValuesTest`, `JsonGrowthTest` for the room an edit may take |
| change what a mapping may do | `JsonProjection.map`, `JsonProjection.project` | `JsonProjectionTest`, `JsonProjectTest` |

## Where next

- [JSON in cdb](../json.md): paths, schemas and lambdas as a user writes them.
- [The package `internal.planner`](planner.md): who compiles them, and when.
- [cdb internals](../modules/cdb.md): where the functions of a query run.
- [ADR 0014](../adr/0014-cdb-json-type.md): why JSON is stored as text.
- [ADR 0027](../adr/0027-cdb-generated-columns.md): columns kept from a document.
