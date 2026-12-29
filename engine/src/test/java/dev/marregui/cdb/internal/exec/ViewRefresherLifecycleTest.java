package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.JOINED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.LISTED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.micros;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.beforeTxnReplace;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.buckets;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.settles;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.threads;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.append;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.join;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.waitsForPlan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The refresher's thread from its start to its close, and what arrives while it refreshes, each phase reached by a
/// latch.
class ViewRefresherLifecycleTest {

    private static final String ON_COMMIT = " REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY;
    // the refresher's own bound for its thread to end: a close that takes as long has not stopped it
    private static final long PROMPT_CLOSE_MILLIS = 2_000L;
    // the 10 s the store waits for a writer, the refresher's 2 s part of them, and time for the close's own work
    private static final long STUCK_CLOSE_MILLIS = 11_500L;

    @TempDir
    private Path root;

    /// A view whose plans failed is dropped and made again under its name: the new one's first plan does not wait for
    /// the try the old one had due.
    @Test
    void aFailedPlanDoesNotDelayTheViewMadeAgain() throws Exception {
        final AtomicLong logged = new AtomicLong();
        final AtomicLong lastFailedNanos = new AtomicLong();
        final AtomicLong againNanos = new AtomicLong();
        try (final Db db = ViewColumnWindowTest.open(root);
             final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
            final long first = db.store.views().created("joined");
            refresher.message = countFailedPlans(logged);
            refresher.planner = view -> {
                if (view.equals("joined")) {
                    final long created = db.store.views().created(view);
                    if (created == first) {
                        lastFailedNanos.set(System.nanoTime());
                        planFails(view, db.store);
                    } else if (created != 0L) {
                        againNanos.compareAndSet(0L, System.nanoTime());
                    }
                }
            };
            refresher.start();
            append(db, "extra");
            // the next try is due 4 s after the third, far longer than the statements take
            awaitTrue(() -> logged.get() >= 3L);
            db.run("DROP MATERIALIZED VIEW joined");
            db.run("CREATE MATERIALIZED VIEW joined REFRESH ON READ FULL REFRESH PARTITION BY DAY AS " + JOINED);
            append(db, "extra2");
            awaitTrue(() -> againNanos.get() != 0L);
        }
        assertThat(againNanos.get() - lastFailedNanos.get()).isLessThan(4L * ViewRefresher.RETRY_NANOS);
    }

    /// A pass plans before it lists: a view its plan finds invalid is listed so in the same pass.
    @Test
    void aPassListsWhatItsPlansFound() throws Exception {
        final AtomicBoolean appended = new AtomicBoolean();
        final AtomicReference<Views.Status> first = new AtomicReference<>();
        final CountDownLatch listed = new CountDownLatch(1);
        try (final Db db = ViewColumnWindowTest.open(root);
             final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
            refresher.planner = view -> {
                // after the start has planned every view, and before the first pass lists them
                if (appended.compareAndSet(false, true)) {
                    append(db, "w");
                }
                ViewRunner.planChanged(view, db.store);
            };
            refresher.statuses = () -> {
                first.compareAndSet(null, ViewRunner.status("joined", db.store));
                listed.countDown();
                return db.store.views().statuses();
            };
            refresher.columnsChanged("joined");
            refresher.start();
            await(listed);
            assertThat(first.get().invalidityOrNull()).isEqualTo(Views.Invalidity.NOT_PLANNED);
        }
    }

