package dev.marregui.cdb.internal.exec;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.exec.ViewColumnWindowTest.Told;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.JOINED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.LISTED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ_SPARES;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.SPARES;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.STOP_SECONDS;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.open;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.outcome;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.append;
import static org.assertj.core.api.Assertions.assertThat;

/// A change of a table's columns is counted before it can be read and once it is done: whoever comes between the two
/// plans the views that read the table, and the refresher is told by the second alone.
class ViewColumnCountTest {

    @TempDir
    private Path root;

    /// A thread looks at the columns of t with w, w goes, and the thread then plans the view: it is valid, and recorded
    /// as planned under w. An appender adds w again: before it is done with its commit, the view is listed invalid, as
    /// its query is refused.
    @Test
    void anAppendedColumnBringsBackThoseOfALatePlan() throws Exception {
        final List<String> seen = new ArrayList<>();
        try (final Db db = open(root); final BoundedPool other = new BoundedPool("ViewColumnCountTest-other", 1)) {
            final String stored = String.valueOf(db.query(READ));
            db.run("ALTER TABLE t ADD COLUMN w LONG");
            assertThat(db.query(LISTED)).containsExactly("invalid");
            // the columns of c are looked at after those of t, so its lock holds the thread between the two
            final ReentrantLock lockOfC = lockOf(db.store, "c");
            final Future<?> latePlan;
            lockOfC.lock();
            try {
                latePlan = other.submit(() -> ViewRunner.planChanged("joined", db.store));
                awaitTrue(lockOfC::hasQueuedThreads);
                db.run("ALTER TABLE t DROP COLUMN w");
                assertThat(lockOfC.hasQueuedThreads())
                        .as("window missed: the late plan is held at the lock of c until w is gone").isTrue();
            } finally {
                lockOfC.unlock();
            }
            latePlan.get(STOP_SECONDS, TimeUnit.SECONDS);
            assertThat(db.status("joined").reason()).isNull();
            assertThat(db.store.def("t").columnIndex("w")).isNegative();
            assertThat(plannedUnder(db.store, "joined", "t"))
                    .as("window missed: the late plan is recorded under the columns of t with w").contains("w");
            db.store.views().listen(new Told(() -> {
                if (seen.isEmpty() && db.store.def("t").columnIndex("w") >= 0) {
                    for (final String sql : List.of(JOINED, READ, LISTED)) {
                        seen.add(outcome(() -> other.submit(() -> outcome(() -> db.query(sql)))
                                .get(STOP_SECONDS, TimeUnit.SECONDS)));
                    }
                }
            }));
            append(db, "w");
            assertThat(seen).hasSize(3);
            assertThat(seen.getFirst()).startsWith("failed");
            assertThat(seen.get(1)).isEqualTo(stored);
            assertThat(seen.getLast()).isEqualTo("[invalid]");
        }
    }

    /// A column the view reads is added while another thread plans the view: the statement ends before that plan does,
    /// and the next read plans the view again and answers the query's rows.
    @Test
    void aStatementDoesNotWaitForAnotherThreadsPlan() throws Exception {
        final CountDownLatch planning = new CountDownLatch(1);
        final CountDownLatch goOn = new CountDownLatch(1);
        final AtomicInteger plans = new AtomicInteger();
        try (final Db db = open(root); final BoundedPool other = new BoundedPool("ViewColumnCountTest-other", 1)) {
            final List<String> stored = db.query(READ_SPARES);
            db.run("ALTER TABLE t DROP COLUMN spare");
            append(db, "extra");
            final Future<?> plan = other.submit(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                planning.countDown();
                await(goOn);
            }).run(() -> ViewRunner.planChanged("spares", db.store)));
            try {
                await(planning);
                // one that waited would be refused, as the plan goes on only after it
                db.run("ALTER TABLE t ADD COLUMN spare LONG");
                assertThat(plan.isDone()).isFalse();
                assertThat(db.status("spares").invalidityOrNull()).isEqualTo(Views.Invalidity.NOT_PLANNED);
            } finally {
                goOn.countDown();
            }
            plan.get(STOP_SECONDS, TimeUnit.SECONDS);
            append(db, "spare");
            final List<String> read = ScopedValue.where(ViewRunner.AFTER_REPLAN, plans::incrementAndGet)
                    .call(() -> db.query(READ_SPARES));
            assertThat(plans).hasPositiveValue();
            assertThat(read).isEqualTo(db.query(SPARES)).isNotEqualTo(stored);
            assertThat(db.status("spares").reason()).isNull();
        }
    }

    /// The count before a change tells the refresher nothing; the one after it does, and the refresher plans the view
    /// with no read of it.
    @Test
    void theRefresherIsToldOnceTheChangeIsDone() {
        final List<String> told = new CopyOnWriteArrayList<>();
        final Set<String> planned = ConcurrentHashMap.newKeySet();
        try (final Db db = open(root); final ViewRefresher refresher = new ViewRefresher(db.store, "count")) {
            refresher.planner = view -> {
                ViewRunner.planChanged(view, db.store);
                planned.add(view);
            };
            refresher.start();
            db.store.views().listen(new Recorded(refresher, told));
            db.store.views().columnsChanging("t");
            // a listener is told on the thread of the change
            assertThat(told).isEmpty();
            append(db, "w");
            assertThat(told).containsExactlyInAnyOrder("joined", "spares");
            awaitTrue(() -> planned.containsAll(told));
            // read from the state itself, which plans nothing
            assertThat(db.status("joined").invalidityOrNull()).isEqualTo(Views.Invalidity.NOT_PLANNED);
            assertThat(db.status("spares").reason()).isNull();
        }
    }

    // the lock a read of the table's columns takes
    private static ReentrantLock lockOf(final Store store, final String table) throws ReflectiveOperationException {
        return (ReentrantLock) valueOf(((Map<?, ?>) valueOf(store, "tables")).get(table), "lock");
    }

    // the names of the columns of table that the last plan of view is recorded under
    private static List<String> plannedUnder(final Store store, final String view, final String table)
            throws ReflectiveOperationException {
        final Object state = ((Map<?, ?>) valueOf(store.views(), "states")).get(view);
        return ((List<?>) ((Map<?, ?>) valueOf(state, "plannedUnder")).get(table)).stream()
                .map(column -> ((ColumnDef) column).name()).toList();
    }

    private static Object valueOf(final Object owner, final String name) throws ReflectiveOperationException {
        final Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    /// Adds each view whose inputs' columns changed to `told`, and passes everything on to `next`.
    private record Recorded(Views.Listener next, List<String> told) implements Views.Listener {

        @Override
        public void columnsChanged(final String view) {
            told.add(view);
            next.columnsChanged(view);
        }

        @Override
        public void dirty(final String view) {
            next.dirty(view);
        }

        @Override
        public void requested(final String view, final TimeSpans output) {
            next.requested(view, output);
        }
    }
}
