# The benchmark: cdb beside QuestDB and DuckDB

![Median times of sixteen questions in cdb, QuestDB and DuckDB on two Linux machines, on a logarithmic scale](images/bench-questions.svg)

## In one paragraph

This page is for you if you are choosing a database for measurements and want numbers before you try one. The same
data, questions and memory go to cdb 1.13.0, QuestDB 10.4.0 and DuckDB 2.0.1. A question's time counts only when all
three answer it alike.

In short: cdb takes durable single-row writes faster than the other two, starts faster and in less memory than
QuestDB, and wins the `ASOF JOIN` and the top-100 question by a wide margin. QuestDB is ahead on most filters and
time buckets, DuckDB on whole-table scans of JSON, and both load files faster. Every measure cdb loses is in
the tables.

## 1. What is measured

One gateway's month: 10,000,000 readings of 1,000 sensors over 30 days, 1,000,000 events with a JSON document, and one
calibration of each sensor a day. The files are Parquet, one for each table and day, and every engine loads the same ones.

| | |
|---|---|
| Rounds | six for load and questions, four for stream and small writes, each on empty data; the engines take turns at going first |
| A question | asked for 2 s unmeasured, then five times; the round's number is the median of the five |
| A number below | the median of the rounds, with the smallest and largest in brackets; the best of a row is **bold** |
| Memory | 4 GB for each engine: cdb a Java heap of 3 GB, QuestDB a heap of 1 GB and 3 GB outside it, DuckDB its `memory_limit` |
| Machine | GitHub's Linux machine: 4 processors, 16 GB. The two runs met two machines, so compare within a run only |

## 2. On Linux

The first machine has an Intel Xeon 6973P-C, the second an AMD EPYC 7763 64-Core Processor.
The tables of writes, load and memory are the first machine's.

### 2.1 Writes

cdb answers a write once it is on the disk. QuestDB does that when `cairo.commit.mode` is `sync`; its default answers
before. DuckDB is a library, so its one client is its own process and it has no stream.

| | cdb | QuestDB, sync | QuestDB | DuckDB |
|---|---|---|---|---|
| stream, rows a second | 760,876 (588,447–776,870) | 287,919 (284,834–291,564) | **917,649 (789,944–1,095,298)** | – |
| one client, rows a second | 1,966 (1,882–2,021) | 682 (676–694) | **25,367 (4,605–27,014)** | 967 (957–981) |
| one client, median ms | 0.478 (0.469–0.485) | 1.31 (1.29–1.31) | **0.0313 (0.0274–0.0545)** | 1.01 (1.01–1.03) |
| one client, p99 ms | 0.995 (0.881–1.12) | 4.29 (3.78–4.67) | **0.137 (0.126–1.01)** | 1.22 (1.17–1.28) |
| 8 clients, rows a second | 9,284 (9,110–9,583) | 1,286 (1,282–1,291) | **55,766 (52,674–57,194)** | – |
| 8 clients, median ms | 0.821 (0.8–0.837) | 4.07 (3.99–4.24) | **0.0575 (0.0534–0.0643)** | – |
| 8 clients, p99 ms | 1.62 (1.34–1.86) | 31.3 (27.8–34.1) | **1.54 (1.46–1.67)** | – |

`QuestDB, sync` and DuckDB make the same promise as cdb. Over the two runs:

| Single rows a second | Times |
|---|---|
| cdb over QuestDB with sync, one client | 2.9 to 3.3 |
| cdb over QuestDB with sync, 8 clients | 6.4 to 7.2 |
| cdb over DuckDB, one client | 2.0 to 2.1 |
| QuestDB's default over cdb, one client | 3.0 to 12.9 |
| QuestDB's default over cdb, 8 clients | 2.0 to 6.0 |

### 2.2 Load

| | cdb | QuestDB, sync | QuestDB | DuckDB |
|---|---|---|---|---|
| load 10,000,000 readings, s | 8.53 (8.34–12.9) | 5.94 (5.72–6.79) | 2.71 (2.56–2.86) | **2.08 (1.92–2.38)** |
| load 1,000,000 JSON events, s | 1.82 (1.72–1.97) | 1.13 (1.11–1.28) | **0.426 (0.415–0.506)** | 0.86 (0.827–1.53) |
| load 30,000 calibrations in 30 statements, s | 0.16 (0.158–0.191) | 0.177 (0.166–0.186) | 0.105 (0.0943–0.225) | **0.0541 (0.0532–0.0553)** |

