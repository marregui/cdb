# 34. cdb compresses the partitions it no longer writes to

| Date | Status | Decided by |
|---|---|---|
| 2026-12-28 | accepted | Miguel |

## 1. Context

cdb kept every number in 8 bytes and every `SYMBOL` key in 4. A day of wind farm readings, a time, a turbine and five
measurements, took 52 bytes a row. DuckDB kept the same rows in 14. The only way to a smaller file was
`DETACH … TO PARQUET`, which hides the rows from queries.

The aim was that no query gets slower for it.

6,220,800 readings of 24 turbines, read whole (time, wind and power), on an Apple M2 Max:

| | Bytes a row | 1 thread | 8 threads |
|---|--:|--:|--:|
| plain files | 52 | 3.9 ms | 1.7 ms |
| codes of whole bytes | 11.4 | 6.2 ms | 1.0 ms |
| codes of exactly the bits they need | 8.0 | 14.8 ms | 2.6 ms |

One thread waits for the arithmetic. Eight threads wait for the memory, and a compressed column asks less of it.

## 2. Decision

| Question | Decision |
|---|---|
| What is compressed | the columns `LONG`, `TIMESTAMP`, `TIMESTAMP_NS`, `DOUBLE` and `SYMBOL` of a partition. Texts, JSON, UUIDs, arrays, bytes and booleans keep their files |
| How | blocks of 4,096 rows. A block stores the distance of each value from its smallest one, in 0, 1, 2 or 4 bytes. Times count in their common step, decimals as whole numbers of tenths, hundredths and so on up to ten places. A value always comes back bit for bit |
| A column that does not shrink | keeps its plain file when it would save less than an eighth |
| Filters | compare the stored codes. Each block's entry has its smallest and largest value, so a filter passes over blocks as it does with a zone map |
| Which partitions | those a statement names (`COMPRESS PARTITION LIST`), or, with `COMPRESSION ON`, every partition but the newest, 60 s after its last change |
| Who does the second | a thread of the store. It writes the compressed files without a lock and takes the table's writer only to put them in place |
| A row that arrives late | writes the partition anew, plain (since [ADR 0038](0038-cdb-partition-parts.md), the part it falls in). With `COMPRESSION ON` it is compressed again |
| `UPDATE` | compresses the columns it writes in the same commit |
| Default | off. A release before this one refuses a data root with a table of `COMPRESSION ON` (format 9), and cannot use a table with a compressed partition (`@packed=` in `_txn`). An upgrade must not close the way back by itself |

## 3. Consequences

- The 6,220,800 readings of the wind farm take 75 MB instead of 324, 12 bytes a row instead of 52. 71 of their 72
  partitions are compressed in 0.5 to 1 s.
- Queries on a table without compression take what they did. Of the farm's 14 questions, 13 take the same time or less
  on compressed partitions. The other, three days of output and wind, takes 3.8 ms instead of 3.5: it reads three
  columns whole and does little else, so turning codes into decimals shows. Measured on 17 fresh servers of
  each kind, as a server's start alone moves that question between 3.5 and 6.2 ms, with and without compression.
- A partition is written twice, plain and then compressed. It needs room for both until the last query on the old files
  ends.
- A row that arrives late in a compressed partition always costs a rewrite. In a plain one, a row after the last is
  added in place.
- Each block's codes have no checksum, as plain files have none. The header and the list of blocks have one.
- `COMPRESS PARTITION LIST` holds the table's writer while it works, as `DETACH … TO PARQUET` does.

## 4. Alternatives not taken

| Alternative | Why not |
|---|---|
| Codes of exactly the bits they need | 3 bytes a row less, and slower than plain files with any number of threads |
| A general compressor such as LZ4 or Zstandard over the columns | a query would have to unpack a whole block before it can skip or compare a value |
| Parquet in place | the same, and a second reader for every operator |
| Compress the newest partition too | every save would have to rewrite it |
| On by default | an older release could no longer open the root after an upgrade |
