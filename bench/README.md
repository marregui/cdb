# The benchmarks of cdb's packages

This module measures one package of the engine at a time, so that a change that makes a package slower or hungrier is
seen in that package. It is for whoever changes one. cdb as a whole is measured by [the soak](../docs/soak.md) and by
`tools/bench`. No release holds this module.

## 1. Two kinds of figures

| | Counts | Times |
|---|---|---|
| What | writes of a file, forces, bytes of heap | nanoseconds per row or per block |
| Same on every machine | yes, but for the short-lived objects that compiled code leaves out: a limit on heap is set over what code not yet compiled takes | no |
| Held by | a test, `*CountsTest`, in every `./gradlew build` | `tools/perf/perf.py`, which runs two builds of the engine in turn and judges the ratio |
| When it is worse | the build fails | the run of [`perf.yml`](../.github/workflows/perf.yml) fails, unless a commit accepts it ([section 4](#4-accept-a-slowdown)) |

A force is counted and never timed: its time is the device's. A count that a test of the engine already holds is not
counted again here.

## 2. What is measured

### `internal.store.wal`

[The contract of the package](../engine/src/main/java/dev/marregui/cdb/internal/store/wal/CONTRACT.md#9-performance-and-threads)
holds the figures. The load is [`WalLoad`](src/main/java/dev/marregui/cdb/internal/store/wal/WalLoad.java), for the
benchmarks and the counts alike: readings in six columns, two of them texts. A log takes 10,000 rows a pass, and a
block in memory 1,000, so that it and its copy fit the cache of a core. A block holds the
readings of 64 devices. Every commit of a pass writes the same block again: with commits of one row, one row 10,000
times.

| Benchmark | The question | What is in the time | What is not |
|---|---|---|---|
| `WalBenchmark.write`, commits of 1 and of 1,000 rows | What does a row cost on its way into the log? | encoding, checksum, opening the file, one write, the space laid out | the force; the reset that empties the log before each pass |
| `WalBenchmark.scan`, the same commits | What does a row cost at a start? | reading, checksum, decoding into blocks, closing them | the cut of the space, done once before |
| `RowBlockBenchmark.fill` | What does it cost to set a row, value by value? | a new block, its six values a row, its close | making the strings |
| `RowBlockBenchmark.copyRange` | What does a row cost when a whole block is copied? | a new block, the copy, its close | |
| `RowBlockBenchmark.copyPicked` | And when rows are picked by number? | the same, every other row | |
| `BlockArenasBenchmark.alone` | What does a block pay for its memory? | join, one segment of 64 bytes, its return, leave | |
| `BlockArenasBenchmark.contended` | And when four threads ask at once? | the same, on four threads | |

[`WalCountsTest`](src/test/java/dev/marregui/cdb/internal/store/wal/WalCountsTest.java) counts the writes and forces of
a commit, the heap a commit takes, and the heap a copy takes.

Not measured: `append`, which is `write` and a force; `retract`, `reset` and `resetThrough`, whose time is their forces;
waiting for a force, whose time is the device's.

## 3. How a time is measured

1. Each benchmark runs in a JVM of its own: one second of warm-up, then five times 0.2 seconds.
   [`PackageBenchmark`](src/main/java/dev/marregui/cdb/bench/PackageBenchmark.java) says so for all of them.
2. The two engines run one after the other, five rounds, and take turns in starting. What slows the machine for a while
   slows both.
3. The ratio new/old is taken in each round. A benchmark is slower when the median ratio is over 1.10 and at most one
   round disagrees.
4. A slower one is run again, and is reported only when the second run agrees.
5. Files are written to memory: `/dev/shm`, or on macOS a RAM disk that the tool makes and removes. On a Mac's own disk
   the same code took from 78 to 284 ns a row.

A time of one machine is never compared with a time of another.

## 4. Accept a slowdown

A change may cost time for a good reason. Say so in the message of its commit, in a line of its own:

```
Slower: internal.store.wal.WalBenchmark.write 1.25 a second checksum per record
```

The line names the benchmark as the table of the run does, without its parameters, then the highest ratio that is fine,
then the reason. A second slowdown of the same benchmark is accepted on top of the first. A line without this form
accepts nothing. It holds for every comparison that has the commit between its two builds: the one of the change, and
each night's until the next release. When the line was forgotten, a later commit can bring it: the run of the change
stays red, the nights pass.

## 5. Run it

It needs Java 25 and Python 3.13, and takes about five minutes. Leave the machine alone meanwhile.

```sh
./gradlew :bench:benchFolder
python3 -I tools/perf/perf.py compare HEAD bench/build/perf/engine.jar
```

This compares the working tree with its last commit. Either side can be a commit or a jar of the engine.
`--only 'WalBenchmark.scan'` runs a part, and `--rounds 9` looks closer. To read one benchmark with JMH's own options,
such as its profilers:

```sh
java -cp 'bench/build/perf/engine.jar:bench/build/perf/lib/*' org.openjdk.jmh.Main WalBenchmark.scan -prof gc
```

## 6. Add a package

1. Put its benchmarks in the package they measure, under `src/main/java`, and let them extend `PackageBenchmark`.
2. Put the rows or values they use in one `<Package>Load` class, and use it in the counts too.
3. Read the tests of the package first, and count in `<Package>CountsTest` only what they do not.
4. Name every benchmark in the package's `CONTRACT.md`. `python3 -I tools/perf/perf.py names` checks that the two agree.
5. Add the package to the paths of `perf.yml`, and its table to section 2.
6. Compare a build with itself: nothing may be slower. Then slow the code down on purpose: it must be found.
