# 25. cdb stores a UUID as two longs in a 16-byte slot

| Date | Status | Decided by |
|---|---|---|
| 2026-12-24 | accepted | Miguel |

## 1. Context

Identifiers of requests, devices and events are often UUIDs. As text, each takes 36 bytes and an 8-byte offset, is
compared character by character, and is a different value in upper and lower case. QuestDB has a `UUID` type, and
clients of PostgreSQL and Parquet expect one.

## 2. Decision

| Question | Decision |
|---|---|
| Storage | Two 64-bit halves in a fixed slot of 16 bytes, the high half first, in column files, the log and vectors. `_meta` format 5 identifies tables with a `UUID` column. Tables without one keep their existing encoding. |
| NULL | Both halves hold the smallest signed long, as in QuestDB: `80000000-0000-0000-8000-000000000000` reads back as NULL. The nil and max UUIDs are ordinary values. |
| Order | Both halves compare unsigned, the high one first. This is the order of the text, and NULL sorts before every value. `java.util.UUID` compares signed and is not used to order. |
| Since 1.17.0 | [Record 41](0041-cdb-postgresql-answers.md) changes two answers named in this table: NULL sorts after every value, and NULL does not equal NULL. |
| Text | Read in either case, answered in lower case, only in the form `8-4-4-4-12`. Text compared with or written to a `UUID` column is read as a `UUID`, and malformed text is refused. A cast of malformed text gives NULL, as other casts of text do; a malformed constant is refused, because NULL equals NULL and `id = 'typo'::UUID` would match every row without a value (2026-12-26; NULL before). |
| Write paths | `/ingest` and `/write` convert text into an existing `UUID` column. Neither creates one, since text in the form of a UUID may be meant as text. The embedded appender creates one, because its caller names the type. |
| Read paths | HTTP JSON answers text. The PostgreSQL wire uses OID 2950, as text and as 16 bytes. Parquet stores `FIXED_LEN_BYTE_ARRAY(16)` with logical type `UUID`. |
| Pruning | The zone map keeps the high halves and serves equality alone. Random UUIDs spread over every block, so ranges would skip next to nothing. |

## 3. Consequences

- Older engines refuse a table with definition format 5. Backups and detached Parquet partitions carry the type.
- One value of the 2^128 cannot be stored. Its version digit is 0, which RFC 9562 leaves unused, so no generator
  produces it.
- A `UUID` goes into a `VARCHAR` column only with a cast, as cdb asks of its other types. QuestDB converts it
  without one.
- Text beside a `UUID` in `CASE` and `coalesce` needs a cast, and a comparison with malformed text fails the statement.
  QuestDB's source shows it reading the first as a `UUID` and answering "not equal" for the second.
- A `UUID` cannot be a designated timestamp, and arithmetic, `LIKE`, `sum` and `avg` refuse it.
- Query memory counts 16 bytes for each `UUID` value held.
