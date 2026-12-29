package dev.marregui.cdb;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/// Views read while their tables are written and while they are refreshed, by statements and in the background. Each
/// bucket holds at most one row of each table, and that row holds the number of the commit that wrote it: so a bucket
/// of an answer tells which commits it was made of, and must be what the query gave at some moment of the read.
class ViewInterleavingTest {

    /// The value of a bucket without a row.
    private static final long ABSENT = -1L;
    /// The buckets the writers change, an hour each, over the day partitions of two days: few, so that a bucket changes
    /// often while a read is under way.
    private static final int BUCKETS = 16;
    /// The refresher and the store each wait ten seconds at most for what still runs; the rest is for a loaded machine.
    private static final long CLOSE_BOUND_NANOS = TimeUnit.SECONDS.toNanos(30);
    /// The commits of each writer: some seconds, with thousands of reads beside them.
    private static final int COMMITS = 150;
    /// Failures shown of each reader.
    private static final int SHOWN = 3;
    private static final int READERS = 3;
    private static final Instant START = Instant.parse("2026-06-20T16:00:00Z");
    /// The threads of a run: a writer for each table, the readers, and the one that refreshes.
    private static final int THREADS = READERS + 3;
    /// The most a thread may take before the test calls it stuck.
    private static final long WAIT_SECONDS = 120;
    /// Operations each thread ends before the store is closed under them.
    private static final int WARM = 5;
    private static final List<String> VIEWS = List.of("sampled", "joined", "matched");

    @TempDir
    private Path root;

    /// Every bucket of every read, while both tables are written and the views refreshed, is what the query gave at a
    /// moment between the read's start and its end. Once all is still, each view gives the rows of its query.
    @ParameterizedTest
    @ValueSource(strings = {"REFRESH ON READ", "REFRESH ON COMMIT", "REFRESH EVERY 20T"})
    void readsUnderWritesAreOfSomeMoment(final String clause) throws Exception {
        final long seed = seed();
        try (final Cdb cdb = Cdb.open(root)) {
            final Load load = new Load(cdb, clause, new Random(seed));
            try (final ExecutorService threads = threads()) {
                final CountDownLatch writing = new CountDownLatch(2);
                final List<Future<List<String>>> running = load.start(threads, writing);
                final List<String> failures = new ArrayList<>();
                for (final Future<List<String>> future : running) {
                    failures.addAll(future.get(WAIT_SECONDS, TimeUnit.SECONDS));
                }
                assertThat(failures).as("seed=%d %s", seed, clause).isEmpty();
            }
            assertViewsAnswerTheirQueries(cdb, "seed=" + seed + ' ' + clause);
        }
    }

    /// The store closed while its tables are written and its views read and refreshed: the close ends within its bound,
    /// every thread is refused or done, and the store opens again with views that give the rows of their queries.
    @ParameterizedTest
    @ValueSource(strings = {"REFRESH ON READ", "REFRESH ON COMMIT", "REFRESH EVERY 20T"})
    void aCloseUnderLoadEndsAndLeavesTheViewsRight(final String clause) throws Exception {
        final long seed = seed();
        final Cdb cdb = Cdb.open(root);
        try (final ExecutorService threads = threads()) {
            final Load load = new Load(cdb, clause, new Random(seed));
            final List<Future<List<String>>> running;
            final long tookNanos;
            try {
                running = load.start(threads, new CountDownLatch(2));
                assertThat(load.warm.await(WAIT_SECONDS, TimeUnit.SECONDS)).as("every thread at work").isTrue();
                load.closing = true;
                final long startNanos = System.nanoTime();
                cdb.close();
                tookNanos = System.nanoTime() - startNanos;
            } finally {
                // a no-op after the close above; else the close the test did not reach, which ends the threads
                load.closing = true;
                cdb.close();
            }
            final List<String> failures = new ArrayList<>();
            for (final Future<List<String>> future : running) {
                failures.addAll(future.get(WAIT_SECONDS, TimeUnit.SECONDS));
            }
            assertThat(failures).as("seed=%d %s", seed, clause).isEmpty();
            assertThat(tookNanos).as("the close's nanoseconds").isLessThan(CLOSE_BOUND_NANOS);
        }
        try (final Cdb again = Cdb.open(root)) {
            assertViewsAnswerTheirQueries(again, "opened again, seed=" + seed + ' ' + clause);
        }
    }

