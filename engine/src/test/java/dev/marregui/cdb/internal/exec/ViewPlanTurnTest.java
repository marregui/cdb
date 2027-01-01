package dev.marregui.cdb.internal.exec;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.StreamHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;

import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.STOP_SECONDS;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.open;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.append;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.waitsForPlan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// When a view is planned again, and who waits for it: a change told of before, during and after a plan, a plan that
/// ends while another thread waits, one that fails or is cancelled, and one under the definitions of another store.
class ViewPlanTurnTest {

    private static final int ROUNDS = 21;
    // a thread that is not woken looks again 50 ms after it began to wait, which is when the plan ends here; measured
    // over the rounds as a median, so a few that the machine holds up do not count
    private static final long WOKEN_NANOS = TimeUnit.MILLISECONDS.toNanos(20L);

    @TempDir
    private Path root;

    /// A change of columns is announced, the view is planned, and the change ends, here as one that failed and left
    /// the columns as they were: the view is planned once more, as its plan can have come before the change held.
    @Test
    void aChangeThatEndsAfterAPlanIsPlannedAgain() {
        try (final Db db = open(root)) {
            final Views views = db.store.views();
            final AtomicInteger plans = new AtomicInteger();
            views.plan("joined", () -> {
            });
            views.columnsChanging("t");
            views.plan("joined", plans::incrementAndGet);
            assertThat(plans).hasValue(1);
            views.columnsChanged("t");
            views.plan("joined", plans::incrementAndGet);
            assertThat(plans).hasValue(2);
            views.plan("joined", plans::incrementAndGet);
            assertThat(plans).hasValue(2);
        }
    }

    /// A change announced while the view is planned is not one that plan saw: the view is planned again after it.
    @Test
    void aChangeDuringAPlanIsPlannedAfterIt() {
        try (final Db db = open(root)) {
            final Views views = db.store.views();
            final AtomicInteger plans = new AtomicInteger();
            views.columnsChanging("t");
            views.plan("joined", () -> views.columnsChanging("t"));
            views.plan("joined", plans::incrementAndGet);
            assertThat(plans).hasValue(1);
        }
    }

    /// A plan of the refresher is cancelled while the refresher goes on: it is tried again as one that failed.
    @Test
    void aCancelledPlanIsTriedAgain() {
        final AtomicInteger tries = new AtomicInteger();
        final AtomicInteger planned = new AtomicInteger();
        try (final Db db = open(root); final ViewRefresher refresher = new ViewRefresher(db.store, "turn")) {
            refresher.planner = view -> {
                if (view.equals("joined")) {
                    if (tries.incrementAndGet() == 1) {
                        throw CdbException.queryCancelled();
                    }
                    ViewRunner.planChanged(view, db.store);
                    planned.incrementAndGet();
                }
            };
            refresher.start();
            append(db, "w");
            awaitTrue(() -> planned.get() > 0);
            assertThat(db.store.views().statuses()).filteredOn(s -> s.def().name().equals("joined"))
                    .extracting(Views.Status::invalidityOrNull).containsExactly(Views.Invalidity.NOT_PLANNED);
        }
    }

    /// What tells the refresher of work while a failed plan waits does not put the next try off: it comes as its wait
    /// ends, and not an idle look later. The first round in time is enough, as a loaded machine only makes one later.
    @Test
    void aSignalDoesNotPutTheNextTryOff() {
        final AtomicBoolean passes = new AtomicBoolean();
        final AtomicInteger planned = new AtomicInteger();
        final List<Long> triesNanos = new CopyOnWriteArrayList<>();
        long bestNanos = Long.MAX_VALUE;
        try (final Db db = open(root); final ViewRefresher refresher = new ViewRefresher(db.store, "turn")) {
            refresher.planner = view -> {
                if (view.equals("joined")) {
                    if (passes.get()) {
                        planned.incrementAndGet();
                    } else {
                        triesNanos.add(System.nanoTime());
                        throw new IllegalStateException("injected");
                    }
                }
            };
            refresher.start();
            for (int i = 0; i < 5 && bestNanos > ViewRefresher.RETRY_NANOS * 3L / 2L; i++) {
                triesNanos.clear();
                passes.set(false);
                final int before = planned.get();
                refresher.columnsChanged("joined");
                awaitTrue(() -> !triesNanos.isEmpty());
                final long signalNanos = triesNanos.getFirst() + ViewRefresher.RETRY_NANOS * 4L / 5L;
                while (signalNanos - System.nanoTime() > 0L) {
                    LockSupport.parkNanos(signalNanos - System.nanoTime());
                }
                refresher.columnsChanged("spares");
                awaitTrue(() -> triesNanos.size() > 1);
                bestNanos = Math.min(bestNanos, triesNanos.get(1) - triesNanos.getFirst());
                passes.set(true);
                awaitTrue(() -> planned.get() > before);
            }
        }
        // put off, it comes an idle look of 1 s after the signal, 1.8 s after the first try
        assertThat(bestNanos).isBetween(ViewRefresher.RETRY_NANOS, ViewRefresher.RETRY_NANOS * 3L / 2L);
    }

