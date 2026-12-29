package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.ViewColumnWindowTest.Told;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.ColumnDef;

import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.JOINED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.LISTED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ_SPARES;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.SPARES;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.STOP_SECONDS;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.open;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.outcome;
import static dev.marregui.cdb.internal.exec.ViewRefresherTest.await;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.append;
import static org.assertj.core.api.Assertions.assertThat;

/// Columns that come back to those a view was last planned under: the view is planned again all the same.
class ViewColumnBackTest {

    // with it the name w in the query of the view joined is one of two tables
    private static final String ADD = "ALTER TABLE t ADD COLUMN w LONG";
    private static final String DROP = "ALTER TABLE t DROP COLUMN w";

    @TempDir
    private Path root;

    /// A column is added on the thread that plans the view, which cannot wait for itself: the change holds, and the
    /// next read goes by it.
    @Test
    void aChangeWhileTheViewIsPlannedDoesNotWait() {
        final AtomicBoolean fired = new AtomicBoolean();
        final List<String> added = new ArrayList<>();
        try (final Db db = open(root)) {
            append(db, "extra");
            ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                // the change plans the other view that reads t, which comes here too
                if (fired.compareAndSet(false, true)) {
                    added.add(outcome(() -> db.run(ADD)));
                }
            }).run(() -> outcome(() -> db.query(READ)));
            assertThat(added).hasSize(1).noneMatch(end -> end.startsWith("failed"));
            assertThat(outcome(() -> db.query(JOINED))).startsWith("failed");
            assertThat(db.query(LISTED)).containsExactly("invalid");
        }
    }

    /// A plan of the view starts without w, finds w, and ends with w gone again, before the thread that changes the
    /// columns is done: the view is not listed invalid, as its query answers.
    @Test
    void comesAndGoesWhileTheViewIsPlanned() {
        final CountDownLatch planning = new CountDownLatch(1);
        final CountDownLatch added = new CountDownLatch(1);
        final CountDownLatch planned = new CountDownLatch(1);
        final CountDownLatch dropped = new CountDownLatch(1);
        final List<String> seen = new ArrayList<>();
        try (final Db db = open(root); final BoundedPool other = new BoundedPool("ViewColumnBackTest-other", 1)) {
            append(db, "extra");
            final Future<?> plan = other.submit(() -> db.store.views().plan("joined", () -> {
                planning.countDown();
                await(added);
                ViewRunner.revalidate("joined", db.store);
                planned.countDown();
                await(dropped);
            }));
            await(planning);
            ViewRunner.changeColumns("t", db.store, () -> {
                try (final TableWriter t = db.store.writer("t", UpdateRunner.WAIT_MILLIS)) {
                    t.addColumn(new ColumnDef("w", CdbType.LONG));
                    UpdateRunner.commitCheckpoint(t);
                    added.countDown();
                    await(planned);
                    seen.add(db.status("joined").state());
                    t.dropColumn("w");
                    UpdateRunner.commitCheckpoint(t);
                }
                dropped.countDown();
                seen.add(outcome(() -> plan.get(STOP_SECONDS, TimeUnit.SECONDS)));
                seen.add(outcome(() -> db.query(JOINED)));
                seen.add(outcome(() -> db.query(LISTED)));
            });
        }
        assertThat(seen).hasSize(4);
        assertThat(seen.getFirst()).isEqualTo("invalid");
        assertThat(seen.get(1)).isEqualTo("null");
        assertThat(seen.get(2)).doesNotStartWith("failed");
        assertThat(seen.getLast()).isNotEqualTo("[invalid]").doesNotStartWith("failed");
    }

    /// A listing planned the view with w, and w went. It comes again, and the plan of the thread that adds it fails:
    /// the next read answers what is stored, and the listing finds the view invalid.
    @Test
    void comesBackAndItsPlanFails() {
        try (final Db db = open(root)) {
            final String stored = String.valueOf(db.query(READ));
            db.run(ADD);
            assertThat(db.query(LISTED)).containsExactly("invalid");
            db.run(DROP);
            assertThat(failing(db, ADD)).startsWith("failed");
            assertThat(outcome(() -> db.query(JOINED))).startsWith("failed");
            assertThat(outcome(() -> db.query(READ))).isEqualTo(stored);
            assertThat(db.query(LISTED)).containsExactly("invalid");
        }
    }

    /// A listing planned the view with w, and w went. It comes again, and others ask before its thread has planned the
    /// view: the query is refused, the read answers what is stored, and the view is listed invalid.
    @ParameterizedTest
    @ValueSource(strings = {"append", ADD})
    void comesBackInTheWindow(final String change) {
        final List<String> seen = new ArrayList<>();
        try (final Db db = open(root); final BoundedPool other = new BoundedPool("ViewColumnBackTest-other", 1)) {
            final String stored = String.valueOf(db.query(READ));
            db.run(ADD);
            assertThat(db.query(LISTED)).containsExactly("invalid");
            db.run(DROP);
            db.store.views().listen(new Told(() -> {
                if (seen.isEmpty() && db.store.def("t").columnIndex("w") >= 0) {
                    for (final String sql : List.of(JOINED, READ, LISTED)) {
                        seen.add(outcome(() -> other.submit(() -> outcome(() -> db.query(sql)))
                                .get(STOP_SECONDS, TimeUnit.SECONDS)));
                    }
                }
            }));
            if (change.equals("append")) {
                append(db, "w");
            } else {
                db.run(change);
            }
            assertThat(seen).hasSize(3);
            assertThat(seen.getFirst()).startsWith("failed");
            assertThat(seen.get(1)).isEqualTo(stored);
            assertThat(seen.getLast()).isEqualTo("[invalid]");
        }
    }

    /// A column the view reads goes and comes back, and the plan of the thread that adds it fails: the view reads as
    /// its query, is refreshed, and is listed valid.
    @Test
    void theColumnItReadsComesBackAndItsPlanFails() {
        try (final Db db = open(root)) {
            db.query(READ_SPARES);
            db.run("ALTER TABLE t DROP COLUMN spare");
            assertThat(failing(db, "ALTER TABLE t ADD COLUMN spare LONG")).startsWith("failed");
            assertThat(db.query(READ_SPARES)).isEqualTo(db.query(SPARES));
            db.run("REFRESH MATERIALIZED VIEW spares");
            assertThat(db.query("SELECT state FROM materialized_views() WHERE view_name = 'spares'"))
                    .containsExactly("valid");
        }
    }

    // the outcome of sql, each plan of a view in it failing
    private static String failing(final Db db, final String sql) {
        return outcome(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
            throw new StackOverflowError("injected");
        }).call(() -> db.run(sql)));
    }
}
