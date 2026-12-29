package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.micros;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.beforeTxnReplace;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.buckets;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.settles;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.threads;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The refresher's thread from its start to its close, and what arrives while it refreshes, each phase reached by a
/// latch.
class ViewRefresherLifecycleTest {

    private static final String ON_COMMIT = " REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY;
    // the 10 s the store waits for a writer, the refresher's 2 s part of them, and time for the close's own work
    private static final long STUCK_CLOSE_MILLIS = 11_500L;

    @TempDir
    private Path root;

    /// A refresher closed before its thread runs refreshes nothing, and leaves no thread.
    @Test
    void closedBeforeItsStart() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w" + ON_COMMIT);
            final ViewRefresher refresher = new ViewRefresher(db.store, "test");
            refresher.close();
            refresher.start();
            awaitTrue(() -> threads("cdb-view-refresher-test") == 0L);
            assertThat(db.stored("w")).isEmpty();
            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
            assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(HOURLY));
            refresher.close();
        }
    }

    /// A close between a refresh's write and its `cleared` waits for both; the reopened store agrees.
    @Test
    void closedBetweenTheWriteAndTheMark() {
        final CountDownLatch written = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final List<String> want;
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w" + ON_COMMIT);
            final ViewRefresher refresher = new ViewRefresher(db.store, "test");
            StoreFiles.recorder = new SilentRecorder() {

                @Override
                public void moved(final Path from, final Path to) {
                    if (to.equals(root.resolve("w").resolve("_txn")) && written.getCount() > 0L) {
                        written.countDown();
                        await(go);
                    }
                }
            };
            try {
                refresher.start();
                await(written);
                final Thread closer = new Thread(refresher::close, "closer");
                closer.start();
                awaitTrue(() -> closer.getState() == Thread.State.TIMED_WAITING);
                go.countDown();
                awaitTrue(() -> !closer.isAlive());
            } finally {
                StoreFiles.recorder = null;
            }
            assertThat(threads("cdb-view-refresher-test")).isZero();
            want = db.query(HOURLY);
            assertThat(db.stored("w")).isNotEmpty();
            assertThat(db.query("SELECT * FROM w")).isEqualTo(want);
        }
        try (final Db db = new Db(root)) {
            assertThat(db.query("SELECT * FROM w")).isEqualTo(want);
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(want);
        }
    }

    /// A signal after the close, for a view there or gone, does nothing and starts nothing.
    @Test
    void aSignalAfterTheClose() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w" + ON_COMMIT);
            final ViewRefresher refresher = new ViewRefresher(db.store, "test");
            refresher.start();
            awaitTrue(() -> db.dirty("w").isEmpty());
            refresher.close();
            refresher.dirty("w");
            refresher.dirty("gone");
            refresher.requested("w", TimeSpans.ALL);
            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
            assertThat(threads("cdb-view-refresher-test")).isZero();
            assertThat(db.dirty("w").isEmpty()).isFalse();
            assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// A request and a mark of a view that is dropped and made again with another query store the new one's.
    @Test
    void aSignalOfAViewMadeAgain() {
        final String daily = HOURLY.replace("1h", "1d").replace("sum(v)", "max(v)");
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w" + ON_COMMIT);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.start();
                for (int i = 0; i < 20; i++) {
                    final String query = i % 2 == 0 ? daily : HOURLY;
                    db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', " + i + ')');
                    db.store.views().request("w", TimeSpans.ALL);
                    db.run("DROP MATERIALIZED VIEW w");
                    db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS " + query);
                    assertThat(threads("cdb-view-refresher-test")).as("refreshers in round " + i).isOne();
                    awaitTrue(() -> db.dirty("w").isEmpty());
                    assertThat(db.stored("w")).isEqualTo(db.query(query));
                }
            }
        }
    }

    /// A close that a stuck refresh outlasts ends within the store's bound for one writer, the refresher's wait part of
    /// it; an open is refused until the refresh ends, and has one refresher then.
    @Test
    void openedAgainAfterAFailedClose() {
        final Path folder = root.resolve("again");
        final CountDownLatch stuck = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final AtomicReference<Thread> refresher = new AtomicReference<>();
        final Cdb first = Cdb.open(folder);
        first.run("CREATE TABLE t (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        first.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1)");
        StoreFiles.recorder = new SilentRecorder() {

            @Override
            public void created(final Path path) {
                if (path.startsWith(folder.resolve("w"))
                        && Thread.currentThread().getName().equals("cdb-view-refresher-again")) {
                    refresher.set(Thread.currentThread());
                    stuck.countDown();
                    await(go);
                }
            }
        };
        try {
            first.run("CREATE MATERIALIZED VIEW w" + ON_COMMIT);
            await(stuck);
            final long startNanos = System.nanoTime();
            try {
                first.close();
            } catch (final RuntimeException _) {
                // it may say what outlasted it: the open below is what is asked here
            }
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)).isLessThan(STUCK_CLOSE_MILLIS);
            assertThatThrownBy(() -> Cdb.open(folder).close()).isInstanceOf(RuntimeException.class);
        } finally {
            go.countDown();
            StoreFiles.recorder = null;
        }
        awaitTrue(() -> !refresher.get().isAlive());
        first.close();
        try (final Cdb second = Cdb.open(folder)) {
            assertThat(threads("cdb-view-refresher-again")).isOne();
            assertThat(second.run("SELECT * FROM w").rowCount()).isOne();
        }
        assertThat(threads("cdb-view-refresher-again")).isZero();
    }

    /// A close with refreshes queued ends the one that runs, starts no other, and loses none.
    @Test
    void closedWithRefreshesQueued() {
        final List<String> names = List.of("w1", "w2", "w3");
        final CountDownLatch looked = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final AtomicLong looks = new AtomicLong();
        try (final Db db = new Db(root)) {
            db.createBase();
            names.forEach(name -> db.run("CREATE MATERIALIZED VIEW " + name + ON_COMMIT));
            final ViewRefresher refresher = new ViewRefresher(db.store, "test");
            refresher.clockMicros = () -> {
                looks.incrementAndGet();
                looked.countDown();
                await(go);
                return Db.NOW_MICROS;
            };
            refresher.start();
            await(looked);
            final Thread closer = new Thread(refresher::close, "closer");
            closer.start();
            awaitTrue(() -> closer.getState() == Thread.State.TIMED_WAITING);
            go.countDown();
            awaitTrue(() -> !closer.isAlive());
            assertThat(threads("cdb-view-refresher-test")).isZero();
            assertThat(looks.get()).isOne();
            names.forEach(name -> assertThat(db.dirty(name).isEmpty()).isFalse());
        }
        try (final Db db = new Db(root); final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
            refresher.start();
            names.forEach(name -> awaitTrue(() -> db.dirty(name).isEmpty()));
            names.forEach(name -> assertThat(db.stored(name)).isEqualTo(db.query(HOURLY)));
        }
    }

    /// `ON CLOSE` over a clock set back a day and forward again, and over a reopen: late rows are stored once the
    /// clock is back, a bucket once each time it changes, and the thread does not spin.
    @Test
    void onCloseWithAClockSetBack() {
        final AtomicLong clock = new AtomicLong(micros("2026-11-11T03:05:00Z"));
        final AtomicLong looks = new AtomicLong();
        final String until = HOURLY.replace("FROM t", "FROM t WHERE ts < '2026-11-11T03'");
        final String tenth = "2026-11-10T00:30:00Z";
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON CLOSE DELAY 5m PARTITION BY DAY AS " + HOURLY);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.clockMicros = () -> {
                    looks.incrementAndGet();
                    return clock.get();
                };
                refresher.start();
                awaitTrue(() -> db.stored("w").equals(db.query(until)));
                clock.set(micros("2026-11-09T03:05:00Z"));
                db.run("INSERT INTO t VALUES ('" + tenth + "', 'a', 1000)");
                final long before = buckets(db);
                assertThat(settles(() -> db.stored("w").equals(db.query(until)))).isFalse();
                assertThat(buckets(db)).isEqualTo(before);
                clock.set(micros("2026-11-11T03:05:00Z"));
                awaitTrue(() -> db.stored("w").equals(db.query(until)));
                awaitTrue(() -> buckets(db) > before);
                assertThat(buckets(db) - before).isOne();
            }
        }
        assertThat(looks.get()).isLessThan(100L);
        try (final Db db = new Db(root)) {
            db.run("INSERT INTO t VALUES ('" + tenth + "', 'a', 2000)");
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.clockMicros = clock::get;
                refresher.start();
                awaitTrue(() -> db.stored("w").equals(db.query(until)));
                awaitTrue(() -> buckets(db) > 0L);
                assertThat(buckets(db)).isOne();
            }
        }
    }

    /// `EVERY` under a refresh longer than its interval: the next starts an interval after it ends, not at once.
    @Test
    void everyWithASlowRefresh() {
        final AtomicLong slowNanos = new AtomicLong();
        final AtomicLong nextNanos = new AtomicLong();
        final CountDownLatch looked = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH EVERY 1s PARTITION BY DAY AS " + HOURLY);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.clockMicros = () -> {
                    if (looked.getCount() > 0L) {
                        looked.countDown();
                        await(go);
                        slowNanos.set(System.nanoTime());
                    } else {
                        nextNanos.compareAndSet(0L, System.nanoTime());
                    }
                    return Db.NOW_MICROS;
                };
                refresher.start();
                await(looked);
                final long startNanos = System.nanoTime();
                awaitTrue(() -> System.nanoTime() - startNanos > TimeUnit.MILLISECONDS.toNanos(2_500L));
                go.countDown();
                awaitTrue(() -> db.dirty("w").isEmpty());
                db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
                awaitTrue(() -> db.dirty("w").isEmpty());
                assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
            }
        }
        final long gapMillis = TimeUnit.NANOSECONDS.toMillis(nextNanos.get() - slowNanos.get());
        assertThat(gapMillis).isBetween(1_000L, 3_000L);
    }

    /// A drop of the view, a new policy, a truncate and a column drop, each arriving between two parts' commits.
    @ParameterizedTest
    @ValueSource(strings = {"DROP MATERIALIZED VIEW w", "ALTER MATERIALIZED VIEW w SET REFRESH ON READ",
            "TRUNCATE TABLE t", "ALTER TABLE t DROP COLUMN v", "ALTER TABLE t DROP PARTITION LIST '2026-11-10'"})
    void aStatementDuringARefresh(final String sql) throws Exception {
        final CountDownLatch written = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w" + ON_COMMIT);
            db.run("CREATE MATERIALIZED VIEW other" + ON_COMMIT.replace("sum(v)", "count(k)"));
            beforeTxnReplace(db.store, () -> {
                if (Thread.currentThread().getName().equals("cdb-view-refresher-test") && written.getCount() > 0L
                        && !db.dirty("w").isEmpty()) {
                    written.countDown();
                    await(go);
                }
            });
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.start();
                await(written);
                final Thread statement = new Thread(() -> {
                    try {
                        db.run(sql);
                    } catch (final Throwable t) {
                        failure.set(t);
                    }
                }, "statement");
                statement.start();
                awaitTrue(() -> !statement.isAlive() || statement.getState() == Thread.State.TIMED_WAITING);
                go.countDown();
                awaitTrue(() -> !statement.isAlive());
                assertThat(failure.get()).isNull();
                final boolean settled = settles(() -> db.store.views().statuses().stream()
                        .allMatch(s -> s.invalidityOrNull() != null || db.dirty(s.def().name()).isEmpty()
                                || s.def().name().equals("w") && sql.endsWith("ON READ")));
                if (sql.startsWith("DROP") || sql.endsWith("READ")) {
                    for (final Views.Status s : db.store.views().statuses()) {
                        final String query = s.def().name().equals("w") ? HOURLY
                                : HOURLY.replace("sum(v)", "count(k)");
                        assertThat(db.query("SELECT * FROM " + s.def().name())).isEqualTo(db.query(query));
                    }
                }
                assertThat(threads("cdb-view-refresher-test")).isOne();
                assertThat(settled).isTrue();
            }
        }
    }

    /// A close stops a refresh that computes, long before the refresh would end.
    @Test
    void closedWhileItComputes() {
        try (final Db db = new Db(root)) {
            db.run("CREATE TABLE t (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO t SELECT timestamp_sequence('2026-11-10', 4000), 'a', x FROM long_sequence(20000000)");
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS "
                    + HOURLY.replace("sum(v)", "count_distinct(v)"));
            final CountDownLatch looked = new CountDownLatch(1);
            final ViewRefresher refresher = new ViewRefresher(db.store, "test");
            refresher.clockMicros = () -> {
                looked.countDown();
                return Db.NOW_MICROS;
            };
            refresher.start();
            await(looked);
            // the writer is taken before the inputs are read
            awaitTrue(() -> {
                try (final TableWriter _ = db.store.writer("w", 0L)) {
                    return false;
                } catch (final RuntimeException _) {
                    return true;
                }
            });
            final long startNanos = System.nanoTime();
            refresher.close();
            final long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertThat(closeMillis).isLessThan(2_000L);
            assertThat(db.dirty("w").isEmpty()).isFalse();
        }
    }

    /// A writer that never pauses, with and without a view `ON COMMIT` first filled beside it.
    @Test
    void ingestBesideTheFirstFill() {
        final long[] commits = new long[2];
        for (int with = 0; with < 2; with++) {
            try (final Db db = new Db(root.resolve("ingest" + with))) {
                db.run("CREATE TABLE t (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
                db.run("INSERT INTO t SELECT timestamp_sequence('2026-11-10', 300000), 'a', x"
                        + " FROM long_sequence(5000000)");
                try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                    refresher.start();
                    if (with == 1) {
                        db.run("CREATE MATERIALIZED VIEW w" + ON_COMMIT);
                    }
                    final long endNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
                    while (System.nanoTime() - endNanos < 0L) {
                        db.run("INSERT INTO t VALUES ('2026-11-27T12:00:00Z', 'a', 1)");
                        commits[with]++;
                    }
                    if (with == 1) {
                        awaitTrue(() -> db.dirty("w").isEmpty());
                        assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
                    }
                }
            }
        }
        assertThat(commits[1]).isGreaterThan(commits[0] / 4L);
    }

    /// Two databases of one folder name in one process: each refreshes its own views alone.
    @Test
    void twoDatabasesDoNotCross() {
        try (final Cdb a = Cdb.open(root.resolve("a").resolve("db"));
             final Cdb b = Cdb.open(root.resolve("b").resolve("db"))) {
            for (final Cdb db : List.of(a, b)) {
                db.run("CREATE TABLE t (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
                db.run("CREATE MATERIALIZED VIEW w" + ON_COMMIT);
            }
            assertThat(threads("cdb-view-refresher-db")).isEqualTo(2L);
            a.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1)");
            awaitTrue(() -> a.run("SELECT * FROM w").rowCount() == 1);
            assertThat(b.run("SELECT * FROM w").rowCount()).isZero();
        }
        assertThat(threads("cdb-view-refresher-db")).isZero();
    }
}
