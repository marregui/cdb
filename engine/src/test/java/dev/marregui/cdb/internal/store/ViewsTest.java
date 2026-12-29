package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;

import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.B;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY1;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY2;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.MV;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.change;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.membership;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.refresh;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.row;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.sums;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.QUERY;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The views of an open store against their tables: who is told of a change and when, which view is which after one is
/// made again, and what a view reads as when its table was made again, lost many days, or has no space left.
class ViewsTest {

    private static final long LIMIT_BYTES = 400_000L;
    // no test holds a writer across another's request: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // past the ten seconds a new view waits for a commit under way
    private static final long REFUSED_WAIT_MILLIS = 30_000L;
    // every step takes milliseconds; this only bounds one that hangs, below the 30 s a plan is waited for
    private static final long STOP_SECONDS = 10L;
    // a wake-up is early in the first round on an idle machine; the others are for a loaded one
    private static final int WAKE_ROUNDS = 100;
    // half the 50 ms after which a thread that waits for a plan looks by itself
    private static final long WOKEN_NANOS = TimeUnit.MILLISECONDS.toNanos(25L);

    /// A new view waits for a commit to its table that is under way, and is refused when that takes too long. One that
    /// is there already is said to be so at once.
    @Test
    void aNewViewWaitsForACommitUnderWay(@TempDir final Path root) throws Exception {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            final TableState table = state(store);
            table.applyLock.lock();
            try {
                assertThatThrownBy(() -> createAside(store, false).get(REFUSED_WAIT_MILLIS, TimeUnit.MILLISECONDS))
                        .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(CdbException.class);
            } finally {
                table.applyLock.unlock();
            }
            assertThat(store.create(MV, false)).isTrue();

            table.applyLock.lock();
            try {
                assertThat(createAside(store, true).get(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isFalse();
            } finally {
                table.applyLock.unlock();
            }
        }
    }

    /// A plan that fails wakes the thread that waits for it at once, which then plans the view: it does not sleep until
    /// it next looks by itself. A loaded machine can only make a wake-up later, so one early one of many is enough.
    @Test
    void aPlanThatFailsWakesItsWaiter(@TempDir final Path root) throws Exception {
        long leastNanos = Long.MAX_VALUE;
        for (int round = 0; round < WAKE_ROUNDS && leastNanos >= WOKEN_NANOS; round++) {
            leastNanos = Math.min(leastNanos, wakeNanos(root));
        }
        assertThat(leastNanos).isLessThan(WOKEN_NANOS);
    }

    /// A table whose folder is gone at an open is created again under its name: the view shows its rows.
    @Test
    void aTableMadeAgainAfterItsFolderWasLostIsRead(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
            commit(store, DAY1, 1L);
            commit(store, DAY2, 1L);
            refresh(store);
        }
        PowerCuts.delete(root.resolve(B.name()));
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            commit(store, DAY2, 9L);
            refresh(store);

            assertThat(sums(store, MV.name())).isEqualTo(sums(store, B.name()));
        }
    }

    /// A view is dropped as a thread is about to plan it: the view that is gone is not planned, and one made again
    /// under its name is planned once.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aViewGoneAsItsPlanStartsIsNotPlanned(final boolean madeAgain, @TempDir final Path root) {
        final Dropping tables = new Dropping();
        final Views views = new Views(tables);
        views.register(MV, root);
        tables.onLookup = () -> {
            views.forget(MV.name());
            if (madeAgain) {
                views.register(MV, root);
            }
        };
        final AtomicInteger plans = new AtomicInteger();

        views.plan(MV.name(), plans::incrementAndGet);
        assertThat(tables.onLookup).as("dropped").isNull();
        views.plan(MV.name(), plans::incrementAndGet);

        assertThat(plans).hasValue(madeAgain ? 1 : 0);
    }

    /// A view dropped and made again under its name is another one, and a view that is gone is none.
    @Test
    void aViewMadeAgainHasAnotherNumber(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
            final long first = store.views().created(MV.name());

            assertThat(first).isPositive();
            assertThat(store.views().created(MV.name())).isEqualTo(first);

            assertThat(store.dropView(MV.name(), WAIT_MILLIS)).isTrue();

            assertThat(store.views().created(MV.name())).isZero();

            store.create(MV, false);

            assertThat(store.views().created(MV.name())).isPositive().isNotEqualTo(first);
        }
    }

    /// Any row of the table can change all of a view with no range of its own: a partition dropped or detached marks
    /// it as a write does, and its listener is told once the rows are gone.
    @Test
    void aViewOfAllRowsIsMarkedByARemoval(@TempDir final Path root) {
        final TableDef view = new TableDef("whole", MV.columns(), 0, MV.partitionBy(), List.of(), 0L)
                .withView(new ViewDef(MV.view().query(), MV.view().refresh(),
                        List.of(new ViewInput(B.name(), ViewMapping.FULL, 0L, null, 0L, 0L))));
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(view, false);
            commit(store, DAY1, 1L);
            commit(store, DAY2, 1L);
            final TableState table = state(store);
            final List<Long> told = new ArrayList<>();
            store.views().listen(listener(() -> told.add(table.current().txn())));

            clear(store, view.name());
            assertThat(store.views().dirty(view.name()).input()).isEmpty();
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-01'");

            assertThat(store.views().dirty(view.name()).input()).containsEntry(B.name(), TimeSpans.of(DAY1, DAY1));
            assertThat(told.getLast()).isEqualTo(table.current().txn());

            clear(store, view.name());
            assertThat(store.views().dirty(view.name()).input()).isEmpty();
            membership(store, PartitionAction.DETACH);

            assertThat(store.views().dirty(view.name()).input()).containsEntry(B.name(), TimeSpans.of(DAY2, DAY2));
            assertThat(told.getLast()).isEqualTo(table.current().txn());
        }
    }

    /// Every other day of 2,100 is dropped, up to the 1,024 spans a set to compute holds apart and then past them;
    /// after each a row is added to every day left, and the view has it.
    @Test
    void daysBetweenManyDroppedOnesAreComputed(@TempDir final Path root) {
        final int days = 2_100;
        final LocalDate first = LocalDate.of(2020, 1, 1);
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            for (int d = 0; d < days; d += 100) {
                cdb.run(insert(first, d, Math.min(days, d + 100), 1));
                cdb.run("SELECT count(*) FROM b");
            }
            cdb.run("CREATE MATERIALIZED VIEW mv REFRESH ON READ PARTITION BY YEAR AS " + QUERY);
            cdb.run("REFRESH MATERIALIZED VIEW mv");
            final List<String> wrong = new ArrayList<>();
            for (final int[] range : new int[][] {{0, 2_048}, {2_048, days}}) {
                final StringBuilder drop = new StringBuilder("ALTER TABLE b DROP PARTITION LIST ");
                for (int d = range[0]; d < range[1]; d += 2) {
                    drop.append(d == range[0] ? "'" : ", '").append(first.plusDays(d)).append('\'');
                }
                cdb.run(drop.toString());
                for (int d = 1; d < days; d += 200) {
                    cdb.run(insert(first, d, Math.min(days, d + 200), 2));
                    cdb.run("SELECT count(*) FROM b");
                }
                final String check = "SELECT count(*), count(*) FROM (" + QUERY + ") q JOIN mv ON q.ts = mv.ts"
                        + " WHERE q.total != mv.total";
                final long read = cdb.run(check).getLong(0, 0);
                cdb.run("REFRESH MATERIALIZED VIEW mv");
                final long refreshed = cdb.run(check).getLong(0, 0);
                if (read + refreshed != 0L) {
                    wrong.add("dropped=" + range[1] / 2 + " wrongRead=" + read + " wrongRefreshed=" + refreshed);
                }
            }
            assertThat(wrong).isEmpty();
        }
    }

    /// Rows are refused at the store's limit; the table still takes a DELETE, and the view reads as its query, after a
    /// reopen too.
    @Test
    void readsAsItsQueryAtTheStoresLimit(@TempDir final Path root) {
        try (final Cdb cdb = Cdb.open(root, new CdbOptions(0L, LIMIT_BYTES))) {
            cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE MATERIALIZED VIEW mv REFRESH ON READ PARTITION BY DAY AS " + QUERY);
            boolean refused = false;
            for (int i = 0; i < 10_000 && !refused; i++) {
                final StringBuilder rows = new StringBuilder("INSERT INTO b VALUES ");
                for (int r = 0; r < 500; r++) {
                    rows.append(r == 0 ? "" : ", ").append("('2026-11-0").append(1 + i % 5).append("T01:00:00Z', 1)");
                }
                try {
                    cdb.run(rows.toString());
                } catch (final CdbException _) {
                    refused = true;
                }
            }
            assertThat(refused).isTrue();
            try {
                cdb.run("REFRESH MATERIALIZED VIEW mv");
            } catch (final CdbException _) {
                // no space to store it: reads compute what is marked
            }
            assertReadsAsItsQuery(cdb);
            cdb.run("DELETE FROM b WHERE ts < '2026-11-04'");
            assertReadsAsItsQuery(cdb);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertReadsAsItsQuery(cdb);
        }
    }

    /// The listener is told again once a commit that goes past the log can be read: a refresh it starts then has it.
    @Test
    void tellsTheListenerOnceADirectCommitCanBeRead(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
            final TableState table = state(store);
            final List<Long> told = new ArrayList<>();
            store.views().listen(listener(() -> told.add(table.current().txn())));
            store.directRows = 1;
            commit(store, DAY1, 1L);

            assertThat(told).isNotEmpty();
            assertThat(told.getLast()).isEqualTo(table.current().txn()).isPositive();
        }
    }

    // the table b
    static TableState state(final Store store) {
        for (final TableState state : store.states()) {
            if (state.key.equals(B.name())) {
                return state;
            }
        }
        throw new AssertionError("no table [table=" + B.name() + ']');
    }

    private static void assertReadsAsItsQuery(final Cdb cdb) {
        assertThat(text(cdb.run("SELECT * FROM mv ORDER BY ts"))).isEqualTo(text(cdb.run(QUERY + " ORDER BY ts")));
    }

    // takes away every mark, as a refresh that stored all would
    private static void clear(final Store store, final String view) {
        final Map<String, Long> upTo = store.views().begin(view);
        store.views().cleared(view, TimeSpans.ALL, Map.of(B.name(), TimeSpans.ALL), upTo);
    }

    private static void commit(final Store store, final long ts, final long value) {
        try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
            row(b, ts, value);
            b.commit();
        }
    }

    // a row for every step-th day from the day `from`
    private static FutureTask<Boolean> createAside(final Store store, final boolean ifNotExists) {
        final FutureTask<Boolean> created = new FutureTask<>(() -> store.create(MV, ifNotExists));
        Thread.ofVirtual().name("create-view-aside").start(created);
        return created;
    }

    private static String insert(final LocalDate first, final int from, final int to, final int step) {
        final StringBuilder sql = new StringBuilder("INSERT INTO b VALUES ");
        for (int d = from; d < to; d += step) {
            sql.append(d == from ? "('" : ", ('").append(first.plusDays(d)).append("T01:00:00Z', 1)");
        }
        return sql.toString();
    }

    private static Views.Listener listener(final Runnable onDirty) {
        return new Views.Listener() {
            @Override
            public void columnsChanged(final String view) {
                throw new AssertionError("no appender adds a column [view=" + view + ']');
            }

            @Override
            public void dirty(final String view) {
                onDirty.run();
            }

            @Override
            public void requested(final String view, final TimeSpans output) {
                throw new AssertionError("no read asks for output [view=" + view + ", output=" + output + ']');
            }
        };
    }

    // from the last look at the view of a thread that waits for a plan to the one after the plan fails
    private static long wakeNanos(final Path root) throws Exception {
        final Thread planner = Thread.currentThread();
        final List<Long> looksNanos = Collections.synchronizedList(new ArrayList<>());
        final Views views = new Views(new AbstractMap<>() {

            @Override
            public Set<Entry<String, TableState>> entrySet() {
                return Set.of();
            }

            // a thread looks the view's input up before each wait
            @Override
            public TableState get(final Object key) {
                if (Thread.currentThread() != planner) {
                    looksNanos.add(System.nanoTime());
                }
                return null;
            }
        });
        views.register(MV, root);
        final AtomicInteger plans = new AtomicInteger();
        final FutureTask<Void> waiting =
                new FutureTask<>(() -> views.plan(MV.name(), plans::incrementAndGet), null);
        final IllegalStateException injected = new IllegalStateException("injected");
        assertThatThrownBy(() -> views.plan(MV.name(), () -> {
            final Thread waiter = Thread.ofPlatform().daemon().name("ViewsTest-waiter").start(waiting);
            final long startNanos = System.nanoTime();
            while (waiter.getState() != Thread.State.TIMED_WAITING) {
                if (System.nanoTime() - startNanos > TimeUnit.SECONDS.toNanos(STOP_SECONDS)) {
                    throw new AssertionError("thread does not wait [state=" + waiter.getState() + ']');
                }
                LockSupport.parkNanos(100_000L);
            }
            throw injected;
        })).isSameAs(injected);
        waiting.get(STOP_SECONDS, TimeUnit.SECONDS);
        assertThat(plans).hasValue(1);
        return looksNanos.getLast() - looksNanos.get(looksNanos.size() - 2);
    }

    /// The tables of a store that has none; a lookup runs `onLookup` first, once.
    private static final class Dropping extends AbstractMap<String, TableState> {

        private Runnable onLookup;

        @Override
        public Set<Entry<String, TableState>> entrySet() {
            return Set.of();
        }

        @Override
        public TableState get(final Object key) {
            final Runnable once = onLookup;
            onLookup = null;
            if (once != null) {
                once.run();
            }
            return null;
        }
    }
}
