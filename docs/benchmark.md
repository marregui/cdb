# The benchmark: cdb beside QuestDB and DuckDB

![Median times of sixteen questions in cdb, QuestDB and DuckDB on two Linux machines, on a logarithmic scale](images/bench-questions.svg)

## In one paragraph

This page is for you if you are choosing a database for measurements and want numbers before you try one. The same
data, questions and memory go to cdb 1.14.0, QuestDB 10.4.0 and DuckDB 2.0.1. A question's time counts only when all
three answer it alike.

In short: cdb takes durable single-row writes faster than the other two, and starts faster and in less memory than
QuestDB. On both Linux machines it is the first of the three on the percentile, the `ASOF JOIN`, the top-100 question,
the sensors seen on each day and the newest reading of each. QuestDB is ahead on filters and most time buckets, DuckDB
on two groupings of a whole table, and both load files faster. Every measure cdb loses is in the tables.

## 1. What is measured

One gateway's month: 10,000,000 readings of 1,000 sensors over 30 days, 1,000,000 events with a JSON document, and one
calibration of each sensor a day. The files are Parquet, one for each table and day, and every engine loads the same ones.

| | |
|---|---|
| Rounds | six for load and questions, four for stream and small writes, each on empty data; the engines take turns at going first |
| A question | asked for 2 s unmeasured, then five times; the round's number is the median of the five |
| A number below | the median of the rounds, with the smallest and largest in brackets; the best of a row is **bold** |
| Memory | 4 GB for each engine: cdb a Java heap of 3 GB, QuestDB a heap of 1 GB and 3 GB outside it, DuckDB its `memory_limit` |
| Machine | GitHub's Linux machine: 4 processors, 16 GB. The two runs met two machines of one type |

## 2. On Linux

Both machines have an AMD EPYC 9V74 80-Core Processor, of which they get 4 processors. The tables of writes, load and
memory are the first machine's.

### 2.1 Writes

cdb answers a write once it is on the disk. QuestDB does that when `cairo.commit.mode` is `sync`; its default answers
before. DuckDB is a library, so its one client is its own process and it has no stream.

| | cdb | QuestDB, sync | QuestDB | DuckDB |
|---|---|---|---|---|
| stream, rows a second | 630,651 (497,098–661,483) | 218,983 (191,493–253,450) | **788,820 (714,241–928,235)** | – |
| one client, rows a second | 2,160 (1,429–2,456) | 645 (519–710) | **10,791 (9,223–12,620)** | 1,017 (992–1,050) |
| one client, median ms | 0.345 (0.344–0.374) | 0.989 (0.964–0.998) | **0.0737 (0.0697–0.0844)** | 0.781 (0.766–0.785) |
| one client, p99 ms | 1.29 (1.14–3.8) | 15.9 (13.9–17.4) | **0.601 (0.156–0.999)** | 3.42 (1.55–5.74) |
| 8 clients, rows a second | 8,256 (5,755–9,959) | 1,175 (916–1,237) | **31,073 (29,580–31,546)** | – |
| 8 clients, median ms | 0.655 (0.638–0.665) | 5.39 (5.28–5.49) | **0.125 (0.12–0.136)** | – |
| 8 clients, p99 ms | 3.43 (1.96–5.31) | 41.8 (30.1–98) | **2.36 (1.94–2.57)** | – |

`QuestDB, sync` and DuckDB make the same promise as cdb. Over the two runs:

| Single rows a second | Times |
|---|---|
| cdb over QuestDB with sync, one client | 3.4 to 3.7 |
| cdb over QuestDB with sync, 8 clients | 7.0 to 7.6 |
| cdb over DuckDB, one client | 1.8 to 2.1 |
| QuestDB's default over cdb, one client | 5.0 to 7.7 |
| QuestDB's default over cdb, 8 clients | 3.8 to 4.2 |

### 2.2 Load

| | cdb | QuestDB, sync | QuestDB | DuckDB |
|---|---|---|---|---|
| load 10,000,000 readings, s | 10 (9.36–12.2) | 7.8 (6.65–9.16) | 3.21 (3.07–3.4) | **2.45 (2.32–3.13)** |
| load 1,000,000 JSON events, s | 2.04 (1.94–2.59) | 1.47 (1.28–2.17) | **0.518 (0.494–0.582)** | 1.09 (0.955–1.51) |
| load 30,000 calibrations in 30 statements, s | 0.224 (0.179–0.298) | 0.246 (0.213–0.982) | 0.138 (0.0875–0.182) | **0.0442 (0.0411–0.137)** |

