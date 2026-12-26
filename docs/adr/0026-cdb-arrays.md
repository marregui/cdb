# 26. cdb stores an array of numbers as a VARCHAR stores text

| Date | Status | Decided by |
|---|---|---|
| 2026-12-25 | accepted | Miguel |

## 1. Context

A spectrum, a waveform or an embedding is one value made of many numbers. As a row per number it repeats the
timestamp and the keys, and as JSON it is text that must be parsed. QuestDB has `DOUBLE[]`, and clients of PostgreSQL
and Parquet know arrays.

## 2. Decision

| Question | Decision |
|---|---|
| Types | `DOUBLE[]` and `LONG[]`, of one dimension. The type names its element, and there is no `ARRAY` type with a parameter. |
| Storage | An array is a value of variable length, as a text is: its elements lie in `<column>.d`, 8 bytes each and little-endian, and `<column>.i` holds an 8-byte end offset per row. Column files, the log, row blocks, rewrites and vectors move both kinds of value through the same code, which takes the size of an element as a parameter: 1 byte for text, 8 for an array. `_meta` format 6 identifies tables with an array column, format 7 those that have a generated column as well. Tables without one keep their existing encoding. |
| NULL | A NULL array and an empty array are different values. A cast of a text that is no array gives NULL, and is refused for a constant, as for a `UUID` ([0025](0025-cdb-uuid.md)). A NULL element is NaN in a `DOUBLE[]` and the smallest signed long in a `LONG[]`, the NULL of a `DOUBLE` and of a `LONG`. |
| Size | An array has the limit of a text value, 2 GiB less 8 bytes, which is 268,435,454 elements, and none of its own. |
| Equality | Two arrays are equal when they have the same length and equal elements, a NULL element being equal to a NULL element and 0.0 to -0.0. |
| Order | An array has none. Ordering, grouping, distinct rows, join keys, deduplication keys and the designated timestamp refuse it, and the message names the type. |
| Corruption | An end offset that goes backwards, runs past the file or cuts an element is refused when it is read, and the message names the column and the row. |
| Parquet | A three-level `LIST` of `DOUBLE` or `INT64`, plain encoded. `read_parquet` reads such a list, whoever wrote it, as an array. |
| SQL | `ARRAY[…]` writes an array, `a[i]` reads an element counted from 1, and `a[low:high]` a slice without its upper bound. `[…]` where a value starts stays a JSON literal. |
| Casts | `LONG[]` becomes `DOUBLE[]` where the two meet; every other cast is written. Text and JSON in a statement never become an array by themselves. A text constant or parameter of the PostgreSQL wire does in `VALUES`, in `SET`, beside an array in a comparison or `dot_product`, and as the default of `lag` and `lead`, since a client may send an array without its type; elsewhere the statement casts it. |
| Arithmetic | The functions and aggregates over arrays call the arithmetic of single numbers per element, so an element follows the rules of a `LONG` or a `DOUBLE`. |
| Write path | The embedded appender's `doubleArrayColumn` and `longArrayColumn`, and `/write`'s `[1.5,null]` and `[1i,null]`, add the column when the table lacks it. `/ingest` writes a JSON array into a declared array column only, because a missing column takes a JSON array as text. |
| Wires | HTTP answers a JSON array of numbers, and `/arrow` a list column. The PostgreSQL wire uses `float8[]` and `int8[]`, as text and in binary, in answers and as parameters. Each wire writes an element with the code that writes one number. |

### 2.1 Where cdb differs from QuestDB

Names, positions from 1, slices, and the treatment of NULL elements are QuestDB's. These differ:

| | QuestDB | cdb | Why |
|---|---|---|---|
| Element types | `DOUBLE[]` | also `LONG[]` | a counter keeps all its digits |
| Dimensions | one or more | one; `dim_length` of another dimension fails | a waveform, a spectrum and an embedding have one |
| Infinity | not finite, so skipped as NULL | a value: counted, summed and compared | a `DOUBLE` of cdb keeps infinities, and one element follows the same rule |
| Sums of `DOUBLE` | compensated (Kahan) | plain addition | `sum` over a column adds that way, so both give one answer |
| `array_elem_*` | also over several arrays of one row | an aggregate only | `a + b` covers two arrays |
| A slice that starts below 1 | not documented | cut to the array | an upper bound past the end is cut too |
| Arrays in the line protocol | a binary field, with protocol version 2 | text, `wave=[1.5,null]` and `counts=[1i,null]`; the binary form is refused | a line stays text that `curl` can send and a person can read, and it carries both element types |

## 3. Consequences

- Older engines refuse a table with definition format 6 or 7. Backups and detached Parquet partitions carry the types.
- An array column costs 8 bytes per element and 8 per row, compressed only in a detached Parquet partition.
- An `UPDATE` of another column shares the array's files, as it shares a text's.
- Query memory and the storage budget count an array by the bytes of its elements.
- A block of an array column has no smallest and largest value, so no predicate on one skips it.
- A QuestDB client library that writes arrays through protocol version 2 cannot write them to cdb.
- JSON has no infinity: HTTP answers an infinite element as `null`, as it does an infinite `DOUBLE`. The PostgreSQL wire
  keeps it.
- An array counts by its bytes in the limits of a request's body, of an answer and of a page, as a text does.
- `LATEST ON`, `first`, `last` and the `array_elem_*` aggregates keep arrays in memory, which counts as the query's.
- `read_csv` reads an array from its text form.