    /// The wait after a failure doubles from one second and stays at one minute, however many failures came before.
    @Test
    void theWaitAfterAFailureHasALongest() throws Exception {
        final Method wait = ViewRefresher.class.getDeclaredMethod("retryNanos", int.class);
        wait.setAccessible(true);
        for (int failures = 0; failures < 6; failures++) {
            assertThat(wait.invoke(null, failures)).isEqualTo(TimeUnit.SECONDS.toNanos(1L << failures));
        }
        for (final int failures : new int[]{6, 7, 30, 63, 64, Integer.MAX_VALUE}) {
            assertThat(wait.invoke(null, failures)).isEqualTo(TimeUnit.SECONDS.toNanos(60L));
        }
    }

    /// A thread that waits for another's plan of the view is woken as that plan ends, whether it succeeds or fails.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPlanThatEndsWakesWhoWaitsForIt(final boolean fails) throws Exception {
        final long[] wokenNanos = new long[ROUNDS];
        try (final Db db = open(root); final BoundedPool others = new BoundedPool("ViewPlanTurnTest-other", 2)) {
            final Views views = db.store.views();
            for (int i = 0; i < ROUNDS; i++) {
                views.columnsChanging("t");
                final CountDownLatch planning = new CountDownLatch(1);
                final CountDownLatch goOn = new CountDownLatch(1);
                final AtomicReference<Thread> waiter = new AtomicReference<>();
                final Future<?> plan = others.submit(() -> views.plan("joined", () -> {
                    planning.countDown();
                    await(goOn);
                    if (fails) {
                        throw new IllegalStateException("injected");
                    }
                }));
                await(planning);
                final Future<Long> woken = others.submit(() -> {
                    waiter.set(Thread.currentThread());
                    views.plan("joined", () -> {
                    });
                    return System.nanoTime();
                });
                final long startNanos = System.nanoTime();
                // looked at without a pause, so that the plan ends as soon as the wait has begun
                while (waiter.get() == null || !waitsForPlan(waiter.get())) {
                    assertThat(System.nanoTime() - startNanos).isLessThan(TimeUnit.SECONDS.toNanos(STOP_SECONDS));
                    Thread.onSpinWait();
                }
                final long endedNanos = System.nanoTime();
                goOn.countDown();
                wokenNanos[i] = woken.get(STOP_SECONDS, TimeUnit.SECONDS) - endedNanos;
                if (fails) {
                    assertThatThrownBy(() -> plan.get(STOP_SECONDS, TimeUnit.SECONDS))
                            .hasRootCauseInstanceOf(IllegalStateException.class);
                } else {
                    plan.get(STOP_SECONDS, TimeUnit.SECONDS);
                }
            }
        }
        Arrays.sort(wokenNanos);
        assertThat(wokenNanos[ROUNDS / 2]).isLessThan(WOKEN_NANOS);
    }

    /// A view whose bucket has no unit, as release 1.16.0 took one, is not refreshed again and again in the
    /// background: no refresh of it can hold, and each try would be logged.
    @Test
    void aViewWithoutAUnitIsLeftAlone() throws Exception {
        try (final Db db = open(root)) {
            db.run("CREATE MATERIALIZED VIEW w REFRESH ON COMMIT PARTITION BY DAY AS SELECT"
                    + " timestamp_floor('1h', ts) AS b, sum(v) AS s FROM t GROUP BY b");
        }
        final Path meta = root.resolve("w").resolve(TableFiles.META);
        final TableDef made = TableFiles.decodeMeta(Files.readString(meta), meta.toString());
        final ViewInput in = made.view().inputs().getFirst();
        Files.writeString(meta, TableFiles.encodeMeta(made.withView(new ViewDef(
                made.view().query().replace("'1h'", "'1-'"), made.view().refresh(),
                List.of(new ViewInput(in.table(), in.mapping(), 1, null, 0, 0))))));
        final List<String> logged = new CopyOnWriteArrayList<>();
        final AtomicInteger passes = new AtomicInteger();
        final Logger logger = Logger.getLogger(ViewRefresher.class.getName());
        final Handler handler = new StreamHandler() {

            @Override
            public synchronized void publish(final LogRecord record) {
                logged.add(record.getMessage());
            }
        };
        logger.addHandler(handler);
        try (final Db db = new Db(root); final ViewRefresher refresher = new ViewRefresher(db.store, "turn")) {
            refresher.statuses = () -> {
                passes.incrementAndGet();
                return db.store.views().statuses();
            };
            refresher.start();
            db.run("INSERT INTO t (ts, k, v) VALUES ('2026-11-10T01:00:00Z', 'a', 1)");
            // a later pass begins once the one that would refresh the view has ended
            awaitTrue(() -> passes.get() > 3);
        } finally {
            logger.removeHandler(handler);
        }
        assertThat(logged).isEmpty();
    }

    /// A statement planned under the definitions of one store reads a view of another: the first store's tables say
    /// nothing of it, though one had a view of that name.
    @Test
    void theDefinitionsOfAnotherStoreDoNotRefuseARead() {
        try (final Db planned = open(root.resolve("planned")); final Db read = open(root.resolve("read"))) {
            planned.run("DROP MATERIALIZED VIEW joined");
            final Store.PlannedDefs defs = planned.store.plannedDefs();
            final Plan plan = read.plan(READ);
            assertThat(ScopedValue.where(Store.PLANNED_UNDER, defs)
                    .call(() -> ViewReads.expand(plan, read.store).reads())).hasSize(1);
        }
    }
}
