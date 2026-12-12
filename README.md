# cdb

![cdb: clients reach three doors, and the data lives in one folder of column files](docs/images/cdb-overview.svg)

cdb is a small columnar database for data that carries a timestamp: measurements, events, a log of what happened
when. Each table is a folder of time partitions with one file per column, so a question about one day reads only that
day's files. You reach it three ways: SQL over HTTP (`GET /exec`), rows as line protocol over HTTP (`POST /write`) and
the PostgreSQL wire. It speaks QuestDB's formats, so clients made for QuestDB or PostgreSQL connect unchanged. It is
one Java process on the JDK alone. cdb was extracted from [comando](https://github.com/marregui/comando), which embeds
it as a library.

## When it fits

| cdb fits when | Pick another database when |
|---|---|
| every row carries a timestamp and rows arrive roughly in time order | rows are found by an id and updated in place all day |
| your questions are about time: the last hour, per day, the latest per device | you need a transaction that spans statements or tables |
| you want one process and one folder, with nothing to install but a JDK | you need users and grants finer than "owner" and "reader" |
| a QuestDB or PostgreSQL client must connect to it | you need more than one machine |

## Quick start

You need JDK 25. Download the jar from the [latest release](https://github.com/marregui/cdb/releases/latest)
(`cdb-<version>.jar`, with its `SHA256SUMS`), or build it with `./gradlew jar` (it lands in `build/libs/`).

```sh
curl -LO https://github.com/marregui/cdb/releases/download/v1.0.0/cdb-1.0.0.jar
java -cp cdb-1.0.0.jar dev.marregui.cdb.CdbServe data 9100 --pg-port 8813
```

`CdbServe` takes the data folder (made if absent), the HTTP port and, with `--pg-port`, the PostgreSQL port. It
listens on `127.0.0.1` until you stop it. From another shell, write a row and read it back:

```sh
curl --data-binary 'weather,city=Oslo temp=3.5' http://127.0.0.1:9100/write
curl -G --data-urlencode 'query=SELECT city, temp, timestamp FROM weather' http://127.0.0.1:9100/exec
```

The first answers `204` and creates the table; the second answers JSON:

```json
{"query":"SELECT city, temp, timestamp FROM weather","columns":[{"name":"city","type":"SYMBOL"},
{"name":"temp","type":"DOUBLE"},{"name":"timestamp","type":"TIMESTAMP"}],"timestamp":2,
"dataset":[["Oslo",3.5,"2026-12-12T00:12:35.779572Z"]],"count":1}
```

Or connect with `psql`. Without `--auth-dir` any user name is accepted, the database name is ignored and no password
is asked:

```sh
psql -h 127.0.0.1 -p 8813 -U admin -d qdb -c 'SELECT * FROM weather'
```

The other options (`--bind`, `--auth-dir`, `--log-force-ms`, `--read-max-lag-ms`, `--query-threads`, `--restore`)
are in [the guide](docs/cdb.md).

## Documentation

[docs/README.md](docs/README.md) is the map of the pages, with reading paths for using cdb, writing its SQL and
working on the engine.

| Page | Answers |
|---|---|
| [docs/cdb.md](docs/cdb.md) | how to run cdb, reach it, secure it, keep and back up its data |
| [docs/cdb-sql.md](docs/cdb-sql.md) | the SQL: statements, grammar, types, functions |
| [docs/modules/cdb.md](docs/modules/cdb.md) | how the engine works inside |
| [docs/development.md](docs/development.md) | how to build, test and release cdb |

## Build, test, release

- Build and test: `./gradlew build` (JDK 25) compiles, runs every test and the style checks, and makes the jar.
- Serve from the source tree: `./gradlew serve -Proot=<folder> -Pport=9100 -PpgPort=8813`.
- Release: a tag `v<version>` publishes `cdb-<version>.jar` and its `SHA256SUMS` as a GitHub release.

## Licence

Apache License 2.0: see [LICENSE](LICENSE).
