# A live wind farm on cdb

![The wind farm dashboard in Grafana: output and wind over a day, 24 turbine tiles with one tripped in red, a temperature map of every gearbox, power curves of two firmware versions, the gearboxes that fail next, and a forecast of the next half hour](../../docs/images/wind-farm.png)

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
| Gearbox temperature of every turbine | Who is in trouble? | The weather crosses the farm in diagonal bands. A bright streak along one row is not weather: that gearbox overheats and trips. |
| Did the new firmware pay off? | Was the upgrade worth it? | Half of the turbines were upgraded, one by one. `ASOF JOIN` gives each reading the firmware its turbine ran at that moment. |
| Which gearbox fails next? | Who trips within the hour? | Each turbine is compared with what is normal at its wind, a median over a million readings. |
| T24, the next half hour | What will it give? | The wind that passes `T01` now reaches `T24` about 34 minutes later. |
| How far ahead does T01 see? | How do we know how long the wind takes? | One join pairs each minute at `T01` with 61 later ones at `T24`. The best match is the travel time. |
| Energy lost | What do trips and old firmware cost? | Each reading is compared with the power curve of the turbines that did better. |
| What the turbines say | What happened, and when? | Each event is a JSON document, checked against a schema when it was written and taken apart in SQL. |

Every 20 minutes one turbine trips, turns red in the tiles and restarts ten minutes later. Its gearbox has been warming
for an hour by then. The turbine's own alarm comes at 95 °C, about six minutes before the trip. The table of the
gearboxes that fail next names it about 50 minutes before.

**The dashboard finds the rules of the farm.** [farm.mjs](farm.mjs) makes firmware 2.0 give 7 % more power below full
load, and makes the weather take 34.5 minutes from `T01` to `T24`. The dashboard is told neither number: both come out
of the readings, in plain SQL. The questions are not about wind, and they carry over to any system that leaves
timestamped records, a CI pipeline for one:

| The question | Here | In a CI pipeline |
|---|---|---|
| What is normal, and who has left it? | gearbox temperature at equal wind | a job's duration at equal size of change |
| What comes first, and how long before? | the wind at `T01`, then at `T24` | the queue grows, then builds time out |
| What did a change do, at equal conditions? | firmware 2.0 at equal wind | a new runner image on the same jobs |
| What did it cost? | energy not made | minutes waited |

This script asks Grafana for every panel, checks that the gain comes out between 6 and 8 % and the travel time at 34 or
35 minutes, and checks that new readings keep arriving:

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

All three have tripped in the last day.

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
