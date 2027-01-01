package dev.marregui.cdb.internal.exec;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.micros;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.span;
import static org.assertj.core.api.Assertions.assertThat;

/// The thread that refreshes a store's views: when each policy has it work, what it leaves alone, and how it stops.
class ViewRefresherTest {

    // a bound for a wait no test reaches: a refresh here takes milliseconds
    private static final long LONG_WAIT_SECONDS = 60L;
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(5L);
    // over the burst, the idle look (1 s) and a refresh of milliseconds, several times
    private static final long SETTLE_SECONDS = 8L;

    // held here: the log manager keeps a logger, and the handlers added to it, only while someone else does
    private static final Logger LOGGER = Logger.getLogger(ViewRefresher.class.getName());

    @TempDir
    private Path root;

    /// `ON COMMIT` fills the view and follows each commit; `EVERY` fills it at once and follows on its interval.
    @ParameterizedTest
    @ValueSource(strings = {"REFRESH ON COMMIT", "REFRESH EVERY 1s"})
    void followsItsBase(final String policy) {
        try (final Db db = new Db(root)) {
            db.createBase();
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.start();
                db.run("CREATE MATERIALIZED VIEW w " + policy + " PARTITION BY DAY AS " + HOURLY);
                awaitClean(db, "w");
                assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
                db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
                awaitClean(db, "w");
                assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
            }
        }
    }

    /// `EVERY` waits its interval after a refresh: a change is stored by a later run, not by its commit.
    @Test
    void everyWaitsForItsInterval() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH EVERY 1h PARTITION BY DAY AS " + HOURLY);
            db.run("CREATE MATERIALIZED VIEW after REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.start();
                awaitClean(db, "w");
                awaitClean(db, "after");
                db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
                // the same passes look at both
                awaitClean(db, "after");
                assertThat(db.dirty("w").isEmpty()).isFalse();
            }
        }
    }

    /// The commits made while a refresh waits are one refresh of all they changed.
    @Test
    void aBurstIsOneRefresh() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            final long buckets = buckets(db);
            final int commits = 40;
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.clockMicros = () -> Db.NOW_MICROS;
                refresher.start();
                // the writer of the view's table is taken: no refresh ends before the last commit
                try (final TableWriter _ = db.store.writer("w", TableChange.WAIT_MILLIS)) {
                    for (int i = 0; i < commits; i++) {
                        db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', " + i + ')');
                    }
                }
                awaitClean(db, "w");
            }
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
            assertThat(buckets(db) - buckets).isBetween(1L, 2L);
        }
    }

    /// `ON CLOSE DELAY` stores a bucket once its end and the delay have passed by the clock, and none before.
    @Test
    void aBucketIsStoredOnceItIsClosed() {
        final AtomicLong clockMicros = new AtomicLong(micros("2026-11-10T03:04:59.999999Z"));
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON CLOSE DELAY 5m PARTITION BY DAY AS " + HOURLY);
            final String until = "SELECT ts, k, sum(v) AS total, count() AS n FROM t WHERE ts < '2026-11-10T0%d'"
                    + " SAMPLE BY 1h";
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.clockMicros = clockMicros::get;
                refresher.start();
                awaitTrue(() -> !db.stored("w").isEmpty());
                assertThat(db.stored("w")).isEqualTo(db.query(until.formatted(2)));
                clockMicros.set(micros("2026-11-10T03:05:00Z"));
                final List<String> three = db.query(until.formatted(3));
                awaitTrue(() -> db.stored("w").equals(three));
                // a late row of a closed bucket goes with the next look, no clock needed
                db.run("INSERT INTO t VALUES ('2026-11-10T00:30:00Z', 'a', 1000)");
                final List<String> late = db.query(until.formatted(3));
                assertThat(late).isNotEqualTo(three);
                awaitTrue(() -> db.stored("w").equals(late));
            }
        }
    }

    /// `ON READ` computes what a read asked for and nothing else.
    @Test
    void onReadComputesWhatAReadAskedFor() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("CREATE MATERIALIZED VIEW after REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.start();
                awaitClean(db, "after");
                assertThat(db.stored("w")).isEmpty();
                final TimeSpans asked = span("2026-11-10T05:00:00Z", "2026-11-10T07:00:00Z");
                db.store.views().request("w", asked);
                awaitTrue(() -> db.dirty("w").intersect(asked).isEmpty());
                assertThat(db.stored("w")).isEqualTo(db.query("SELECT ts, k, sum(v) AS total, count() AS n FROM t"
                        + " WHERE ts >= '2026-11-10T05' AND ts < '2026-11-10T07' SAMPLE BY 1h"));
            }
        }
    }

    /// What the view's TTL would drop as it is stored is not computed, and does not keep the thread busy.
    @Test
    void leavesWhatTheTtlWouldDrop() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("INSERT INTO t VALUES ('2026-11-14T05:00:00Z', 'a', 1)");
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            db.run("ALTER TABLE w SET TTL 2 DAYS");
            db.run("REFRESH MATERIALIZED VIEW w RANGE '2026-11-14' TO '2026-11-14T23:59:59Z'");
            final TimeSpans old = span("2026-11-10T00:00:00Z", "2026-11-11T00:00:00Z");
            final TimeSpans last = span("2026-11-14T00:00:00Z", "2026-11-15T00:00:00Z");
            // a refresh reads the clock once or twice, so its reads count the refreshes
            final AtomicLong looks = new AtomicLong();
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.clockMicros = () -> {
                    looks.incrementAndGet();
                    return Db.NOW_MICROS;
                };
                refresher.start();
                db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1)");
                for (int hour = 6; hour < 9; hour++) {
                    db.run("INSERT INTO t VALUES ('2026-11-14T0" + hour + ":00:00Z', 'a', 1)");
                    awaitTrue(() -> db.dirty("w").intersect(last).isEmpty());
                }
            }
            assertThat(db.stored("w")).hasSize(4);
            assertThat(db.dirty("w").intersect(old)).isEqualTo(old);
            assertThat(looks.get()).isBetween(1L, 10L);
        }
    }

    /// A refresh that fails is logged with its exception, its view stays valid, and it is tried again.
    @Test
    void aFailureIsLoggedAndTriedAgain() throws InterruptedException {
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final CountDownLatch failed = new CountDownLatch(1);
        final Handler capture = capture(record -> {
            records.add(record);
            failed.countDown();
        });
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                try (final TableWriter _ = db.store.writer("w", TableChange.WAIT_MILLIS)) {
                    refresher.start();
                    assertThat(failed.await(LONG_WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                    assertThat(db.status("w").reason()).isNull();
                }
                awaitClean(db, "w");
                assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
            }
            assertThat(records.getFirst().getThrown()).isNotNull();
            assertThat(records.getFirst().getMessage()).contains("view=w");
        } finally {
            LOGGER.removeHandler(capture);
        }
    }

    /// A close while a refresh waits for the view's writer ends the thread within the bound the store's other threads
    /// keep, and leaves what was not computed for the next.
    @Test
    void stopsWhileARefreshRuns() throws InterruptedException {
        final long boundMillis = 5_000L;
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            final Semaphore looked = new Semaphore(0);
            final ViewRefresher refresher = new ViewRefresher(db.store, "stops");
            refresher.clockMicros = () -> {
                looked.release();
                return Db.NOW_MICROS;
            };
            try (final TableWriter _ = db.store.writer("w", TableChange.WAIT_MILLIS)) {
                refresher.start();
                assertThat(looked.tryAcquire(LONG_WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                final long startNanos = System.nanoTime();
                refresher.close();
                assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)).isLessThan(boundMillis);
            }
            assertThat(threads("cdb-view-refresher-stops")).isZero();
            refresher.close();
            assertThat(db.dirty("w").isEmpty()).isFalse();
        }
    }

    /// The database starts the thread with the store's folder in its name, and ends it as it closes.
    @Test
    void theDatabaseOwnsTheThread() {
        final Path folder = root.resolve("owned");
        try (final Cdb _ = Cdb.open(folder)) {
            assertThat(threads("cdb-view-refresher-owned")).isOne();
        }
        assertThat(threads("cdb-view-refresher-owned")).isZero();
    }

    /// A view dropped while another is refreshed leaves the refresher at work for those that are left, and is no
    /// failure of its own.
    @Test
    void aDropDuringAnothersRefreshKeepsTheThread() {
        final CountDownLatch looked = new CountDownLatch(1);
        final CountDownLatch dropped = new CountDownLatch(1);
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final Handler capture = capture(records::add);
        try (final Db db = new Db(root)) {
            db.createBase();
            for (final String view : List.of("w1", "w2", "w3")) {
                db.run("CREATE MATERIALIZED VIEW " + view + " REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            }
            final String last = db.store.views().statuses().getLast().def().name();
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.clockMicros = () -> {
                    looked.countDown();
                    await(dropped);
                    return Db.NOW_MICROS;
                };
                refresher.start();
                await(looked);
                db.run("DROP MATERIALIZED VIEW " + last);
                dropped.countDown();
                final String left = last.equals("w2") ? "w3" : "w2";
                final boolean clean = settles(() -> db.dirty(left).isEmpty());
                assertThat(threads("cdb-view-refresher-test")).as("refresher threads").isOne();
                assertThat(clean).as("view left is refreshed").isTrue();
                // the pass that found the view gone has ended once another stores this row
                db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
                awaitClean(db, left);
                assertThat(records).extracting(LogRecord::getMessage).isEmpty();
            }
        } finally {
            LOGGER.removeHandler(capture);
        }
    }

    /// An `Error` outside the refresh of a view, as the pass lists the views, looks at one or logs its failure, ends
    /// neither the thread nor the views' refreshes; nor does a second one, as the text that tells of the first is made.
    @ParameterizedTest
    @ValueSource(strings = {"list", "view", "log", "list text", "log text"})
    void anErrorBetweenTwoViewsKeepsTheThread(final String where) {
        final boolean asItLogs = where.startsWith("log");
        final boolean asItLists = where.startsWith("list");
        final AtomicBoolean textFails = new AtomicBoolean(where.endsWith("text"));
        final AtomicBoolean failed = new AtomicBoolean();
        final AtomicBoolean thrown = new AtomicBoolean();
        final Handler capture = capture(_ -> {
            if (asItLogs && thrown.compareAndSet(false, true)) {
                throw new OutOfMemoryError("injected");
            }
        });
        try (final Db db = new Db(root)) {
            db.createBase();
            for (final String view : List.of("w1", "w2")) {
                db.run("CREATE MATERIALIZED VIEW " + view + " REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            }
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.statuses = () -> {
                    if (asItLists && thrown.compareAndSet(false, true)) {
                        throw new OutOfMemoryError("injected");
                    }
                    return db.store.views().statuses();
                };
                refresher.clockMicros = () -> {
                    if (!asItLists && failed.compareAndSet(false, true)) {
                        if (asItLogs) {
                            throw new IllegalStateException("injected");
                        }
                        thrown.set(true);
                        throw new OutOfMemoryError("injected");
                    }
                    return Db.NOW_MICROS;
                };
                refresher.message = text -> {
                    if (textFails.compareAndSet(true, false)) {
                        throw new OutOfMemoryError("injected");
                    }
                    return text;
                };
                refresher.start();
                awaitTrue(() -> thrown.get() && !textFails.get());
                final boolean clean = holds(() -> db.dirty("w1").isEmpty() && db.dirty("w2").isEmpty(),
                        LONG_WAIT_SECONDS);
                assertThat(threads("cdb-view-refresher-test")).as("refresher threads").isOne();
                assertThat(clean).as("both views are refreshed").isTrue();
            }
        } finally {
            LOGGER.removeHandler(capture);
        }
    }

    /// The rows of a direct commit that takes longer than a burst waits are stored by the refresher.
    @Test
    void aDirectCommitLongerThanTheBurstIsRefreshed() throws Exception {
        final CountDownLatch written = new CountDownLatch(1);
        final CountDownLatch looked = new CountDownLatch(1);
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            final Thread updater = new Thread(() -> db.run("UPDATE t SET v = v + 1000 WHERE k = 'a'"), "updater");
            beforeTxnReplace(db.store, () -> {
                if (Thread.currentThread() == updater) {
                    written.countDown();
                    await(looked);
                }
            });
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.start();
                assertThat(settles(() -> db.dirty("w").isEmpty())).as("clean before the update").isTrue();
                final long buckets = buckets(db);
                updater.start();
                await(written);
                // the refresh the mark asked for ran, and could not read the rows
                awaitTrue(() -> buckets(db) > buckets);
                looked.countDown();
                awaitTrue(() -> !updater.isAlive());
                final boolean clean = settles(() -> db.dirty("w").isEmpty());
                assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(HOURLY));
                assertThat(threads("cdb-view-refresher-test")).isOne();
                assertThat(clean).as("the update's rows are stored").isTrue();
            }
        }
    }

    /// One bulk `INSERT` of more rows than a direct commit takes is stored by the refresher.
    @ParameterizedTest
    @ValueSource(ints = {150_000, 1_000_000, 8_000_000})
    void aBulkInsertIsRefreshed(final int rows) {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.start();
                awaitClean(db, "w");
                db.run("INSERT INTO t SELECT timestamp_sequence('2026-10-01', " + 1_600_000_000_000L / rows
                        + "), 'c', x % 7 FROM long_sequence(" + rows + ')');
                // a refresh that is lost stays lost, so the long bound finds it too, and a slow disk does not reach it
                assertThat(holds(() -> db.dirty("w").isEmpty(), LONG_WAIT_SECONDS))
                        .as(() -> "the insert's rows are stored " + db.status("w")).isTrue();
            }
        }
    }

    /// An `Error` in the refresh of one view leaves the others refreshed.
    @Test
    void anErrorOfOneViewLeavesTheOthers() {
        try (final Db db = new Db(root)) {
            db.createBase();
            for (final String view : List.of("w1", "w2")) {
                db.run("CREATE MATERIALIZED VIEW " + view + " REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            }
            final String first = db.store.views().statuses().getFirst().def().name();
            final String second = db.store.views().statuses().getLast().def().name();
            final AtomicBoolean thrown = new AtomicBoolean();
            StoreFiles.recorder = new SilentRecorder() {

                @Override
                public void created(final Path path) {
                    if (path.startsWith(root.resolve(first)) && thrown.compareAndSet(false, true)) {
                        throw new OutOfMemoryError("injected");
                    }
                }
            };
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.start();
                final boolean clean = settles(() -> db.dirty(second).isEmpty());
                assertThat(thrown).isTrue();
                assertThat(threads("cdb-view-refresher-test")).as("refresher threads").isOne();
                assertThat(clean).as("the other view is refreshed").isTrue();
            } finally {
                StoreFiles.recorder = null;
            }
        }
    }

    /// A view made again under its name is filled at once under `EVERY`, whatever the one before it waited for.
    @Test
    void aViewMadeAgainIsFilledAtOnce() {
        try (final Db db = new Db(root)) {
            db.createBase();
            final String create = "CREATE MATERIALIZED VIEW w REFRESH EVERY 1h PARTITION BY DAY AS " + HOURLY;
            db.run(create);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.start();
                assertThat(settles(() -> db.dirty("w").isEmpty())).as("the first is filled").isTrue();
                db.run("DROP MATERIALIZED VIEW w");
                db.run(create);
                assertThat(settles(() -> db.dirty("w").isEmpty())).as("the second is filled").isTrue();
            }
        }
    }

    /// A view that keeps failing holds back no other, and is tried a few times, not in a loop.
    @Test
    void aFailingViewHoldsBackNoOther() {
        try (final Db db = new Db(root)) {
            db.createBase();
            for (final String view : List.of("w1", "w2")) {
                db.run("CREATE MATERIALIZED VIEW " + view + " REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            }
            final String first = db.store.views().statuses().getFirst().def().name();
            final String second = db.store.views().statuses().getLast().def().name();
            final AtomicInteger failures = new AtomicInteger();
            StoreFiles.recorder = new SilentRecorder() {

                @Override
                public void created(final Path path) {
                    if (path.startsWith(root.resolve(first))) {
                        failures.incrementAndGet();
                        throw new IllegalStateException("injected");
                    }
                }

                @Override
                public void deleted(final Path path) {
                    if (path.startsWith(root.resolve(first))) {
                        throw new IllegalStateException("injected cleanup");
                    }
                }
            };
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.start();
                awaitTrue(() -> db.dirty(second).isEmpty());
                awaitTrue(() -> failures.get() >= 3);
                db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
                awaitTrue(() -> db.dirty(second).isEmpty());
                assertThat(failures.get()).isBetween(3, 6);
                StoreFiles.recorder = null;
                awaitTrue(() -> db.dirty(first).isEmpty());
                assertThat(db.stored(first)).isEqualTo(db.query(HOURLY));
            } finally {
                StoreFiles.recorder = null;
            }
        }
    }

    /// A view made and read while the pass refreshes another has what the read asked for stored.
    @Test
    void aViewMadeDuringAPassIsStoredAsRead() {
        final CountDownLatch looked = new CountDownLatch(1);
        final CountDownLatch made = new CountDownLatch(1);
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.clockMicros = () -> {
                    looked.countDown();
                    await(made);
                    return Db.NOW_MICROS;
                };
                refresher.start();
                await(looked);
                db.run("CREATE MATERIALIZED VIEW small PARTITION BY DAY AS " + HOURLY);
                db.store.views().request("small", TimeSpans.ALL);
                made.countDown();
                awaitClean(db, "small");
                assertThat(db.stored("small")).isEqualTo(db.query(HOURLY));
            }
        }
    }

    /// `ON CLOSE` over buckets that have all closed leaves the view valid: the time after them has no row to await.
    @Test
    void onCloseLeavesNothingToFillPastTheLastRow() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON CLOSE PARTITION BY DAY AS " + HOURLY);
            assertThat(db.status("w").state()).isEqualTo("filling");
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.clockMicros = () -> Db.NOW_MICROS;
                refresher.start();
                awaitTrue(() -> db.status("w").state().equals("valid"));
                assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
            }
        }
    }

    static void await(final CountDownLatch latch) {
        try {
            assertThat(latch.await(LONG_WAIT_SECONDS, TimeUnit.SECONDS)).as("latch reached").isTrue();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static void awaitTrue(final BooleanSupplier condition) {
        assertThat(holds(condition, LONG_WAIT_SECONDS)).as("condition reached").isTrue();
    }

    /// Has each writer of the store run `hook` once its rows are written and before its transaction is.
    static void beforeTxnReplace(final Store store, final Runnable hook) throws ReflectiveOperationException {
        final Field field = Store.class.getDeclaredField("beforeTxnReplace");
        field.setAccessible(true);
        field.set(store, hook);
    }

    static long buckets(final Db db) {
        return db.status("w").samples().stream().mapToLong(Views.Sample::buckets).sum();
    }

    /// Whether `condition` came to hold in the time a refresh of milliseconds has.
    static boolean settles(final BooleanSupplier condition) {
        return holds(condition, SETTLE_SECONDS);
    }

    static long threads(final String name) {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals(name)).count();
    }

    private static void awaitClean(final Db db, final String view) {
        awaitTrue(() -> db.dirty(view).isEmpty());
    }

    // a handler of the refresher's log, added to it, that hands each record to sink
    private static Handler capture(final Consumer<LogRecord> sink) {
        final Handler capture = new Handler() {

            @Override
            public void close() {
            }

            @Override
            public void flush() {
            }

            @Override
            public void publish(final LogRecord record) {
                sink.accept(record);
            }
        };
        LOGGER.addHandler(capture);
        return capture;
    }

    private static boolean holds(final BooleanSupplier condition, final long seconds) {
        final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadlineNanos >= 0L) {
                return false;
            }
            LockSupport.parkNanos(POLL_NANOS);
        }
        return true;
    }
}
