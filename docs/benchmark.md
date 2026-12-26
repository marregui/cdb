# The benchmark: cdb beside other databases

![Time of sixteen questions in each database, one line for each question and one dot for each database](images/bench-questions.svg)

This page is for you if you are choosing a database for measurements and want numbers first. Every database gets the
same data, the same questions, the same machine and the same memory. A question counts only when all of them give the
same answer.

**In short**

- **cdb is strongest** at saving single rows safely, at finding the newest reading of every sensor, and at joining each
  reading with the value in force at its time.
- **Another database is faster** at loading files, at simple filters and at most averages over time. The tables show
  each case.

**How to read the tables.** The best number of each row is **bold**. The last column says where cdb stands: `1st, 3.3×
ahead` means 3.3 times better than the next, `2nd, 3.0× behind` means the best one is 3 times better. Numbers less than
10% apart are called level.

## 1. Saving new rows

When a database says "saved", is the row on the disk? If the power fails a moment later, that decides whether the row is
still there.

| When it answers | After a power cut | In this benchmark |
|---|---|---|
| **after the row is on the disk** | every row it confirmed is there | every database runs this way |
| before, and writes to the disk a little later | the last confirmed rows can be lost | not measured |

cdb always waits for the disk. QuestDB does not by default: it leaves the moment to the operating system, which is much
faster and can lose the last rows in a power cut. Here it runs with `cairo.commit.mode=sync`, which makes it wait too.
Comparing cdb with QuestDB's default would compare two different promises.

<!-- numbers: writes -->
| Writing | cdb | QuestDB | DuckDB | cdb's place |
|---|--:|--:|--:|---|
| One client, one row at a time: rows a second | **2,160** | 645 | 1,017 | 1st, 2.1× ahead |
| Eight clients, one row at a time each: rows a second | **8,256** | 1,175 | – | 1st, 7.0× ahead |
| Four clients, 1,000 rows at a time: rows a second | **630,651** | 218,983 | – | 1st, 2.9× ahead |
| One client, a typical write: ms | **0.35** | 0.99 | 0.78 | 1st, 2.3× ahead |
| One client, the slowest write in 100: ms | **1.3** | 16 | 3.4 | 1st, 2.7× ahead |
<!-- end -->

The first three rows count rows a second, so more is better. The last two are waiting times, so less is better. DuckDB
is a library inside one program, so it has no numbers for several clients.

## 2. Loading files

One month of a gateway's data, in one file for each table and day. Less is better.

<!-- numbers: load -->
| Loading files | cdb | QuestDB | DuckDB | cdb's place |
|---|--:|--:|--:|---|
| Readings: s | 10.0 | 7.8 | **2.5** | 3rd, 4.1× behind |
| Events with a JSON document: s | 2.0 | 1.5 | **1.1** | 3rd, 1.9× behind |
| Calibrations, in small files: s | 0.22 | 0.25 | **0.044** | 2nd, 5.1× behind |
<!-- end -->

## 3. Asking questions

Ten million readings of 1,000 sensors over 30 days, and one million events. Times are in milliseconds, so less is better.

<!-- numbers: questions -->
| Question, in ms | cdb | QuestDB | DuckDB | cdb's place |
|---|--:|--:|--:|---|
| Count, average, lowest and highest of each gateway | 36 | 92 | **27** | 2nd, 1.3× behind |
| Count the rows that match two conditions | 16 | **5.6** | 11 | 3rd, 2.8× behind |
| Average of one sensor over 30 days | 4.3 | **1.6** | 14 | 2nd, 2.6× behind |
| Hourly average of one sensor over one day | 0.69 | **0.33** | 1.8 | 2nd, 2.1× behind |
| 5-minute averages of each gateway over one day | **7.7** | 8.8 | 9.5 | 1st, 1.1× ahead |
| Hourly average of all sensors over 30 days | 9.4 | **3.1** | 46 | 2nd, 3.1× behind |
| Highest value of each sensor on each day | 65 | **46** | 78 | 2nd, 1.4× behind |
| The 10 sensors most often above a limit | 16 | **6.2** | 16 | 3rd, 2.6× behind |
| The newest reading of every sensor | **0.97** | 1.1 | 37 | 1st, 1.2× ahead |
| The 99th percentile of each gateway | **84** | 214 | 179 | 1st, 2.1× ahead |
| How many sensors reported on each day | **51** | 66 | 58 | 1st, 1.1× ahead |
| Readings corrected by the calibration then in force | **132** | 435 | 1,302 | 1st, 3.3× ahead |
| Total change from one reading to the next, one day | 18 | **16** | 25 | level with the best |
| The 100 hottest readings | **12** | 88 | 20 | 1st, 1.7× ahead |
| Count and sum by a field inside JSON | 76 | 88 | **68** | 2nd, 1.1× behind |
| Count events by a nested field inside JSON | 53 | **51** | 55 | level with the best |
<!-- end -->

## 4. Start, memory and disk

Less is better.

<!-- numbers: resources -->
| Resource | cdb | QuestDB | DuckDB | cdb's place |
|---|--:|--:|--:|---|
| From start to the first answer: s | 0.45 | 2.1 | **0.13** | 2nd, 3.6× behind |
| Memory after the start: MB | 99 | 558 | **86** | 2nd, 1.1× behind |
| Most memory while loading: MB | 590 | 646 | **333** | 2nd, 1.8× behind |
| Most memory while answering: MB | 2,107 | **1,120** | 1,514 | 3rd, 1.9× behind |
| Disk space of the three tables: MB | 472 | 480 | **178** | 2nd, 2.6× behind |
<!-- end -->

The memory includes files the system keeps at hand and gives back when it needs the space. DuckDB's includes the Python
program it runs in.

## 5. How it was measured

| | |
|---|---|
| Machine | GitHub's Linux machine: 4 processors of an AMD EPYC 9V74, 16 GB of memory |
| Versions | cdb 1.14.0, QuestDB 10.4.0, DuckDB 2.0.1 |
| Memory given | 4 GB to each |
| One number | a question is asked for 2 seconds first, then five times. The number is the middle one of the five, and then of the rounds |
| Rounds | each starts with empty data, and the databases take turns at going first |

The raw numbers of every round, with a second machine of the same type and an Apple laptop with ten times the data, are
in [`tools/bench/results`](../tools/bench/results).

## 6. What to keep in mind

- cdb's author wrote this benchmark. The code and the raw numbers are there to be checked.
- The questions are those of one gateway. There are no joins of large tables, no updates, and only one reader at a time.
- Each database runs with its own defaults, apart from memory, QuestDB's telemetry and its `sync` setting.
- QuestDB gets the hint that makes its join on time fastest here, `asof_linear`. The 99th percentile is approximate in
  all of them, and the answers may differ by 1%.
- A server's time ends with the last byte of its answer. DuckDB answers inside its own program, with no network.
- cdb and DuckDB keep JSON documents in a type of their own, QuestDB keeps them as text.
- The clients run on the same machine as the server and take some of its processors.

## 7. Run it yourself

```sh
tools/bench/bench.sh --rows 1000000 --rounds 1 --write-rounds 1
```

It needs Java 25, Python 3.13 and curl. It downloads each version, checks it and prints the results; the raw numbers go
to `bench.json`. Without options it runs the full size. `tools/bench/page.py` writes the tables and the picture of this
page from that file.

## Where next

- [The soak](soak.md): cdb alone under a mixed load, and how to size a node
- [cdb, the user's guide](cdb.md)
- [cdb SQL](cdb-sql.md), for the questions' language
