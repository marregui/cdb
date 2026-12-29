package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.span;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The first fill of a view over a base larger than the query memory budget: one partition at a time, each halved
/// until it fits, and what does not fit in one bucket left to be computed.
class ViewFirstFillTest {

    private static final int DAYS = 4;
    // a group a row, so a refresh keeps as much as it reads
    private static final String BY_KEY = "SELECT ts, id, sum(v) AS total FROM b SAMPLE BY 1h";
    private static final int ROWS_A_DAY = 60_000;

    @TempDir
    private Path root;

    /// A budget that holds a day and not all of them fills the view with no refusal, where the query at once is
    /// refused.
    @Test
    void fillsPartitionByPartition() {
        try (final Db db = new Db(root)) {
            createBase(db);
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + BY_KEY);
            final QueryMemory.Budget day = new QueryMemory.Budget(10L << 20);
            assertThatThrownBy(() -> QueryMemory.scoped(day, () -> db.query(BY_KEY)))
                    .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOverMemory()).isTrue());
            final long refused = day.refused();
            final long rows = QueryMemory.scoped(day, () -> db.run("REFRESH MATERIALIZED VIEW w"));
            assertThat(rows).isEqualTo((long) DAYS * ROWS_A_DAY);
            assertThat(day.refused()).isEqualTo(refused);
            assertThat(day.usedBytes()).isZero();
            assertFilled(db);
        }
    }

    /// A budget that holds less than a day fills it in halves, and the view is as full.
    @Test
    void halvesWhatIsRefused() {
        try (final Db db = new Db(root)) {
            createBase(db);
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + BY_KEY);
            final QueryMemory.Budget hours = new QueryMemory.Budget(4L << 20);
            final long rows = QueryMemory.scoped(hours, () -> db.run("REFRESH MATERIALIZED VIEW w"));
            assertThat(hours.refused()).isPositive();
            assertThat(hours.usedBytes()).isZero();
            assertThat(rows).isEqualTo((long) DAYS * ROWS_A_DAY);
            assertFilled(db);
        }
    }

    /// A bucket larger than the budget is refused and stays to be computed, the others are stored, and the view stays
    /// valid; with memory enough it is computed.
    @Test
    void aBucketTooLargeStaysToBeComputed() {
        try (final Db db = new Db(root)) {
            createBase(db);
            db.run("DELETE FROM b WHERE ts >= '2026-11-11' AND id % 100 != 0");
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS SELECT ts, id, sum(v) AS total FROM b SAMPLE BY 1d");
            final QueryMemory.Budget small = new QueryMemory.Budget(2L << 20);
            assertThatThrownBy(() -> QueryMemory.scoped(small, () -> db.run("REFRESH MATERIALIZED VIEW w")))
                    .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOverMemory()).isTrue());
            assertThat(small.usedBytes()).isZero();
            assertThat(db.status("w").reason()).isNull();
            assertThat(db.dirty("w")).isEqualTo(span("2026-11-10T00:00:00Z", "2026-11-11T00:00:00Z"));
            assertThat(db.stored("w")).hasSize((DAYS - 1) * ROWS_A_DAY / 100);
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.dirty("w")).isEqualTo(TimeSpans.NONE);
        }
    }

    private static void assertFilled(final Db db) {
        assertThat(db.stored("w")).isEqualTo(db.query(BY_KEY));
        assertThat(db.dirty("w")).isEqualTo(TimeSpans.NONE);
    }

    // a day of rows after the other, evenly apart, each with an id of its own
    private static void createBase(final Db db) {
        db.run("CREATE TABLE b (ts TIMESTAMP, id LONG, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO b SELECT timestamp_sequence('2026-11-10', " + TimeUnit.DAYS.toMicros(1L) / ROWS_A_DAY
                + "), x, x % 7 FROM long_sequence(" + DAYS * ROWS_A_DAY + ')');
    }
}
