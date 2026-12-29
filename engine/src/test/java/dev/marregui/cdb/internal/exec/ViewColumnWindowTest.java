package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.files.ViewFiles;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.awaitTrue;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.append;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.join;
import static org.assertj.core.api.Assertions.assertThat;

/// What reads a view while a change of its input's columns is under way: the view reads as its query, or says that it
/// is invalid.
class ViewColumnWindowTest {

    // a column w of t makes the name in it one of two tables
    static final String JOINED = "SELECT t.ts, w FROM t ASOF JOIN c";
    static final String LISTED = "SELECT state FROM materialized_views() WHERE view_name = 'joined'";
    static final String READ = "SELECT * FROM joined";
    static final String READ_SPARES = "SELECT * FROM spares";
    static final String SPARES = "SELECT ts, sum(spare) AS total FROM t SAMPLE BY 1h";
    // not measured: every step takes milliseconds, so this only bounds one that hangs. A step seen to end later
    // than this on a loaded machine would settle it
    static final long STOP_SECONDS = 20L;

    @TempDir
    private Path root;

    /// A view is planned, a column then takes a name of its query, and the view is created: it reads as its query, or
    /// says that it is invalid.
    @ParameterizedTest
    @ValueSource(strings = {"append", "ALTER TABLE t ADD COLUMN w LONG"})
    void aColumnAddedWhileAViewIsCreated(final String change) {
        try (final Db db = open(root)) {
            final String sql = "CREATE MATERIALIZED VIEW late REFRESH ON READ FULL REFRESH PARTITION BY DAY AS "
                    + JOINED;
            final Store.PlannedDefs defs = db.store.plannedDefs();
            final Plan.CreateView plan = (Plan.CreateView) db.plan(sql);
            if (change.equals("append")) {
                append(db, "w");
            } else {
                db.run(change);
            }
            ScopedValue.where(Store.PLANNED_UNDER, defs).run(() -> ViewRunner.create(plan, db.store));
            assertThat(outcome(() -> db.query(JOINED))).startsWith("failed");
            assertThat(db.query("SELECT state FROM materialized_views() WHERE view_name = 'late'"))
                    .containsExactly("invalid");
        }
    }

