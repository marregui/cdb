package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A materialized view read under every operator, refreshed in every form and changed with one failure thrown from
/// several places.
class ViewEdgesTest {

    @TempDir
    private Path root;

    private Db db;

    @BeforeEach
    void open() {
        db = new Db(root);
        db.createBase();
        db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
    }

    @AfterEach
    void close() {
        db.close();
    }

    /// The view under each operator answers what its query answers there, before its first refresh, after it, and with
    /// rows that came since.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT DISTINCT k FROM (%s)",
            "SELECT k, count(*) FROM (%s) GROUP BY k",
            "SELECT * FROM (%s) ORDER BY ts, k LIMIT 7",
            "SELECT * FROM (%s) WHERE k = 'a' UNION ALL SELECT * FROM (%s) WHERE k <> 'a'",
            "SELECT ts, k, row_number() OVER (PARTITION BY k ORDER BY ts) FROM (%s)",
            "SELECT * FROM (%s) LATEST ON ts PARTITION BY k",
            "SELECT a.k, count(*) FROM (%s) a JOIN (%s) b ON a.ts = b.ts AND a.k = b.k GROUP BY a.k",
            "SELECT a.ts, a.k, b.ts FROM (SELECT * FROM (%s) ORDER BY ts) TIMESTAMP(ts) a ASOF JOIN"
                    + " (SELECT * FROM (%s) ORDER BY ts) TIMESTAMP(ts) b ON (k)",
            "SELECT ts, count(*) FROM (%s) SAMPLE BY 1d",
            "SELECT count(*) FROM t WHERE ts IN (SELECT ts FROM (%s))",
            "SELECT count(*) FROM (%s) CROSS JOIN long_sequence(3)"
    })
    void aViewUnderAnyOperatorAnswersItsQuery(final String shape) {
        final String read = shape.replace("%s", "SELECT * FROM w");
        final String computed = shape.replace("%s", HOURLY);

        assertThat(db.query(read)).isEqualTo(db.query(computed));
        db.run("REFRESH MATERIALIZED VIEW w");
        assertThat(db.query(read)).isEqualTo(db.query(computed));
        db.run("INSERT INTO t VALUES ('2026-11-10T03:30:00Z', 'a', 41)");
        assertThat(db.query(read)).isNotEmpty().isEqualTo(db.query(computed));
        assertThat(db.query("EXPLAIN " + read)).isNotEmpty();
    }

    /// A view computed as a whole answers its query in the order of time, whatever operator ends it: before its first
    /// refresh, after it, and with a row that came since.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT DISTINCT ts, k FROM t",
            "SELECT ts, k FROM t UNION ALL SELECT ts, 'z' FROM t",
            "SELECT ts, v, sum(v) OVER (PARTITION BY k ORDER BY ts) AS running FROM t",
            "SELECT a.ts, a.v, b.v AS other FROM t a JOIN t b ON a.ts = b.ts",
            "SELECT b.v, a.ts FROM t a JOIN t b ON a.ts = b.ts",
            "SELECT a.v, b.ts FROM t a JOIN t b ON a.ts = b.ts",
            "SELECT a.ts, b.v FROM t a ASOF JOIN t b ON (k)",
            "SELECT ts, v FROM t LATEST ON ts PARTITION BY k",
            "SELECT ts, v FROM t ORDER BY ts LIMIT 20",
            "SELECT ts, v FROM t ORDER BY ts DESC LIMIT 20",
            "SELECT ts, v FROM t ORDER BY v, ts LIMIT 20",
            "SELECT ts, v FROM t LIMIT 20",
            "SELECT t.ts, j.value FROM t CROSS JOIN json_each(JSON: [1,2]) j",
            "SELECT j.at AS ts, t.v FROM t CROSS JOIN json_each(JSON: [{\"at\":\"2026-11-10T02:00:00Z\"},"
                    + "{\"at\":\"2026-11-10T01:00:00Z\"}] COLUMNS(at TIMESTAMP)) j",
            "SELECT a.ts, j.value FROM (SELECT * FROM t ORDER BY v, ts LIMIT 30) a CROSS JOIN json_each(JSON: [1,2]) j",
            "SELECT a.ts, j.value FROM (SELECT * FROM t ORDER BY v DESC LIMIT 30) a"
                    + " CROSS JOIN json_each(JSON: [1,2]) j",
            "SELECT a.ts, b.v FROM (SELECT * FROM t ORDER BY v, ts LIMIT 30) a JOIN t b ON a.ts = b.ts",
            "SELECT max(ts) AS ts, count() AS n FROM t SAMPLE BY 1h",
            "SELECT max(ts) AS ts, k, count() AS n FROM t SAMPLE BY 1h",
            "SELECT timestamp_floor('1h', ts) AS ts, count() AS n FROM t GROUP BY timestamp_floor('1h', ts)"
    })
    void aViewComputedWholeAnswersInTheOrderOfTime(final String query) {
        // the first key seen in the hour has the last row of it, and the values fall as the time rises
        db.run("INSERT INTO t VALUES ('2026-11-10T05:10:00Z', 'a', 900), ('2026-11-10T05:20:00Z', 'b', 800),"
                + " ('2026-11-10T05:50:00Z', 'a', 700)");
        db.run("CREATE MATERIALIZED VIEW x FULL REFRESH PARTITION BY DAY AS " + query);

        assertAnswersInOrder(query);
        db.run("REFRESH MATERIALIZED VIEW x");
        assertAnswersInOrder(query);
        db.run("INSERT INTO t VALUES ('2026-11-10T03:30:00Z', 'a', 41)");
        assertAnswersInOrder(query);
    }

    /// A view and its table, each one partition, answer alike once every row of the table is gone and once one is back.
    @Test
    void aViewOfATableThatWasEmptiedIsEmpty() {
        db.run("CREATE TABLE e (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY NONE");
        final String query = HOURLY.replace("FROM t", "FROM e");
        db.run("CREATE MATERIALIZED VIEW x PARTITION BY NONE AS " + query);
        db.run("INSERT INTO e VALUES ('2026-11-10T03:30:00Z', 'a', 41)");
        db.run("REFRESH MATERIALIZED VIEW x");
        assertThat(db.stored("x")).hasSize(1);

        db.run("DELETE FROM e");
        for (final String form : List.of("", " FULL", "")) {
            db.run("REFRESH MATERIALIZED VIEW x" + form);
            assertThat(db.stored("x")).isEmpty();
            assertThat(db.query("SELECT * FROM x")).isEmpty();
        }
        db.run("INSERT INTO e VALUES ('2026-11-12T03:30:00Z', 'b', 1)");
        db.run("REFRESH MATERIALIZED VIEW x");
        assertThat(db.stored("x")).hasSize(1).isEqualTo(db.query(query));
    }

    // runs columns when a view's columns change, and adds each view with work to told
    private static Views.Listener listener(final Runnable columns, final List<String> told) {
        return new Views.Listener() {
            @Override
            public void columnsChanged(final String view) {
                columns.run();
            }

            @Override
            public void dirty(final String view) {
                told.add(view);
            }

            @Override
            public void requested(final String view, final TimeSpans output) {
                told.add(view);
            }
        };
    }

    private void assertAnswersInOrder(final String query) {
        final List<String> rows = db.query("SELECT * FROM x");
        assertThat(rows).isNotEmpty().containsExactlyInAnyOrderElementsOf(db.query(query));
        final List<Long> times = new ArrayList<>();
        try (final Cursor cursor = Executor.open(db.plan("SELECT ts FROM x"), db.store, Db.NOW_MICROS)) {
            for (Page page = cursor.next(); page != null; page = cursor.next()) {
                for (int r = 0; r < page.size; r++) {
                    times.add(page.columns[0].getLong(r));
                }
            }
        }
        assertThat(times).hasSameSizeAs(rows).isSorted();
    }

    /// The change and the plan of the view after it throw the same exception: it is thrown with nothing added, as an
    /// exception cannot carry itself.
    @Test
    void oneFailureThrownTwiceIsThrownOnce() {
        final IllegalStateException failure = new IllegalStateException("injected");

        assertThatThrownBy(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
            throw failure;
        }).run(() -> ViewRunner.changeColumns("t", db.store, () -> {
            throw failure;
        }))).isSameAs(failure);
        assertThat(failure.getSuppressed()).isEmpty();
    }

    /// Two views whose plans throw the same exception: both were tried, and it is thrown with nothing added.
    @Test
    void oneFailureOfTwoViewsIsThrownOnce() {
        db.run("CREATE MATERIALIZED VIEW z PARTITION BY DAY AS " + HOURLY);
        final IllegalStateException failure = new IllegalStateException("injected");
        final int[] tried = {0};

        assertThatThrownBy(() -> ScopedValue.where(ViewRunner.AFTER_REPLAN, () -> {
            tried[0]++;
            throw failure;
        }).run(() -> db.run("ALTER TABLE t ADD COLUMN extra LONG"))).isSameAs(failure);
        assertThat(tried[0]).isEqualTo(2);
        assertThat(failure.getSuppressed()).isEmpty();
    }

    /// A view computed as a whole whose query fails keeps what it stored, and is refreshed once the query answers.
    @Test
    void aWholeViewWhoseQueryFailsKeepsItsRows() {
        db.run("CREATE TABLE f (ts TIMESTAMP, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO f VALUES ('2026-11-10', '1'), ('2026-11-11', '2')");
        db.run("CREATE MATERIALIZED VIEW x FULL REFRESH PARTITION BY DAY AS SELECT ts, CAST(s AS JSON) AS n FROM f");
        db.run("REFRESH MATERIALIZED VIEW x");
        final List<String> before = db.stored("x");
        assertThat(before).hasSize(2);

        db.run("INSERT INTO f VALUES ('2026-11-12', '{')");
        assertThatThrownBy(() -> db.run("REFRESH MATERIALIZED VIEW x")).isInstanceOf(CdbException.class);
        assertThat(db.stored("x")).isEqualTo(before);

        db.run("UPDATE f SET s = '3' WHERE s = '{'");
        db.run("REFRESH MATERIALIZED VIEW x");
        assertThat(db.stored("x")).hasSize(3).isEqualTo(db.query("SELECT ts, CAST(s AS JSON) AS n FROM f"));
    }

    /// A view with changes to compute, set to be refreshed on commit, is made known to who refreshes it.
    @Test
    void aViewSetToRefreshOnCommitIsAnnounced() {
        final List<String> told = new ArrayList<>();
        db.store.views().listen(listener(() -> { }, told));
        db.run("ALTER MATERIALIZED VIEW w SET REFRESH ON COMMIT");

        assertThat(told).contains("w");
    }

    /// A listener that fails after its change did is heard: its exception is added to the change's.
    @Test
    void aListenerThatFailsAfterItsChangeIsHeard() {
        final IllegalStateException failure = new IllegalStateException("injected");
        final IllegalStateException heard = new IllegalStateException("listener");
        db.store.views().listen(listener(() -> {
            throw heard;
        }, new ArrayList<>()));

        assertThatThrownBy(() -> ViewRunner.changeColumns("t", db.store, () -> {
            throw failure;
        })).isSameAs(failure);
        assertThat(failure.getSuppressed()).containsExactly(heard);
    }

    /// A listener that throws the exception of the change it is told of adds nothing to it.
    @Test
    void aListenerThatThrowsTheChangesFailureAddsNothing() {
        final IllegalStateException failure = new IllegalStateException("injected");
        db.store.views().listen(listener(() -> {
            throw failure;
        }, new ArrayList<>()));

        assertThatThrownBy(() -> ViewRunner.changeColumns("t", db.store, () -> {
            throw failure;
        })).isSameAs(failure);
        assertThat(failure.getSuppressed()).isEmpty();
    }

    /// Nothing is said of a loss where the table is no view, or is gone, or where the partition is kept aside.
    @Test
    void aTableThatIsNoViewHasNoNote() {
        assertThat(db.frozenNote("ALTER TABLE t DROP PARTITION LIST '2026-11-10'")).isNull();
        assertThat(db.frozenNote("ALTER TABLE w DETACH PARTITION LIST '2026-11-10'")).isNull();
        assertThat(ViewRunner.frozenNote(new Plan.DropPartitions("gone", new long[] {0L}, new long[] {1L}), db.store))
                .isNull();
    }

    /// A refresh of what is fresh already, in full and of a range, leaves the view answering its query.
    @Test
    void aRefreshOfAFreshViewKeepsIt() {
        for (final String form : List.of("", " FULL", " RANGE '2026-11-10' TO '2026-11-11'", " FULL", "")) {
            db.run("REFRESH MATERIALIZED VIEW w" + form);

            assertThat(db.query("SELECT * FROM w")).isNotEmpty().isEqualTo(db.query(HOURLY));
        }
        assertThat(db.stored("w")).isEqualTo(db.query(HOURLY));
    }

    /// A view one of whose partitions was detached answers from the others.
    @Test
    void aViewWithADetachedPartitionKeepsTheOthers() {
        db.run("REFRESH MATERIALIZED VIEW w");
        final List<String> second = db.query("SELECT * FROM w WHERE ts >= '2026-11-11'");
        db.run("ALTER TABLE w DETACH PARTITION LIST '2026-11-10'");

        assertThat(db.query("SELECT * FROM w WHERE ts >= '2026-11-11'")).isNotEmpty().isEqualTo(second);
        assertThat(db.frozenNote("ALTER TABLE w DROP PARTITION LIST '2026-11-11'")).isNull();
    }
}
