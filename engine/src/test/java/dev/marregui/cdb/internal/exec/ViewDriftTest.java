package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static dev.marregui.cdb.internal.exec.ViewRefreshTest.span;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What each change of a base table, and each change of the view's own table, makes of a materialised view: valid or
/// not, and which of its buckets are to be computed again.
class ViewDriftTest {

    private static final String DAY = "'2026-11-10'";
    private static final TimeSpans DAY_SPAN = span("2026-11-10T00:00:00Z", "2026-11-11T00:00:00Z");

    @TempDir
    private Path root;

    /// A column the query reads, renamed: the view answers its stored rows, is not refreshed, says why, and is computed
    /// again, whole, once the column is back.
    @Test
    void aReadColumnThatLeavesEndsTheView() {
        try (final Db db = open()) {
            final List<String> stored = db.stored("w");
            db.run("ALTER TABLE t RENAME COLUMN v TO other");
            assertThat(db.status("w").reason()).contains("v");
            assertThat(db.stored("w")).isEqualTo(stored);
            assertThatThrownBy(() -> db.run("REFRESH MATERIALIZED VIEW w FULL")).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("cannot refresh an invalid materialized view [view=w, reason=");
            assertThat(db.stored("w")).isEqualTo(stored);
            db.run("ALTER TABLE t RENAME COLUMN other TO v");
            assertThat(db.status("w").reason()).isNull();
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// A column the query reads, dropped: added again it has other values, and the stored rows follow them.
    @Test
    void aColumnAddedAgainIsReadAnew() {
        try (final Db db = open()) {
            db.run("ALTER TABLE t DROP COLUMN v");
            assertThat(db.status("w").reason()).isNotNull();
            db.run("ALTER TABLE t ADD COLUMN v LONG");
            assertThat(db.status("w").reason()).isNull();
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// A column that comes back with another type gives the view other columns: it stays invalid.
    @Test
    void aColumnOfAnotherTypeKeepsItInvalid() {
        try (final Db db = open()) {
            db.run("ALTER TABLE t DROP COLUMN v");
            db.run("ALTER TABLE t ADD COLUMN v DOUBLE");
            assertThat(db.status("w").reason()).isNotNull();
        }
    }

    /// A change of a column the query does not read, or of another table, changes nothing of the view.
    @ParameterizedTest
    @ValueSource(strings = {
            "ALTER TABLE t ADD COLUMN extra LONG",
            "ALTER TABLE t DROP COLUMN spare",
            "ALTER TABLE t RENAME COLUMN spare TO other",
            "ALTER TABLE u DROP COLUMN v"
    })
    void anUnreadColumnChangesNothing(final String change) {
        try (final Db db = open()) {
            db.run("CREATE TABLE u (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run(change);
            assertThat(db.status("w").reason()).isNull();
            assertThat(db.dirty("w")).isEqualTo(TimeSpans.NONE);
        }
    }

    /// Rows of the base that leave with their partition freeze their buckets; rows changed, deleted or attached are to
    /// be computed again.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "ALTER TABLE t DROP PARTITION LIST " + DAY + "; false",
            "ALTER TABLE t DETACH PARTITION LIST " + DAY + "; false",
            "ALTER TABLE t SET TTL 1 HOUR; false",
            "UPDATE t SET v = 0 WHERE ts < '2026-11-11'; true",
            "DELETE FROM t WHERE ts < '2026-11-11'; true"
    })
    void aChangeOfRowsIsComputedAgainButARemovalIsNot(final String change, final boolean dirty) {
        try (final Db db = new Db(root)) {
            final String ddl = change.contains("TTL") ? "HOUR" : "DAY";
            db.run("CREATE TABLE t (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY " + ddl);
            db.run("INSERT INTO t VALUES ('2026-11-10T00:10:00Z', 'a', 1), ('2026-11-12T00:10:00Z', 'a', 2)");
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            final List<String> stored = db.stored("w");
            db.run(change);
            assertThat(db.status("w").reason()).isNull();
            assertThat(db.dirty("w").intersect(DAY_SPAN).isEmpty()).isEqualTo(!dirty);
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(dirty ? db.query(HOURLY) : stored);
        }
    }

    /// A detached partition of the base attached again is live: its buckets are computed from it.
    @Test
    void anAttachedBasePartitionIsComputedAgain() {
        try (final Db db = open()) {
            db.run("ALTER TABLE t DETACH PARTITION LIST " + DAY);
            assertThat(db.dirty("w")).isEqualTo(TimeSpans.NONE);
            db.run("ALTER TABLE t ATTACH PARTITION LIST " + DAY);
            assertThat(db.dirty("w").intersect(DAY_SPAN).isEmpty()).isFalse();
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// A base table is not dropped while a view reads it, and is once none does.
    @Test
    void aBaseIsKeptWhileAViewReadsIt() {
        try (final Db db = open()) {
            assertThatThrownBy(() -> db.run("DROP TABLE t")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("w");
            db.run("DROP MATERIALIZED VIEW w");
            db.run("DROP TABLE t");
            assertThat(db.store.def("t")).isNull();
        }
    }

    /// A compressed or Parquet partition of the base is read as any other.
    @ParameterizedTest
    @ValueSource(strings = {"COMPRESS", "DETACH"})
    void aPartitionInAnotherFormIsReadTheSame(final String form) {
        try (final Db db = open()) {
            if (form.equals("COMPRESS")) {
                db.run("ALTER TABLE t COMPRESS PARTITION LIST " + DAY);
            } else {
                db.run("ALTER TABLE t DETACH PARTITION LIST " + DAY + " TO PARQUET");
                db.run("ALTER TABLE t ATTACH PARTITION LIST " + DAY);
            }
            db.run("REFRESH MATERIALIZED VIEW w FULL");
            assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
        }
    }

    /// The view's own partitions are dropped, detached, compressed and detached to Parquet as a table's; those that
    /// left are to be computed again, a compressed one is not.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "ALTER TABLE w DROP PARTITION LIST " + DAY + "; true",
            "ALTER TABLE w DETACH PARTITION LIST " + DAY + "; true",
            "ALTER TABLE w DETACH PARTITION LIST " + DAY + " TO PARQUET; true",
            "ALTER TABLE w COMPRESS PARTITION LIST " + DAY + "; false"
    })
    void itsOwnPartitionsAreTheUsersToManage(final String change, final boolean dirty) {
        try (final Db db = open()) {
            assertThat(db.run(change)).isOne();
            assertThat(db.dirty("w")).isEqualTo(dirty ? DAY_SPAN : TimeSpans.NONE);
            assertThat(db.status("w").reason()).isNull();
            if (!dirty) {
                db.run("REFRESH MATERIALIZED VIEW w FULL");
                assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
            }
        }
    }

    /// The rows and the columns of a view are its query's: a statement that writes either is refused.
    @ParameterizedTest
    @ValueSource(strings = {
            "INSERT INTO w VALUES ('2026-11-10', 'a', 1, 1)",
            "UPDATE w SET n = 1",
            "DELETE FROM w",
            "TRUNCATE TABLE w",
            "DROP TABLE w",
            "ALTER TABLE w ADD COLUMN c LONG",
            "ALTER TABLE w DROP COLUMN n",
            "ALTER TABLE w RENAME COLUMN n TO m"
    })
    void itsRowsAndColumnsAreItsQuerys(final String change) {
        try (final Db db = open()) {
            final List<String> stored = db.stored("w");
            assertThatThrownBy(() -> db.run(change)).isInstanceOf(CdbException.class);
            assertThat(db.stored("w")).isEqualTo(stored);
        }
    }

    /// A view that no longer plans when the store opens is found invalid, and valid again after its column is back.
    @Test
    void aStoreThatOpensPlansItsViews() {
        try (final Db db = open()) {
            db.run("ALTER TABLE t RENAME COLUMN v TO other");
            // as a store whose columns changed with nothing planning its views again
            db.store.views().valid("w");
            assertThat(db.status("w").reason()).isNull();
            ViewRunner.revalidateAll(db.store);
            assertThat(db.status("w").reason()).isNotNull();
        }
        try (final Db db = new Db(root)) {
            db.run("ALTER TABLE t RENAME COLUMN other TO v");
            assertThat(db.status("w").reason()).isNull();
        }
    }

    /// An invalidity of another cause than the plan is not ended by a plan.
    @Test
    void aPlanEndsOnlyWhatAPlanFound() {
        try (final Db db = open()) {
            db.store.views().invalid("w", Views.Invalidity.STATE_UNREADABLE, "state lost");
            ViewRunner.revalidateAll(db.store);
            assertThat(db.status("w").reason()).isEqualTo("state lost");
        }
    }

    // a store whose view w of t is stored whole; t has a column, spare, that w does not read
    private Db open() {
        final Db db = new Db(root);
        db.createBase();
        db.run("ALTER TABLE t ADD COLUMN spare LONG");
        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
        db.run("REFRESH MATERIALIZED VIEW w");
        return db;
    }
}
