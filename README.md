# cdb

![cdb: clients reach three doors, and the data lives in one folder of column files](docs/images/cdb-overview.svg)

cdb is a small columnar database for timestamped measurements and events. It stores columns in separate files
within each partition. A query for one day can skip the other days' partitions on a table partitioned by day.
cdb runs in one Java process from one jar that needs only a JDK. It serves SQL over HTTP (`GET /exec`, and
`POST /query` with the statement and its parameters in the body), accepts line protocol (`POST /write`) and JSON
lines (`POST /ingest/<table>`) over HTTP, and supports PostgreSQL wire clients such as `psql` and pgjdbc.
[comando](https://github.com/marregui/comando) embeds it as a library.

## When it fits

| cdb fits when | Pick another database when |
|---|---|
| every row carries a timestamp and rows arrive roughly in time order | rows are found by an id and updated in place all day |
| your questions are about time: the last hour, per day, the latest per device, the state in force at each reading ([`ASOF JOIN`](docs/cdb-sql.md#71-asof-join-the-state-at-each-rows-time)) | you need a transaction that spans statements or tables |
| you want one process and one folder, with nothing to install but a JDK | you need users and grants finer than "owner" and "reader" |
| your clients use HTTP or the PostgreSQL wire | you need data types outside [cdb's types](docs/cdb-sql.md#144-types-and-casts) or a store distributed across machines |

## Quick start

Run cdb from a clone of this repository, in one of two ways. Releases are on the
[GitHub releases page](https://github.com/marregui/cdb/releases) and may lag `main`, which this page documents.

With JDK 25, build the jar and run it (other Gradle tasks are in
[developing cdb](docs/development.md#2-gradle-tasks)):

```sh
./gradlew shadowJar
java --enable-native-access=ALL-UNNAMED -cp build/libs/cdb-0.0.0-SNAPSHOT.jar dev.marregui.cdb.CdbServe \
  cdb-data/db 9100 --pg-port 8813 --auth-dir cdb-data/auth
```

Or, with Docker alone, build the image (the [Dockerfile](Dockerfile) builds the jar too) and run it:

```sh
docker build -t cdb .
mkdir -p cdb-data
docker run -d --name cdb --user "$(id -u):$(id -g)" -p 127.0.0.1:9100:9000 -p 127.0.0.1:8813:8812 \
  -v "$PWD/cdb-data:/data" cdb
```

`CdbServe` takes the data folder (made if absent), the HTTP port and, with `--pg-port`, the PostgreSQL port. When
another process already holds a port, choose free ones. The jar listens on `127.0.0.1` until you stop it. The image
runs the same server on `/data/db` with ports `9000` and `8812` inside the container, which `-p` maps to `9100` and
`8813` on `127.0.0.1`; arguments after the image name are added to its options, and `docker stop cdb` stops it. Both
keep the secrets in `cdb-data/auth`: on its first start cdb writes the owner secret to `secret` and the reader secret
to `secret.readonly`, and every client must present one. For clients on another machine, add TLS with `--tls-dir`
([cdb §4.1](docs/cdb.md#41-tls)). From another shell, write a row and read it back:

```sh
SECRET="$(cat cdb-data/auth/secret)"
curl -H "Authorization: Bearer $SECRET" --data-binary 'weather,city=Oslo temp=3.5' http://127.0.0.1:9100/write
curl -H "Authorization: Bearer $SECRET" -G --data-urlencode 'query=SELECT city, temp, timestamp FROM weather' \
  http://127.0.0.1:9100/exec
```

The first answers `204` and creates the table; the second answers JSON:

```json
{"query":"SELECT city, temp, timestamp FROM weather","columns":[{"name":"city","type":"SYMBOL"},
{"name":"temp","type":"DOUBLE"},{"name":"timestamp","type":"TIMESTAMP"}],"timestamp":2,
"dataset":[["Oslo",3.5,"2026-12-12T00:12:35.779572Z"]],"count":1}
```

Or connect with `psql`. Any user name is accepted, the database name is ignored and the password is a secret:

```sh
PGPASSWORD="$SECRET" psql -h 127.0.0.1 -p 8813 -U admin -d cdb -c 'SELECT * FROM weather'
```

The other options (`--bind`, `--log-force-ms`, `--read-max-lag-ms`, `--query-threads`, `--storage-limit`,
`--restore`) and the two secrets are in [the guide](docs/cdb.md).

## Documentation

[docs/README.md](docs/README.md) is the map of the pages, with reading paths for using cdb, writing its SQL and
working on the engine.

| Page | Answers |
|---|---|
| [docs/cdb.md](docs/cdb.md) | how to run cdb, reach it, secure it, keep and back up its data |
| [docs/cdb-sql.md](docs/cdb-sql.md) | the SQL: statements, grammar, types, functions |
| [docs/json.md](docs/json.md) | write and query JSON, validate documents, change schemas and filter arrays |
| [docs/modules/cdb.md](docs/modules/cdb.md) | how the engine works inside |
| [docs/development.md](docs/development.md) | how to build, test and release cdb |

## Build, test, release

- Build and test: `./gradlew build` (JDK 25) compiles, runs every test and the style checks, and makes the runnable jar.
- Serve from the source tree: `./gradlew serve -Proot=<folder> -Pport=9100 -PpgPort=8813`.
- Release: a tag `v<version>` publishes `cdb-<version>.jar` and its `SHA256SUMS` as a GitHub release.

## Licence

Apache License 2.0: see [LICENSE](LICENSE).
