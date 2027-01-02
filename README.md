# cdb

**The database for what happened, and when.**

[![CI](https://github.com/marregui/cdb/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/marregui/cdb/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/marregui/cdb)](https://github.com/marregui/cdb/releases/latest)
[![Licence](https://img.shields.io/github/license/marregui/cdb)](LICENSE)

cdb is a columnar SQL database for measurements and events. It is one Java process, started from one jar, and your data
is one folder. Send it rows with `curl`, query it with `psql` or Grafana, or open it inside your own Java program.

![cdb: clients reach three doors, and the data lives in one folder of column files](docs/images/cdb-overview.svg)

[Why cdb](#why-cdb) · [See it live](#see-it-live) · [See it work](#see-it-work) · [Quick start](#quick-start) ·
[What you can rely on](#what-you-can-rely-on) · [When it fits](#when-it-fits) · [Documentation](#documentation) ·
[Release notes](https://github.com/marregui/cdb/releases)

## Why cdb

Sensors, services and gateways all produce the same kind of data: a time, a few labels, some numbers, sometimes a
document. You ask about it by time: the last hour, the daily average, the newest value of each device, what was true
when this went wrong.

Files are easy to write and hard to question. A general-purpose database answers questions, but to it time is one more
column. A large time-series platform handles both, and is one more system to run. cdb is for everything that needs the
answers without the platform.

- **Time is the layout.** Rows are kept in time order, cut by hour, day, week, month or year, with one file per
  column. A question about Tuesday's temperature reads Tuesday's files for the columns it names, and nothing else.
- **Time is in the language.** `SAMPLE BY` cuts it into buckets, `LATEST ON` finds the newest row of each key, and
  [`ASOF JOIN`](docs/cdb-sql.md#71-asof-join-the-state-at-each-rows-time) finds the state in force at each row's time.
- **It speaks what you already use.** SQL and JSON over HTTP, line protocol, and the PostgreSQL wire for `psql`, pgjdbc
  and [Grafana](examples/analytics/README.md).
- **JSON is checked, not just stored.** Give a column a [JSON Schema](docs/json.md), and a document that breaks it is
  refused with the path that failed.
- **An answered write is on the disk.** That is the default, not an option to find later.
- **Old data takes less room.** Turn [compression](docs/cdb.md#55-compressed-partitions) on for a table, and cdb shrinks
  the days it has finished writing. Wind farm readings take a quarter of the space, and your queries stay as they are.
- **A summary keeps up by itself.** A [materialised view](docs/cdb-sql.md#114-materialised-views) stores the answer of a
  query, such as a daily average. When rows change, cdb marks the days they span, and a read computes those again. Once
  stored, the averages can stay for years after the raw rows expire.
- **There is little to operate.** You need JDK 25, a jar and a folder. Old data can expire by itself, or be archived as
  Parquet.

### Ten million rows on a laptop

| Statement | Time |
|---|---|
| `INSERT` 10,000,000 generated rows, 30 days from 8 sensors | 1.5 s |
| average and maximum of one day | 5 ms |
| average per sensor, all rows | 9 ms |
| average per hour, all rows (720 buckets) | 7 ms |
| the newest row of each sensor | 1 ms |

The table takes 200 MB on disk. Measured on 2027-01-02 on cdb 1.17.0, with a 1 GB heap on an Apple M2 Max, timed over
HTTP. Each query time is the median of seven runs after a first one, and that first run took 19 to 215 ms. To try it on
your own machine, start cdb as in [Quick start](#quick-start) and send each statement by itself, with `psql` or as the
body of `/query`:

```sql
CREATE TABLE readings (ts TIMESTAMP, sensor SYMBOL, temp DOUBLE) TIMESTAMP(ts) PARTITION BY DAY;
INSERT INTO readings
SELECT timestamp_sequence('2026-06-01', 259200), rnd_symbol('s1','s2','s3','s4','s5','s6','s7','s8'), rnd_double() * 40
FROM long_sequence(10000000);

SELECT avg(temp), max(temp) FROM readings WHERE ts IN '2026-06-15';
SELECT sensor, avg(temp) FROM readings GROUP BY sensor;
SELECT ts, avg(temp) FROM readings SAMPLE BY 1h;
SELECT * FROM readings LATEST ON ts PARTITION BY sensor;
```

## See it live

[![A wind farm dashboard in Grafana on cdb: a day of output and wind, 24 turbines with one tripped in red, a temperature map of every gearbox, the power curves of two firmware versions, the gearboxes that fail next, and a forecast of the next half hour](docs/images/wind-farm.png)](examples/analytics/README.md)

Twenty-four simulated turbines write to cdb every second, on top of a day of history: over a million readings in
about 14 MB. Grafana asks for all of it in SQL, over the PostgreSQL wire. One panel finds what a firmware upgrade
gained, with an `ASOF JOIN` of every reading and the version its turbine ran at that moment. Another names the gearbox
that fails next, about 50 minutes before its turbine trips. With Docker, from a clone of this repository:

```sh
cd examples/analytics
docker compose up --build --wait
```

Then open <http://127.0.0.1:3000/d/cdb-wind-farm?kiosk>, and wait for a turbine to trip.
[The example's page](examples/analytics/README.md) shows where the turbines stand, how the simulation
works, what to look for and how to stop it.

## See it work

Two weather stations report temperatures. Each has a calibration that changes now and then:

```sql
CREATE TABLE stations (ts TIMESTAMP, city SYMBOL, temp DOUBLE) TIMESTAMP(ts) PARTITION BY DAY;
INSERT INTO stations VALUES
    ('2026-06-02T06:00:00Z', 'Madrid', 19.5), ('2026-06-02T06:00:00Z', 'Oslo', 8.0),
    ('2026-06-02T12:00:00Z', 'Madrid', 31.0), ('2026-06-02T12:00:00Z', 'Oslo', 12.5);

CREATE TABLE station_calibrations (ts TIMESTAMP, city SYMBOL, bias DOUBLE) TIMESTAMP(ts) PARTITION BY DAY;
INSERT INTO station_calibrations VALUES
    ('2026-06-01T00:00:00Z', 'Madrid', -0.5), ('2026-06-01T00:00:00Z', 'Oslo', 0.2),
    ('2026-06-02T09:00:00Z', 'Madrid', -0.8);
```

Correct every reading with the calibration in force when it was taken:

```sql
SELECT s.ts, s.city, s.temp, c.bias, round(s.temp + c.bias, 1) AS corrected
FROM stations s ASOF JOIN station_calibrations c ON city ORDER BY s.ts, s.city;
```

```text
ts                           city    temp  bias  corrected
2026-06-02T06:00:00.000000Z  Madrid  19.5  -0.5  19.0
2026-06-02T06:00:00.000000Z  Oslo    8.0   0.2   8.2
2026-06-02T12:00:00.000000Z  Madrid  31.0  -0.8  30.2
2026-06-02T12:00:00.000000Z  Oslo    12.5  0.2   12.7
```

Madrid was recalibrated at 09:00, so its two readings use different values. In standard SQL that takes a correlated
subquery or a window function. Here it is one join, and cdb reads each table once.

## Quick start

You need JDK 25. Download the [latest release](https://github.com/marregui/cdb/releases/latest), check it and start it:

```sh
curl -fLO https://github.com/marregui/cdb/releases/download/v1.17.0/cdb-1.17.0.jar
curl -fLO https://github.com/marregui/cdb/releases/download/v1.17.0/SHA256SUMS
shasum -a 256 -c SHA256SUMS
java --enable-native-access=ALL-UNNAMED -cp cdb-1.17.0.jar dev.marregui.cdb.CdbServe \
  cdb-data/db 9100 --pg-port 8813 --auth-dir cdb-data/auth
```

On a Linux without `shasum`, check with `sha256sum -c SHA256SUMS`.

cdb listens on `127.0.0.1`, with HTTP on port 9100 and the PostgreSQL wire on 8813, until you stop it. If a port is
taken, choose another. From a second shell in the same folder, write a row and read it back:

```sh
SECRET="$(cat cdb-data/auth/secret)"
curl -H "Authorization: Bearer $SECRET" --data-binary 'outdoor,city=Oslo temp=3.5' http://127.0.0.1:9100/write
curl -H "Authorization: Bearer $SECRET" --data-binary 'SELECT city, temp FROM outdoor' http://127.0.0.1:9100/query
```

The first command creates the table, writes the row and prints nothing. The second prints this, on one line:

```json
{"query":"SELECT city, temp FROM outdoor","columns":[{"name":"city","type":"SYMBOL"},
{"name":"temp","type":"DOUBLE"}],"timestamp":-1,"dataset":[["Oslo",3.5]],"count":1}
```

Or use `psql`. The password is the secret, and any user name is accepted:

```sh
PGPASSWORD="$SECRET" psql -h 127.0.0.1 -p 8813 -U admin -d cdb -c 'SELECT * FROM outdoor'
```

On its first start cdb made two secrets in `cdb-data/auth`: `secret` for the owner and `secret.readonly` for clients
that may only read. Before you accept clients from other machines, turn on [TLS](docs/cdb.md#41-tls).

### With Homebrew

On macOS or Linux, this installs the latest release, with Java 25, as the command `cdb-server`:

```sh
brew tap marregui/cdb https://github.com/marregui/cdb
brew install marregui/cdb/cdb-server
cdb-server cdb-data/db 9100 --pg-port 8813 --auth-dir cdb-data/auth
```

### With Docker

The image runs on Intel and ARM machines. It holds a cut-down Java runtime and no shell, and does not run as root:

```sh
mkdir -p cdb-data
docker run -d --name cdb --stop-timeout 80 --user "$(id -u):$(id -g)" -p 127.0.0.1:9100:9000 \
  -p 127.0.0.1:8813:8812 -v "$PWD/cdb-data:/data" ghcr.io/marregui/cdb:1.17.0
```

The commands above then work unchanged. A busy cdb can take up to 75 s to stop, and `--stop-timeout` allows for it.
Every option is in [the guide](docs/cdb.md).

### With an AI assistant

cdb's SQL looks like PostgreSQL's and is not the same, so an assistant that guesses gets some statements refused. The
[skill](skills/cdb/SKILL.md) is one page that tells it what differs. For Claude Code, put it in your skills folder:

```sh
mkdir -p ~/.claude/skills/cdb
curl -fsSL https://raw.githubusercontent.com/marregui/cdb/main/skills/cdb/SKILL.md -o ~/.claude/skills/cdb/SKILL.md
```

Any other assistant can read the same file. CI runs its examples on every change.

## What you can rely on

- **Your writes survive.** By default cdb forces a write to disk before it answers. The tests simulate a power cut at
  every step of a seeded workload, and check that the answered rows come back.
- **Your data stays readable.** cdb opens data written by every earlier release, back to 1.0.0. CI keeps one data
  folder from each release and opens all of them on every run.
- **You can get your data out.** `BACKUP TO` copies the store while it serves, and an archived partition is an ordinary
  Parquet file.
- **A full disk is refused, not discovered.** cdb checks the free space before a write, and reads go on.
- **It tells you before your users do.** [`/ready`](docs/cdb.md#81-a-probe-get-ready) answers a container platform's
  probe, and [`/metrics`](docs/cdb.md#82-metrics-get-metrics) answers Prometheus.
- **Errors say what happened.** A refused statement names what is wrong and where. If cdb cannot confirm that a write
  reached the disk, it tells you so.
- **It is tested as a database should be.** More than 9,000 tests run on Linux and macOS for every change, with crash,
  concurrency and randomised runs among them.

[comando](https://github.com/marregui/comando) embeds cdb and keeps its own metrics in it.

## When it fits

| cdb fits when | Pick another database when |
|---|---|
| every row carries a timestamp and rows arrive roughly in time order | rows are found by an id and updated in place all day |
| your questions are about time | you need a transaction that spans statements or tables |
| one machine is enough | you need replication or a cluster |
| an owner and a reader are all the roles you need | you need users and grants |
| your clients use HTTP or the PostgreSQL wire, or your program runs on the JVM | you need data types outside [cdb's types](docs/types.md) |

## Documentation

| Page | Answers |
|---|---|
| [The guide](docs/cdb.md) | how to run cdb, reach it, secure it, keep and back up its data |
| [Upgrading cdb](docs/upgrading.md) | how to move to a newer release, and back |
| [Column types](docs/types.md) | which types a column can have, their sizes, ranges and limits, and which to choose |
| [cdb SQL](docs/cdb-sql.md) | the language, taught from the first query, then the full reference |
| [cdb and PostgreSQL](docs/postgresql.md) | what a query answers as in PostgreSQL, what it answers otherwise, and what cdb does not have |
| [cdb from Python](docs/python.md) | how to read results of any size into pandas, Polars and DuckDB |
| [JSON in cdb](docs/json.md) | write and query JSON, validate documents, work with arrays |
| [The soak](docs/soak.md) | what one server holds under a mixed load, measured on 1.12.0, and how to size yours |
| [The skill](skills/cdb/SKILL.md) | what an AI assistant must know to write cdb's SQL |
| [Wind farm example](examples/analytics/README.md) | a live dashboard on cdb in Grafana, started with one command |
| [Release notes](https://github.com/marregui/cdb/releases) | what each release brings, with examples |
| [Internals](docs/modules/cdb.md) and [decisions](docs/adr/README.md) | how the engine works, and why it is built that way |
| [Developing cdb](docs/development.md) | how to build, test and release cdb |

[docs/README.md](docs/README.md) is the map, with a reading path for each purpose. These pages describe `main`, which
can be ahead of the latest release.

## Build it

```sh
./gradlew build
```

With JDK 25, this compiles, runs every test and style check, and leaves the runnable jar in `build/libs`.

## Licence

cdb is free software under the [Apache License 2.0](LICENSE).
