# 15. cdb can keep a detached partition as one Parquet file

| Date | Status | Decided by |
|---|---|---|
| 2026-12-16 | accepted | Miguel |

## 1. Context

A detached partition leaves the queries of its table but keeps its folder of column files, one file per column, in
cdb's own format. A standard archive format lets other tools read the partition directly and gives cdb a way to
compress old data. [ADR 0001](0001-cdb-comandos-own-database.md) chose the JDK alone; this record supersedes that
clause for the libraries named below; cdb's servers and engine still use the JDK alone.

## 2. Decision

| Question | Rule |
|---|---|
| what becomes Parquet | Only a detached partition, and only when the statement asks for it (`DETACH … TO PARQUET`). A bare `DETACH` keeps the column files. Attached partitions, queries and ingest stay on the column files |
| the file | One `data.parquet` per partition, in a new version folder named by an `@parquet=` entry of `_txn` ([cdb internals §1](../modules/cdb.md#1-the-idea-columns-time-files)) |
| the way back | `ATTACH` writes the partition's column files again from the Parquet file |
| the writer | Apache Parquet Java (`parquet-hadoop`) with the Hadoop client libraries. The Apache project maintains the implementation |
| compression | GZIP, which runs in Java; the native Snappy and Zstandard codecs are left out, so nothing native has to be installed |
| the check | The file is read back and every row compared with the partition before `_txn` names it |
| the jar | One runnable `cdb-<version>.jar` still: the libraries go inside it, their Parquet, Hadoop and SLF4J packages moved under `dev.marregui.cdb.internal`. `./gradlew jar` keeps working; the classes alone are a thin jar that is not published ([development §2](../development.md#2-gradle-tasks)) |

## 3. Costs

- The published jar is many times larger than a jar of cdb's classes alone, and an embedder carries the libraries.
- A conversion writes every named partition before its one checkpoint, so the disk holds both forms of each until the
  old folders are released ([cdb internals §4](../modules/cdb.md#4-how-a-commit-runs)).
- The `_txn` format moves one step further: an engine without Parquet partitions refuses a store that holds one
  ([cdb internals §1](../modules/cdb.md#1-the-idea-columns-time-files)).
- How much smaller the Parquet file is depends on the data; this record claims no ratio.

## 4. Alternatives not taken

| Alternative | Why not |
|---|---|
| Keep detached partitions only as column files | No other tool reads them |
| A Parquet writer of cdb's own, JDK only | Every reader then depends on cdb's reading of the format; the reference implementation is checked by its project and its users |
| Snappy or Zstandard | Native code to install for every platform the jar runs on |
| A separate runnable jar beside the old one | Two published files where one did; the same file name and `java -cp` start keep working |
