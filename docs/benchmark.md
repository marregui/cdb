# The benchmark: cdb beside QuestDB and DuckDB

![Median times of sixteen questions in the three databases on Linux: as released, no cdb answer comes before 40 ms; with TCP_NODELAY on, cdb's times fall among the others](images/bench-questions.svg)

## In one paragraph

This page is for you if you are choosing a database for measurements and want numbers before you try one. The same
data, questions and memory go to cdb 1.12.0, QuestDB 10.4.0 and DuckDB 2.0.1. A question's time counts only when all
three answer it alike. In short: cdb accepts durable single-row writes faster than the other two, starts faster and in
less memory than QuestDB, and is slower than both at loading files. QuestDB answers most questions first. On Linux,
cdb 1.12.0 also adds about 40 ms to every query on a kept HTTP connection; [§3](#3-the-40-ms-on-linux) says why and
how to turn it off. Every measure cdb loses is in the tables.

## 1. What is measured

One gateway's month: 10,000,000 readings of 1,000 sensors over 30 days, 1,000,000 events with a JSON document, and one
calibration of each sensor a day. The files are Parquet, one for each table and day, and every engine loads the same ones.

| | |
|---|---|
| Rounds | six for load and questions, four for stream and small writes, each on empty data; the engines take turns at going first |
| A question | asked for 2 s unmeasured, then five times; the round's number is the median of the five |
| A number below | the median of the rounds, with the smallest and largest in brackets; the best of a row is **bold** |
| Memory | 4 GB for each engine: cdb a Java heap of 3 GB, QuestDB a heap of 1 GB and 3 GB outside it, DuckDB its `memory_limit` |
| Machine | GitHub's Linux machine: 4 processors, 16 GB. The three runs met three processor types, so compare within a run only |

## 2. Linux, as released

AMD EPYC 7763. This is the first complete run.

### 2.1 Writes

cdb answers a write once it is on the disk. QuestDB does that when `cairo.commit.mode` is `sync`; its default answers
before. DuckDB is a library, so its one client is its own process and it has no stream.

| | cdb | QuestDB, sync | QuestDB | DuckDB |
|---|---|---|---|---|
| stream, rows a second | 495,258 (479,058–568,753) | 420,864 (376,045–429,810) | **674,711 (633,442–787,392)** | – |
| one client, rows a second | 2,052 (1,921–2,093) | 624 (608–628) | **6,472 (6,438–6,663)** | 985 (973–1,003) |
| one client, median ms | 0.453 (0.443–0.483) | 1.2 (1.19–1.26) | **0.141 (0.133–0.142)** | 0.972 (0.962–0.991) |
| one client, p99 ms | 1.27 (1.01–1.5) | 9.06 (8.66–10.3) | **0.411 (0.255–0.99)** | 1.97 (1.64–2.16) |
| 8 clients, rows a second | 8,301 (7,976–8,463) | 1,278 (1,244–1,286) | **17,260 (16,371–18,352)** | – |
| 8 clients, median ms | 0.875 (0.858–0.922) | 4.03 (3.98–4.6) | **0.285 (0.275–0.298)** | – |
| 8 clients, p99 ms | **2.9 (2.8–2.98)** | 35.8 (33.5–37.6) | 2.95 (2.89–3.21) | – |

`QuestDB, sync` and DuckDB make the same promise as cdb. Over the three Linux runs:

| Single rows a second | Times |
|---|---|
| cdb over QuestDB with sync, one client | 3.3 to 3.7 |
| cdb over QuestDB with sync, 8 clients | 6.5 to 10.1 |
| cdb over DuckDB, one client | 2.1 to 3.8 |
| QuestDB's default over cdb, one client | 3.2 to 8.2 |
| QuestDB's default over cdb, 8 clients | 2.1 to 5.2 |

### 2.2 Load

| | cdb | QuestDB, sync | QuestDB | DuckDB |
|---|---|---|---|---|
| load 10,000,000 readings, s | 13 (12.7–13.9) | 5.49 (5.29–5.65) | 4.28 (4.05–4.62) | **1.91 (1.89–1.94)** |
| load 1,000,000 JSON events, s | 2.91 (2.82–3.05) | 0.974 (0.916–1.05) | **0.646 (0.63–0.72)** | 0.735 (0.713–0.754) |
| load 30,000 calibrations in 30 statements, s | 1.43 (1.42–1.44) | 0.214 (0.201–0.288) | 0.146 (0.141–0.189) | **0.0538 (0.0511–0.0581)** |

### 2.3 Questions

Left, cdb as released. Right, the run of [§3](#3-the-40-ms-on-linux), on another machine.

| Question, ms | cdb, as released | QuestDB, as released | DuckDB, as released | cdb, TCP_NODELAY | QuestDB, TCP_NODELAY | DuckDB, TCP_NODELAY |
|---|---|---|---|---|---|---|
| `fleet`: count, average, minimum and maximum temperature of each gateway, all rows | 83.9 | 114 | **37.9** | 46.3 | 112 | **31.9** |
| `filter`: count the rows of one status above a vibration, all rows | 61 | **4.92** | 11.8 | 20 | **7.76** | 12.1 |
| `one-sensor`: count and average of one sensor over 30 days | 49 | **1.83** | 15.8 | 8.15 | **1.77** | 15.1 |
| `sensor-day`: one sensor's hourly average over one day | 42.9 | **0.542** | 2.29 | 1.17 | **0.472** | 2.27 |
| `dashboard`: 5-minute average and maximum of each gateway over one day | 50.2 | **10.7** | 11.4 | 9.1 | **8.69** | 10.1 |
| `month`: hourly average of everything over 30 days | 55.7 | **3.44** | 58 | 16.8 | **3.26** | 52.3 |
| `sensor-days`: highest vibration of each sensor on each day | 108 | **59.8** | 103 | 77.9 | **55.1** | 88 |
| `alarms`: the 10 sensors with the most readings above a limit | 60 | **7.62** | 19.2 | 18.4 | **7.98** | 17.8 |
| `newest`: the newest reading of every sensor | 42.2 | **1.65** | 49.3 | **1.15** | 1.39 | 42.6 |
| `percentile`: approximate 99th percentile of each gateway | **186** | 312 | 217 | **164** | 210 | 204 |
| `active`: sensors seen on each day | 121 | 80.9 | **76** | 75.4 | 70 | **62.1** |
| `calibrated`: average of each gateway, each reading corrected by the calibration in force at its time | 1,387 | **597** | 1,626 | 1,312 | **491** | 1,542 |
| `steps`: sum of the jumps between one reading and the next of each sensor, one day | 59.9 | **24.8** | 31.7 | 22.7 | **17.6** | 30.9 |
| `top`: the 100 hottest readings | 147 | 119 | **24.8** | 107 | 92.3 | **23.4** |
| `json-group`: events and summed level of each kind, read from the JSON document | 144 | 124 | **92.7** | 84 | 110 | **81.8** |
| `json-filter`: count the events with one nested code | 158 | **74.5** | 74.7 | 104 | 67.8 | **64.8** |

As released, cdb is faster than QuestDB on 2 of the 16 and faster than DuckDB on 4. With
`TCP_NODELAY` on it is faster than QuestDB on 4 and faster than DuckDB on 9.

### 2.4 Start, memory and disk

| | cdb | QuestDB | DuckDB |
|---|---|---|---|
| start to the first answer, s | 0.581 (0.553–0.617) | 2.62 (2.46–2.7) | **0.147 (0.144–0.153)** |
| memory after the start, MB | 98.8 (97.6–99.4) | 558 (556–560) | **86.2 (86.1–86.4)** |
| most memory while loading, MB | 582 (532–632) | 650 (635–663) | **334 (324–339)** |
| most memory while asking, MB | 1,333 (1,312–1,910) | **1,116 (1,112–1,119)** | 1,449 (1,417–1,555) |
| the same without mapped files, MB | 847 (825–1,424) | **536 (526–552)** | 1,384 (1,353–1,491) |
| disk, MB | 472 | 480 | **178** |

DuckDB's start and memory include the Python process it runs in.

## 3. The 40 ms on Linux

cdb 1.12.0 sends the head and the body of an HTTP answer separately, and does not ask the network to send the second
part at once. On a connection that stays open, Linux then holds it back for about 40 ms. A query on a new connection
does not wait, nor does one over the PostgreSQL wire, and neither do writes to `/write`, whose answers have no body.
One option of the Java command turns the wait off:

```sh
java -Dsun.net.httpserver.nodelay=true --enable-native-access=ALL-UNNAMED -jar cdb-1.12.0.jar
```

On one kept connection, `SELECT 1` takes 43 ms without it and 0.3 ms with it.

> **Learn: why a network waits.** Sending a postcard for every word is wasteful, so a sender with a little left to say
> waits until the last card is confirmed. The receiver is thrifty too: it confirms late, hoping to do it along with a
> reply. Each waits for the other, until the receiver's patience ends after 40 ms. `TCP_NODELAY` tells the sender not
> to wait.

## 4. A laptop, and ten times the data

Apple M2 Max, 12 processors, 32 GB, macOS; three rounds, with other programs open. macOS does not show the 40 ms. The
writes are left out: on macOS cdb makes the disk empty its own cache at every commit, and it is not known that the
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

## 5. What the numbers do not say

- cdb's author wrote this benchmark. Its code and [raw results](../tools/bench/results) are there to be checked.
- The questions are those of one gateway. There are no joins of large tables, no updates, and only one reader at a time.
- Each engine runs with its defaults, except its memory, QuestDB's telemetry and, where the table says so, its sync.
- QuestDB gets the join hint that made its `ASOF JOIN` fastest here, `asof_linear`. Without a hint a million rows took
  3.6 s instead of 0.05 s. Its percentile runs at two digits of precision, and the answers may differ by 1%.
- A server's time ends with the last byte of its JSON answer. DuckDB's ends when its rows are Python objects, inside
  its own process, with no network.
- The clients share the machine with the server. With eight clients they took 23.1% of the processors for QuestDB and
  11.8% for cdb, so QuestDB's small writes are a little understated.
- cdb and DuckDB keep the documents in their `JSON` type, QuestDB in a `VARCHAR`.
- Each file is loaded once into a server that has just started.
- On an Apple processor QuestDB does not use its fastest instructions. On Linux it does.
- Resident memory counts mapped files, which the system takes back when it needs the space.

## 6. Run it

```sh
tools/bench/bench.sh --rows 1000000 --rounds 1 --write-rounds 1
```

It needs Java 25, Python 3.13 and curl, downloads the three versions, checks their hashes and prints the table. The
data goes to `bench-work/` and the raw numbers to `bench.json`. Without options it runs the 10,000,000 rows of
[§2](#2-linux-as-released), which takes about 25 minutes on GitHub's machine.

## Where next

- [The soak](soak.md): cdb alone under a mixed load, and how to size a node
- [cdb, the user's guide](cdb.md)
- [cdb SQL](cdb-sql.md), for the questions' language