    /// The check itself: a bucket's value of a commit before the read, or of one after it, is of no moment of the read.
    @Test
    void aValueOfNoMomentOfTheReadIsTold() {
        final Table table = new Table("t", new Random(1L));
        final int bucket = table.buckets[10];
        int next = 11;
        while (table.buckets[next] != bucket) {
            next++;
        }
        assertThat(table.held(bucket, table.values[10], 10, 10)).isTrue();
        assertThat(table.held(bucket, table.values[10], 10, next)).isTrue();
        assertThat(table.held(bucket, table.values[next], 10, next)).isTrue();
        assertThat(table.held(bucket, table.values[next], 10, next - 1)).isFalse();
        assertThat(table.held(bucket, table.values[10], next, next)).isFalse();
    }

    // as the writers left the tables, and again after a row in each, in the bucket after theirs
    private static void assertViewsAnswerTheirQueries(final Cdb cdb, final String what) {
        for (final String view : VIEWS) {
            // the join gives no row when the store was closed before the tables had a bucket in common
            assertThat(text(cdb.run("SELECT * FROM " + view))).as("%s: %s", what, view)
                    .isEqualTo(text(cdb.run("SELECT * FROM (" + query(view) + ") ORDER BY ts")));
        }
        cdb.run("INSERT INTO t VALUES (" + time(BUCKETS) + ", 'a', 1)");
        cdb.run("INSERT INTO u VALUES (" + time(BUCKETS) + ", 'a', 1)");
        for (final String view : VIEWS) {
            assertThat(text(cdb.run("SELECT * FROM " + view))).as("%s, a row later: %s", what, view).isNotEmpty()
                    .isEqualTo(text(cdb.run("SELECT * FROM (" + query(view) + ") ORDER BY ts")));
        }
    }

    private static String query(final String view) {
        return switch (view) {
            case "sampled" -> "SELECT ts, sum(qty) AS q FROM t SAMPLE BY 1h";
            case "joined" -> "SELECT x.b AS ts, x.q AS q, y.p AS p FROM (SELECT timestamp_floor('1h', ts) AS b,"
                    + " sum(qty) AS q FROM t GROUP BY b) x JOIN (SELECT timestamp_floor('1h', ts) AS b, sum(qty) AS p"
                    + " FROM u GROUP BY b) y ON x.b = y.b";
            default -> "SELECT timestamp_floor('1h', t.ts) AS ts, sum(t.qty) AS q, sum(u.qty) AS p FROM t ASOF JOIN u"
                    + " ON (sym) TOLERANCE 10s GROUP BY 1";
        };
    }

    private static long seed() {
        final long seed = Long.getLong("cdb.view.seed", System.nanoTime());
        System.out.println("ViewInterleavingTest seed=" + seed);
        return seed;
    }

