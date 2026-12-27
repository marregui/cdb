# 24. cdb reads Parquet and CSV files as tables

| Date | Status | Decided by |
|---|---|---|
| 2026-12-24 | accepted | Miguel |

## 1. Context

An archived day could only come back into its own table with `ATTACH PARTITION`, and a file from another program had to
pass through a script that sent its rows. A question about one old day should not need either.

Any client can send SQL, the reader's secret included, so a function that takes a path is also a way to read the
server's disk.

## 2. Decision

| Question | Decision |
|---|---|
| Form | Two table functions, `read_parquet(path)` and `read_csv(path [, types])`. No stored external table: the files are named where they are read, and nothing has to be kept in step with them. |
| Where files come from | One folder, named by the server's owner with `--files-dir`, and none by default. It shares nothing with the data root, the secrets or the TLS identity. |
| How a path is held inside | Each step of the path is followed on disk and a link's target must be in the folder. A refusal says the same whether or not the target exists. The path is checked again once the file is open, and after every read. Whoever can write to the folder is trusted. |
| Several files | A `*` in the last part of the path, files in name order, at most 10,000. The same columns are required; cdb does not merge different ones, as a misspelt column would then read as `NULL`. |
| Parquet columns cdb has no type for | Kept by name and refused when a query names them, so one nested column does not hide the rest of the file. |
| Codecs | GZIP from the JDK, Snappy and Zstandard from aircompressor, which is Java alone. Parquet's native codecs stay out ([0015](0015-cdb-detached-parquet.md)). aircompressor was already in the jar for Parquet, so the jar grows by about 70 KB, all of it cdb's own classes. |
| CSV types | `VARCHAR` unless the call lists a type. cdb guesses no type, as a guess from the first rows can fail at a later one. |
| CSV that breaks RFC 4180 | Refused with the file and the line. A record is at most 1 MiB, so one missing quote cannot fill the memory. |
| Text that does not convert | Ends the statement. `CAST` answers `NULL` there, which would hide a damaged file. |
| Reading | A part at a time: a CSV file on one thread, a Parquet file's row groups on the query's threads, in order. Row groups are skipped by their stored smallest and largest values. |
| Without the module `parquet` | `read_csv` works and `read_parquet` is refused, so the engine keeps no library. |

## 3. Consequences

- A file is not part of a snapshot. cdb compares its size, time and identity while it reads, and a change ends the
  statement.
- A scan of CSV files runs on one thread, so a query over a large one is slower than over the same rows in a table.
- Text skips row groups only for a comparison with an ASCII constant, as Parquet orders text by bytes and cdb by
  UTF-16 units.
- aircompressor uses `sun.misc.Unsafe`. JDK 25 prints a warning the first time a Snappy or Zstandard file is read, and a
  later JDK removes the methods. The library then needs its successor.
- A filter runs before a row is used, so an error in a row that no filter lets through may go unreported.