### 2.3 Questions

| Question, ms | cdb, first machine | QuestDB, first machine | DuckDB, first machine | cdb, second machine | QuestDB, second machine | DuckDB, second machine |
|---|---|---|---|---|---|---|
| `fleet`: count, average, minimum and maximum temperature of each gateway, all rows | 36.1 | 87.1 | **25.7** | 43.4 | 128 | **37.9** |
| `filter`: count the rows of one status above a vibration, all rows | 16.9 | **5.99** | 9.03 | 19.4 | **5.17** | 12 |
| `one-sensor`: count and average of one sensor over 30 days | 6.03 | **1.19** | 10 | 7.21 | **1.92** | 15.9 |
| `sensor-day`: one sensor's hourly average over one day | 0.79 | **0.416** | 1.74 | 0.933 | **0.574** | 2.21 |
| `dashboard`: 5-minute average and maximum of each gateway over one day | 7.08 | **5.94** | 7.37 | **8.9** | 10.4 | 11.2 |
| `month`: hourly average of everything over 30 days | 12.6 | **2.35** | 41.2 | 14.1 | **3.01** | 58.3 |
| `sensor-days`: highest vibration of each sensor on each day | 64.8 | **40.1** | 68.6 | 68.6 | **59** | 104 |
| `alarms`: the 10 sensors with the most readings above a limit | 15 | **7.48** | 12.3 | 19 | **8.25** | 19.4 |
| `newest`: the newest reading of every sensor | 0.912 | **0.799** | 32 | **1.3** | 1.48 | 49.5 |
| `percentile`: approximate 99th percentile of each gateway | 173 | 166 | **157** | **152** | 308 | 218 |
| `active`: sensors seen on each day | 55.2 | 56.6 | **46.1** | 79.6 | **74.3** | 76.5 |
| `calibrated`: average of each gateway, each reading corrected by the calibration in force at its time | **139** | 401 | 1,297 | **162** | 593 | 1,653 |
| `steps`: sum of the jumps between one reading and the next of each sensor, one day | 19.4 | **13** | 23.3 | 21.1 | **20.3** | 32.1 |
| `top`: the 100 hottest readings | **10.8** | 76.3 | 17 | **14.6** | 115 | 24.8 |
| `json-group`: events and summed level of each kind, read from the JSON document | 70.7 | 99.1 | **64.6** | 104 | 125 | **92.8** |
| `json-filter`: count the events with one nested code | 82 | 53 | **50.8** | 118 | 76.3 | **74.7** |

Of the 16, cdb is faster than QuestDB on 5 and 7, and faster than DuckDB on 9 and 11.

### 2.4 Start, memory and disk

| | cdb | QuestDB | DuckDB |
|---|---|---|---|
| start to the first answer, s | 0.396 (0.371–0.419) | 1.92 (1.86–1.99) | **0.108 (0.101–0.115)** |
| memory after the start, MB | 99.3 (98.7–99.9) | 558 (557–612) | **86.1 (85.9–86.2)** |
| most memory while loading, MB | 663 (610–704) | 639 (630–675) | **334 (326–342)** |
| most memory while asking, MB | 1,722 (1,660–1,793) | **1,122 (1,119–1,127)** | 1,542 (1,440–1,573) |
| the same without mapped files, MB | 1,236 (1,174–1,306) | **539 (536–561)** | 1,478 (1,376–1,509) |
| disk, MB | 472 | 480 | **178** |

DuckDB's start and memory include the Python process it runs in.

## 3. A laptop, and ten times the data

This section was measured with cdb 1.12.0, before the changes that make the numbers of §2.
Apple M2 Max, 12 processors, 32 GB, macOS; three rounds, with other programs open. The writes are left out: on macOS cdb makes the disk empty its own cache at every commit, and it is not known that the
others do.