### 2.3 Questions

| Question, ms | cdb, first machine | QuestDB, first machine | DuckDB, first machine | cdb, second machine | QuestDB, second machine | DuckDB, second machine |
|---|---|---|---|---|---|---|
| `fleet`: count, average, minimum and maximum temperature of each gateway, all rows | 36.4 | 92.4 | **27.5** | 36 | 100 | **27.4** |
| `filter`: count the rows of one status above a vibration, all rows | 15.7 | **5.64** | 10.7 | 15.8 | **5.63** | 10.8 |
| `one-sensor`: count and average of one sensor over 30 days | 4.33 | **1.64** | 13.5 | 4.56 | **1.59** | 13.6 |
| `sensor-day`: one sensor's hourly average over one day | 0.689 | **0.332** | 1.79 | 0.815 | **0.4** | 1.82 |
| `dashboard`: 5-minute average and maximum of each gateway over one day | **7.69** | 8.79 | 9.5 | **8.12** | 8.17 | 9.37 |
| `month`: hourly average of everything over 30 days | 9.39 | **3.08** | 45.7 | 9.7 | **3.36** | 45.7 |
| `sensor-days`: highest vibration of each sensor on each day | 64.9 | **46.1** | 78.1 | 62.4 | **46.8** | 78.1 |
| `alarms`: the 10 sensors with the most readings above a limit | 16 | **6.22** | 15.9 | 15.7 | **7.14** | 15.9 |
| `newest`: the newest reading of every sensor | **0.967** | 1.14 | 37.2 | **0.94** | 1.23 | 37 |
| `percentile`: approximate 99th percentile of each gateway | **83.7** | 214 | 179 | **87.2** | 222 | 180 |
| `active`: sensors seen on each day | **51** | 66.1 | 58.2 | **52.2** | 60.7 | 57.6 |
| `calibrated`: average of each gateway, each reading corrected by the calibration in force at its time | **132** | 435 | 1,302 | **132** | 439 | 1,293 |
| `steps`: sum of the jumps between one reading and the next of each sensor, one day | 17.5 | **16.5** | 25.4 | 17.7 | **17.1** | 25.5 |
| `top`: the 100 hottest readings | **11.7** | 87.6 | 19.8 | **12** | 95 | 19.8 |
| `json-group`: events and summed level of each kind, read from the JSON document | 75.6 | 88.3 | **67.9** | 75.1 | 85.5 | **68.1** |
| `json-filter`: count the events with one nested code | 52.9 | **50.5** | 55 | 53 | **51.3** | 55.7 |

Of the 16, cdb is faster than QuestDB on 8 and 8, and faster than DuckDB on 12 and 13.

### 2.4 Start, memory and disk

| | cdb | QuestDB | DuckDB |
|---|---|---|---|
| start to the first answer, s | 0.45 (0.41–0.505) | 2.09 (1.99–2.27) | **0.127 (0.121–0.136)** |
| memory after the start, MB | 98.7 (98.3–99.6) | 558 (557–561) | **86.1 (85.9–86.3)** |
| most memory while loading, MB | 590 (563–613) | 646 (632–653) | **333 (329–339)** |
| most memory while asking, MB | 2,107 (1,334–2,398) | **1,120 (1,117–1,121)** | 1,514 (1,473–1,741) |
| the same without mapped files, MB | 1,620 (847–1,911) | **537 (532–566)** | 1,450 (1,409–1,677) |
| disk, MB | 472 | 480 | **178** |

DuckDB's start and memory include the Python process it runs in.

## 3. A laptop, and ten times the data

Apple M2 Max, 12 processors, 32 GB, macOS; three rounds, with other programs open. The writes are left out: on macOS cdb
makes the disk empty its own cache at every commit, and it is not known that the others do.

