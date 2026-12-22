# A live wind farm on cdb

![The wind farm dashboard in Grafana: output and wind over a day, 24 turbine tiles with one tripped in red, a temperature map of every gearbox, and power curves of two firmware versions](../../docs/images/wind-farm.png)

Twenty-four simulated turbines write to cdb once a second. One command starts the farm with a day of history, a little
over a million readings, and puts a Grafana dashboard on top of it. Every number and
every chart is one SQL statement over the PostgreSQL wire.

You need a clone of cdb, Docker with Compose, and Node.js 22 or later for the check in step 2. Run the commands from
this directory.

## 1. Start it

```sh
docker compose up --build --wait
```

The first run downloads images and builds cdb from your clone, so give it a few minutes. When the command returns, open
<http://127.0.0.1:3000/d/cdb-wind-farm?kiosk>. There is no login: both ports are open on your machine only.

## 2. What to look for

| Panel | The question | How cdb answers it |
|---|---|---|
| Output and wind | What did the farm do all day? | `SAMPLE BY` folds a million readings into one point per pixel. Drag over an hour to zoom in, and the buckets shrink. |
| Every turbine, now | Who is running? | `LATEST ON` finds the newest reading of each turbine. |
| Gearbox temperature of every turbine | Who is in trouble? | The weather crosses the farm in diagonal bands. The bright streak on `T17` is not weather: it overheats and trips. |
| Did the new firmware pay off? | Was the upgrade worth it? | Half of the turbines were upgraded, one by one. `ASOF JOIN` gives each reading the firmware its turbine ran at that moment. |
| What the turbines say | What happened, and when? | Each event is a JSON document, checked against a schema when it was written and taken apart in SQL. |

Stay for three minutes. In every three, one more turbine heats up, trips, turns red in the tiles and restarts.

The farm is made so that firmware 2.0 gives 7 % more power below full load. The dashboard is not told that number: it
finds it in the readings. This script asks Grafana for every panel, checks that the gain comes out between 6 and 8 %,
and checks that new readings keep arriving:

```sh
node grafana-check.mjs http://127.0.0.1:3000
```

## 3. Ask your own questions

In Grafana, open a panel's menu and choose **Edit** to change its SQL. Or send SQL over HTTP, with the secret that may
only read:

```sh
SECRET="$(docker compose exec -T farm cat /data/auth/secret.readonly)"
curl -sS --fail-with-body -H "Authorization: Bearer $SECRET" http://127.0.0.1:9100/query --data-binary "
  SELECT turbine, max(gearbox_c) AS hottest
  FROM readings
  WHERE ts > dateadd('h', -24, now())
  GROUP BY turbine ORDER BY hottest DESC LIMIT 3"
```

`T17` comes first or close to it, next to any turbine that has tripped since you started the farm.

| Table | One row is | Columns |
|---|---|---|
| `readings` | one turbine at one moment | `ts`, `turbine`, `wind` (m/s), `rpm`, `power_kw`, `gearbox_c`, `vibration` |
| `firmware` | a turbine's firmware from `ts` on | `ts`, `turbine`, `version` |
| `events` | something a turbine reported | `ts`, `turbine`, `doc` (JSON) |

## 4. Stop it

```sh
docker compose down --volumes --rmi local
```

This removes the containers, the data and the image built from your clone. To stop the farm and keep its data, run
`docker compose stop`; `docker compose start` carries on, with a gap for the time in between.

## How it is put together

| File | What it does |
|---|---|
| [compose.yml](compose.yml) | three services: cdb built from the [Dockerfile](../../Dockerfile), the farm, and Grafana, which reads cdb with the read-only secret |
| [farm.mjs](farm.mjs) | the turbines: creates the tables, writes the history and then the live rows, through `POST /ingest` |
| [grafana/](grafana) | the data source and the dashboard |
| [grafana-check.mjs](grafana-check.mjs) | the check of step 2 |
| [smoke.sh](smoke.sh) | runs the commands of this page in order; CI runs it for every change |

`FARM_HOURS=6 docker compose up --build --wait` starts with six hours of history instead of 24. It takes effect on a new
farm, so stop an old one as in step 4 first. `readings` keeps three days and drops older hours by itself.