| Question, ms | cdb, 10 million | QuestDB, 10 million | DuckDB, 10 million | cdb, 100 million | QuestDB, 100 million | DuckDB, 100 million |
|---|---|---|---|---|---|---|
| `fleet`: count, average, minimum and maximum temperature of each gateway, all rows | 9.28 | 16.1 | **7.71** | 83.6 | 131 | **65.7** |
| `filter`: count the rows of one status above a vibration, all rows | 5.46 | **2.09** | 2.6 | 111 | **15.4** | 23.6 |
| `one-sensor`: count and average of one sensor over 30 days | 3 | **1.23** | 3.01 | 54.6 | **8.22** | 30.1 |
| `sensor-day`: one sensor's hourly average over one day | 0.476 | **0.38** | 1.15 | 4.27 | **0.721** | 2.69 |
| `dashboard`: 5-minute average and maximum of each gateway over one day | 4.59 | **3.19** | 6.32 | 9.02 | **4.8** | 13.6 |
| `month`: hourly average of everything over 30 days | 4.93 | **1.96** | 15.7 | 46.2 | **11.5** | 148 |
| `sensor-days`: highest vibration of each sensor on each day | 24.1 | **12.7** | 26.5 | 120 | **42.4** | 179 |
| `alarms`: the 10 sensors with the most readings above a limit | 5.38 | **2.56** | 4.5 | 73.9 | **17** | 36.9 |
| `newest`: the newest reading of every sensor | **0.619** | 0.625 | 9.91 | 0.664 | **0.585** | 95.1 |
| `percentile`: approximate 99th percentile of each gateway | 65.4 | 195 | **46.9** | 679 | 1,857 | **465** |
| `active`: sensors seen on each day | 18.5 | 18.9 | **15.5** | 173 | 207 | **149** |
| `calibrated`: average of each gateway, each reading corrected by the calibration in force at its time | 991 | 515 | **346** | 9,331 | 5,593 | **5,377** |
| `steps`: sum of the jumps between one reading and the next of each sensor, one day | 10.9 | 14.6 | **9.16** | 86 | 142 | **54.9** |
| `top`: the 100 hottest readings | 27 | 38 | **6.99** | 251 | 304 | **34.5** |
| `json-group`: events and summed level of each kind, read from the JSON document | 21 | 102 | **20.3** | 182 | 536 | **148** |
| `json-filter`: count the events with one nested code | 23.7 | 31.1 | **15.9** | 204 | 547 | **119** |

| | cdb, 10 million | QuestDB, 10 million | DuckDB, 10 million | cdb, 100 million | QuestDB, 100 million | DuckDB, 100 million |
|---|---|---|---|---|---|---|
| load the readings, s | 9.29 | 2.14 | **1.06** | 77.5 | 18 | **2.69** |
| load the events, s | 1.19 | **0.376** | 0.471 | 8.87 | 2.75 | **1.92** |
| most memory while asking, MB | 1,556 | **1,286** | 1,607 | 6,911 | **5,166** | 5,230 |
| start to the first answer, s | 0.293 | 1.64 | **0.121** | 0.303 | 1.76 | **0.122** |
| disk, MB | 472 | 481 | **194** | 4,711 | 4,789 | **1,738** |

With ten times the rows, cdb's simple filter takes 20 times as long and QuestDB's 7 times.

## 4. What the numbers do not say

- cdb's author wrote this benchmark. Its code and [raw results](../tools/bench/results) are there to be checked.
- The questions are those of one gateway. There are no joins of large tables, no updates, and only one reader at a time.
- Each engine runs with its defaults, except its memory, QuestDB's telemetry and, where the table says so, its sync.
- QuestDB gets the join hint that made its `ASOF JOIN` fastest here, `asof_linear`. Without a hint a million rows took
  3.6 s instead of 0.05 s. Its percentile runs at two digits of precision, and the answers may differ by 1%.
- A server's time ends with the last byte of its JSON answer. DuckDB's ends when its rows are Python objects, inside
  its own process, with no network.
- The clients share the machine with the server. With eight clients they took 27.4% of the processors for QuestDB and
  8.21% for cdb, so QuestDB's small writes are a little understated.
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
