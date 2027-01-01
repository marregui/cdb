package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.files.ViewFiles;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.span;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A materialized view that is dropped, made again, marked invalid or short of memory while it is read or refreshed,
/// and the repair of one whose state was lost.
class ViewChangedMeanwhileTest {

    private static final Duration BOUND = Duration.ofSeconds(30);
    private static final String LARGE_HOURLY = "SELECT ts, id, sum(v) AS total FROM b SAMPLE BY 1h";
    private static final String PLAIN = "SELECT ts, v FROM t";

    @TempDir
    private Path root;

    private Db db;

    @BeforeEach
    void open() {
        db = new Db(root);
        db.createBase();
    }

    @AfterEach
    void close() {
        db.close();
    }

    /// A view computed as a whole that is made again while it is refreshed: the refresh of the old one is refused, the
    /// new one stays as it was made, with no reason against it, and is filled by its own.
    @Test
    void aWholeViewMadeAgainIsNotFilledByTheOldRefresh() {
        final String create = "CREATE MATERIALIZED VIEW x FULL REFRESH PARTITION BY DAY AS " + PLAIN;
        db.run(create);

        assertThatThrownBy(() -> ScopedValue.where(ViewRunner.AFTER_PLAN, once(() -> {
            db.run("DROP MATERIALIZED VIEW x");
            db.run(create);
        })).run(() -> db.run("REFRESH MATERIALIZED VIEW x"))).isInstanceOf(CdbException.class)
                .hasMessageContaining("dropped meanwhile");
        assertThat(db.stored("x")).isEmpty();
        assertThat(db.status("x").reason()).isNull();

        db.run("REFRESH MATERIALIZED VIEW x");
        assertThat(db.stored("x")).isNotEmpty().isEqualTo(db.query(PLAIN));
    }

    /// A view whose query gives a row with no time says so after each refresh, and one marked invalid meanwhile keeps
    /// the reason it was given.
    @Test
    void aRowWithoutTimeLeavesAnotherReasonAlone() {
        db.run("ALTER TABLE t ADD COLUMN at TIMESTAMP");
        db.run("CREATE MATERIALIZED VIEW x FULL REFRESH PARTITION BY DAY AS SELECT at, v FROM t");
        for (int i = 0; i < 2; i++) {
            assertThat(db.run("REFRESH MATERIALIZED VIEW x")).isZero();
            assertThat(db.status("x").reason()).contains("NULL time");
            assertThat(db.status("x").invalidityOrNull()).isNull();
        }

        db.run("DROP MATERIALIZED VIEW x");
        db.run("CREATE MATERIALIZED VIEW x FULL REFRESH PARTITION BY DAY AS SELECT at, v FROM t");
        ScopedValue.where(ViewRunner.AFTER_PLAN, () -> db.store.views().invalid("x", Views.Invalidity.NOT_PLANNED,
                "given")).run(() -> db.run("REFRESH MATERIALIZED VIEW x"));
        assertThat(db.status("x").reason()).isEqualTo("given");
        assertThat(db.status("x").invalidityOrNull()).isEqualTo(Views.Invalidity.NOT_PLANNED);
    }

    /// A view computed as a whole that is marked invalid while it is refreshed stays invalid once its rows are stored.
    @Test
    void aWholeViewMarkedInvalidStaysInvalid() {
        db.run("CREATE MATERIALIZED VIEW x FULL REFRESH PARTITION BY DAY AS " + PLAIN);

        ScopedValue.where(ViewRunner.AFTER_PLAN, () -> db.store.views().invalid("x", Views.Invalidity.NOT_PLANNED,
                "given")).run(() -> db.run("REFRESH MATERIALIZED VIEW x"));
        assertThat(db.status("x").reason()).isEqualTo("given");
    }

