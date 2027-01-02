# Developing cdb

![A local build makes the runnable jar and a jar per module; a version tag makes a release of the jars and their checksums](images/dev-build.svg)

## In one paragraph

This page covers what you need to develop cdb, how to build and release it, and the rules for code and documentation.
cdb is a Gradle build of three modules on JDK 25: `engine`, `parquet` and `server`, packed into one runnable jar. What
each holds is in [cdb internals §2](modules/cdb.md#2-what-it-offers), and its runtime libraries in
[§7](modules/cdb.md#7-dependencies-allowed). A fourth module, [`bench`](../bench/README.md), measures single packages
of the engine and is in no release.

## 1. Prerequisites

| Need | Version |
|---|---|
| JDK | 25 (`release = 25`) |
| Gradle | the wrapper, `./gradlew` |
| Python | 3.13 or newer, for the client in `python/` and the tools in `tools/bench`, `tools/coverage`, `tools/docs`, `tools/mutate`, `tools/perf` and `tools/postgres` |
| OS | macOS or Linux (CI runs both) |

## 2. Gradle tasks

| Task | What it does |
|---|---|
| `./gradlew build` | compiles with `-Xlint:all,-serial -Xdoclint:all/private,-missing -Werror`, runs Checkstyle, the tests and `testPageReuse`, and builds the jars |
| `./gradlew test` | the test suite; `./gradlew :engine:test` runs one module's |
| `./gradlew testPageReuse` | the tests of the cursors, joins, windows, sorts, limits, groups and as-of joins, and of others that read through lent pages, with `Page`'s assertions off, so lent pages are refilled |
| `./gradlew check` | Checkstyle, `test` and `testPageReuse` |
| `./gradlew coverageReport` | one coverage report of all modules, from what the last test runs left, in `build/reports/jacoco/coverageReport`; `tools/coverage/coverage.py` with its XML compares it with `config/coverage` |
| `./gradlew shadowJar` | the runnable jar, `build/libs/cdb-<version>.jar`, with its runtime libraries bundled |
| `./gradlew assemble` | the runnable jar, and each module's `cdb-<module>-<version>.jar` in `<module>/build/libs/`. The `parquet` jar needs the [runtime libraries](modules/cdb.md#7-dependencies-allowed) on the classpath |
| `./gradlew serve -Proot=<folder> -Pport=9100 [-PpgPort=8813] [-Pbind=<address>]` | runs `CdbServe` on a folder, without secrets ([cdb §2](cdb.md#2-run-it)) |
| `./gradlew :bench:benchFolder` | the benchmarks of single packages and what they need, in `bench/build/perf`, for `tools/perf/perf.py` ([bench](../bench/README.md)) |
| `./gradlew javadoc` | the API documentation |

Every jar carries `Implementation-Version` in the manifest. `SELECT version()` over the PostgreSQL wire reads it. A
local build uses `0.0.0-SNAPSHOT` unless you pass `-Pversion=<v>`. See the runnable jar in [cdb
§2.1](cdb.md#21-get-cdb).

## 3. CI and release

| Workflow | When | What |
|---|---|---|
| `.github/workflows/ci.yml` | a push to `main`, a pull request | `./gradlew build` on Ubuntu and macOS, Temurin 25; on each in two jobs, `build -PtestPart=1` and `:engine:test -PtestPart=2`, which share the classes of `:engine:test` between them; job `coverage` joins what the two on Ubuntu ran, and fails when a package misses more than `config/coverage/packages.txt` says, or is in only one of the two; on Ubuntu, job `example` runs the [wind farm example](../examples/analytics/README.md) as written (`smoke.sh`, Docker Compose, Node 22, Grafana), whose first step builds the commit's image from the [Dockerfile](../Dockerfile); job `python` runs the tests of the [Python client](python.md) and the statements of the [skill](../skills/cdb/SKILL.md) on Python 3.13 against the commit's jar, exchanges Parquet files with pyarrow, DuckDB and Polars both ways, checks every local link, runs the README's quick start and the SQL tutorial as written, and runs the tests of the tools; job `rehearsal` runs `tools/release/rehearse.sh` on the commit's jar and image |
| `.github/workflows/bench.yml` | by hand | the benchmark, `tools/bench/bench.sh`, on two Ubuntu machines, as GitHub's are not alike; it measures the released cdb, or with `build` the commit's own. The tables go to the run's summary, the raw measurements to its artifact |
| `.github/workflows/formula.yml` | a change to `Formula/` | on Ubuntu and macOS, installs the [Homebrew formula](../Formula/cdb-server.rb), starts its server, writes a row and reads it back |
| `.github/workflows/nightly.yml` | every night, or by hand | the full power-cut suite (`CDB_POWERCUT_FULL=true`), 300 seconds of [the soak](soak.md) on the commit's jar, and cdb beside PostgreSQL 18.6: `tools/postgres/answers.py check` asks PostgreSQL again what `PostgresAnswersTest` compares cdb with, and 4,000 random statements are asked of both; each on a new seed; the run's summary records the seed and the command that replays it |
| `.github/workflows/perf.yml` | a push to `main` or a pull request that changes a package with benchmarks, `bench` or `tools/perf`; every night; by hand | `tools/perf/perf.py compare`: the [benchmarks of single packages](../bench/README.md) on two builds of the engine in turn, the change against the commit before it, and at night `main` against the latest release. A slower benchmark fails the run, unless a commit [accepts it](../bench/README.md#4-accept-a-slowdown) |
| `.github/workflows/release.yml` | a tag `v<version>` | on an Intel and on an ARM machine, `./gradlew assemble -Pversion=<version>` and an image of the same commit, and `tools/release/rehearse.sh` on both; then the image `ghcr.io/marregui/cdb:<version>` for the two, also tagged `latest` when no release has a higher version and its own holds no hyphen, and a GitHub release with the runnable `cdb-<version>.jar`, its `SHA256SUMS`, the three modules' jars with theirs, `SHA256SUMS.modules`, and the text of `docs/releases/v<version>.md` |

The Python client's tests start the newest runnable jar in `build/libs`, or the one `CDB_JAR` names:

```sh
./gradlew shadowJar
python3 -m venv build/python && build/python/bin/pip install './python[test]'
build/python/bin/python -m pytest -s python/tests/test_client.py python/tests/test_types.py python/tests/test_skill.py \
    python/tests/test_parquet.py
```

`-s` shows the seed of the random tables; set `CDB_PYTHON_SEED` to it to get the same tables again. After a change to
the client, install it again.

`test_skill.py` runs the examples of [`skills/cdb/SKILL.md`](../skills/cdb/SKILL.md), the page that teaches cdb to an AI
assistant, and checks that every form it calls refused is refused. When cdb learns one of those forms, the test fails:
take the form out of the skill's table and out of the test. A release that changes the SQL also moves the `version` at the
top of the skill.

A random test prints its seeds as the properties it reads them from. When a test fails, the build's log shows what
its class wrote to standard output, seeds included, and CI keeps every module's `build/test-results` as the run's
artifact `test-results-<os>-<part>`. To replay `AsOfFramesCursorTest seeds [cdb.asof.seed0=7, cdb.asof.seed1=9]`, give Gradle
the same properties, or the environment variables of the same names in capitals with underscores:

```sh
./gradlew :engine:test --tests '*AsOfFramesCursorTest' --rerun -Dcdb.asof.seed0=7 -Dcdb.asof.seed1=9
CDB_ASOF_SEED0=7 CDB_ASOF_SEED1=9 ./gradlew :engine:test --tests '*AsOfFramesCursorTest' --rerun
```

One rule in `build.gradle.kts` hands both to the tests, sizes such as `CDB_SQL_STATEMENTS` too, so a new test's
property needs no entry anywhere. Name it `cdb.<name>.<setting>`, the setting one word; `TestPropertiesTest` fails on
a name that no variable reaches.

When a write fails with `cannot commit`, the error names the table, transaction and cause, and the server log
includes the exception.

A release is a tag on a `main` commit whose CI is green: `git tag v<version> && git push origin v<version>`.

The commit must hold the release's notes, `docs/releases/v<version>.md`. Without them the workflow fails before it
builds. Write them for a reader who runs cdb: what the release brings, an example per feature, what changes on
upgrade and how to get the jar. Run every example against the candidate jar and paste what it printed. Keep each
paragraph on one line, as GitHub shows every line break of a release's text. To correct published notes, change the
file and run `gh release edit v<version> --notes-file docs/releases/v<version>.md`.

After a release, move the Homebrew formula to it: `tools/release/formula.sh <version>` writes the jar's address and
the checksum from the release's `SHA256SUMS` into [`Formula/cdb-server.rb`](../Formula/cdb-server.rb). The repository
is its own tap, so users get the new version from `main` with their next `brew upgrade`.

Then add the release's data root to the compatibility fixtures: append the version to `RELEASES` in
`tools/compat/make-fixtures.sh` and run `tools/compat/make-fixtures.sh <version>` (it needs `gh` signed in). It writes
`engine/src/test/resources/compat/<version>/`, which `CompatTest` then opens on every run ([Upgrading cdb
§5](upgrading.md#5-how-the-promise-is-kept)). Set the version in these to it too: `previous_version` in
`tools/release/rehearse.sh`, `version` in `tools/backup/smoke.sh`, `new_version` in `tools/backup/rollback.sh`, and
`cdb` in `tools/bench/bench.sh`, with its checksum. The release's own commit has already moved the jar and image names
in `README.md` and `skills/cdb/SKILL.md`, and the log line in `docs/upgrading.md`.

[`tools/release/rehearse.sh`](../tools/release/rehearse.sh) puts the runnable jar, and an image when you name one,
through what goes wrong in use. CI runs it on every change, and the release workflow runs it before it publishes, on
the jar it is about to publish. Run it as `tools/release/rehearse.sh build/libs/cdb-<version>.jar cdb`:

| Failure | What must hold |
|---|---|
| The server is killed while a client writes | after a restart every answered row is there |
| The client leaves without reading the answer and sends the row again | a table with dedup keys holds it once |
| The previous release is killed with commits in its log | the candidate opens them and keeps every row |
| A late row has cut a day, or a `BOOLEAN` column is new | after the steps of [Upgrading cdb §4](upgrading.md#4-go-back-to-an-older-release) the previous release opens the folder, ready and with every row, and the candidate then opens what it wrote |
| The data is lost and a backup is restored | exactly the backup's rows come back |
| The disk fills up | the write is refused, reads go on, a killed server starts again, and writes resume when space is free |

It needs Java 25, signed-in `gh`, `shasum`, `curl` and `jq`, and Docker for the image. It makes a small disk of its
own, with `sudo` on Linux. A run works in a folder under `build/release-rehearsal` and removes it at its end, also after
a failure; `--keep` leaves it there, with the servers' logs.

Run [`tools/backup/smoke.sh`](../tools/backup/smoke.sh) to check backup and restore with the latest release's jar. It
verifies the jar's checksum, takes a backup, writes another row, and restores the backup into a fresh root. The restored
table must contain exactly the three rows from the backup, with their microsecond timestamps. The script needs Java 25,
signed-in `gh`, `shasum`, `curl` and `jq`. It leaves each run under `build/backup-smoke`. To check a local runnable jar,
pass `--nanoseconds <jar>`. This run keeps all nine timestamp digits, including two rows within the same microsecond. It
uses the supplied jar directly and needs only Java 25, `curl` and `jq`.

Run [`tools/backup/rollback.sh`](../tools/backup/rollback.sh) to rehearse a rollback from the latest release to v1.9.0,
or give it a candidate jar. It upgrades a root of two related tables, checks that the old release refuses it, and
restores the backup taken before the upgrade. It needs the same tools.

Run [`tools/soak/soak.sh`](../tools/soak/soak.sh) to put a jar under a mixed load for as long as you say, with a
backup and a kill on the way. It needs only Java 25. [The soak](soak.md) says what runs and what must hold. Run it for
30 minutes on a release's jar, and bring the numbers of that page up to date.

Run [`tools/mutate/mutate.py`](../tools/mutate/README.md) to see whether the tests notice when the code is wrong. It
applies the changes a file lists, one at a time in a copy of the checkout, runs the tests named for each, and reports
which tests failed. It needs Python 3.13 and what the build needs.

The [Dockerfile](../Dockerfile) builds an image from the checkout: `./gradlew shadowJar` in Temurin 25's JDK image, a
Java runtime cut by `jlink` to the modules `jdeps` finds in the jar, and Google's distroless `base-debian12` as user
`nonroot`, with no shell. Both base images are pinned by digest; to move one, replace its digest with the current one
(`docker buildx imagetools inspect <image>:<tag>`). The release workflow publishes the image after its rehearsal.

## 4. The coding standard

cdb follows the [Java Coding Standard v3.0.0](https://github.com/marregui/java-standard/blob/v3.0.0/STANDARD.md).

**The Apply section.**

| Part | cdb |
|---|---|
| 1. Version | v3.0.0, JDK 25 |
| 2. Hot paths | Per-row code, hot by its throughput: the store's ingest, apply and replay loops (`internal.store` and its packages), the executor's kernels and cursors (`internal.vector`, `internal.expr`, `internal.agg`, `internal.exec`), the server's row encoders and line-protocol parser (`internal.server`) |
| 3. Applied | G-10.10 (`-Xlint:all -Werror`, `serial` excluded); G-9.5 (`this-escape`); G-10.2, G-10.8's braces and line limit, G-10.11 and G-16.10's module imports (the standard's Checkstyle configuration in `config/checkstyle/checkstyle.xml` with one module of cdb's own, `final` on try-with-resources variables, main and test code); page borrowing, threads and the order of the packages (`CdbArchitectureTest`, `CdbThreadConfinementTest`, `CdbLayersTest`; records 4, 9, 21); every other rule by review |
| 4. Departures | The store opens and maps its own column files and copies mappings in bulk; the applier, the checkpointer, the compressor, the timed log force and the query pool run platform threads (records 3, 5, 6, 30); G-11.4: most tests draw from one printed seed; G-15.9: the store format is one-way since the write-ahead log (record 2), and an older engine refuses a newer store; G-5.7: `CdbException` has no public error code. Code asks for the kind of a failure, such as `isCancellation()`, `isMemoryBusy()` or `isOverMemory()`, and never reads it from the message. All other refusals of a statement share one kind and differ in the text a user reads, so the tests assert that text (a fragment, or the whole in differential tests), and the text of a refusal inside the engine in the same way, where it names the value refused; G-10.1: test methods stand in the order a reader needs them, and helpers after them, each after what uses it; G-10.5: a boolean accessor is named by its state alone (`closed()`, `cancelled()`), as a record's is, a text or byte length is `length()`, `isEmpty()` has no `notEmpty()` where nothing asks it (`RowsPacker`), a holder of static helpers may be singular (`Arithmetic`), and a test class that covers a behaviour rather than a whole class is named for it (`ViewPowerCutTest`, `WalCutFailureTest`); G-7.6: a wait for a table's apply lock or its force lock, for the table-creation lock, for the storage walk's lock and for a log's monitor has no bound of its own, as their holder waits on the disk alone; past the log write, giving up would also leave the commit in doubt; a read that waits for its table's apply is bounded from the last progress it counts, not as a whole, as a long apply that goes on is no fault, and its cancel, a suspend and the close end it; the store's close gives each of its six stages 10 s instead of one deadline for all, as a later stage can only finish the work with time of its own, and `CdbServe.CLOSE_WAIT_SECONDS` is above their sum |
| 5. Not applied | None |
| 6. Project packages | `^dev\.marregui\.cdb\.` |
| 7. Member order | Alphabetical inside a band; related constants keep their declaration order, and fields are grouped by the lock or thread that owns them |
| 8. Import order | The standard's |
| 9. Preview features | None |
| 10. Doc comments | `/** */` |
| 11. Nullability | None; `org.jetbrains:annotations` `compileOnly` |
| 12. Licence header | None |
| 13. Logging | `System.Logger` (G-6.5) |
| 14. Metrics | `Metrics`, written by hand in the Prometheus text format on `/metrics` (record 22); in SQL, `SHOW WAL`, `wal_apply_stats()` and `SHOW STORAGE` |
| 15. Test framework | JUnit Jupiter, AssertJ, ArchUnit, Lincheck |
| 16. Entry points | `dev.marregui.cdb`, `dev.marregui.cdb.server` |
| 17. Configuration interface | None: `CdbOptions` and the command line of `CdbServe` |
| 18. Latency budgets | None |
| 19. Hang limit | None, as no operation has a budget |
| 20. Line limit | 120 characters (the default) |

**Where code goes.** A new class goes into the lowest package that has all it needs, and depends only on its own package
and those below it, in the order of [cdb internals §2](modules/cdb.md#2-what-it-offers). When a lower package needs
something from a higher one, move the shared part down or pass it in through an interface the lower package owns. A
class is `public` only when another package uses it. Only what a program may rely on goes into `dev.marregui.cdb` or
`dev.marregui.cdb.server`.

## 5. Documentation

The documents are cdb's specification as much as its manual. Every page stands alone, links to its neighbours, and
teaches the idea behind what it describes. [docs/README.md](README.md) is the entry point.

| Rule | How |
|---|---|
| One shape | A page has a title, one picture within its first five lines, "In one paragraph" (what, for whom, why), numbered sections, and "Where next" with two to five links. The root `README.md` is a landing page and keeps its own shape. |
| Learn boxes | A general idea is taught where cdb uses it: a blockquote that starts `> **Learn: <idea>.**`, three to six sentences a sharp 13-year-old can follow, then how cdb applies it. |
| Plain words | Short sentences, active voice, present tense, the reader as "you". Tables for comparisons and reference lists. Exact names stay exact. |
| No history | A page says what is, not what was. It names no internal task or ticket. Why a thing is the way it is belongs to a decision record. |
| One canonical place | Each concept is described on one page; [§5.2](#52-where-each-concept-lives) says which. The others link to it in at most a line. |
| True to the code | The code is the source of truth. A claim about behaviour is checked against the code when it is written, and a change to the code changes the page in the same commit. What cannot be verified is left out. |
| Links resolve | Every relative link, image and anchor in `README.md` and `docs/` lands on a file and a heading that exist. A link never points at `#` alone. |
| Examples in order | The examples of a page that is read in order are run in that order on an empty server, and give the answers the page shows. So are those of the pages a reader meets before it: two pages of one path use different table names. |
| Figures name their build | A time, a size or a count that was measured says on which release, or which build, and on what machine. |
| Features name their release | The pages describe `main`. A feature that the latest release lacks says from which release on it works, and what an older one does with it. |
| Where files sit | Every page but the root `README.md` sits in `docs/`, or beside the code it is about: `bench/README.md`, `tools/mutate/README.md`, the example's page, the assistant's `skills/cdb/SKILL.md`, and a package's `CONTRACT.md`, which states for whoever rebuilds the package what its page teaches. The folders are `modules/` (the internals as a whole), `packages/` (one page per package), `images/`, `adr/` and `releases/`. |
| Decisions | One record per decision in `adr/`, dated, with who decided. [adr/README.md](adr/README.md) is the index. Records 0001 to 0014 were written while cdb lived in comando and keep that context. |

### 5.1 Pictures

Every picture is a hand-drawn SVG in `docs/images/`, embedded with a sentence that says what it shows as its
alternative text. There are no Mermaid diagrams, and one screenshot: `wind-farm.png`, the example's dashboard, taken
again when the dashboard changes. A picture earns its place when it shows a
structure or a sequence that text cannot. All pictures share one look, graphite and gold:

| Element | Value |
|---|---|
| ground | graphite, `#121212` to `#1B1B1B` |
| title | spaced capitals in gold `#E7C55A`, a light headline under them |
| text | `#E8E8E8`; secondary `#9AA0A6`; at least 13 px, readable at a width of 800 to 1200 px |
| fonts | `-apple-system, Segoe UI, Helvetica, Arial, sans-serif`; code labels in `Menlo, Consolas, monospace` |
| lines and boxes | hairlines; a box is outlined in its owner's colour on a fill of `#1E1E1E` |
| owners | cdb gold `#E7C55A` at the centre of the picture; clients and embedders silver `#AEB6C1` |
| legend | real swatches, wherever a colour means something |
| footer | `cdb · docs/<page>` |
| file | self-contained, with a `viewBox` and a `<title>` element that says what the picture shows |

Check each picture before it lands: `xmllint --noout <file>` exits 0; then render it to a PNG and look at it. Fix
every overlap and every clipped text.

| Prefix | Page |
|---|---|
| `cdb-` | [cdb](cdb.md) |
| `upgrading-` | [Upgrading cdb](upgrading.md) |
| `sql-` | [cdb SQL](cdb-sql.md) |
| `types-` | [cdb's column types](types.md) |
| `postgresql-` | [cdb and PostgreSQL](postgresql.md) |
| `json-` | [JSON in cdb](json.md) |
| `python-` | [cdb from Python](python.md) |
| `mod-cdb-` | [cdb internals](modules/cdb.md) |
| `pkg-<page>-` | [the package's page](modules/cdb.md#2-what-it-offers) |
| `soak-` | [the soak](soak.md) |
| `farm-` | [the wind farm example](../examples/analytics/README.md) |
| `dev-` | this page |

### 5.2 Where each concept lives

When a feature lands, its description goes to the one page below that owns the concept, and every other mention
becomes a link.

| Concept | Owner |
|---|---|
| what cdb is, when it fits, the quick start | [README](../README.md) |
| the map of the pages and the reading paths | [docs/README.md](README.md) |
| cdb for its user: running it, the three doors, access, storage, durability, retention, backup, limits and embedding | [cdb](cdb.md) |
| moving to another release and back, what a start checks and logs, table formats and the releases that open them | [Upgrading cdb](upgrading.md) |
| cdb's SQL: statements, grammar, casts, operators and functions | [cdb SQL](cdb-sql.md) |
| the column types: what each holds, sizes, ranges, `NULL`, the largest value, other names | [cdb's column types](types.md) |
| what a query answers as in PostgreSQL, and what differs for good | [cdb and PostgreSQL](postgresql.md) |
| JSON examples, schema validation and changes, JSON path and array predicate behaviour | [JSON in cdb](json.md) |
| the Python client: installing it, reading results, DataFrame tools, Arrow types, errors | [cdb from Python](python.md) |
| cdb inside comando: folders, ports, secrets; the tables of a coding harness's events | [cdb inside comando](comando.md) |
| how single packages are measured, with which loads | [bench](../bench/README.md) |
| the load one server is measured under, how to run it, its numbers, sizing a node | [the soak](soak.md) |
| the engine's internals: packages, a query's path, a commit's path, threads, the server, dependencies, tests | [cdb internals](modules/cdb.md) |
| how one package works: its classes, its rules, where to change it | the package's page, from [cdb internals §2](modules/cdb.md#2-what-it-offers) |
| what a release brings and what changes on upgrade | its page in [releases/](releases) |
| prerequisites, Gradle tasks, CI, release, the coding standard, these rules, the pictures | this page |
| why a thing is the way it is | [Decisions](adr/README.md) |

## Where next

- [cdb internals](modules/cdb.md): how the engine is built.
- [Decisions](adr/README.md): why it is built that way.
- [cdb](cdb.md): what a user sees.
