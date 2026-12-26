# 31. cdb stores bytes as a VARCHAR stores text

| Date | Status | Decided by |
|---|---|---|
| 2026-12-25 | accepted | Miguel |

## 1. Context

A payload that is no text, such as a Protobuf message, had no column in cdb: a `VARCHAR` must be UTF-8, and base64 in a
`VARCHAR` takes a third more room and says nothing of what it holds.

## 2. Decision

| Question | Decision |
|---|---|
| Name | `BINARY`; `BYTEA`, `BLOB` and `VARBINARY` are aliases |
| Storage | that of a text: the bytes in `<column>.d`, an 8-byte end offset per row in `<column>.i`. No UTF-8 check. `_meta` format 8 identifies tables with such a column; other tables keep their format |
| NULL | a NULL value and an empty one are different values |
| Text form | `\x` and hex digits, PostgreSQL's, in SQL casts and in text answers of the PostgreSQL wire. A cast of any other text gives NULL, and is refused for a constant, as for a `UUID` ([0025](0025-cdb-uuid.md)) |
| JSON form | base64 with padding (RFC 4648, section 4), in HTTP answers, `/ingest` and `/write` |
| Comparison | `=` and `!=`. Order, grouping, distinct rows and keys of any kind refuse it, as they refuse an array |
| Joining | `\|\|` and `concat` join the bytes of `BINARY` values and refuse any other beside one: the text forms of two values, joined, are the text form of none |
| Functions | `length`, `encode`, `decode`, `convert_from` and `convert_to`, named as PostgreSQL's. A text that is not in the form named gives NULL, as a cast does, where PostgreSQL fails |
| Wires | PostgreSQL `bytea` (OID 17), Arrow `Binary`, Parquet `BINARY` without an annotation |
| Untyped parameters | on the PostgreSQL wire a text constant or parameter in the `\x` form is a `BINARY` where one goes, as an array's text is an array, and any other text there is refused. A parameter in the binary format without a type goes in as its text, and the planner, which knows it by its position, reads it as its own bytes where a `BINARY` goes; so a statement is planned once however many it has. Where a text goes, bytes that are no UTF-8 are refused |
| Base64 from a wire | the store's appender decodes it under the table's writer, where the column's type is certain. The embedded `stringColumn` still refuses a `BINARY` column |
| Checksum | none in the type |

### 2.1 Why no checksum

The log's records carry a CRC32C. The column files carry none, for any type: a damaged number is as silent as a damaged
byte. A checksum in this type alone would protect one column and suggest that the others need none. Protection of the
column files would be a feature of its own, per block and for every type.

## 3. Consequences

- An older engine refuses a table with definition format 8, and with it the whole data root that holds the table.
- `read_parquet` answers a `BINARY` column without an annotation as `BINARY`. Up to 1.13.0 it answered `VARCHAR`, and
  failed on bytes that are not UTF-8. `convert_from(column, 'UTF8')` gives the text.
- `CdbType` has a new constant, so an exhaustive `switch` over it in an embedding program needs a new branch.
- In JSON a value takes a third more room, and in PostgreSQL's text form twice as much. The limits on an answer and on a
  request's body count the encoded form.
- A missing column that receives a text is still made a `VARCHAR`: no door makes a `BINARY` column from a text.
