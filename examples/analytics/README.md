# A live wind farm on cdb

![The wind farm dashboard in Grafana: output and wind over a day, 24 turbine tiles with one tripped in red, a temperature map of every gearbox, power curves of two firmware versions, the gearboxes that fail next, and a forecast of the next half hour](../../docs/images/wind-farm.png)

Twenty-four simulated turbines write to cdb once a second. One command starts the farm with a day of history, a little
over a million readings, and puts a Grafana dashboard on top of it. Every number and every chart is one SQL statement
over the PostgreSQL wire, the protocol that Grafana already speaks.

The farm is invented. It stands in no real place, and no machine was measured. That is the point of it: the rules it
runs by are known, so you can check what the SQL finds against them.

1. [Start it](#1-start-it)
2. [The farm](#2-the-farm): where the turbines stand, and what one turbine is
3. [What to look for](#3-what-to-look-for): the panels, and the rules they find
4. [How the simulation works](#4-how-the-simulation-works): the wind, the power, the faults
5. [What runs](#5-what-runs): the containers, the first start, a stop and a restart
6. [Change a rule](#6-change-a-rule), and see whether the dashboard notices
7. [Ask your own questions](#7-ask-your-own-questions)
8. [Stop it](#8-stop-it)

## 1. Start it

You need a clone of cdb, Docker with Compose, and Node.js 22 or later for the check in section 3. Run the commands from
this directory.

```sh
docker compose up --build --wait
```

The first run downloads images and builds cdb from your clone, so give it a few minutes; later starts take seconds. When
the command returns, open <http://127.0.0.1:3000/d/cdb-wind-farm?kiosk>. There is no login: both ports are open on your
machine only. The three containers use about 500 MB of memory. The day of history takes about 54 MB of disk at first, and
14 MB a minute later, when cdb has [compressed](../../docs/cdb.md#55-compressed-partitions) it.

## 2. The farm

![Twenty-four turbines in one line along the wind: the weather reaches T01 first and T24 34.5 minutes later, and every second turbine gets firmware 2.0](../../docs/images/farm-layout.svg)

The turbines stand in one line, `T01` to `T24`, and the wind always blows along it from `T01`. A change in the weather
reaches each turbine 1.5 minutes after the one before it, so it takes 34.5 minutes to cross the farm.

The simulation has no map: it knows the minutes, not the metres. The distances in the picture are what the wind covers
in that time at its average speed of 9 m/s, about 810 m from one turbine to the next and 18.6 km in all.
Real turbines of this size stand about that far apart. Real farms are seldom one long line: this one is, because it
makes the travelling wind easy to see.

All 24 turbines are the same machine:

| | |
|---|---|
| Full load, its most power | 4.2 MW, from a wind of 12.5 m/s on; the whole farm, 100.8 MW |
| Starts to give power | at 3 m/s |
| Speed of the rotor, the three blades | 4.5 to 12.5 turns a minute, and 0 when it stands still |
| Gearbox | 46 to 68 °C when healthy, warmer with more wind; the limit is 95 °C |
| Firmware, the software that steers it | 1.4 on all of them at first; the even ones, `T02` to `T24`, get 2.0 during the history |

A few words the page uses: a *power curve* says how much power a turbine gives at each wind speed. The *gearbox* sits
between the slow rotor and the generator, and it overheats when its cooling fails. A turbine *trips* when it stops
itself to protect the machine. Its *controller* is the computer in it that decides that, and reports it.

Firmware 2.0 stands for a better way to steer the blades: it gets more power out of the same wind. Only half of the farm
gets it, so that the other half shows what the same wind gives without it.

## 3. What to look for

| Panel | The question | How cdb answers it |
|---|---|---|
| Output and wind | What did the farm do all day? | [`SAMPLE BY`](../../docs/cdb-sql.md#101-sample-by-one-row-per-stretch-of-time) folds a million readings into one point per pixel. Drag over an hour to zoom in, and the buckets shrink. |
| Output and wind, from the view farm_minute | The same, from stored minutes | The last panel of the page. The [materialised view](../../docs/cdb-sql.md#114-materialised-views) `farm_minute` holds a row a minute, so the panel reads about 1,440 rows for a day and not a million. Its lines are those of the first panel. |
| Every turbine, now | Who is running? | Each tile is a turbine's power at this moment; red stands still. [`LATEST ON`](../../docs/cdb-sql.md#102-latest-on-the-newest-row-of-each-group) finds the newest reading of each. |
| Gearbox temperature of every turbine | Who is in trouble? | The weather crosses the farm in diagonal bands. A bright streak along one row is not weather: that gearbox overheats and trips. |
| Did the new firmware pay off? | Was the upgrade worth it? | Half of the turbines were upgraded, one by one. [`ASOF JOIN`](../../docs/cdb-sql.md#71-asof-join-the-state-at-each-rows-time) gives each reading the firmware its turbine ran at that moment. |
| Which gearbox fails next? | Who trips within the hour? | Each turbine is compared with what is normal at its wind, a median over a million readings. |
| T24, the next half hour | What will it give? | The wind that passes `T01` now reaches `T24` about 34 minutes later. What `T24` gave at that wind over the last 12 hours is the forecast. A wind that those hours did not have counts as the nearest one they had. |
| How far ahead does T01 see? | How do we know how long the wind takes? | One join pairs each minute at `T01` with 61 later ones at `T24`. A likeness of 1 is a perfect match, and the best one is the travel time. |
| Energy lost | What do trips and old firmware cost? | Each reading is compared with the power curve of the turbines that did better. |
| What the turbines say | What happened, and when? | Each event is a JSON document, checked against a schema when it was written and taken apart in SQL. |

### A gearbox that fails

![A gearbox warms for an hour before its turbine trips: cdb names it after about six minutes, the turbine raises its own alarm only about six minutes before the trip](../../docs/images/farm-fault.svg)

Every 20 minutes one turbine trips, turns red in the tiles and restarts ten minutes later. Its gearbox has been warming
for an hour by then. The turbine's own alarm, a warning from its controller, comes at 95 °C, about six minutes before
the trip. "Which gearbox fails next?" names it about 50 minutes before, because it asks another question: not "is it too
hot?", but "is it hotter than the others at this wind, and getting worse?"

So three gearboxes are on their way to a trip at almost any moment. Real turbines trip far less often. Here a day holds
72 trips, about three for each turbine, so that you see one soon after you open the page.

### The dashboard finds the rules of the farm

[farm.mjs](farm.mjs) makes firmware 2.0 give 7 % more power below full load, and makes the weather take 34.5 minutes
from `T01` to `T24`. "Gain from firmware 2.0" and "How far ahead does T01 see?" are told neither number: both come out
of the readings, in plain SQL. The forecast for `T24` then uses the 34 minutes. The questions are not about wind, and
they carry over to any system that leaves timestamped records, a CI pipeline for one:

| The question | Here | In a CI pipeline |
|---|---|---|
| What is normal, and who has left it? | gearbox temperature at equal wind | a job's duration at equal size of change |
| What comes first, and how long before? | the wind at `T01`, then at `T24` | the queue grows, then builds time out |
| What did a change do, at equal conditions? | firmware 2.0 at equal wind | a new runner image on the same jobs |
| What did it cost? | energy not made | minutes waited |

This script asks Grafana for every panel, checks that the gain comes out between 6 and 8 % and the travel time at 34 or
35 minutes, that the view gives the same output as the readings, and that new readings keep arriving:

```sh
node grafana-check.mjs http://127.0.0.1:3000
```

## 4. How the simulation works

![How farm.mjs makes one reading: the time and the turbine number give the wind, the firmware and the fault; the power curve and the temperature turn them into power, speed, temperature and vibration](../../docs/images/farm-reading.svg)

[farm.mjs](farm.mjs) is one file of about 230 lines, with no packages to install. Its heart is the function
`reading(t, i)`: give it a time and a turbine, and it returns that turbine's reading. It remembers nothing. The one
other thing it needs is when the farm was first started and with how much history, as the firmware upgrades are counted
from the middle of it.

| The rule | In `farm.mjs` | What it does |
|---|---|---|
| Weather | `wind` | Adds three waves around 9 m/s that repeat every 18 hours, 5 hours and 82 minutes. Turbine `i` gets them `i * 1.5` minutes late. |
| Gusts | `wind`, `noise` | Add up to about 0.9 m/s that is different at each turbine and each second. All in all the wind stays between 3 and 15 m/s. |
| Power | `reading` | Grows with the cube of the wind from 3 to 12.5 m/s, then stays at full load. At 6 m/s that is about 410 kW, at 9 m/s 1,530 kW. |
| Scatter | `reading`, `noise` | Moves the power by up to 1.5 % each second, never above 4,200 kW, as no two moments of a real turbine are quite alike. |
| Firmware | `upgradedAt` | Multiplies the power by 1.07 from the turbine's upgrade on, but never above 4,200 kW. |
| Faults | `failing`, `fault` | Pick a turbine every 20 minutes, in an order that takes all 24 before it starts over. A number called `heat` goes from 0 to 1 in an hour; then the turbine stands still for ten minutes and `heat` goes back to 0. |
| Temperature | `reading` | 46 °C, up to 20 °C more with the wind, and with the heat up to 98 °C whatever the wind. |
| Vibration | `reading` | A level without a unit: about 1 to 2 when healthy, about 5 to 6 just before a trip. |
| Events | `events` | Compares two readings in a row, and reports a gearbox that reaches 95 °C, a trip, a restart and an upgrade. |

`noise` looks random and is not: it turns two whole numbers into a number from 0 to 1, always the same one. So nothing
in the farm depends on chance. Two farms give the same readings for the same moment, except for the firmware, whose
upgrades are counted from the first start.

**What it leaves out.** The wind never turns, and its strength does not change how fast the weather travels. A turbine
does not take wind away from the one behind it. There is no night, no season and no storm that stops the farm, and only
the gearbox ever fails.

## 5. What runs

![Three containers: the farm writes 24 rows a second to cdb over HTTP, Grafana asks cdb in SQL over the PostgreSQL wire, and your browser shows the dashboard](../../docs/images/farm-run.svg)

[compose.yml](compose.yml) starts three containers. `cdb` makes its secrets on its first start and keeps them beside its
tables, in the volume `data`. The farm reads the one that may write, Grafana the one that may only read.

![What farm.mjs writes on its first start: 24 hours of readings, twelve firmware upgrades, a trip every twenty minutes and their events, then live rows every second](../../docs/images/farm-history.svg)

The farm's container runs `node /farm.mjs http://cdb:9000 /data/auth/secret`, and the script goes through these steps:

1. **Wait for cdb.** It asks `SELECT 1` twice a second, for a minute at most.
2. **Create the tables** `farm`, `readings`, `firmware` and `events`, unless they are there. `farm` gets one row: when
   the farm was first started, and with how many hours of history.
3. **Look for a history.** The rows of `firmware` are written last, so if there is one, the history is complete and the
   script goes to step 5.
4. **Write the history:** 24 hours of readings, one every 2 seconds from each turbine, through `POST /ingest`. Then come
   the events and the firmware. If an earlier start was cut short, this one writes the history again. Nothing is stored
   twice: the tables are made with
   [`DEDUP UPSERT KEYS(ts, turbine)`](../../docs/cdb-sql.md#111-create-table), so a row replaces the one with the same
   time and turbine.
5. **Make the view** `farm_minute`, unless it is there. cdb fills it from the history in the background, and refreshes
   it after each write.
6. **Say that it is ready.** Compose waits for this before it starts Grafana.
7. **Go on live**, a few seconds after the history ends. Each second it writes one reading of each turbine, and an event
   when something happened. It logs a second that cdb did not take, and goes on with the next.

The view is one statement:

```sql
CREATE MATERIALIZED VIEW IF NOT EXISTS farm_minute REFRESH ON COMMIT PARTITION BY DAY AS
SELECT ts, sum(power_kw) AS power_sum, sum(wind) AS wind_sum, count() AS readings
FROM readings SAMPLE BY 1m
```

It stores sums and a count, not averages. An average of averages is wrong when the minutes hold different numbers of
readings, as they do here: 720 in the history, 1,440 live. `sum(power_sum) / sum(readings)` is exact for any stretch.

The script prints one line when the history is written:

```sh
docker compose logs farm
```

```text
farm-1  | {"history":1036800,"hours":24,"seconds":4.4}
```

**Stop and restart.** `docker compose stop` keeps the data, and `docker compose start` carries on. The time in between
stays empty, and the farm is where it would have been: the weather has moved on, and the next trip comes at :00, :20 or
:40 of the hour, UTC, as before. A first start that was cut short and is started again later leaves such a gap too,
between its history and the live rows.

**Less history, or more.** `FARM_HOURS=6 docker compose up --build --wait` starts with six hours instead of 24; 48 is
the most. A farm keeps the hours it was first started with, so to change them, stop it as in section 8 first. `readings`
keeps three days and drops older hours by itself. `farm_minute` keeps its minutes when the readings under them are gone,
until a reading is written into one of those hours again.

**Without Docker.** The script needs only Node.js and a cdb that runs with its secrets on:
`node farm.mjs <cdb-url> <secret-file>`. It writes until you stop it with Ctrl-C. Give it a cdb of its
own: it refuses one that has other `readings` or `events`.

## 6. Change a rule

The best way to trust the dashboard is to change the farm and not tell it. Stop the farm as in section 8, change two
numbers in `farm.mjs`, and start it again as in section 1. The new farm's whole history is made with the new rules, so
there is nothing to wait for:

| Rule | Change | The dashboard then says |
|---|---|---|
| Firmware 2.0 gives 15 % more | in `reading`, `1.07` to `1.15` | "Gain from firmware 2.0" shows about 15 % |
| The weather crosses the farm in 23 minutes | in `wind`, `i * 1.5` to `i * 1` | "How far ahead does T01 see?" has its top at 23 minutes |

The check of section 3 now fails, as it should: it knows the rules the farm is made with. The forecast for `T24` is off
too, as its SQL still looks 34 minutes ahead. `git checkout farm.mjs` brings the old rules back.

## 7. Ask your own questions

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

Every turbine trips about three times a day, so all three have been past the limit.

| Table | One row is | Columns |
|---|---|---|
| `readings` | one turbine at one moment | `ts`, `turbine`, `wind` (m/s), `rpm`, `power_kw`, `gearbox_c`, `vibration` |
| `farm_minute` | one minute of the whole farm, a view of `readings` | `ts`, `power_sum` (kW), `wind_sum` (m/s), `readings` (how many) |
| `farm` | the farm's first start, one row in all | `ts`, `hours` (of history) |
| `firmware` | a turbine's firmware from `ts` on | `ts`, `turbine`, `version` |
| `events` | something a turbine reported | `ts`, `turbine`, `doc` (JSON) |

## 8. Stop it

```sh
docker compose down --volumes --rmi local
```

This removes the containers, the data and the image built from your clone.

## The files

| File | What it does |
|---|---|
| [compose.yml](compose.yml) | the three containers of section 5; cdb is built from the [Dockerfile](../../Dockerfile) |
| [farm.mjs](farm.mjs) | the simulation of section 4 |
| [grafana/](grafana) | the data source and the dashboard |
| [grafana-check.mjs](grafana-check.mjs) | the check of section 3 |
| [smoke.sh](smoke.sh) | runs the commands of this page in order; CI runs it for every change |
