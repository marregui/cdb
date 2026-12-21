# 20. cdb adds nanosecond timestamps as a second timestamp type

| Date | Status | Decided by |
|---|---|---|
| 2026-12-21 | accepted | Miguel |

## 1. Context

Two readings can occur within the same microsecond. A microsecond timestamp makes them indistinguishable as
time keys and loses digits when cdb receives a nanosecond instant. Existing tables and clients use microseconds
for their stored values, numeric timestamps and partition APIs.

## 2. Decision

| Question | Decision |
|---|---|
| Type | `TIMESTAMP_NS` is an ordinary or designated timestamp. It holds a signed 64-bit count of nanoseconds since 1970 UTC and reserves the smallest long for NULL. |
| Comparison | Mixed timestamp comparisons meet in nanoseconds. Outside the nanosecond range the microsecond instant compares as the nearest endpoint. An explicit conversion to nanoseconds rejects overflow. An explicit conversion to microseconds floors. |
| Arithmetic | `TIMESTAMP_NS` `+`, `-` and `dateadd` give NULL when the result leaves the nanosecond range. `LONG` and `TIMESTAMP` arithmetic keeps wrapping on overflow. |
| Storage | `_meta` format 4 identifies tables with a nanosecond column. All column values and WAL records keep the eight-byte timestamp layout. Tables without the new type keep their existing encoding. |
| Time ordering | Sort, deduplication, scans and joins use the column's timestamp precision. The partition and TTL APIs keep their microsecond units. |
| Write paths | ILP field suffix `n` declares nanoseconds. An explicit `/write?precision=n` selects the nanosecond designated type at table creation. JSON and embedded ingestion can send the full count of nanoseconds. |
| Read paths | HTTP JSON and PostgreSQL text carry nine fractional digits. PostgreSQL uses OID 1114 and its binary form floors to microseconds. Parquet stores `INT64 TIMESTAMP(NANOS)`. |

## 3. Consequences

- The nanosecond range is September 1677 to April 2262. Operations on a nanosecond column use that range.
- Older engines refuse a table with definition format 4. Backups and detached Parquet partitions carry the type.
- A new `/write` table uses a microsecond designated timestamp when the precision parameter is absent or names
  another unit. Existing tables keep their designated type for every request precision.
- `ASOF JOIN` accepts both timestamp types, with tolerances still expressed in whole microseconds.