    /// A view that no longer plans, and is made again with another query as that is found out: the refresh ends with
    /// the failure of the plan, and does not go on to the days of the new view.
    @Test
    void aViewMadeAgainEndsTheRefreshOfTheOld() {
        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
        final String counted = "SELECT ts, k, count() AS n FROM t SAMPLE BY 1h";
        final AtomicInteger plans = new AtomicInteger();

        // the change of the column plans the view first, and the refresh after it
        assertThatThrownBy(() -> ScopedValue.where(ViewRunner.BEFORE_WRITER,
                () -> db.run("ALTER TABLE t DROP COLUMN v")).where(ViewRunner.AFTER_REPLAN, () -> {
                    if (db.store.def("t").columns().size() == 2 && db.status("w").invalidityOrNull() != null
                            && plans.incrementAndGet() == 2) {
                        db.run("DROP MATERIALIZED VIEW w");
                        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + counted);
                    }
                }).run(() -> db.run("REFRESH MATERIALIZED VIEW w"))).isInstanceOf(CdbException.class)
                .hasMessageNotContaining("meanwhile");
        assertThat(plans.get()).isGreaterThanOrEqualTo(2);
        assertThat(db.stored("w")).isEmpty();

        db.run("REFRESH MATERIALIZED VIEW w");
        assertThat(db.stored("w")).isNotEmpty().isEqualTo(db.query(counted));
    }

    /// A view dropped as a full refresh plans it has nothing to repair: the refresh says that it is gone.
    @Test
    void aViewDroppedBeforeItsRepairIsRefused() {
        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);

        assertThatThrownBy(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> db.run("DROP MATERIALIZED VIEW w"))
                .run(() -> db.run("REFRESH MATERIALIZED VIEW w FULL"))).isInstanceOf(CdbException.class)
                .hasMessageContaining("=w");
    }

    /// A read planned of a view that is then dropped is refused as one to plan again, also when a table has its name.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReadOfAViewThatIsGoneIsPlannedAgain(final boolean tableInItsPlace) {
        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
        final Store.PlannedDefs defs = db.store.plannedDefs();
        final Plan plan = Planner.plan(Parser.parse("SELECT * FROM w"), defs, Db.NOW_MICROS);
        db.run("DROP MATERIALIZED VIEW w");
        if (tableInItsPlace) {
            db.run("CREATE TABLE w (ts TIMESTAMP, k SYMBOL, total LONG, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
        }

        // as every statement runs
        ScopedValue.where(Store.PLANNED_UNDER, defs).run(() -> {
            assertThatThrownBy(() -> ViewReads.expand(plan, db.store)).isInstanceOf(Store.DefinitionChanged.class);
            assertThatThrownBy(() -> ViewReads.note((Plan.ViewScan) plan, db.store))
                    .isInstanceOf(Store.DefinitionChanged.class);
        });
    }

    /// The stored rows of an invalid view that is valid again before they are opened are not its answer: a statement
    /// that can be planned again is.
    @Test
    void aReadOfStoredRowsIsPlannedAgainOnceTheViewIsValid() {
        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
        db.run("REFRESH MATERIALIZED VIEW w");
        db.run("ALTER TABLE t DROP COLUMN v");
        final Plan stored = db.plan("SELECT * FROM w");
        final Store.PlannedDefs defs = db.store.plannedDefs();
        ScopedValue.where(Store.PLANNED_UNDER, defs).run(() ->
                assertThat(ViewReads.expand(stored, db.store).reads()).hasSize(1));
        db.store.views().valid("w");

        ScopedValue.where(Store.PLANNED_UNDER, defs).run(() ->
                assertThatThrownBy(() -> ViewReads.expand(stored, db.store))
                        .isInstanceOf(Store.DefinitionChanged.class));
    }

    /// The buckets of output whose unit there is none of are counted one for each span.
    @Test
    void aBucketWithoutUnitIsCountedOncePerSpan() {
        final List<ViewInput> inputs = List.of(new ViewInput("t", ViewMapping.EXACT, 1, null, 0L, 0L));

        assertThat(ViewReads.buckets(inputs, TimeSpans.of(0L, 9L).union(TimeSpans.of(20L, 29L)), db.store))
                .isEqualTo(2L);
    }

    /// A view computed as a whole with a partition kept aside takes no rows until that is back.
    @Test
    void aWholeViewWithADetachedPartitionWaitsForIt() {
        db.run("CREATE MATERIALIZED VIEW x FULL REFRESH PARTITION BY DAY AS " + PLAIN);
        db.run("REFRESH MATERIALIZED VIEW x");
        db.run("ALTER TABLE x DETACH PARTITION LIST '2026-11-10'");
        final List<String> before = db.stored("x");
        db.run("INSERT INTO t VALUES ('2026-11-11T03:30:00Z', 'a', 41)");

        assertThat(db.run("REFRESH MATERIALIZED VIEW x")).isZero();
        assertThat(db.stored("x")).isNotEmpty().isEqualTo(before);

        db.run("ALTER TABLE x ATTACH PARTITION LIST '2026-11-10'");
        db.run("REFRESH MATERIALIZED VIEW x");
        assertThat(db.stored("x")).isEqualTo(db.query(PLAIN));
    }

    /// A refresh in the background of a view computed as a whole stores nothing for changes its TTL would drop, and
    /// all of it when a statement asks.
    @Test
    void aWholeViewIsNotRefreshedForWhatItsTtlDrops() {
        db.run("INSERT INTO t VALUES ('2026-11-20T05:00:00Z', 'a', 1)");
        db.run("CREATE MATERIALIZED VIEW x FULL REFRESH PARTITION BY DAY AS " + PLAIN);
        db.run("ALTER TABLE x SET TTL 2 DAYS");
        db.run("REFRESH MATERIALIZED VIEW x");
        final List<String> before = db.stored("x");
        assertThat(before).hasSize(1);
        db.run("INSERT INTO t VALUES ('2026-11-20T06:00:00Z', 'a', 2)");

        final TimeSpans dropped = span("2026-11-10T00:00:00Z", "2026-11-11T00:00:00Z");
        assertThat(db.refresh("x", dropped, true)).isZero();
        assertThat(db.stored("x")).isEqualTo(before);
        db.refresh("x", dropped, false);
        assertThat(db.stored("x")).hasSize(2);
    }

    /// Two hours that fit the memory budget one at a time are stored one at a time.
    @Test
    void twoBucketsThatDoNotFitTogetherAreStoredApart() {
        createLarge();
        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + LARGE_HOURLY);
        final AtomicInteger plans = new AtomicInteger();

        ScopedValue.where(ViewRunner.AFTER_PLAN, plans::incrementAndGet).run(() -> QueryMemory.scoped(
                new QueryMemory.Budget(3L << 20), () -> db.run("REFRESH MATERIALIZED VIEW w")));
        // both hours, refused, then each
        assertThat(plans.get()).isEqualTo(3);
        assertThat(db.stored("w")).hasSize(40_000).containsExactlyInAnyOrderElementsOf(db.query(LARGE_HOURLY));
    }

    /// A view computed as a whole that does not fit the memory budget is refused for that, once, and keeps its rows.
    @Test
    void aWholeViewThatDoesNotFitIsTriedOnce() {
        createLarge();
        db.run("CREATE MATERIALIZED VIEW x FULL REFRESH PARTITION BY DAY AS SELECT ts, id, v FROM b"
                + " ORDER BY v, id LIMIT 30000");
        db.run("REFRESH MATERIALIZED VIEW x");
        final List<String> before = db.stored("x");
        assertThat(before).hasSize(30_000);
        db.run("INSERT INTO b VALUES ('2026-11-10', 0, 0)");
        final AtomicInteger plans = new AtomicInteger();

        assertThatThrownBy(() -> ScopedValue.where(ViewRunner.AFTER_PLAN, plans::incrementAndGet).run(() ->
                QueryMemory.scoped(new QueryMemory.Budget(1L << 19), () -> db.run("REFRESH MATERIALIZED VIEW x"))))
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOverMemory()).isTrue());
        assertThat(plans.get()).isEqualTo(1);
        assertThat(db.stored("x")).isEqualTo(before);
        assertThat(db.status("x").reason()).isNull();
    }

    /// A view that says why it cannot be stored goes on saying so when its next refresh is refused for memory.
    @Test
    void aRefusalForMemoryKeepsTheReason() {
        db.run("CREATE TABLE b (ts TIMESTAMP, id LONG, v LONG, at TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO b (ts, id, v) VALUES ('2026-11-09', 0, 0)");
        db.run("CREATE MATERIALIZED VIEW x FULL REFRESH PARTITION BY DAY AS SELECT at, id, v FROM b"
                + " ORDER BY v, id LIMIT 30000");
        db.run("REFRESH MATERIALIZED VIEW x");
        assertThat(db.status("x").reason()).contains("NULL time");
        db.run("INSERT INTO b SELECT timestamp_sequence('2026-11-10', 180000), x, x % 7,"
                + " timestamp_sequence('2026-11-10', 180000) FROM long_sequence(40000)");
        // the row without a time goes
        db.run("ALTER TABLE b DROP PARTITION LIST '2026-11-09'");

        assertThatThrownBy(() -> QueryMemory.scoped(new QueryMemory.Budget(1L << 19),
                () -> db.run("REFRESH MATERIALIZED VIEW x"))).isInstanceOfSatisfying(CdbException.class,
                        e -> assertThat(e.isOverMemory()).isTrue());
        assertThat(db.status("x").reason()).contains("NULL time");
    }

    /// A refresh that finds no memory while another query holds it goes on with a part of the view, and with the other
    /// once that query has ended: every row is stored.
    @Test
    void aViewIsStoredInPartsWhileAnotherQueryHoldsTheMemory() throws InterruptedException {
        createLarge();
        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + LARGE_HOURLY);
        final long bytes = 16L << 20;
        final QueryMemory.Budget budget = new QueryMemory.Budget(bytes);
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean released = new AtomicBoolean();
        final Thread holder = Thread.ofPlatform().name("test-view-memory").start(() -> QueryMemory.scoped(budget,
                () -> {
                    QueryMemory.current().add(bytes);
                    held.countDown();
                    released.set(reached(release));
                    return null;
                }));
        final AtomicInteger parts = new AtomicInteger();
        try {
            await(held);
            ScopedValue.where(ViewRunner.AFTER_PLAN, () -> {
                if (parts.incrementAndGet() == 2) {
                    release.countDown();
                    join(holder);
                }
            }).run(() -> QueryMemory.scoped(budget, () -> db.run("REFRESH MATERIALIZED VIEW w")));
        } finally {
            release.countDown();
        }
        assertThat(holder.join(BOUND)).isTrue();
        assertThat(released.get()).isTrue();
        assertThat(parts.get()).isEqualTo(3);
        assertThat(db.stored("w")).hasSize(40_000).containsExactlyInAnyOrderElementsOf(db.query(LARGE_HOURLY));
    }

    /// The state of a view joined to the newest row before is lost, and a day of its table dropped: a full refresh
    /// keeps the rows of that day, which only the table they are of gives, whatever the other still holds.
    @ParameterizedTest
    @ValueSource(strings = {"u", "t"})
    void aRepairKeepsTheRowsOfADroppedDay(final String looked) throws IOException {
        db.run("CREATE TABLE u (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO u SELECT * FROM t");
        final String query = "SELECT a.ts, a.k, a.v, b.v AS other FROM t a ASOF JOIN " + looked
                + " b ON (k) TOLERANCE 1h";
        db.run("CREATE MATERIALIZED VIEW j PARTITION BY DAY AS " + query);
        db.run("REFRESH MATERIALIZED VIEW j");
        final String first = "SELECT * FROM j WHERE ts < '2026-11-11'";
        final List<String> dropped = db.query(first);
        db.run("ALTER TABLE t DROP PARTITION LIST '2026-11-10'");
        loseState();

        db.run("REFRESH MATERIALIZED VIEW j FULL");
        assertThat(db.status("j").invalidityOrNull()).isNull();
        assertThat(db.query(first)).isNotEmpty().isEqualTo(dropped);
        db.run("INSERT INTO t VALUES ('2026-11-11T12:00:00Z', 'a', 77)");
        final String second = " WHERE ts >= '2026-11-11T02'";
        assertThat(db.query("SELECT * FROM j" + second)).isNotEmpty()
                .isEqualTo(db.query("SELECT * FROM (" + query + ')' + second));
    }

    /// A partition of the view kept aside is no row the repair of its state has to keep: nothing is said to be gone
    /// for it.
    @Test
    void aRepairLeavesADetachedPartitionOut() throws IOException {
        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
        db.run("REFRESH MATERIALIZED VIEW w");
        db.run("ALTER TABLE w DETACH PARTITION LIST '2026-11-10'");
        db.run("ALTER TABLE t DROP PARTITION LIST '2026-11-10'");
        loseState();

        db.run("REFRESH MATERIALIZED VIEW w FULL");
        assertThat(db.store.views().dirty("w").removed().values()).allMatch(TimeSpans::isEmpty);
    }

    /// A listing of the tables that is cancelled while it waits for a commit to be applied ends with that: the table
    /// is not left out as one dropped meanwhile.
    @Test
    void aCancelledListingIsNotAnswered() throws ReflectiveOperationException {
        final CdbCancel cancel = new CdbCancel();
        final Thread reader = Thread.currentThread();
        // nothing is applied while it is held
        final ReentrantLock applying = applyLock("t");
        applying.lock();
        try {
            db.run("INSERT INTO t VALUES ('2026-11-11T12:00:00Z', 'a', 77)");
            final Thread canceller = Thread.ofPlatform().name("test-view-cancel").start(() -> {
                awaitTrue(() -> reader.getState() == Thread.State.TIMED_WAITING);
                cancel.cancel();
            });
            ScopedValue.where(Store.READ_CANCEL, cancel).run(() -> assertThatThrownBy(() ->
                    db.query("SELECT * FROM tables()")).isInstanceOfSatisfying(CdbException.class,
                            e -> assertThat(e.isCancellation()).isTrue()));
            join(canceller);
        } finally {
            applying.unlock();
        }
    }

    private static void join(final Thread thread) {
        try {
            assertThat(thread.join(BOUND)).isTrue();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }

    // action, run the first time alone
    private static Runnable once(final Runnable action) {
        final AtomicInteger runs = new AtomicInteger();
        return () -> {
            if (runs.getAndIncrement() == 0) {
                action.run();
            }
        };
    }

    // whether latch came down in time, for a thread that is not the test's
    private static boolean reached(final CountDownLatch latch) {
        try {
            return latch.await(BOUND.toSeconds(), TimeUnit.SECONDS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // the lock whoever applies the commits of table holds
    private ReentrantLock applyLock(final String table) throws ReflectiveOperationException {
        final Field tables = Store.class.getDeclaredField("tables");
        tables.setAccessible(true);
        final Object state = ((Map<?, ?>) tables.get(db.store)).get(table);
        final Field lock = state.getClass().getDeclaredField("applyLock");
        lock.setAccessible(true);
        return (ReentrantLock) lock.get(state);
    }

    // the table b: two hours of 20 000 rows, each of its own id
    private void createLarge() {
        db.run("CREATE TABLE b (ts TIMESTAMP, id LONG, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO b SELECT timestamp_sequence('2026-11-10', 180000), x, x % 7 FROM long_sequence(40000)");
    }

    // opens the store again with the state of its one view unreadable
    private void loseState() throws IOException {
        db.close();
        Files.writeString(stateFile(), "format=9\n");
        db = new Db(root);
    }

    // where the state of its one view is
    private Path stateFile() throws IOException {
        try (final Stream<Path> files = Files.walk(root)) {
            return files.filter(file -> file.endsWith(ViewFiles.VIEW)).findFirst().orElseThrow();
        }
    }
}
