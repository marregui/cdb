# The benchmark: cdb beside other databases

![How the benchmark works: one month of a gateway's data goes into six databases, each alone on the same machine; the same tests run on each, and an answer counts only when all agree](images/bench-setup.svg)

## In one paragraph

This page is for you if you are choosing a database for measurements and want numbers before you try one. cdb is
measured beside QuestDB, DuckDB, TimescaleDB, InfluxDB and SQLite, with the same data, questions, machine and memory. A
question counts only when every database that can be asked it gives the same answer. The picture shows the whole setup;
[§1](#1-what-the-numbers-say) says what came out.

## 1. What the numbers say

**cdb is the steadiest at questions. It is third at saving single rows, at loading readings and at disk space.**

- **Questions: cdb has no slow one.** Its slowest of the sixteen takes 0.15 seconds. The slowest takes 0.6 seconds in
  QuestDB, 1.6 in DuckDB, 4.6 in InfluxDB, 11 in SQLite and 24 in TimescaleDB. cdb is first or level with the first in
  11 of the 16. Its widest lead, 3.9 times, is in matching each reading with the calibration then in force.
- **Where cdb loses a question.** For one sensor alone, TimescaleDB, SQLite and QuestDB are faster, up to 6 times, though
  cdb needs 6 ms or less. QuestDB is 2 to 3 times faster at counting rows that match a condition, and at hourly averages of
  all sensors.
- **Saving one row at a time: cdb is not the fastest.** With one client, SQLite saves 3.6 times as many rows a second
  and TimescaleDB 1.8 times as many. cdb saves twice as many as DuckDB and over three times as many as QuestDB. With
  eight clients, TimescaleDB is 1.4 times ahead of cdb, and cdb is 6 times ahead of QuestDB.
- **Saving 1,000 rows at a time:** cdb and TimescaleDB are level, at over 550,000 rows a second.
- **Loading files:** DuckDB loads the readings 5 times faster than cdb, and QuestDB nearly twice as fast. TimescaleDB,
  InfluxDB and SQLite take longer than cdb for the readings and the events.
- **Disk space:** TimescaleDB needs about a quarter of cdb's space, and DuckDB less than half.

What that means for a choice:

| If this matters most | Look first at |
|---|---|
| Many kinds of questions over measurements, and saved rows that survive a power cut | cdb |
| Files analysed inside your own program | DuckDB |
| One program that saves single rows and looks up one sensor at a time | SQLite |
| Many clients that save single rows, or little disk space | TimescaleDB |
| Counts by a condition and averages over time, with rows saved in batches | QuestDB |

InfluxDB 3 Core is not in this list. It is the quickest to start, but it was the slowest or second slowest in 10 of the 14
questions it could be asked, and its saving could not be compared.

The second machine, with another processor, gives the same picture with some close calls changed. There cdb is first or
level in 9 of the 16 questions, and 1.3 times ahead of TimescaleDB at saving 1,000 rows at a time. TimescaleDB's largest
lead, on the average of one sensor over 30 days, grows from 6 to 10 times.

> **Learn: reading the tables.** The best number of each row is **bold**. The last column says where cdb stands: `1st,
> 3.3× ahead` means 3.3 times better than the next, and `2nd, 3.0× behind` means the best one is 3 times better.
> Numbers less than 10% apart are called level, as most questions differ by up to that much from round to round. The
> shortest ones differ by more. A dash means the database could not take part, and the text beside the table says why.

## 2. Saving new rows

When a database says "saved", is the row on the disk? If the power fails a moment later, that decides whether the row is
still there.

| When it answers | After a power cut | Who |
|---|---|---|
| **after the row is on the disk** | every row it confirmed is there | cdb, DuckDB, TimescaleDB and SQLite here; QuestDB when told to |
| before that | the last confirmed rows can be lost | QuestDB as it comes, InfluxDB 3 Core |

Only databases that wait for the disk are compared, as an answer that promises less is easier to give fast.

- **QuestDB** runs with `cairo.commit.mode=sync`. By default it hands the row to the operating system, which writes it
  to the disk a little later. That is much faster, and a power cut in between loses rows it had confirmed.
- **InfluxDB 3 Core** has no such setting, so it is left out of this table. It gathers rows for up to a second, writes a
  file and answers, without asking the system to put that file on the disk.
- **SQLite** runs with `synchronous=FULL`, and the others as they come.

<!-- numbers: writes -->
| Writing | cdb | QuestDB | DuckDB | TimescaleDB | InfluxDB | SQLite | cdb's place |
|---|--:|--:|--:|--:|--:|--:|---|
| One client, one row at a time: rows a second | 2,093 | 604 | 993 | 3,686 | – | **7,455** | 3rd, 3.6× behind |
| Eight clients, one row at a time each: rows a second | 8,248 | 1,278 | – | **11,748** | – | – | 2nd, 1.4× behind |
| Four clients, 1,000 rows at a time: rows a second | 555,377 | 446,524 | – | **566,298** | – | – | level with the best |
| One client, a typical write: ms | 0.45 | 1.3 | 0.97 | 0.26 | – | **0.12** | 3rd, 3.8× behind |
| One client, the slowest write in 100: ms | 1.2 | 8.3 | 1.8 | 0.41 | – | **0.31** | 3rd, 3.7× behind |
<!-- end -->

The first three rows count rows a second, so more is better. The last two are waiting times, so less is better. DuckDB
and SQLite are libraries inside one program: nothing travels between a client and a server, and there are no several
clients to measure.

## 3. Loading files

The whole month: 10,000,000 readings, 1,000,000 events and 30,000 calibrations, in one file for each table and day. Less
is better.

<!-- numbers: load -->
| Loading files | cdb | QuestDB | DuckDB | TimescaleDB | InfluxDB | SQLite | cdb's place |
|---|--:|--:|--:|--:|--:|--:|---|
| Readings: s | 9.5 | 5.4 | **1.9** | 40 | 114 | 26 | 3rd, 5.0× behind |
| Events with a JSON document: s | 1.8 | 1.0 | **0.73** | 5.4 | 8.2 | 5.3 | 3rd, 2.4× behind |
| Calibrations, in small files: s | 0.26 | 0.23 | **0.05** | 0.16 | 3.9 | 2.2 | 4th, 5.2× behind |
<!-- end -->

cdb, QuestDB and DuckDB read Parquet files themselves. TimescaleDB reads the same rows as CSV, and its time includes
turning them into its column store. InfluxDB reads no files, so eight clients send it the rows. SQLite gets them from a
small program, and its time includes building two indexes.

## 4. Asking questions

![Time of each question in each database: one line for each question, one dot for each database, further left is faster](images/bench-questions.svg)

The same numbers as a table, in milliseconds. Less is better. Where one dot covers another, the table has both.

<!-- numbers: questions -->
| Question, in ms | cdb | QuestDB | DuckDB | TimescaleDB | InfluxDB | SQLite | cdb's place |
|---|--:|--:|--:|--:|--:|--:|---|
| Count, average, lowest and highest of each gateway | 41 | 130 | **38** | 171 | 499 | 7,972 | level with the best |
| Count the rows that match two conditions | 20 | **6.4** | 12 | 115 | 1,494 | 425 | 3rd, 3.1× behind |
| Average of one sensor over 30 days | 6.0 | 1.9 | 16 | **0.93** | 998 | 5.6 | 4th, 6.4× behind |
| Hourly average of one sensor over one day | 0.92 | 0.56 | 2.3 | 0.37 | 65 | **0.21** | 4th, 4.5× behind |
| 5-minute averages of each gateway over one day | **8.8** | 11 | 11 | 42 | 49 | 195 | 1st, 1.2× ahead |
| Hourly average of all sensors over 30 days | 7.0 | **3.6** | 58 | 341 | 473 | 2,759 | 2nd, 2.0× behind |
| Highest value of each sensor on each day | 70 | **64** | 104 | 676 | 690 | 6,856 | level with the best |
| The 10 sensors most often above a limit | 18 | **7.9** | 20 | 87 | 841 | 5,040 | 2nd, 2.3× behind |
| The newest reading of every sensor | **1.3** | 1.6 | 49 | 1,042 | 1,458 | 6,482 | 1st, 1.3× ahead |
| The 99th percentile of each gateway | **92** | 292 | 218 | 1,204 | 624 | 7,844 | 1st, 2.4× ahead |
| How many sensors reported on each day | **71** | 92 | 76 | 4,201 | 579 | 3,450 | level with the best |
| Readings corrected by the calibration then in force | **152** | 588 | 1,644 | 23,757 | 4,600 | 11,097 | 1st, 3.9× ahead |
| Total change from one reading to the next, one day | 23 | **21** | 32 | 148 | 89 | 352 | level with the best |
| The 100 hottest readings | **15** | 116 | 25 | 546 | 1,811 | 627 | 1st, 1.7× ahead |
| Count and sum by a field inside JSON | **95** | 126 | 95 | 188 | – | 894 | level with the best |
| Count events by a nested field inside JSON | **70** | 80 | 78 | 117 | – | 125 | 1st, 1.1× ahead |
<!-- end -->

InfluxDB 3 Core has no functions that read JSON, so it cannot be asked the last two. QuestDB, DuckDB and cdb have a join
made for "the calibration then in force". The others are asked with a longer statement that gives the same answer.

## 5. Start, memory and disk

Less is better.

<!-- numbers: resources -->
| Resource | cdb | QuestDB | DuckDB | TimescaleDB | InfluxDB | SQLite | cdb's place |
|---|--:|--:|--:|--:|--:|--:|---|
| From start to the first answer: s | 0.58 | 2.5 | 0.15 | 0.26 | **0.12** | 0.22 | 5th, 4.9× behind |
| Memory after the start: MB | 98 | 558 | 86 | **66** | 134 | 204 | 3rd, 1.5× behind |
| Most memory while loading: MB | 585 | 655 | **332** | 995 | 3,086 | 1,267 | 2nd, 1.8× behind |
| Most memory while answering: MB | 1,235 | 1,117 | 1,431 | **481** | 3,773 | 1,373 | 3rd, 2.6× behind |
| Disk space of the three tables: MB | 472 | 480 | 178 | **125** | 751 | 955 | 3rd, 3.8× behind |
<!-- end -->

The memory includes files the system keeps at hand and gives back when it needs the space. DuckDB's and SQLite's include
the Python program they run in. TimescaleDB runs in a container, so its start includes creating one. InfluxDB's disk
space includes its log.

## 6. How it was measured

| | |
|---|---|
| Machines | two of GitHub's Linux machines, each with 4 processors and 16 GB of memory: an AMD EPYC 7763 and an Intel Xeon Platinum 8573C |
| Versions | cdb 1.14.0, QuestDB 10.4.0, DuckDB 2.0.1, TimescaleDB 2.32.3 on PostgreSQL 18.7, InfluxDB 3 Core 3.12.4, SQLite 3.55.0 |
| Memory given | 4 GB to each |
| One number | a question is asked for 2 seconds first, then five times. The number is the middle one of the five, and then of the rounds |
| Rounds | three, each on empty data and in another order. Six would give every database every place in the order |

The tables and the picture hold the numbers of the AMD machine. The raw numbers of every round of both are in [`tools/bench/results`](../tools/bench/results).

## 7. What to keep in mind

- cdb's author wrote this benchmark. The code and the raw numbers are there to be checked.
- The questions are those of one gateway. There are no joins of large tables, no updates, and only one reader at a time.
- Each database runs with its own defaults, apart from its memory and processors, the disk settings of
  [§2](#2-saving-new-rows), QuestDB's telemetry, and InfluxDB's limit on the files a question may read. As it comes,
  InfluxDB 3 Core refuses questions about more than some three days.
- TimescaleDB keeps readings and events in its column store, and SQLite has indexes on the sensor and on the time.
- QuestDB gets the hint that makes its join on time fastest here, `asof_linear`. The 99th percentile is exact in
  SQLite and approximate in the others, and the answers may differ by 1%.
- A server's time ends with the last byte of its answer. DuckDB and SQLite answer inside their own program, with no
  network.
- QuestDB and InfluxDB keep JSON documents as text, the others in a type or form of their own.
- The clients run on the same machine as the server and take some of its processors.

## 8. Run it yourself

```sh
tools/bench/bench.sh --rows 1000000 --rounds 1 --write-rounds 1
```

It needs Java 25, Python 3.13, curl and Docker, on Linux x86-64 or an Apple processor. It downloads each version, checks
it and prints the results. The raw numbers go to `bench.json`, and `tools/bench/page.py` writes the tables and the
picture of this page from that file. Without options it runs the full size.

## Where next

- [The soak](soak.md): cdb alone under a mixed load, and how to size a node
- [cdb, the user's guide](cdb.md)
- [cdb SQL](cdb-sql.md), for the questions' language
