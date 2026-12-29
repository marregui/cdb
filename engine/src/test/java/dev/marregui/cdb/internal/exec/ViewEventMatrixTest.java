package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.beforeTxnReplace;
import static org.assertj.core.api.Assertions.assertThat;

/// Each thing that can happen to a view, at each step of a refresh of it: what the view answers right after, after one
/// more refresh and after the store is opened again is what its query answers.
class ViewEventMatrixTest {

    // every step takes milliseconds; this only bounds one that hangs
    private static final long JOIN_MILLIS = TimeUnit.SECONDS.toMillis(60L);
    private static final String OTHER = HOURLY.replace("sum(v)", "max(v)");
    // it plans whatever columns t has, and counts by all of them
    private static final String STAR = "SELECT ts, count() AS n FROM (SELECT DISTINCT * FROM t) SAMPLE BY 1h";

    @TempDir
    private Path root;

    /// Every event at every step, for a view stored by partition and for one stored whole.
    @ParameterizedTest
    @MethodSource("rows")
    void theViewAnswersItsQuery(final boolean whole, final Step step, final Event event) throws Exception {
        final AtomicReference<Throwable> refreshed = new AtomicReference<>();
        final AtomicReference<Throwable> happened = new AtomicReference<>();
        final CdbCancel cancel = new CdbCancel();
        final AtomicBoolean fired = new AtomicBoolean();
        final List<List<String>> frozen = new ArrayList<>();
        Db db = new Db(root);
        try {
            final Db first = db;
            db.createBase();
            db.run(create(whole, event == Event.COLUMN_GONE ? STAR : HOURLY));
            db.run("REFRESH MATERIALIZED VIEW w");
            frozen.add(day10(db.stored("w")));
            db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 1000), ('2026-11-11T01:00:00Z', 'a', 9), "
                    + "('2026-11-11T01:00:00Z', 'a', 10)");
            frozen.add(day10(db.query(HOURLY)));
            final Thread actor = new Thread(() -> {
                try {
                    act(first, event, whole);
                } catch (final Throwable e) {
                    happened.set(e);
                }
            }, "actor");
            final Runnable fire = () -> {
                if (!fired.compareAndSet(false, true)) {
                    return;
                }
                if (event == Event.CANCEL) {
                    cancel.cancel();
                } else if (event == Event.ERROR) {
                    throw new OutOfMemoryError("injected");
                } else {
                    actor.start();
                    // ended, or waiting for what this refresh holds
                    awaitTrue(() -> actor.getState() == Thread.State.TERMINATED
                            || actor.getState() == Thread.State.TIMED_WAITING);
                }
            };
            final AtomicInteger plans = new AtomicInteger();
            final Runnable afterPlan = () -> {
                final int plan = plans.incrementAndGet();
                if (step == Step.PLANNED && plan == 1 || step == Step.BETWEEN && plan == 2) {
                    fire.run();
                }
            };
            final Thread refresher = new Thread(() -> {
                try {
                    ScopedValue.where(ViewRunner.AFTER_PLAN, afterPlan)
                            .where(ViewRunner.BEFORE_WRITER, at(step == Step.WAITING && event == Event.ERROR, fire))
                            .where(ViewRunner.BEFORE_REFLECTED, at(step == Step.REFLECTING, fire))
                            .run(() -> ViewRunner.refresh("w", TimeSpans.ALL, first.store, Db.NOW_MICROS,
                                    Db.context(cancel)));
                } catch (final Throwable e) {
                    refreshed.set(e);
                }
            }, "refresher");
            if (step == Step.WRITING) {
                StoreFiles.recorder = new SilentRecorder() {

                    @Override
                    public void created(final Path path) {
                        if (Thread.currentThread() == refresher && path.startsWith(root.resolve("w"))) {
                            fire.run();
                        }
                    }
                };
            }
            if (step == Step.REPLACING) {
                beforeTxnReplace(db.store, () -> {
                    if (Thread.currentThread() == refresher) {
                        fire.run();
                    }
                });
            }
            // an error is thrown by the refresh itself, as it is about to wait
            if (step == Step.WAITING && event != Event.ERROR) {
                final CountDownLatch held = new CountDownLatch(1);
                final CountDownLatch go = new CountDownLatch(1);
                final Thread holder = new Thread(() -> {
                    try (final TableWriter _ = first.store.writer("w", 1_000L)) {
                        held.countDown();
                        await(go);
                    }
                }, "holder");
                holder.start();
                await(held);
                refresher.start();
                awaitTrue(() -> refresher.getState() == Thread.State.TIMED_WAITING);
                fire.run();
                go.countDown();
                holder.join(JOIN_MILLIS);
                assertThat(holder.isAlive()).as("the holder ended").isFalse();
            } else {
                refresher.start();
            }
            refresher.join(JOIN_MILLIS);
            assertThat(refresher.isAlive()).as("refresh ended").isFalse();
            actor.join(JOIN_MILLIS);
            assertThat(actor.isAlive()).as("event ended").isFalse();
            StoreFiles.recorder = null;
            assertThat(fired).isTrue();
            assertEnded(event, refreshed.get(), happened.get());
            if (event != Event.CLOSE) {
                check(db, event, frozen, "right after");
                if (event != Event.ERROR || refreshes(db)) {
                    check(db, event, frozen, "after one more refresh");
                }
            }
            db.close();
            db = new Db(root);
            check(db, event, frozen, "opened again");
            assertThat(event == Event.DROP || refreshes(db)).as("refreshes once opened again").isTrue();
            check(db, event, frozen, "opened again and refreshed");
        } finally {
            StoreFiles.recorder = null;
            db.close();
        }
    }

    // the event itself never fails; an error reaches the caller of the refresh, and nothing but a refusal else does
    private static void assertEnded(final Event event, final Throwable refreshed, final Throwable happened) {
        assertThat(happened).satisfiesAnyOf(e -> assertThat(e).isNull(),
                e -> assertThat(e).isInstanceOf(CdbException.class));
        if (event == Event.ERROR) {
            assertThat(refreshed).isInstanceOf(OutOfMemoryError.class).hasMessage("injected");
        } else {
            assertThat(refreshed).satisfiesAnyOf(e -> assertThat(e).isNull(),
                    e -> assertThat(e).isInstanceOf(CdbException.class));
        }
    }

    private static Stream<Arguments> rows() {
        final List<Arguments> rows = new ArrayList<>();
        for (final boolean whole : new boolean[] {false, true}) {
            for (final Step step : Step.values()) {
                for (final Event event : Event.values()) {
                    // stored whole there is one commit, and STAR can only be stored so
                    if (whole ? step != Step.BETWEEN : event != Event.COLUMN_GONE) {
                        rows.add(Arguments.of(whole, step, event));
                    }
                }
            }
        }
        return rows.stream();
    }

    private static void act(final Db db, final Event event, final boolean whole) {
        switch (event) {
            case DUPLICATE -> db.refresh("w", TimeSpans.ALL, false);
            case DUPLICATE_BACKGROUND -> db.refresh("w", TimeSpans.ALL, true);
            case DROP -> db.run("DROP MATERIALIZED VIEW w");
            case RECREATE -> {
                db.run("DROP MATERIALIZED VIEW w");
                db.run(create(whole, OTHER));
            }
            case RECREATE_AND_REFRESH -> {
                db.run("DROP MATERIALIZED VIEW w");
                db.run(create(whole, OTHER));
                db.run("INSERT INTO t VALUES ('2026-11-11T01:00:00Z', 'a', 5000)");
                db.refresh("w", TimeSpans.ALL, false);
                db.run("INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 6000)");
            }
            case COLUMN -> {
                db.run("ALTER TABLE t DROP COLUMN v");
                db.run("ALTER TABLE t ADD COLUMN v LONG");
            }
            case COLUMN_ADDED -> db.run("ALTER TABLE t ADD COLUMN extra LONG");
            case COLUMN_GONE -> db.run("ALTER TABLE t DROP COLUMN v");
            case COLUMN_REPLACED -> {
                db.run("ALTER TABLE t ADD COLUMN extra LONG");
                db.run("ALTER TABLE t RENAME COLUMN v TO other");
                db.run("ALTER TABLE t RENAME COLUMN extra TO v");
            }
            case LOGGED_COMMIT -> db.run(
                    "INSERT INTO t VALUES ('2026-11-10T01:00:00Z', 'a', 7), ('2026-11-11T01:00:00Z', 'b', 8)");
            case DIRECT_COMMIT -> db.run("UPDATE t SET v = v + 1000 WHERE k = 'a'");
            case BASE_PARTITION -> db.run("ALTER TABLE t DROP PARTITION LIST '2026-11-10'");
            case OWN_PARTITION -> db.run("ALTER TABLE w DROP PARTITION LIST '2026-11-10'");
            case CLOSE -> db.close();
            case CANCEL, ERROR -> throw new AssertionError("not the actor's");
        }
    }

    private static Runnable at(final boolean here, final Runnable fire) {
        return here ? fire : () -> {
        };
    }

    private static void check(final Db db, final Event event, final List<List<String>> frozen, final String when) {
        if (event == Event.DROP) {
            assertThat(db.store.def("w")).as(when).isNull();
            return;
        }
        final String query = switch (event) {
            case RECREATE, RECREATE_AND_REFRESH -> OTHER;
            case COLUMN_GONE -> STAR;
            default -> HOURLY;
        };
        final List<String> rows = db.query("SELECT * FROM w");
        if (event == Event.BASE_PARTITION && db.status("w").def().view().inputs().getFirst().bucketCount() > 0
                && !frozen.isEmpty() && !day10(rows).isEmpty()) {
            assertThat(day10(rows)).as(when).isIn(frozen);
            assertThat(rows.stream().filter(row -> !day10(rows).contains(row)).toList()).as(when)
                    .isEqualTo(db.query(query));
            return;
        }
        assertThat(rows).as(when).isEqualTo(db.query(query));
    }

    private static String create(final boolean whole, final String query) {
        return "CREATE MATERIALIZED VIEW w " + (whole ? "FULL REFRESH " : "") + "PARTITION BY DAY AS " + query;
    }

    // the rows of the first day: times are microseconds, eleven past midnight the next is the first of the second
    private static List<String> day10(final List<String> rows) {
        final long end = ViewRefreshTest.micros("2026-11-11T00:00:00Z");
        return rows.stream().filter(row -> Long.parseLong(row.substring(0, row.indexOf('|'))) < end).toList();
    }

    private static boolean refreshes(final Db db) {
        try {
            db.run("REFRESH MATERIALIZED VIEW w");
            return true;
        } catch (final CdbException _) {
            return false;
        }
    }

    private enum Event {
        DUPLICATE, DUPLICATE_BACKGROUND, DROP, RECREATE, RECREATE_AND_REFRESH, COLUMN, COLUMN_ADDED, COLUMN_GONE,
        COLUMN_REPLACED, LOGGED_COMMIT, DIRECT_COMMIT, BASE_PARTITION, OWN_PARTITION, CLOSE, CANCEL, ERROR
    }

    private enum Step {
        WAITING, PLANNED, WRITING, REPLACING, BETWEEN, REFLECTING
    }
}