| Question, ms | cdb, 10 million | QuestDB, 10 million | DuckDB, 10 million | cdb, 100 million | QuestDB, 100 million | DuckDB, 100 million |
|---|---|---|---|---|---|---|
| `fleet`: count, average, minimum and maximum temperature of each gateway, all rows | 8.47 | 14.7 | **8.39** | 73.4 | 120 | **62.7** |
| `filter`: count the rows of one status above a vibration, all rows | 4.13 | **1.98** | 2.46 | 35.1 | **14.7** | 22.4 |
| `one-sensor`: count and average of one sensor over 30 days | 1.85 | **1.21** | 3.16 | 15.3 | **8.29** | 28.8 |
| `sensor-day`: one sensor's hourly average over one day | **0.292** | 0.371 | 1.07 | 1.14 | **0.72** | 2.38 |
| `dashboard`: 5-minute average and maximum of each gateway over one day | 4.91 | **3.07** | 6.48 | 8.09 | **4.8** | 12.1 |
| `month`: hourly average of everything over 30 days | 2.42 | **1.78** | 15.5 | 18.1 | **10.4** | 134 |
| `sensor-days`: highest vibration of each sensor on each day | 24.3 | **13.1** | 27.2 | 104 | **45.6** | 164 |
| `alarms`: the 10 sensors with the most readings above a limit | 3.98 | **2.28** | 4.56 | 34.6 | **16.4** | 33.2 |
| `newest`: the newest reading of every sensor | 0.635 | **0.562** | 10.3 | 0.63 | **0.547** | 82.3 |
| `percentile`: approximate 99th percentile of each gateway | **18.7** | 192 | 47.3 | **206** | 1,785 | 433 |
| `active`: sensors seen on each day | **13.5** | 17 | 14.8 | **124** | 179 | 134 |
| `calibrated`: average of each gateway, each reading corrected by the calibration in force at its time | **44.6** | 509 | 325 | **427** | 5,481 | 4,927 |
| `steps`: sum of the jumps between one reading and the next of each sensor, one day | 9.65 | 14.2 | **8.85** | 81.8 | 153 | **51.6** |
| `top`: the 100 hottest readings | **3.32** | 34.4 | 6.62 | **30.1** | 262 | 31.7 |
| `json-group`: events and summed level of each kind, read from the JSON document | **16.6** | 61.6 | 19.8 | 153 | 523 | **137** |
| `json-filter`: count the events with one nested code | **13.1** | 29.6 | 15.5 | 113 | 542 | **112** |

| | cdb, 10 million | QuestDB, 10 million | DuckDB, 10 million | cdb, 100 million | QuestDB, 100 million | DuckDB, 100 million |
|---|---|---|---|---|---|---|
| load the readings, s | 7 | 2.17 | **1.06** | 50 | 18.9 | **2.5** |
| load the events, s | 1.24 | **0.393** | 0.464 | 7.1 | 2.96 | **1.91** |
| most memory while asking, MB | 1,636 | **1,299** | 1,622 | 7,066 | 5,518 | **5,058** |
| start to the first answer, s | 0.322 | 1.87 | **0.123** | 0.338 | 1.68 | **0.114** |
| disk, MB | 472 | 481 | **191** | 4,711 | 4,789 | **1,729** |

With ten times the rows, cdb's simple filter takes 8 times as long and QuestDB's 7 times.

## 4. What the numbers do not say

- cdb's author wrote this benchmark. Its code and [raw results](../tools/bench/results) are there to be checked.
- The questions are those of one gateway. There are no joins of large tables, no updates, and only one reader at a time.
- Each engine runs with its defaults, except its memory, QuestDB's telemetry and, where the table says so, its sync.
- QuestDB gets the join hint that made its `ASOF JOIN` fastest here, `asof_linear`. Without a hint a million rows took
  3.6 s instead of 0.05 s. Its percentile runs at two digits of precision, and the answers may differ by 1%.
- A server's time ends with the last byte of its JSON answer. DuckDB's ends when its rows are Python objects, inside
  its own process, with no network.
- The clients share the machine with the server. With eight clients they took 25.8% of the processors for QuestDB and
  8.83% for cdb, so QuestDB's small writes are a little understated.
- cdb and DuckDB keep the documents in their `JSON` type, QuestDB in a `VARCHAR`.
- Each file is loaded once into a server that has just started.
- On an Apple processor QuestDB does not use its fastest instructions. On Linux it does.
- Resident memory counts mapped files, which the system takes back when it needs the space.

## 5. Run it

```sh
tools/bench/bench.sh --rows 1000000 --rounds 1 --write-rounds 1
```

It needs Java 25, Python 3.13 and curl, downloads the three versions, checks their hashes and prints the table. The
data goes to `bench-work/` and the raw numbers to `bench.json`. Without options it runs the 10,000,000 rows of
[§2](#2-on-linux), which takes about 25 minutes on GitHub's machine.

## Where next

- [The soak](soak.md): cdb alone under a mixed load, and how to size a node
- [cdb, the user's guide](cdb.md)
- [cdb SQL](cdb-sql.md), for the questions' language
