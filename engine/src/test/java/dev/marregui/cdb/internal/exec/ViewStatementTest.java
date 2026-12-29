package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.micros;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.beforeTxnReplace;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The bounds of one `REFRESH` statement: how many ranges a commit replaces, how many buckets too large for the memory
/// budget it tries, and how often it plans again under a column that changes; which added column ends a view;
/// where a row written to one is refused; what `SHOW CREATE TABLE` answers for one; and what a `CREATE` holds while it
/// waits, and says of a file.
class ViewStatementTest {

    private static final long MINUTE_MICROS = 60_000_000L;
    // everything waited for takes milliseconds; this only bounds a refresh that hangs
    private static final long WAIT_SECONDS = 20L;

    @TempDir
    private Path root;

    /// A refresh of a hundred minutes with a clean minute between each two runs the query over 64 ranges: the 36
    /// nearest gaps are joined, so 36 clean minutes are computed again, and the view is as its query answers.
    @Test
    void aCommitReplacesAtMostSixtyFourRanges() {
        final String perMinute = "SELECT ts, sum(v) AS total FROM t SAMPLE BY 1m";
        try (final Db db = new Db(root)) {
            db.run("CREATE TABLE t (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO t SELECT timestamp_sequence('2026-11-10', " + MINUTE_MICROS + "), x"
                    + " FROM long_sequence(300)");
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + perMinute);
            db.run("REFRESH MATERIALIZED VIEW w");
            final long before = refreshedBuckets(db);
            TimeSpans everySecond = TimeSpans.NONE;
            for (int i = 0; i < 100; i++) {
                final long from = micros("2026-11-10T00:00:00Z") + 2L * i * MINUTE_MICROS;
                everySecond = everySecond.union(TimeSpans.of(from, from + MINUTE_MICROS - 1L));
            }

            db.refresh("w", everySecond, false);

            assertThat(refreshedBuckets(db) - before).isEqualTo(100L + 36L);
            assertThat(db.stored("w")).isEqualTo(db.query(perMinute));
        }
    }

    /// After eight buckets that do not fit the memory budget a refresh tries eight from another place and no other:
    /// sixteen queries for eighteen such days.
    @Test
    void aRefreshStopsAfterEightBucketsTooLarge() {
        try (final Db db = new Db(root)) {
            db.run("CREATE TABLE b (ts TIMESTAMP, id LONG, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            // eighteen days of 60,000 ids
            db.run("INSERT INTO b SELECT timestamp_sequence('2026-11-10', 1440000), x, 1 FROM long_sequence(1080000)");
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS SELECT ts, id, sum(v) AS total FROM b SAMPLE BY 1d");
            final QueryMemory.Budget small = new QueryMemory.Budget(2L << 20);
            final AtomicInteger plans = new AtomicInteger();

            assertThatThrownBy(() -> ScopedValue.where(ViewRunner.AFTER_PLAN, plans::incrementAndGet)
                    .call(() -> QueryMemory.scoped(small, () -> db.run("REFRESH MATERIALIZED VIEW w"))))
                    .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOverMemory()).isTrue());

            assertThat(plans).hasValue(16);
            assertThat(db.stored("w")).isEmpty();
        }
    }

    /// A column of the base renamed between a refresh's plan and its read has it planned again. The refresh holds the
    /// view's writer once before its first plan, so the first rename overtakes none: after eight in a row it still
    /// stores the view; one that finds a rename under each of eight plans gives up and says so.
    @ParameterizedTest
    @CsvSource({"2, true", "8, true", "9, false"})
    void aColumnThatChangesIsPlannedAgain(final int changes, final boolean stores) throws Exception {
        final String hourly = "SELECT ts, sum(v) AS total FROM t SAMPLE BY 1h";
        try (final Db db = new Db(root)) {
            db.run("CREATE TABLE t (ts TIMESTAMP, v LONG, c0 LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO t SELECT timestamp_sequence('2026-11-10', " + MINUTE_MICROS + "), x, x"
                    + " FROM long_sequence(300)");
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + hourly);
            // a refresh plans and then waits for the writer: each rename comes while another holds it, the next
            // holder in line before the refresh can plan again
            TableWriter held = db.store.writer("w", UpdateRunner.WAIT_MILLIS);
            final FutureTask<Long> refresh = new FutureTask<>(() -> db.refresh("w", TimeSpans.ALL, false));
            final Thread refresher = Thread.ofPlatform().name("view-statement-refresh").daemon().start(refresh);
            for (int i = 1; i <= changes; i++) {
                awaitInLine(refresher, refresh);
                final FutureTask<TableWriter> next = new FutureTask<>(
                        () -> db.store.writer("w", UpdateRunner.WAIT_MILLIS));
                if (i < changes) {
                    awaitInLine(Thread.ofPlatform().name("view-statement-writer").daemon().start(next), next);
                }
                db.run("ALTER TABLE t RENAME COLUMN c" + (i - 1) + " TO c" + i);
                held.close();
                if (i < changes) {
                    held = next.get(WAIT_SECONDS, TimeUnit.SECONDS);
                }
            }
            if (stores) {
                assertThat(refresh.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(5L);
                assertThat(db.stored("w")).isEqualTo(db.query(hourly));
            } else {
                assertThatThrownBy(() -> refresh.get(WAIT_SECONDS, TimeUnit.SECONDS)).cause()
                        .hasMessage("cannot refresh a materialized view while table definitions keep changing [view=w,"
                                + " attempts=8]");
                assertThat(db.stored("w")).isEmpty();
            }
        }
    }

    /// A column added to one base ends a view whose query names a column of the other by that name alone, as the name
    /// then means two columns; written with its table the name stays what it was, and so does the view.
    @ParameterizedTest
    @CsvSource(delimiter = ';', nullValues = "-", value = {
            "w; invalid; cannot resolve ambiguous column",
            "c.w; valid; -"
    })
    void anAddedColumnEndsAViewItMakesAmbiguous(final String column, final String state, final String why) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE c (ts TIMESTAMP, w LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO a VALUES ('2026-06-01T00:00:01Z', 1)");
            cdb.run("INSERT INTO c VALUES ('2026-06-01T00:00:00Z', 5)");
            cdb.run("CREATE MATERIALIZED VIEW v AS SELECT a.ts AS b, x, " + column + " AS w FROM a ASOF JOIN c"
                    + " TOLERANCE 10s");
            cdb.run("REFRESH MATERIALIZED VIEW v");

            cdb.run("ALTER TABLE a ADD COLUMN w LONG");

            final CdbResult listed = cdb.run("SELECT state, reason FROM materialized_views()");
            assertThat(listed.getText(0, 0)).isEqualTo(state);
            if (why == null) {
                assertThat(listed.getText(0, 1)).isNull();
            } else {
                assertThat(listed.getText(0, 1)).contains(why);
            }
            assertThat(cdb.run("SELECT w FROM v").getLong(0, 0)).isEqualTo(5L);
        }
    }

    /// A row for a view is refused as it is written, not at the flush, so the rows of other tables beside it are kept
    /// apart from it.
    @Test
    void aRowForAViewIsRefusedAsItIsWritten() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE MATERIALIZED VIEW w AS SELECT ts, sum(v) AS total FROM t SAMPLE BY 1h");
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("t").longColumn("v", 7L).at(MINUTE_MICROS);
                appender.table("w").longColumn("total", 9L);
                assertThatThrownBy(() -> appender.at(MINUTE_MICROS)).isInstanceOf(CdbException.class)
                        .hasMessage("refuse to write rows of a materialized view, its query gives them [view=w]");
                appender.flush();
            }
            assertThat(cdb.run("SELECT total FROM w").getLong(0, 0)).isEqualTo(7L);
        }
    }

    /// The statement of a view with a TTL carries it, as that of a table does.
    @Test
    void theStatementOfAViewCarriesItsTtl() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE MATERIALIZED VIEW d AS SELECT ts, sum(v) AS s FROM t SAMPLE BY 1d");
            cdb.run("ALTER TABLE t SET TTL 9 YEARS");
            cdb.run("ALTER TABLE d SET TTL 9 YEARS");

            assertThat(cdb.run("SHOW CREATE TABLE t").getText(0, 0)).contains("TTL 9 YEARS");
            assertThat(cdb.run("SHOW CREATE TABLE d").getText(0, 0)).contains("9 YEARS");
        }
    }

    /// While a view waits for a long commit to one of its tables, the others take rows and are read as before.
    @Test
    void aCreateThatWaitsHoldsNoOtherTable() throws Exception {
        final CountDownLatch written = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final AtomicReference<Throwable> refused = new AtomicReference<>();
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE TABLE z (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO z VALUES ('2026-11-10', 'a', 1)");
            final Thread updater = new Thread(() -> db.run("UPDATE z SET v = 2 WHERE k = 'a'"), "updater");
            final Thread creator = new Thread(() -> {
                try {
                    db.run("CREATE MATERIALIZED VIEW w FULL REFRESH PARTITION BY DAY AS SELECT t.ts, t.v FROM t"
                            + " JOIN z ON t.k = z.k");
                } catch (final Throwable e) {
                    refused.set(e);
                }
            }, "creator");
            beforeTxnReplace(db.store, () -> {
                if (Thread.currentThread() == updater) {
                    written.countDown();
                    await(go);
                }
            });
            updater.start();
            await(written);
            creator.start();
            awaitTrue(() -> creator.getState() == Thread.State.TIMED_WAITING);
            final long startNanos = System.nanoTime();
            try {
                db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
                assertThat(db.query("SELECT * FROM t")).hasSize(251);
            } finally {
                go.countDown();
                updater.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
                creator.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
            }
            final long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertThat(updater.isAlive() || creator.isAlive()).as("a statement still runs").isFalse();
            assertThat(refused.get()).isNull();
            // far under the 10 s a statement waits for a table it finds held
            assertThat(millis).isLessThan(2_000L);
            assertThat(db.store.def("w")).isNotNull();
        }
    }

    /// A view over a file is refused for what it is, wherever the file is in its query, and whether the database has a
    /// files folder or not.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "true | SELECT ts, v FROM read_csv('x.csv')",
            "false | SELECT ts, v FROM read_csv('x.csv')",
            "true | SELECT ts, v FROM read_csv('missing.csv')",
            "true | SELECT t.ts, t.v FROM t JOIN read_csv('x.csv') f ON t.v = f.v",
            "false | SELECT ts, sum(v) AS s FROM (SELECT ts, v FROM read_csv('x.csv')) SAMPLE BY 1h"
    })
    void aViewOverAFileIsRefusedAsOne(final boolean withFolder, final String query) throws IOException {
        final Path files = Files.createDirectory(root.resolve("files"));
        Files.writeString(files.resolve("x.csv"), "ts,v\n2026-11-10T00:00:00Z,1\n");
        final CdbOptions options = new CdbOptions(CdbOptions.DEFAULT.logForceMillis(),
                CdbOptions.DEFAULT.storageLimitBytes(), withFolder ? files : null);
        try (final Cdb cdb = Cdb.open(root.resolve("data"), options)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            for (final String mode : new String[] {"", "FULL REFRESH "}) {
                assertThatThrownBy(() -> cdb.run("CREATE MATERIALIZED VIEW w " + mode + "AS " + query))
                        .isInstanceOf(CdbException.class).hasMessage("cannot create a materialized view over table"
                                + " function read_csv: it does not tell when its rows change [view=w]");
            }
            assertThat(cdb.run("SELECT * FROM materialized_views()").rowCount()).isZero();
        }
    }

    // until thread, which runs task, waits for the writer of a table
    private static void awaitInLine(final Thread thread, final FutureTask<?> task) {
        final long startNanos = System.nanoTime();
        while (Arrays.stream(thread.getStackTrace()).noneMatch(f -> "leaseUnlessClosed".equals(f.getMethodName()))
                || thread.getState() != Thread.State.TIMED_WAITING) {
            assertThat(task.isDone()).as("ended before it waited").isFalse();
            assertThat(System.nanoTime() - startNanos).as("nanoseconds until it waits")
                    .isLessThan(TimeUnit.SECONDS.toNanos(WAIT_SECONDS));
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
        }
    }

    private static long refreshedBuckets(final Db db) {
        return db.status("w").samples().stream().mapToLong(Views.Sample::buckets).sum();
    }
}
