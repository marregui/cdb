# cdb's documentation: the map

![cdb: clients reach three doors, and the data lives in one folder of column files](images/cdb-overview.svg)

## In one paragraph

This page is the map of cdb's documentation. It names each page and the question it answers, then gives three
reading paths: one for running and using cdb, one for writing its SQL, one for working on the engine. Each concept
lives on one page; the others link to it. Start with the path that matches what you came to do.

## 1. The pages

| Page | It answers |
|---|---|
| [cdb](cdb.md) | Running the server, connecting clients, access, storage, durability, retention, backup and restore, monitoring, limits and embedding |
| [Upgrading cdb](upgrading.md) | Moving to another release: what to replace, what cdb checks and logs on start, which feature needs which release, and how to go back |
| [cdb SQL](cdb-sql.md) | The SQL cdb runs, taught on one example from the first query on: filters, aggregates, joins and `ASOF JOIN`, windows, `SAMPLE BY`, `LATEST ON`, making and changing tables, materialised views; then the reference of statements, grammar, casts, operators and functions |
| [cdb and PostgreSQL](postgresql.md) | What a query answers as in PostgreSQL, what it answers otherwise and why, what cdb does not have, and how the two are compared |
| [cdb's column types](types.md) | The twelve types a column can have: what each holds, its size and range, how it keeps `NULL`, how large a value can be, which one to choose, and the names from other databases that work |
| [JSON in cdb](json.md) | Write and read JSON, check documents with schemas and filter arrays |
| [cdb from Python](python.md) | Query results in a notebook or a script: installing the client, reading batch by batch, pandas, Polars and DuckDB, types and errors |
| [The soak](soak.md) | What one server holds and how fast it answers under events, readings, reports, a backup and a crash at once; how to size a node, and how to run the test on yours. Its numbers are of 1.12.0 |
| [cdb inside comando](comando.md) | Where comando keeps its cdb, and tables and reports for the events of a coding harness |
| [cdb internals](modules/cdb.md) | How the engine works inside: its packages, a query's path, a commit's path, readers, writers and threads, the server, the dependencies allowed, the tests |
| [The packages](modules/cdb.md#2-what-it-offers) | How each package of the code works, one page per package: what it does, its classes, its rules and where to change it; [the store](packages/store.md) is one to start with |
| [Developing cdb](development.md) | The prerequisites, the Gradle tasks, CI, releases, the coding standard, the rules these pages follow and how their pictures are drawn |
| [Decision records](adr/README.md) | Why cdb is the way it is: one record per decision |
| [Release notes](releases) | What each release brings, with examples run on its jar and what changes on upgrade: one page per release |
| [The skill for AI assistants](../skills/cdb/SKILL.md) | What an assistant such as Claude Code must know to write cdb's SQL at the first try, on one page that you install next to it ([how](../README.md#with-an-ai-assistant)) |
| [Wind farm example](../examples/analytics/README.md) | a live farm that writes through `POST /ingest`, and a Grafana dashboard that reads it over the PostgreSQL wire, all in Docker |

## 2. Reading paths

### 2.1 Use it

You want a database to run and send data to.

1. The [quick start](../README.md#quick-start): run the jar, write a row, read it back.
2. [cdb](cdb.md), from "When to use it" through the three doors.
3. The same page's sections on access, durability, retention and backup, before you keep data you care about.
4. [Upgrading cdb](upgrading.md), before you move to another release.
5. [cdb from Python](python.md), if you analyse data in notebooks.
6. The [wind farm example](../examples/analytics/README.md) for a live dashboard over cdb, end to end.
7. [The soak](soak.md), to choose a heap and a disk. Its numbers are of 1.12.0.

### 2.2 Write SQL

You have a cdb running and want to ask it questions.

1. [cdb SQL](cdb-sql.md) from the start: each section builds on the one before.
2. [cdb's column types](types.md), before you create a table of your own.
3. The reference sections of cdb SQL when you need an exact statement, cast or function.
4. [cdb and PostgreSQL](postgresql.md), when you bring a query from there.
5. [cdb](cdb.md) for the doors your SQL arrives through and the limits it runs under.

### 2.3 Work on the engine

You want to change cdb itself.

1. [cdb internals](modules/cdb.md): the packages and how a query and a commit run.
2. The page of the package you want to change, from [the table of packages](modules/cdb.md#2-what-it-offers).
3. [Developing cdb](development.md): build, test, the coding standard and the doc rules.
4. [Decision records](adr/README.md) for why the engine is built as it is.

## Where next

- [The quick start](../README.md#quick-start)
- [cdb, the user's guide](cdb.md)
- [cdb SQL](cdb-sql.md)
- [cdb internals](modules/cdb.md)
- [Decision records](adr/README.md)
