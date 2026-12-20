# cdb analytics example

A disposable cdb server loads timestamped request latencies, each with a JSON payload naming its service. A benchmark
script times the load and two queries; a Grafana dashboard shows the same two queries. Everything runs in Docker on a
private network, with cdb's HTTP port mapped to loopback only.

You need a clone of cdb (this page documents its `main` branch), Docker and Node.js 22 or later. Run the commands
from this directory.

## 1. Start cdb

Build cdb's image from this clone, then run it with the server's data and secrets in a folder of their own:

```sh
DEMO="$HOME/cdb-demo"
docker build -t cdb-demo:local ../..
mkdir -p "$DEMO"
docker network create cdb-demo
docker run -d --name cdb-demo-db --network cdb-demo --network-alias cdb --user "$(id -u):$(id -g)" \
  -p 127.0.0.1:9100:9000 -v "$DEMO:/data" cdb-demo:local
```

The image ([Dockerfile](../../Dockerfile)) builds the jar from the clone and runs `CdbServe` on `/data/db`, HTTP on
port `9000` and the PostgreSQL wire on `8812`, with the secrets in `/data/auth`. cdb listens on all addresses inside
the container, so Grafana reaches it on the private network as `cdb:8812`; from the host, only HTTP is reachable, on
`127.0.0.1:9100`. `--user` runs cdb as you, so the files it writes in `$DEMO` are yours. On its first start cdb
writes the owner secret to `$DEMO/auth/secret` and the reader secret to `$DEMO/auth/secret.readonly`.

## 2. Load the data and run the benchmark

```sh
until [ -s "$DEMO/auth/secret" ]; do sleep 1; done
export CDB_SECRET="$(cat "$DEMO/auth/secret")"
node benchmark.mjs http://127.0.0.1:9100 3600
```

The first line waits until cdb has written its secret. The server's URL is required. The script creates `cdb_analytics_demo` and stops if the table already exists, so use a
fresh data folder for each run. The row count defaults to 3,600 and accepts up to 1,000,000; the rows have
one-second timestamps from midnight UTC on 1 June 2026. Each row goes in as one JSON line through
`POST /ingest/cdb_analytics_demo`, and each query goes through `POST /query`.

The script prints the durable ingest time and five timings per query after one warm-up, and checks that both queries
account for every row loaded. The ingest time covers requests and acknowledgements, not data generation; a query's
time covers the HTTP answer and its JSON decoding. For comparisons, record the cdb and JDK versions, the hardware,
the row count and the server's settings.

## 3. Open the Grafana dashboard

Grafana reads cdb as a PostgreSQL data source, with the reader secret as its password:

```sh
export CDB_PG_ADDRESS=cdb:8812
export CDB_PG_PASSWORD="$(cat "$DEMO/auth/secret.readonly")"
docker run -d --name cdb-demo-grafana --network cdb-demo -p 127.0.0.1:3000:3000 \
  -e CDB_PG_ADDRESS -e CDB_PG_PASSWORD \
  -v "$PWD/grafana/provisioning:/etc/grafana/provisioning:ro" \
  -v "$PWD/grafana/dashboards:/etc/grafana/dashboards:ro" \
  grafana/grafana:12.3.1
```

Open `http://127.0.0.1:3000/d/cdb-analytics-demo` and sign in (Grafana's first login is `admin`/`admin`). The default
time range covers the 3,600-row load: the chart has 60 points, one per minute, and the table shows 1,200 events for
each of `api`, `web` and `worker`. Widen the range for a larger load. The
[Grafana PostgreSQL data source guide](https://grafana.com/docs/grafana/latest/datasources/postgres/configure/)
describes the provisioning fields.

## 4. Clean up

```sh
docker rm -f cdb-demo-grafana cdb-demo-db
docker network rm cdb-demo
docker image rm cdb-demo:local
rm -r "$DEMO"
```

Docker keeps the build's cached layers, so building the image again is quick; `docker builder prune` empties Docker's
whole build cache.

## 5. How CI runs this page

`smoke.sh` runs the four blocks above in order, with `DEMO` set to `SMOKE_DIR`, and between steps 3 and 4 runs
`grafana-check.mjs`, which asks Grafana for both panels and checks that each counts every row. Step 1 builds the image
from the clone, so each commit is checked with its own build:

```text
SMOKE_DIR="$HOME/cdb-demo" ./smoke.sh
```
