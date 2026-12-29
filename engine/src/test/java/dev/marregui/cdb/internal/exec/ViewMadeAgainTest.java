package dev.marregui.cdb.internal.exec;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.internal.exec.ViewColumnWindowTest.Told;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;

import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.JOINED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.LISTED;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.READ_SPARES;
import static dev.marregui.cdb.internal.exec.ViewColumnWindowTest.open;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.micros;
import static dev.marregui.cdb.internal.exec.ViewThroughCdbTest.rows;
import static dev.marregui.cdb.internal.exec.ViewUnplannedReadTest.append;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A view is dropped and made again, or is valid again, while a read has the plan of what it was.
class ViewMadeAgainTest {

    @TempDir
    private Path root;

    /// Rows come each time the read opens, and at its last try the view is made again: the read is planned again, and
    /// never answers for the view that is gone.
    @Test
    void madeAgainAtTheLastTry() {
        try (final Db db = open(root)) {
            final AtomicInteger opened = new AtomicInteger();
            final Runnable change = () -> {
                final int n = opened.getAndIncrement();
                if (n < Executor.VIEW_REBUILDS_MAX) {
                    db.run("INSERT INTO t (ts, k, v) VALUES ('2026-11-10T0" + n + ":00:00Z', 'a', 9)");
                } else {
                    makeSparesAgain(db, "SELECT ts, count(v) AS total FROM t SAMPLE BY 1h");
                }
            };
            assertThatThrownBy(() -> ScopedValue.where(ViewReads.AFTER_CAPTURE, change)
                    .run(() -> db.query(READ_SPARES))).isInstanceOf(Store.DefinitionChanged.class);
            assertThat(opened).hasValue(1 + Executor.VIEW_REBUILDS_MAX);
        }
    }

    /// The read answers what the query of the view made again does, never the no rows it has stored.
    @ParameterizedTest
    @CsvSource({"w", "extra"})
    void madeAgainWhileARead(final String column) throws ReflectiveOperationException {
        final Field field = Cdb.class.getDeclaredField("store");
        field.setAccessible(true);
        try (final Cdb cdb = Cdb.open(root)) {
            // the refresher is not told of the column, so the read is the first to plan the query again
            ((Store) field.get(cdb)).views().listen(new Told(() -> {
                // nor of the rows
            }));
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO t VALUES ('2026-11-10', 1)");
            cdb.run("CREATE TABLE c (ts TIMESTAMP, w LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO c VALUES ('2026-11-10', 7)");
            cdb.run("CREATE MATERIALIZED VIEW joined REFRESH ON READ FULL REFRESH PARTITION BY DAY AS " + JOINED);
            cdb.run("REFRESH MATERIALIZED VIEW joined");
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("t").longColumn("v", 1L).longColumn(column, 1L)
                        .at(micros("2026-11-10T05:00:00.000001Z"));
                appender.flush();
            }
            final String query = "SELECT ts, sum(v) AS w FROM t SAMPLE BY 1h";
            final AtomicBoolean fired = new AtomicBoolean();
            final List<String> read = ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
                if (fired.compareAndSet(false, true)) {
                    cdb.run("DROP MATERIALIZED VIEW joined");
                    cdb.run("CREATE MATERIALIZED VIEW joined REFRESH ON READ PARTITION BY DAY AS " + query);
                }
            }).call(() -> rows(cdb, READ));
            assertThat(fired).isTrue();
            assertThat(read).hasSize(2).isEqualTo(rows(cdb, query));
        }
    }

    /// The view has another query and the same columns, so no table's columns differ from the plan's: the plan is
    /// refused all the same.
    @Test
    void madeAgainWithTheSameColumns() {
        try (final Db db = open(root)) {
            final Store.PlannedDefs defs = db.store.plannedDefs();
            final Plan plan = plan(READ_SPARES, defs);
            makeSparesAgain(db, "SELECT ts, sum(v) AS total FROM t SAMPLE BY 1h");
            assertRefused(db, plan, defs);
        }
    }

    /// The view was invalid, so the plan is of the rows it has stored: it is refused once the view is valid again.
    @Test
    void validAgainSinceItsStoredRowsWerePlanned() {
        try (final Db db = open(root)) {
            append(db, "w");
            assertThat(db.query(LISTED)).containsExactly("invalid");
            final Store.PlannedDefs defs = db.store.plannedDefs();
            final Plan plan = plan(READ, defs);
            db.run("ALTER TABLE t DROP COLUMN w");
            assertRefused(db, plan, defs);
        }
    }

    private static void assertRefused(final Db db, final Plan plan, final Store.PlannedDefs defs) {
        assertThatThrownBy(() -> ScopedValue.where(Store.PLANNED_UNDER, defs).run(() -> {
            try (final Cursor _ = Executor.open(plan, db.store, Db.NOW_MICROS, Db.context(null))) {
                // opened: not refused
            }
        })).isInstanceOf(Store.DefinitionChanged.class);
    }

    private static void makeSparesAgain(final Db db, final String query) {
        db.run("DROP MATERIALIZED VIEW spares");
        db.run("CREATE MATERIALIZED VIEW spares REFRESH ON READ PARTITION BY DAY AS " + query);
    }

    private static Plan plan(final String sql, final Store.PlannedDefs defs) {
        return Planner.plan(Parser.parse(sql), defs, Db.NOW_MICROS);
    }
}