    /// The state of a view cannot be read, a column takes a name of its query, and the view is repaired: it does not
    /// come out valid with a query that does not plan.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRepairAfterTheMarkWasSpent(final boolean empty) throws IOException {
        try (final Db db = open(root)) {
            assertThat(db.query(LISTED)).hasSize(1);
        }
        try (final Stream<Path> files = Files.walk(root)) {
            Files.delete(files.filter(file -> file.endsWith("joined/" + ViewFiles.VIEW)).findFirst().orElseThrow());
        }
        try (final Db db = new Db(root)) {
            if (empty) {
                db.run("TRUNCATE TABLE t");
            }
            assertThat(db.query(LISTED)).containsExactly("invalid");
            append(db, "w");
            if (empty) {
                db.run("TRUNCATE TABLE t");
            }
            assertThat(db.query(LISTED)).containsExactly("invalid");
            assertThat(outcome(() -> db.run("REFRESH MATERIALIZED VIEW joined FULL"))).startsWith("failed");
            assertThat(db.query(LISTED)).containsExactly("invalid");
        }
    }

    /// The change is visible and its thread has yet to say so: a read and the listing go by the new columns.
    @ParameterizedTest
    @ValueSource(strings = {"append", "ALTER TABLE t ADD COLUMN w LONG"})
    void betweenTheCommitAndTheMark(final String change) throws Exception {
        final List<String> seen = new ArrayList<>();
        try (final Db db = open(root);
             final BoundedPool other = new BoundedPool("ViewColumnWindowTest-other", 1)) {
            db.store.views().listen(new Told(() -> {
                if (seen.isEmpty() && db.store.def("t").columnIndex("w") >= 0) {
                    seen.add(result(other, () -> db.query(JOINED).size()));
                    seen.add(result(other, () -> db.query(READ).size()));
                    seen.add(result(other, () -> db.query(LISTED)));
                }
            }));
            if (change.equals("append")) {
                append(db, "w");
            } else {
                db.run(change);
            }
        }
        assertThat(seen).hasSize(3);
        assertThat(seen.getFirst()).startsWith("failed");
        assertThat(seen.getLast()).isEqualTo("[invalid]");
    }

    /// Every way a statement can read a view reads it as its query once the lacking column came back, with a value
    /// that the rows stored before do not have.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT count(total) FROM (%s) q",
            "SELECT count(*) FROM t WHERE v IN (SELECT total FROM (%s) q)",
            "SELECT s FROM (SELECT sum(total) AS s FROM (%s) q) r",
            "WITH q AS (%s) SELECT sum(total) FROM q",
            "SELECT total FROM (%s) q UNION ALL SELECT w FROM c",
            "SELECT count(q.total) FROM c JOIN (%s) q ON c.ts <= q.ts"
    })
    void everyShapeOfARead(final String shape) {
        try (final Db db = open(root)) {
            final String stored = outcome(() -> db.query(shape.formatted(READ_SPARES)));
            db.run("ALTER TABLE t DROP COLUMN spare");
            append(db, "spare");
            final String viewed = outcome(() -> db.query(shape.formatted(READ_SPARES)));
            final String queried = outcome(() -> db.query(shape.formatted(SPARES)));
            assertThat(queried).doesNotStartWith("failed").isNotEqualTo(stored);
            assertThat(viewed).isEqualTo(queried);
        }
    }

    /// The thread that plans fails, or ends late, while others wait for it: each ends, with what the plan of
    /// the next one finds or with the reason it has none, and the view says that it is invalid.
    @ParameterizedTest
    @ValueSource(strings = {"throws", "error", "cancel", "drop", "late"})
    void waitersOf(final String kind) throws Exception {
        final CountDownLatch planning = new CountDownLatch(1);
        final CountDownLatch goOn = new CountDownLatch(1);
        final ConcurrentMap<String, String> ends = new ConcurrentHashMap<>();
        final AtomicBoolean first = new AtomicBoolean();
        try (final Db db = open(root)) {
            append(db, "w");
            final Thread planner = start("planner", ends, () -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                if (first.compareAndSet(false, true)) {
                    planning.countDown();
                    await(goOn);
                    if (kind.equals("throws")) {
                        throw new IllegalStateException("injected");
                    }
                    if (kind.equals("error")) {
                        throw new StackOverflowError("injected");
                    }
                }
            }).call(() -> db.query(READ).size()));
            await(planning);
            final CdbCancel cancel = new CdbCancel();
            final List<Thread> threads = new ArrayList<>(List.of(planner));
            threads.add(start("reader", ends, () -> ScopedValue.where(Store.READ_CANCEL, cancel)
                    .call(() -> db.query(READ).size())));
            threads.add(start("listing", ends, () -> db.query(LISTED)));
            threads.add(start("refresh", ends, () -> db.run("REFRESH MATERIALIZED VIEW joined")));
            awaitTrue(() -> threads.subList(1, 4).stream().allMatch(ViewUnplannedReadTest::waitsForPlan));
            // these end while the plan is still under way
            switch (kind) {
                case "cancel" -> {
                    cancel.cancel();
                    join(threads.subList(1, 2));
                }
                case "drop" -> {
                    db.run("DROP MATERIALIZED VIEW joined");
                    join(threads.subList(1, 4));
                }
                case "late" -> join(threads.subList(1, 4));
                default -> assertThat(ends).isEmpty();
            }
            goOn.countDown();
            join(threads);
            assertThat(ends.get("refresh")).startsWith("failed");
            switch (kind) {
                case "drop" -> assertThat(ends).containsEntry("listing", "[]");
                case "late" -> assertThat(ends.values()).filteredOn(end -> end.startsWith("failed")).hasSize(3);
                default -> {
                    assertThat(ends).containsEntry("listing", "[invalid]");
                    assertThat(ends.get("reader").startsWith("failed")).isEqualTo(kind.equals("cancel"));
                }
            }
            assertThat(db.query(LISTED)).isEqualTo(kind.equals("drop") ? List.of() : List.of("invalid"));
        } finally {
            goOn.countDown();
        }
    }

    /// What else shows a view answers the same before anything looked at the view since the change, and after.
    @ParameterizedTest
    @ValueSource(strings = {
            "EXPLAIN SELECT * FROM joined",
            "SELECT * FROM materialized_view_inputs()",
            "SELECT * FROM materialized_view_stats()",
            "SHOW CREATE TABLE joined",
            "SELECT table_name FROM tables()"
    })
    void whatElseShowsAView(final String sql) {
        try (final Db db = open(root)) {
            append(db, "w");
            final String first = outcome(() -> db.query(sql));
            assertThat(db.query(LISTED)).containsExactly("invalid");
            assertThat(outcome(() -> db.query(sql))).isEqualTo(first);
        }
    }

    // t, c, and the views joined and spares, both stored
    static Db open(final Path root) {
        final Db db = new Db(root);
        try {
            db.createBase();
            db.run("ALTER TABLE t ADD COLUMN spare LONG");
            db.run("CREATE TABLE c (ts TIMESTAMP, w LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO c VALUES ('2026-11-10', 7)");
            db.run("CREATE MATERIALIZED VIEW joined REFRESH ON READ FULL REFRESH PARTITION BY DAY AS " + JOINED);
            db.run("CREATE MATERIALIZED VIEW spares REFRESH ON READ PARTITION BY DAY AS " + SPARES);
            db.run("REFRESH MATERIALIZED VIEW joined");
            db.run("REFRESH MATERIALIZED VIEW spares");
            return db;
        } catch (final Throwable t) {
            try (db) {
                throw t;
            }
        }
    }

    static String outcome(final Work work) {
        try {
            return String.valueOf(work.run());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return "failed: " + e;
        } catch (final Throwable e) {
            return "failed: " + e;
        }
    }

    private static String result(final BoundedPool other, final Work work) {
        try {
            return other.submit(() -> outcome(work)).get(STOP_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return "no answer: " + e;
        } catch (final ExecutionException | TimeoutException e) {
            return "no answer: " + e;
        }
    }

    private static Thread start(final String name, final ConcurrentMap<String, String> ends, final Work work) {
        return Thread.ofPlatform().daemon().name("ViewColumnWindowTest-" + name)
                .start(() -> ends.put(name, outcome(work)));
    }

    /// Runs `onDirty` on the thread of a change, for each view it marks.
    record Told(Runnable onDirty) implements Views.Listener {

        @Override
        public void columnsChanged(final String view) {
            // the readers of the test look by themselves
        }

        @Override
        public void dirty(final String view) {
            onDirty.run();
        }

        @Override
        public void requested(final String view, final TimeSpans output) {
            // nothing is stored in the background
        }
    }

    /// What a case asks of the database.
    @FunctionalInterface
    interface Work {

        Object run() throws Exception;
    }
}