    /// A plan that fails each time is tried, and logged, after the refresher's wait and not for each commit, while
    /// another view is refreshed; a read of the view plans it at once.
    @Test
    void aPlanThatFailsIsNotTriedForEachCommit() throws Exception {
        final int commits = 80;
        final String totals = "SELECT ts, sum(v) AS total FROM t SAMPLE BY 1h";
        final List<Long> triesNanos = Collections.synchronizedList(new ArrayList<>());
        final AtomicLong logged = new AtomicLong();
        try (final Db db = ViewColumnWindowTest.open(root)) {
            db.run("CREATE MATERIALIZED VIEW other REFRESH ON COMMIT PARTITION BY DAY AS " + totals);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.message = countFailedPlans(logged);
                refresher.planner = view -> {
                    if (view.equals("joined")) {
                        triesNanos.add(System.nanoTime());
                        planFails(view, db.store);
                    } else {
                        ViewRunner.planChanged(view, db.store);
                    }
                };
                refresher.start();
                append(db, "w");
                awaitTrue(() -> logged.get() > 0L);
                for (int i = 0; i < commits; i++) {
                    db.run("INSERT INTO t (ts, k, v) VALUES ('2026-11-10T01:00:00Z', 'a', " + i + ')');
                }
                awaitTrue(() -> db.dirty("other").isEmpty());
                assertThat(db.stored("other")).isEqualTo(db.query(totals));
                // it is tried again all the same
                awaitTrue(() -> logged.get() > 1L);
                assertThat(ViewRunner.status("joined", db.store).invalidityOrNull()).isNull();
                // no plan of the refresher's ends, so what is found is the read's own
                db.query(READ);
                assertThat(ViewRunner.status("joined", db.store).invalidityOrNull())
                        .isEqualTo(Views.Invalidity.NOT_PLANNED);
            }
            // the thread has ended: no try is under way
            assertThat(threads("cdb-view-refresher-test")).isZero();
        }
        // one that came after the read had nothing to plan
        assertThat(logged.get()).isBetween(triesNanos.size() - 1L, (long) triesNanos.size());
        long waitNanos = ViewRefresher.RETRY_NANOS;
        for (int i = 1; i < triesNanos.size(); i++) {
            assertThat(triesNanos.get(i) - triesNanos.get(i - 1)).as("wait before try " + i)
                    .isGreaterThanOrEqualTo(waitNanos);
            waitNanos *= 2L;
        }
    }

    /// While the plan of each view of a table keeps failing and two tables take commits, each view is tried after a
    /// wait that doubles, with one log line per try, and a view of the other table is refreshed. Once a plan passes,
    /// its view is not planned again.
    @Test
    void aPlanThatKeepsFailingIsTriedAfterDoublingWaits() throws Exception {
        final String counts = "SELECT ts, count() AS n FROM c SAMPLE BY 1h";
        final List<String> logged = Collections.synchronizedList(new ArrayList<>());
        final List<String> planned = Collections.synchronizedList(new ArrayList<>());
        final Map<String, List<Long>> triesNanos = new ConcurrentHashMap<>();
        final List<String> failing = List.of("joined", "spares");
        failing.forEach(view -> triesNanos.put(view, Collections.synchronizedList(new ArrayList<>())));
        final AtomicBoolean passes = new AtomicBoolean();
        try (final Db db = ViewColumnWindowTest.open(root)) {
            db.run("CREATE MATERIALIZED VIEW other REFRESH ON COMMIT PARTITION BY DAY AS " + counts);
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.message = text -> {
                    if (text.startsWith("failed to plan")) {
                        logged.add(text);
                    }
                    return text;
                };
                refresher.planner = view -> {
                    if (passes.get()) {
                        ViewRunner.planChanged(view, db.store);
                        planned.add(view);
                    } else {
                        triesNanos.get(view).add(System.nanoTime());
                        planFails(view, db.store);
                    }
                };
                refresher.start();
                append(db, "extra");
                awaitTrue(() -> {
                    db.run("INSERT INTO c VALUES ('2026-11-10T02:00:00Z', 1)");
                    db.run("INSERT INTO t (ts, k, v) VALUES ('2026-11-10T02:00:00Z', 'a', 1)");
                    return triesNanos.values().stream().allMatch(tries -> tries.size() >= 3);
                });
                awaitTrue(() -> db.dirty("other").isEmpty());
                assertThat(db.stored("other")).isEqualTo(db.query(counts));
                passes.set(true);
                awaitTrue(() -> planned.containsAll(failing));
                // the pass that stores this commit has looked for views to plan first
                db.run("INSERT INTO c VALUES ('2026-11-10T03:00:00Z', 1)");
                awaitTrue(() -> db.dirty("other").isEmpty());
                assertThat(planned).containsExactlyInAnyOrderElementsOf(failing);
                assertThat(db.query(READ)).isEqualTo(db.query(JOINED));
            }
        }
        for (final String view : failing) {
            final List<Long> tries = triesNanos.get(view);
            assertThat(logged.stream().filter(text -> text.contains("[view=" + view + ']'))).hasSameSizeAs(tries);
            for (int i = 1; i < tries.size(); i++) {
                assertThat(tries.get(i) - tries.get(i - 1)).as("wait before try " + i + " of " + view)
                        .isGreaterThanOrEqualTo(ViewRefresher.RETRY_NANOS << (i - 1));
            }
        }
    }

    /// A plan that succeeds ends the row of failures: the next one that fails waits the first wait again.
    @Test
    void aPlanThatSucceedsForgetsTheFailures() throws Exception {
        final AtomicBoolean passes = new AtomicBoolean();
        final AtomicLong planned = new AtomicLong();
        final List<Long> triesNanos = Collections.synchronizedList(new ArrayList<>());
        final int before;
        try (final Db db = ViewColumnWindowTest.open(root);
             final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
            refresher.planner = view -> {
                if (view.equals("joined")) {
                    if (passes.get()) {
                        ViewRunner.planChanged(view, db.store);
                        planned.incrementAndGet();
                    } else {
                        triesNanos.add(System.nanoTime());
                        planFails(view, db.store);
                    }
                }
            };
            refresher.start();
            append(db, "extra");
            awaitTrue(() -> triesNanos.size() >= 2);
            passes.set(true);
            awaitTrue(() -> planned.get() > 0L);
            before = triesNanos.size();
            passes.set(false);
            append(db, "extra2");
            awaitTrue(() -> triesNanos.size() >= before + 2);
        }
        // a third failure in a row would wait 4 s
        assertThat(triesNanos.get(before + 1) - triesNanos.get(before))
                .isBetween(ViewRefresher.RETRY_NANOS, 4L * ViewRefresher.RETRY_NANOS - 1L);
    }

    /// The folder of the view takes no writes: the refresher's plan sets the state all the same, and logs no
    /// failure, as a later commit writes it.
    @Test
    void aPlanWhoseStateCannotBeWrittenSetsItInMemory() throws Exception {
        final Path folder = root.resolve("joined");
        final AtomicLong logged = new AtomicLong();
        final CountDownLatch planned = new CountDownLatch(1);
        try (final Db db = ViewColumnWindowTest.open(root);
             final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
            refresher.message = text -> {
                if (text.startsWith("failed to plan")) {
                    logged.incrementAndGet();
                }
                return text;
            };
            // a pass lists the views once its plans have ended, and logged what failed
            refresher.statuses = () -> {
                final List<Views.Status> statuses = db.store.views().statuses();
                if (statuses.stream().anyMatch(s -> s.def().name().equals("joined") && s.invalidityOrNull() != null)) {
                    planned.countDown();
                }
                return statuses;
            };
            refresher.start();
            // the marks of the commit are written by then, and what a plan finds is not
            db.store.views().listen(new Views.Listener() {
                @Override
                public void columnsChanged(final String view) {
                    permit(folder, "r-xr-xr-x");
                    refresher.columnsChanged(view);
                }

                @Override
                public void dirty(final String view) {
                    refresher.dirty(view);
                }

                @Override
                public void requested(final String view, final TimeSpans output) {
                    refresher.requested(view, output);
                }
            });
            try {
                append(db, "w");
                await(planned);
            } finally {
                permit(folder, "rwxr-xr-x");
            }
            assertThat(logged).hasValue(0L);
        }
    }

    /// A signal after the close, for a view there or gone, does nothing and starts nothing.
    @Test
    void aSignalAfterTheCloseDoesNothing() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w" + ON_COMMIT);
            final ViewRefresher refresher = new ViewRefresher(db.store, "test");
            try (refresher) {
                refresher.start();
                awaitTrue(() -> db.dirty("w").isEmpty());
            }
            refresher.dirty("w");
            refresher.dirty("gone");
            refresher.requested("w", TimeSpans.ALL);
            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
            assertThat(threads("cdb-view-refresher-test")).isZero();
            assertThat(db.dirty("w").isEmpty()).isFalse();
            assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// A drop of the view, a new policy, a truncate and a column drop, each arriving between two parts' commits.
    @ParameterizedTest
    @ValueSource(strings = {"DROP MATERIALIZED VIEW w", "ALTER MATERIALIZED VIEW w SET REFRESH ON READ",
            "TRUNCATE TABLE t", "ALTER TABLE t DROP COLUMN v", "ALTER TABLE t DROP PARTITION LIST '2026-11-10'"})
    void aStatementDuringARefreshSucceeds(final String sql) throws Exception {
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
                }, "ViewRefresherLifecycleTest-statement");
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

    /// A listing and a `REFRESH` during the wait before the refresher's next try plan the view themselves, and do not
    /// wait for that try.
    @ParameterizedTest
    @ValueSource(strings = {LISTED, "REFRESH MATERIALIZED VIEW joined"})
    void aStatementInTheWaitPlansAtOnce(final String sql) throws Exception {
        final AtomicLong tries = new AtomicLong();
        final AtomicLong logged = new AtomicLong();
        final AtomicLong plans = new AtomicLong();
        try (final Db db = ViewColumnWindowTest.open(root);
             final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
            refresher.message = countFailedPlans(logged);
            refresher.planner = view -> {
                if (view.equals("joined")) {
                    tries.incrementAndGet();
                    planFails(view, db.store);
                } else {
                    ViewRunner.planChanged(view, db.store);
                }
            };
            refresher.start();
            append(db, "w");
            // the wait after the third is 4 s, far longer than the statement takes
            awaitTrue(() -> logged.get() == 3L);
            assertThat(ViewRunner.status("joined", db.store).invalidityOrNull()).isNull();
            ScopedValue.where(ViewRunner.AFTER_REPLAN, plans::incrementAndGet).run(() -> {
                if (sql.equals(LISTED)) {
                    assertThat(db.query(sql)).containsExactly("invalid");
                } else {
                    assertThatThrownBy(() -> db.run(sql)).isInstanceOf(CdbException.class);
                }
            });
            // no try came in between, and none of the refresher's sets a state
            assertThat(tries).hasValue(3L);
            assertThat(plans.get()).isPositive();
            assertThat(ViewRunner.status("joined", db.store).invalidityOrNull())
                    .isEqualTo(Views.Invalidity.NOT_PLANNED);
        }
    }

    /// A request and a mark of a view that is dropped and made again with another query store the new one's.
    @Test
    void aViewMadeAgainStoresItsNewQuery() {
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

    /// A refresher closed before its thread runs refreshes nothing, and leaves no thread.
    @Test
    void closedBeforeItsStart() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w" + ON_COMMIT);
            final ViewRefresher refresher = new ViewRefresher(db.store, "test");
            try (refresher) {
                refresher.close();
                refresher.start();
                awaitTrue(() -> threads("cdb-view-refresher-test") == 0L);
                assertThat(db.stored("w")).isEmpty();
                db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000)");
                assertThat(db.query("SELECT * FROM w")).isEqualTo(db.query(HOURLY));
            }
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
            StoreFiles.recorder = new SilentRecorder() {

                @Override
                public void moved(final Path from, final Path to) {
                    if (to.equals(root.resolve("w").resolve("_txn")) && written.getCount() > 0L) {
                        written.countDown();
                        await(go);
                    }
                }
            };
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.start();
                await(written);
                final Thread closer = startCloser(refresher);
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

    /// A close ends the refresher's wait for the plan another thread is at, long before the plan ends.
    @Test
    void closedWhileAnotherThreadPlans() throws Exception {
        final CountDownLatch planning = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        try (final Db db = ViewColumnWindowTest.open(root)) {
            append(db, "extra");
            final Thread planner = Thread.ofPlatform().name("ViewRefresherLifecycleTest-planner")
                    .start(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                        planning.countDown();
                        await(go);
                    }).run(() -> db.query(READ)));
            try {
                await(planning);
                final ViewRefresher refresher = new ViewRefresher(db.store, "test");
                try (refresher) {
                    refresher.start();
                    append(db, "extra2");
                    awaitTrue(() -> Thread.getAllStackTraces().keySet().stream()
                            .anyMatch(t -> t.getName().equals("cdb-view-refresher-test") && waitsForPlan(t)));
                    final long startNanos = System.nanoTime();
                    refresher.close();
                    final long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                    assertThat(closeMillis).isLessThan(PROMPT_CLOSE_MILLIS);
                    assertThat(threads("cdb-view-refresher-test")).isZero();
                    assertThat(planner.isAlive()).isTrue();
                }
            } finally {
                go.countDown();
                join(List.of(planner));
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
            try (refresher) {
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
                assertThat(closeMillis).isLessThan(PROMPT_CLOSE_MILLIS);
                assertThat(db.dirty("w").isEmpty()).isFalse();
            }
        }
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
            try (final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
                refresher.clockMicros = () -> {
                    looks.incrementAndGet();
                    looked.countDown();
                    await(go);
                    return Db.NOW_MICROS;
                };
                refresher.start();
                await(looked);
                final Thread closer = startCloser(refresher);
                awaitTrue(() -> closer.getState() == Thread.State.TIMED_WAITING);
                go.countDown();
                awaitTrue(() -> !closer.isAlive());
            }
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
        // the interval, and up to 2 s more for the thread to run again: not measured
        assertThat(gapMillis).isBetween(1_000L, 3_000L);
    }

    /// A writer that never pauses, with and without a view `ON COMMIT` first filled beside it.
    @Test
    void ingestGoesOnBesideTheFirstFill() {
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
        // not measured: it looks once a second with nothing due and once for a commit, one that spins does so on and on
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

    /// A close that a stuck refresh outlasts ends within the store's bound for one writer, the refresher's wait part of
    /// it; an open is refused until the refresh ends, and has one refresher then.
    @Test
    void openedAgainAfterAFailedClose() {
        final Path folder = root.resolve("again");
        final CountDownLatch stuck = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        final AtomicReference<Thread> refresher = new AtomicReference<>();
        final Cdb first = Cdb.open(folder);
        try (first) {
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
                final long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                assertThat(closeMillis).isLessThan(STUCK_CLOSE_MILLIS);
                assertThatThrownBy(() -> Cdb.open(folder).close()).isInstanceOf(RuntimeException.class);
            } finally {
                go.countDown();
                StoreFiles.recorder = null;
            }
            awaitTrue(() -> !refresher.get().isAlive());
        }
        try (final Cdb second = Cdb.open(folder)) {
            assertThat(threads("cdb-view-refresher-again")).isOne();
            assertThat(second.run("SELECT * FROM w").rowCount()).isOne();
        }
        assertThat(threads("cdb-view-refresher-again")).isZero();
    }

    /// Each failure in a row doubles the wait before the next try.
    @Test
    void theWaitGrowsWithEachFailedPlan() throws Exception {
        final List<Long> triesNanos = Collections.synchronizedList(new ArrayList<>());
        try (final Db db = ViewColumnWindowTest.open(root);
             final ViewRefresher refresher = new ViewRefresher(db.store, "test")) {
            refresher.planner = view -> {
                if (view.equals("joined")) {
                    triesNanos.add(System.nanoTime());
                    planFails(view, db.store);
                }
            };
            refresher.start();
            append(db, "extra");
            awaitTrue(() -> triesNanos.size() >= 3);
        }
        assertThat(triesNanos.get(1) - triesNanos.getFirst()).isGreaterThanOrEqualTo(ViewRefresher.RETRY_NANOS);
        assertThat(triesNanos.get(2) - triesNanos.get(1)).isGreaterThanOrEqualTo(2L * ViewRefresher.RETRY_NANOS);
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

    // a refresher's message that counts the failed plans of the view `joined`
    private static UnaryOperator<String> countFailedPlans(final AtomicLong logged) {
        return text -> {
            if (text.startsWith("failed to plan") && text.contains("[view=joined]")) {
                logged.incrementAndGet();
            }
            return text;
        };
    }

    private static void permit(final Path folder, final String permissions) {
        try {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString(permissions));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // plans the view as the refresher does, and fails before its state is set
    private static void planFails(final String view, final Store store) {
        ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
            throw new IllegalStateException("injected");
        }).run(() -> ViewRunner.planChanged(view, store));
    }

    private static Thread startCloser(final ViewRefresher refresher) {
        return Thread.ofPlatform().name("ViewRefresherLifecycleTest-closer").start(refresher::close);
    }
}
