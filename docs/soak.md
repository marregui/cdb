# The soak: one server under a mixed load

![A soak's timeline: events, readings and reports run from start to end; halfway one gateway is cut off and a backup runs, then late rows arrive, then the server is killed and starts again; at the end every row is checked](images/soak-run.svg)

## In one paragraph

This page is for the operator who has to choose a machine for cdb. A soak is a long run under a steady load. This one
puts on a single server what a small team produces: the events of coding agents, the readings of a hundred machines, a
dashboard that asks again and again, retention, a backup, a gateway that comes back with old rows, and a crash. It
fixes the server's heap and disk, measures how long every request takes, and at the end compares every row the server
holds with every row it was sent. Read [§4](#4-the-numbers) for the numbers, [§5](#5-size-a-node) for what they say
about your machine, and [§2](#2-run-it) to take your own.

## 1. What runs

Four tables, each partitioned by hour, with `TTL 48 HOURS` and a dedup key, so a row sent twice is kept once. The time
in the rows runs 60 times as fast as the clock: half an hour sees 30 hours of partitions come and as many expire. The
tables start with the two days before the run.

| Table | Who sends | Door | Requests | Rows per second |
|---|---|---|---|---|
| `tool_calls`, with a `JSON` column under a schema | 8 hosts | `/write` | 16 a second, 8 rows each | 128 |
| `turns`, with a `JSON` column under a schema | 8 hosts | `/ingest` | 8 a second, 4 rows each | 32 |
| `agent_runs`, with a `JSON` column under a schema | 8 hosts | `/ingest` | 1.6 a second, 2 rows each | 3.2 |
| `readings`: load and temperature | 4 gateways, 25 machines each | `/ingest` | 4 a second, 100 rows each | 400 |

At the same time, on the same tables:

| What | When |
|---|---|
| eight reports, six over HTTP and two over one PostgreSQL wire connection: the last hour, tokens per day, the newest call of each host, percentiles by tool, failures by exit code, failed calls with the machine's load (`ASOF JOIN`), load by gateway, the newest reading of each machine | each every 2 s |
| a heavy report over every reading the table holds | every 30 s |
| a document its schema refuses | every 10 s |
| one gateway is cut off and keeps its rows; once back, it sends them late in larger requests, every third request twice, beside its new ones | from 1/2 to 6/10 of the run |
| `BACKUP TO` | at 1/2 of the run |
| the server is killed as a crash would, and started again | at 7/10 of the run, or when the backup is over |

In a run of more than 80 minutes these moments come 40, 32 and 24 minutes before the end instead. A row lives for 48
minutes of the clock, so the rows sent around the kill are still there to be checked at the end.

> **Learn: the load that does not wait.** A shop with one till looks fast if you time only the customers at the till.
> When the till jams, the queue outside grows, and nobody times it. A test that sends its next request only after the
> last answer makes the same mistake: while the server stalls, it sends nothing, and the stall counts as one slow
> request. Here each request has a due time set in advance, and its clock starts then. A server that stalls for a
> second makes every request due in that second late, and each one shows in the numbers.

## 2. Run it

```sh
tools/soak/soak.sh cdb-1.12.0.jar 1800 7
```

The arguments are a runnable jar, the seconds to run (40 to 28,800, which is 8 hours) and a seed. The same seed and
duration send the same rows and leave the same rows and checksums. The command needs bash and Java 25: it starts a
server of its own on free ports of `127.0.0.1` and stops it at the end. It prints a table and writes the same as JSON.
Ctrl-C ends it and its server within seconds; on a busy disk the data may take longer to go, and the command then names
the process that is still removing it.

| Exit code | Meaning |
|---|---|
| 0 | every check passed |
| 1 | a check failed. The table and `result.json` name it and hold what was measured until then, also when the server did not start or a step ended early |
| 2 | the arguments are wrong; nothing ran |
| 3 | no check failed, but one is not proven: this machine was too slow for a run of this length. Its line says why; use a longer run |

| Option | Meaning | Default |
|---|---|---|
| `--heap-mib N` | the server's heap, `-Xmx` | 1024 |
| `--storage-mib N` | the server's `--storage-limit`, and the most its data folder may take | 512 |
| `--resident-mib N` | the most resident memory the server may take | 2048 |
| `--drift-floor-ms N` | a kind of request whose median in the last quarter is up to this passes the drift check: a few milliseconds that double are the machine's noise | 250 |
| `--out DIR` | where the run's folder goes | `build` |
| `--keep` | keep the data, the backup and the restored copy | they are deleted |
| `--break row`, `--break backup`, `--break restore` | spoil the run: leave out one row, remove a file from the backup, or empty the restored tables. The check must then fail | |

The run's folder, `soak/run.<id>` under `--out`, keeps `result.json`, the servers' logs and their garbage collection
logs.

## 3. What must hold

| Check | It fails when |
|---|---|
| rows | a row that was acknowledged is missing, is there twice or differs, by a count and a checksum per host and gateway |
| retention | a row older than the time to live is left |
| backup | `--restore` refuses it, or a row acknowledged before the backup began, and still within the time to live, is missing from the restored copy; an empty copy fails |
| heap | more than half of the heap is still in use after a collection |
| resident memory, data folder | the server passes its budget |
| kill | the server does not come back. Not proven when the backup outlasted the run: the kill then met no client |
| drift | one kind of write or report takes more than twice as long in the last quarter of the run as in the second, by its median, and more than `--drift-floor-ms`. The backup, the late rows and the kill fall between the two; when the backup ran into the last quarter, drift is not proven. In a run of more than 80 minutes the last quarter is the last 20 minutes. Refused documents and late rows are not compared |
| reads refused | more than 10 reports, and more than 2% of them, fail with `cannot read table, its logged commits are not applied yet`; or no report was asked. Not proven when the backup ran into the last quarter: the disk was then too slow for both |
| errors | any request fails that the run did not provoke, a report answers no rows, a table is suspended, or a log, of any of the servers or of the restore, holds a severe error or a thread that ended by an exception |

A disk that cannot keep up makes cdb refuse reads until the writes answered before them are applied. The soak counts
these reads apart from the other errors: the result gives their number, and the times of the reports leave them out.

Drift compares medians, because one stall of a shared disk decides a p99 and leaves the median where it was. The
p50 and p99 of both quarters are in `result.json` for each kind. A kind is compared only when both quarters hold at
least 30 of its requests, and the check's line names the kinds it left out. The reports need a run of 4 minutes for
that: a shorter one ends with exit code 3 at best. The heavy report comes twice a minute, and needs an hour.

## 4. The numbers

One run of 30 minutes, seed 20261224, every check passed:

| | |
|---|---|
| cdb | 1.12.0, the runnable jar, Temurin 25.0.5.1 |
| machine | a laptop: Apple M2 Max, 12 cores, 32 GB of memory, its own SSD, macOS |
| budgets | heap 1 GiB, storage limit 512 MiB, three query threads |
| load | 563 rows a second in 30 requests a second, all of them reached, and 4 reports a second |
| table size | 1.66 million rows, held steady by the TTL |
| other work on the machine | the client itself, and other programs: a load average of 5 to 10 |

Milliseconds from the moment a request was due to its whole answer:

| Request | Count | p50 | p99 | Maximum |
|---|---|---|---|---|
| write to `tool_calls` | 28,800 | 8 | 15 | 1,305 |
| write to `turns` | 14,400 | 10 | 15 | 1,346 |
| write to `agent_runs` | 2,880 | 8 | 13 | 1,113 |
| write to `readings` | 7,020 | 9 | 18 | 295 |
| late readings, 1,000 rows a request | 24 | 10 | 21 | 21 |
| report: the last hour of calls | 900 | 13 | 31 | 1,102 |
| report: tokens per day | 900 | 15 | 33 | 1,203 |
| report: the newest call of each host | 900 | 13 | 25 | 673 |
| report: percentiles by tool, 6 hours | 900 | 15 | 31 | 303 |
| report: failures by exit code, from the `JSON`, 24 hours | 900 | 7 | 21 | 256 |
| report: failed calls with the machine's load, `ASOF JOIN`, 6 hours | 900 | 70 | 110 | 289 |
| report over the wire: load by gateway, the last hour | 900 | 4 | 7 | 605 |
| report over the wire: the newest reading of each machine | 900 | 18 | 34 | 71 |
| the heavy report: percentiles of every reading by machine | 60 | 18 | 71 | 71 |

A write is answered when its rows are forced to the disk, so its time depends on the disk more than on the rows. A
request that comes due while the server is down is sent again until it is back, so the restart shows in the maxima.

| What | Peak or time |
|---|---|
| resident memory of the server | 1,136 MiB |
| heap still in use after a collection | 309 MiB |
| data folder | 136 MiB, of which up to 38 MiB temporary: the log not yet applied, and old partition versions |
| writes waiting to be applied | 1.0 s |
| `BACKUP TO`, under load | 2.7 s for 100 MiB |
| from starting the killed server to `/ready` | 0.8 s |
| attempts that failed because of the kill, a request sent again counted each time | 113 |
| late rows, and rows sent twice and kept once | 18,000 and 6,000 |
| documents refused by their schema, each on purpose | 180 |
| median of a kind of write, last quarter of the run against the second | 1.00 to 1.06 times |
| median of a kind of report, last quarter against the second | 1.07 to 1.30 times; the heavy one 28 ms after 15 ms |

Memory, the data folder and the waiting writes are sampled, every second or every five, so a shorter peak can be missed.
The second quarter and the last are measured on two processes, as the server was killed and started again between them.

## 5. Size a node

Start from your own rates and scale one figure at a time.

- **Disk.** Rows a second × seconds kept × bytes a row. These rows take 64 bytes each on average, three in ten of them
  with a JSON document. At the rate above, 30 days are 1.46 billion rows, or 93 GB. Add the largest partition, which a
  late row or a `DELETE` can write anew, and the room for a backup if it goes to the same disk. Set `--storage-limit`
  below the disk's size ([cdb §7.6](cdb.md#76-disk-space)).
- **Memory.** This load keeps 309 MiB of its 1 GiB heap in use. Resident memory was 1.1 GiB here, and up to 1.5 GiB in
  runs of two minutes: the heap, and beside it the column files the queries map. Give a container twice the heap.
  Reports that group by many distinct values hold their groups in the heap, and need more of it.
- **Writes.** The cost is per commit more than per row. A gateway that sends 100 rows in one request waited 9 ms, a
  host that sends 4 rows waited 10 ms. When writes are slow, send larger batches before you buy a larger machine.
- **Reports.** A report costs what it reads. The heavy report reads two days, 1.2 million rows, in 18 ms on three
  threads and the caller's. A `WHERE` on the time column keeps a dashboard's reports to the partitions they need
  ([cdb §5.4](cdb.md#54-what-a-query-touches)).
- **A disk that cannot keep up.** A read waits for the writes answered before it to be applied, and fails with `cannot
  read table, its logged commits are not applied yet [...]` once cdb has written nothing for 10 s. Before 1.17.0 it
  failed after 10 s in any case, and runs of two minutes on the same laptop, while other programs kept its disk busy,
  met this: the backup took 22 to 47 s instead of 3 s, and between two and eight of 484 reports failed, 1.7% at most. No
  row was lost. The soak lets 10 such reports pass, or 2% where that is more ([§3](#3-what-must-hold)). If your run
  meets it, give cdb a disk that is not shared; a dashboard can also ask again.
- **A restart.** The server is back in under a second, as it has little to replay: writes wait about a second to be
  applied. Clients must send again what was not answered; with a dedup key that is safe
  ([cdb §7.3](cdb.md#73-replace-a-row-instead-of-adding-one)).

What the numbers do not show:

- **The limit.** The load is fixed and far from what the machine can take. The run says that this rate is held, not
  how much more would be.
- **Your disk.** A laptop's SSD answers a force in its own time. A network volume can take many times longer, and every
  write waits for it.
- **A network.** The client runs on the same machine: no network is in the times, and the client takes part of the
  processors.
- **A large history.** Two days of rows fit in the machine's memory. Reports over months read from the disk.
- **A quiet machine.** Other programs ran at the same time. Take single maxima as examples, not as bounds.
- **Months.** Half an hour shows no slow growth over weeks. The rows' clock runs fast, the server's does not.

To see your own machine, run [§2](#2-run-it) on it, twice, and compare the two runs before you compare either with this
page.

## Where next

- [cdb](cdb.md): running the server, storage, durability and backup.
- [The harness's tables and reports](comando.md#3-keep-the-events-of-a-coding-harness), small enough to type in.
- [Wind farm example](../examples/analytics/README.md): a live dashboard on cdb.
- [Developing cdb](development.md): the other tests a release passes.
