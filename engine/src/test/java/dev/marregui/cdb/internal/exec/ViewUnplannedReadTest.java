package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;

import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.JOINED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ_SPARES;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.SPARES;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.open;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.outcome;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.micros;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.beforeTxnReplace;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// An appender adds a column to the table a view reads while the refresher is busy with another view: whatever asks for
/// the view next plans its query first, and goes by what that says.
class ViewUnplannedReadTest {

    private static final String LISTED = "SELECT state, reason FROM materialized_views() WHERE view_name = 'joined'";
    // every step takes milliseconds; this only bounds one that hangs
    private static final long STOP_SECONDS = 60L;

    @TempDir
    private Path root;

    /// The column the query lacked comes with the rows: the first read answers the query's rows, not the stored ones.
    @Test
    void aColumnThatComesBackMakesTheViewReadAsItsQuery() throws Exception {
        try (final Held held = new Held(root)) {
            final Db db = held.db;
            final List<String> stored = db.query(READ_SPARES);
            append(db, "spare");
            assertThat(db.query(READ_SPARES)).isEqualTo(db.query(SPARES)).isNotEqualTo(stored);
            assertThat(db.status("spares").reason()).isNull();
            held.assertHeld();
        }
    }

    /// The column the query reads is dropped and added again while the query is planned, so the columns are the same at
    /// its end: the next read plans it once more, and answers the query's rows.
    @Test
    void aColumnThatComesBackWhileItIsPlanned() {
        try (final Db db = open(root)) {
            // invalid, and unplanned since the column is back: the ALTER plans the view itself, the append does not
            db.run("ALTER TABLE t DROP COLUMN spare");
            append(db, "spare");
            final AtomicInteger plans = new AtomicInteger();
            final AtomicBoolean fired = new AtomicBoolean();
            // the read plans until the state agrees: valid with the column, invalid without it, and once more the same.
            // The column is back only after that last one, so the state is wrong as the plan ends
            ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                switch (plans.incrementAndGet()) {
                    // plans the other view too, which is not to count
                    case 1 -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                    }).run(() -> db.run("ALTER TABLE t DROP COLUMN spare"));
                    case 3 -> {
                        fired.set(db.status("spares").reason() != null);
                        append(db, "spare");
                    }
                    default -> {
                    }
                }
            }).run(() -> outcome(() -> db.query(READ_SPARES)));
            assertThat(fired).isTrue();
            assertThat(db.query(READ_SPARES)).isEqualTo(db.query(SPARES));
        }
    }

    /// The query still plans: the view reads as it, the appended row included, and stays valid.
    @Test
    void aColumnTheQueryDoesNotReadLeavesTheViewValid() throws Exception {
        try (final Held held = new Held(root)) {
            final Db db = held.db;
            final List<String> stored = db.query(READ);
            append(db, "extra");
            assertThat(db.query(READ)).isEqualTo(db.query(JOINED)).isNotEqualTo(stored);
            assertThat(db.status("joined").reason()).isNull();
            assertThat(db.query(LISTED)).singleElement().asString().contains("valid").doesNotContain("invalid");
            held.assertHeld();
        }
    }

    /// The query no longer plans: the statement itself finds it, a read answers what is stored with the state saying
    /// so, and a refresh is refused.
    @ParameterizedTest
    @ValueSource(strings = {READ, LISTED, "REFRESH MATERIALIZED VIEW joined"})
    void aNameThatTurnsAmbiguousLeavesTheViewInvalid(final String first) throws Exception {
        try (final Held held = new Held(root)) {
            final Db db = held.db;
            final List<String> stored = db.query(READ);
            append(db, "w");
            if (first.startsWith("REFRESH")) {
                assertThatThrownBy(() -> db.run(first)).isInstanceOf(CdbException.class)
                        .hasMessageStartingWith("cannot refresh an invalid materialized view [view=joined, reason=");
            } else {
                db.query(first);
            }
            // read from the state itself, which plans nothing
            assertThat(db.status("joined").invalidityOrNull()).isEqualTo(Views.Invalidity.NOT_PLANNED);
            assertThat(db.status("joined").reason()).startsWith("query no longer plans: ");
            assertThatThrownBy(() -> db.query(JOINED)).isInstanceOf(CdbException.class);
            assertThat(db.query(LISTED)).singleElement().asString().contains("invalid", "query no longer plans: ");
            assertThat(db.query(READ)).isEqualTo(stored);
            held.assertHeld();
        }
    }

    /// Two readers and the refresher find the change at once: one of them plans, and all go by what it found.
    @Test
    void allAtOnce() throws Exception {
        try (final Held held = new Held(root)) {
            final Db db = held.db;
            append(db, "w");
            final CyclicBarrier start = new CyclicBarrier(3);
            held.beforeGoOn = () -> cross(start);
            final ConcurrentMap<Thread, Boolean> planners = new ConcurrentHashMap<>();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final List<String> seen = new ArrayList<>();
            final Runnable read = () -> {
                cross(start);
                ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> planners.put(Thread.currentThread(), true)).run(() -> {
                    db.query(READ);
                    final String reason = db.status("joined").reason();
                    synchronized (seen) {
                        seen.add(reason);
                    }
                });
            };
            final List<Thread> readers = List.of(start("reader-1", read, failure), start("reader-2", read, failure));
            held.go.countDown();
            join(readers);
            assertThat(failure).hasNullValue();
            // the refresher has planned it, or found it planned, once it stores the other view's rows
            awaitTrue(() -> db.dirty("held").isEmpty());
            assertThat(planners).hasSizeLessThanOrEqualTo(1);
            assertThat(seen).hasSize(2).allMatch(reason -> reason != null
                    && reason.equals(db.status("joined").reason()));
        }
    }

    /// `EXPLAIN` before anything read the view shows the pieces that a read has.
    @Test
    void explainOfAColumnThatComesBack() throws Exception {
        try (final Held held = new Held(root)) {
            final Db db = held.db;
            append(db, "spare");
            final List<String> marked = db.query("EXPLAIN " + READ_SPARES);
            db.query(READ_SPARES);
            assertThat(marked).isEqualTo(db.query("EXPLAIN " + READ_SPARES));
            held.assertHeld();
        }
    }

    /// One reader plans the query: another reader and the refresher wait for it, and one whose statement is cancelled
    /// ends.
    @Test
    void oneAtATime() throws Exception {
        try (final Held held = new Held(root)) {
            final Db db = held.db;
            append(db, "w");
            final CountDownLatch planning = new CountDownLatch(1);
            final CountDownLatch goOn = new CountDownLatch(1);
            final AtomicBoolean plannedByOther = new AtomicBoolean();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicReference<String> seen = new AtomicReference<>();
            final Thread planner = start("planner", () -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                planning.countDown();
                await(goOn);
            }).run(() -> db.query(READ)), failure);
            final List<Thread> threads = new ArrayList<>(List.of(planner));
            try {
                await(planning);
                final Thread reader = start("reader", () -> ScopedValue
                        .where(ViewRunner.AFTER_REPLAN, () -> plannedByOther.set(true)).run(() -> {
                            db.query(READ);
                            seen.set(db.status("joined").reason());
                        }), failure);
                threads.add(reader);
                held.go.countDown();
                awaitTrue(() -> waitsForPlan(reader) && waitsForPlan(held.refresher.get()));
                assertThat(db.status("joined").reason()).isNull();
                final CdbCancel cancel = new CdbCancel();
                cancel.cancel();
                assertThatThrownBy(() -> ScopedValue.where(Store.READ_CANCEL, cancel).run(() -> db.query(READ)))
                        .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isCancellation()).isTrue());
            } finally {
                goOn.countDown();
                join(threads);
            }
            assertThat(failure).hasNullValue();
            assertThat(plannedByOther).isFalse();
            assertThat(seen.get()).startsWith("query no longer plans: ");
        }
    }

    /// A column that comes while the query is planned, or a plan that fails, leaves it to be planned by the next read.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void whatAPlanLeavesOut(final boolean fails) throws Exception {
        try (final Held held = new Held(root)) {
            final Db db = held.db;
            append(db, fails ? "w" : "extra");
            final AtomicBoolean fired = new AtomicBoolean();
            final Runnable once = () -> {
                if (fired.compareAndSet(false, true)) {
                    if (fails) {
                        throw new IllegalStateException("injected");
                    }
                    append(db, "w");
                }
            };
            try {
                ScopedValue.where(ViewRunner.AFTER_REPLAN, once).run(() -> db.query(READ));
            } catch (final IllegalStateException e) {
                assertThat(e).hasMessage("injected");
            }
            assertThat(fired).isTrue();
            assertThat(db.status("joined").reason()).isNull();
            db.query(READ);
            assertThat(db.status("joined").reason()).startsWith("query no longer plans: ");
            held.assertHeld();
        }
    }

    // a row with a value of the column, which is added
    static void append(final Db db, final String column) {
        try (final CdbAppender appender = db.store.appender()) {
            appender.table("t").longColumn("v", 1L).longColumn(column, 1L).at(micros("2026-11-10T05:00:00.000001Z"));
            appender.flush();
        }
    }

    // all of them within one deadline; one that is late is interrupted
    static void join(final List<Thread> threads) throws InterruptedException {
        final long startNanos = System.nanoTime();
        for (final Thread thread : threads) {
            final long leftNanos = TimeUnit.SECONDS.toNanos(STOP_SECONDS) - (System.nanoTime() - startNanos);
            thread.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(leftNanos)));
            if (thread.isAlive()) {
                thread.interrupt();
                throw new AssertionError("thread did not end [thread=" + thread.getName() + ']');
            }
        }
    }

    static boolean waitsForPlan(final Thread thread) {
        return thread.getState() == Thread.State.TIMED_WAITING && Arrays.stream(thread.getStackTrace())
                .anyMatch(frame -> frame.getClassName().equals(Views.class.getName())
                        && frame.getMethodName().equals("plan"));
    }

    private static void cross(final CyclicBarrier barrier) {
        try {
            barrier.await(STOP_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (final BrokenBarrierException | TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Thread start(final String name, final Runnable work, final AtomicReference<Throwable> failure) {
        return Thread.ofPlatform().name("ViewUnplannedReadTest-" + name).start(() -> {
            try {
                work.run();
            } catch (final Throwable e) {
                failure.compareAndSet(null, e);
            }
        });
    }

    /// A store whose refresher is inside a refresh of the view `held` until `go`; `joined` is stored whole, and
    /// `spares` lacks the column `spare`, dropped once it was stored.
    private static final class Held implements AutoCloseable {

        private final Db db;
        private final CountDownLatch go = new CountDownLatch(1);
        private final AtomicReference<Thread> refresher = new AtomicReference<>();
        private final ViewRefresher views;
        // written before go counts down, run by the refresher after
        private Runnable beforeGoOn = () -> {
        };

        private Held(final Path root) throws ReflectiveOperationException {
            db = new Db(root);
            views = new ViewRefresher(db.store, "test");
            try {
                db.createBase();
                db.run("ALTER TABLE t ADD COLUMN spare LONG");
                db.run("CREATE TABLE c (ts TIMESTAMP, w LONG) TIMESTAMP(ts) PARTITION BY DAY");
                db.run("INSERT INTO c VALUES ('2026-11-10', 7)");
                db.run("CREATE MATERIALIZED VIEW held REFRESH ON COMMIT PARTITION BY DAY AS " + HOURLY);
                db.run("CREATE MATERIALIZED VIEW joined REFRESH ON READ FULL REFRESH PARTITION BY DAY AS " + JOINED);
                db.run("CREATE MATERIALIZED VIEW spares REFRESH ON READ PARTITION BY DAY AS " + SPARES);
                db.run("REFRESH MATERIALIZED VIEW held");
                db.run("REFRESH MATERIALIZED VIEW spares");
                db.run("ALTER TABLE t DROP COLUMN spare");
                db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 9)");
                db.run("REFRESH MATERIALIZED VIEW joined");
                final Thread client = Thread.currentThread();
                final CountDownLatch reached = new CountDownLatch(1);
                beforeTxnReplace(db.store, () -> {
                    if (Thread.currentThread() != client && refresher.compareAndSet(null, Thread.currentThread())) {
                        reached.countDown();
                        await(go);
                        beforeGoOn.run();
                    }
                });
                views.clockMicros = () -> Db.NOW_MICROS;
                views.start();
                await(reached);
            } catch (final Throwable t) {
                try (this) {
                    throw t;
                }
            }
        }

        @Override
        public void close() {
            go.countDown();
            views.close();
            db.close();
        }

        private void assertHeld() {
            assertThat(go.getCount()).isOne();
            assertThat(refresher.get().isAlive()).isTrue();
            assertThat(db.dirty("held").isEmpty()).as("the refresh has not ended").isFalse();
        }
    }
}