    private static List<String> text(final CdbResult result) {
        final List<String> rows = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            final StringBuilder text = new StringBuilder();
            for (int column = 0; column < result.columnCount(); column++) {
                text.append(value(result, row, column)).append(' ');
            }
            rows.add(text.toString());
        }
        return rows;
    }

    private static ExecutorService threads() {
        return Executors.newFixedThreadPool(THREADS, Thread.ofPlatform().name("view-interleaving-test-", 0).daemon()
                .factory());
    }

    private static long value(final CdbResult result, final int row, final int column) {
        return result.isNull(row, column) ? ABSENT : result.getLong(row, column);
    }

    /// Two tables, three views of them, and the threads that write, read and refresh them.
    private static final class Load {

        private final Cdb cdb;
        // set before the store is closed: from then on a refused statement ends its thread
        private volatile boolean closing;
        private final Table left;
        private final Random random;
        private final Table right;
        private final CountDownLatch warm = new CountDownLatch(THREADS);

        private Load(final Cdb cdb, final String clause, final Random random) {
            this.cdb = cdb;
            this.random = random;
            left = new Table("t", random);
            right = new Table("u", random);
            for (final Table table : List.of(left, right)) {
                cdb.run("CREATE TABLE " + table.name + " (ts TIMESTAMP, sym SYMBOL, qty LONG) TIMESTAMP(ts)"
                        + " PARTITION BY DAY");
            }
            for (final String view : VIEWS) {
                cdb.run("CREATE MATERIALIZED VIEW " + view + ' ' + clause + " AS " + query(view));
            }
        }

        // every thread's failures; the readers and the refreshes go on until both writers have counted down
        private List<Future<List<String>>> start(final ExecutorService threads, final CountDownLatch writing) {
            final CyclicBarrier start = new CyclicBarrier(THREADS);
            final List<Future<List<String>>> running = new ArrayList<>();
            for (final Table table : List.of(left, right)) {
                running.add(threads.submit(begun(start, () -> {
                    try {
                        return write(table);
                    } finally {
                        writing.countDown();
                    }
                })));
            }
            for (int reader = 0; reader < READERS; reader++) {
                final Random own = new Random(random.nextLong());
                running.add(threads.submit(begun(start, () -> read(own, writing))));
            }
            final Random own = new Random(random.nextLong());
            running.add(threads.submit(begun(start, () -> refresh(own, writing))));
            return running;
        }

        private static Callable<List<String>> begun(final CyclicBarrier start, final Callable<List<String>> work) {
            return () -> {
                start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                return work.call();
            };
        }

        private List<String> write(final Table table) {
            for (int commit = 1; commit <= COMMITS; commit++) {
                table.started.set(commit);
                if (!runs(table.statements[commit])) {
                    return List.of();
                }
                table.committed.set(commit);
                warmed(commit);
            }
            return List.of();
        }

        private List<String> refresh(final Random own, final CountDownLatch writing) {
            int count = 0;
            while (writing.getCount() > 0 || count < WARM) {
                final String view = VIEWS.get(own.nextInt(VIEWS.size()));
                final int from = own.nextInt(BUCKETS);
                final boolean ran = runs("REFRESH MATERIALIZED VIEW " + view + switch (own.nextInt(3)) {
                    case 0 -> "";
                    case 1 -> " FULL";
                    default -> " RANGE " + time(from) + " TO " + time(from + own.nextInt(4));
                });
                if (!ran) {
                    return List.of();
                }
                warmed(++count);
            }
            return List.of();
        }

        private List<String> read(final Random own, final CountDownLatch writing) {
            final List<String> failures = new ArrayList<>();
            int count = 0;
            while ((writing.getCount() > 0 || count < WARM) && failures.size() < SHOWN) {
                final String view = VIEWS.get(own.nextInt(VIEWS.size()));
                final int from = own.nextInt(BUCKETS);
                final int to = own.nextBoolean() ? BUCKETS : from + 1 + own.nextInt(BUCKETS - from);
                final int first = to == BUCKETS ? 0 : from;
                final int[] low = {left.committed.get(), right.committed.get()};
                final CdbResult result;
                try {
                    result = cdb.run("SELECT * FROM " + view + (to == BUCKETS ? ""
                            : " WHERE ts >= " + time(from) + " AND ts < " + time(to)));
                } catch (final CdbException e) {
                    if (closing) {
                        return failures;
                    }
                    throw e;
                }
                final int[] high = {left.started.get(), right.started.get()};
                final String failure = wrong(view, result, first, to, low, high);
                if (failure != null) {
                    failures.add(failure);
                }
                warmed(++count);
            }
            return failures;
        }

        // null, or the first bucket of result that no moment of the read explains
        private String wrong(
                final String view,
                final CdbResult result,
                final int first,
                final int end,
                final int[] low,
                final int[] high
        ) {
            final long[] ofLeft = new long[BUCKETS];
            final long[] ofRight = new long[BUCKETS];
            Arrays.fill(ofLeft, ABSENT);
            Arrays.fill(ofRight, ABSENT);
            final boolean both = result.columnCount() > 2;
            int before = first - 1;
            for (int row = 0; row < result.rowCount(); row++) {
                final int bucket = Math.toIntExact((result.getLong(row, 0) - START.toEpochMilli() * 1_000L)
                        / 3_600_000_000L);
                if (bucket <= before || bucket >= end) {
                    return view + ": bucket " + bucket + " after " + before + " in " + text(result);
                }
                before = bucket;
                ofLeft[bucket] = value(result, row, 1);
                ofRight[bucket] = both ? value(result, row, 2) : ABSENT;
            }
            for (int bucket = first; bucket < end; bucket++) {
                final boolean row = ofLeft[bucket] != ABSENT;
                final boolean leftHeld = left.held(bucket, ofLeft[bucket], low[0], high[0]);
                final boolean rightHeld = !both || right.held(bucket, ofRight[bucket], low[1], high[1]);
                // the join has no row when either table has none; the ASOF join has one whenever the left table does
                final boolean explained = "joined".equals(view) && !row ? leftHeld || rightHeld
                        : leftHeld && (rightHeld || !row);
                if (!explained) {
                    return view + ": bucket " + bucket + " is " + ofLeft[bucket] + ", " + ofRight[bucket]
                            + " while t went from commit " + low[0] + " to " + high[0] + ' '
                            + left.states(bucket, low[0], high[0]) + " and u from " + low[1] + " to " + high[1] + ' '
                            + right.states(bucket, low[1], high[1]);
                }
            }
            return null;
        }

        // false when the store was closed under the statement
        private boolean runs(final String statement) {
            try {
                cdb.run(statement);
                return true;
            } catch (final CdbException e) {
                if (closing) {
                    return false;
                }
                throw e;
            }
        }

        private void warmed(final int count) {
            if (count == WARM) {
                warm.countDown();
            }
        }
    }

    /// A table and the commits one thread makes to it, known before the first: what each bucket holds after each.
    private static final class Table {

        private final int[] buckets = new int[COMMITS + 1];
        // the last commit answered, and the last one begun
        private final AtomicInteger committed = new AtomicInteger();
        private final String name;
        private final AtomicInteger started = new AtomicInteger();
        private final String[] statements = new String[COMMITS + 1];
        // what the commit left in its bucket: its number, or ABSENT
        private final long[] values = new long[COMMITS + 1];

        private Table(final String name, final Random random) {
            this.name = name;
            final boolean[] present = new boolean[BUCKETS];
            buckets[0] = -1;
            for (int commit = 1; commit <= COMMITS; commit++) {
                final int bucket = random.nextInt(BUCKETS);
                final String at = " WHERE ts = " + time(bucket);
                final String row = " VALUES (" + time(bucket) + ", 'a', " + commit + ')';
                final int kind = present[bucket] ? random.nextInt(4) : 3;
                statements[commit] = switch (kind) {
                    case 0 -> "DELETE FROM " + name + at;
                    case 1 -> "UPDATE " + name + " SET qty = " + commit + at;
                    case 2 -> "INSERT INTO " + name + " REPLACE WHERE ts >= " + time(bucket) + " AND ts < "
                            + time(bucket + 1) + row;
                    default -> present[bucket] ? "UPDATE " + name + " SET qty = " + commit + at
                            : "INSERT INTO " + name + row;
                };
                present[bucket] = kind != 0;
                buckets[commit] = bucket;
                values[commit] = kind == 0 ? ABSENT : commit;
            }
        }

        // whether the bucket had the value after one of the commits from low to high
        private boolean held(final int bucket, final long value, final int low, final int high) {
            return states(bucket, low, high).contains(value);
        }

        private List<Long> states(final int bucket, final int low, final int high) {
            final List<Long> states = new ArrayList<>();
            int commit = low;
            while (commit > 0 && buckets[commit] != bucket) {
                commit--;
            }
            states.add(commit == 0 ? ABSENT : values[commit]);
            for (commit = low + 1; commit <= high; commit++) {
                if (buckets[commit] == bucket) {
                    states.add(values[commit]);
                }
            }
            return states;
        }
    }

    private static String time(final int bucket) {
        return "'" + START.plusSeconds(3_600L * bucket) + "'";
    }
}
