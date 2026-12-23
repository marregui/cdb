# 21. cdb is three modules, two public packages and one order of packages

| Date | Status | Decided by |
|---|---|---|
| 2026-12-23 | accepted | Miguel |

## 1. Context

cdb had ten packages, and each could reach every other: the store used the executor's vectors, the parser used the
function registry, the planner used the listings, which used the executor. `store` held the files' formats, the log, the
partitions, Parquet and the commit protocol together. A program that embedded cdb could not tell which public class it
might rely on, and carried Hadoop, 42 of the jar's 61 MB, whether or not it kept a Parquet partition.

## 2. Decision

| Question | Decision |
|---|---|
| Public surface | `dev.marregui.cdb` and `dev.marregui.cdb.server`. Everything else is under `dev.marregui.cdb.internal` and can change in any release. |
| Packages | One package per topic, in one order. A class depends only on its own package and those below it. `CdbLayersTest` checks the order and that no public signature names an internal type. |
| The plan and the planner | The plan tree (`internal.plan`) sits below the expressions that evaluate it; the planner sits above them, as it evaluates constants and asks functions what can fail. A function keeps its type rule and its implementation in one entry. |
| The commit protocol | `Store`, `TableState`, `DefaultWriter`, `Applier` and their helpers stay in one package: they share the lease and the locks. The cursors and the statement runners stay in one package: each opens the others through `Executor`. |
| Modules | `engine` needs the JDK alone. `parquet` is a service the store looks up. `server` holds the listeners. |
| The runnable jar | Unchanged: `cdb-<version>.jar` packs the three, and `dev.marregui.cdb.CdbServe` keeps its name, as every start command uses it. |

## 3. Consequences

- `StoreOptions` is `CdbOptions` in `dev.marregui.cdb`; `CdbServer`, `PgServer`, `Secrets` and `Tls` moved from
  `dev.marregui.cdb.serve` to `dev.marregui.cdb.server`. A program that named the old ones changes its imports.
- Classes that were private to `store` or `serve` are public inside `internal`, where another package uses them. Java has
  no narrower word for it; the package name and the tests hold the line.
- The root package depends on the engine and the engine on the root package's values, the one cycle left. Without it,
  either `Cdb` or `CdbType` would have to leave the package a program imports.
- Without `cdb-parquet`, `DETACH PARTITION … TO PARQUET`, an `ATTACH` of a Parquet partition and a backup of one are refused.
- The files on disk do not change.
