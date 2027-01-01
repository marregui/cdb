package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.plan.Plan;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static org.assertj.core.api.Assertions.assertThat;

/// A view that is partly stored and partly computed, inside each kind of query that can read one; and each kind of
/// query a view can be made of, read in time order whichever order its query gives.
class ViewShapesTest {

    // places the view, or its query, in a query around it
    private static final String VIEW = "{v}";

    @TempDir
    private Path root;

    /// A query around a view with one hour to compute answers what it does around the view's query, and is left as it
    /// is when it reads no view.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM {v} x WHERE total > 9",
            "SELECT * FROM {v} x ORDER BY ts DESC, k LIMIT 30",
            "SELECT * FROM (SELECT * FROM {v} x ORDER BY ts, k) LIMIT 20, 70",
            "SELECT DISTINCT k, n FROM {v} x",
            "SELECT k, max(total) AS m, count() AS c FROM {v} x GROUP BY k",
            "SELECT ts, sum(total) AS s FROM {v} x SAMPLE BY 1d",
            "SELECT * FROM {v} x LATEST ON ts PARTITION BY k",
            "SELECT ts, k, sum(total) OVER (PARTITION BY k ORDER BY ts) AS s FROM {v} x",
            "SELECT ts FROM {v} x UNION ALL SELECT ts FROM t",
            "SELECT ts FROM t UNION ALL SELECT ts FROM {v} x",
            "SELECT ts FROM t EXCEPT SELECT ts FROM {v} x",
            "SELECT x.ts, x.total, o.name FROM {v} x JOIN o ON x.k = o.k",
            "SELECT x.ts, x.total, o.name FROM o JOIN {v} x ON x.k = o.k",
            "SELECT x.ts, x.total, o.name FROM {v} x LEFT JOIN o ON x.k = o.k AND o.name = 'first'",
            "SELECT x.ts, x.total, t.v FROM {v} x ASOF JOIN t ON (k)",
            "SELECT t.ts, t.v, x.total FROM t ASOF JOIN {v} x ON (k)",
            "WITH q AS (SELECT * FROM {v} x) SELECT a.ts, a.total, b.n FROM q a JOIN q b ON a.ts = b.ts AND a.k = b.k",
            "SELECT y.ts, y.total, i.value FROM (SELECT x.ts, x.total, o.doc FROM {v} x JOIN o ON x.k = o.k) y"
                    + " CROSS JOIN json_each(y.doc -> 'items') i"
    })
    void aViewInsideAQueryIsItsQuery(final String around) {
        try (final Db db = open()) {
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            final List<String> before = db.query("SELECT * FROM w");
            db.run("INSERT INTO t VALUES ('2026-11-10T07:30:00Z', 'a', 1000, NULL)");
            final String read = around.replace(VIEW, "w");
            final Plan onTables = db.plan(around.replace(VIEW, "(" + HOURLY + " ORDER BY ts)"));

            assertThat(db.query("SELECT * FROM w")).isNotEqualTo(before);
            assertThat(pieces(db, read)).contains(" 1 computed");
            assertThat(db.query(read)).isNotEmpty()
                    .isEqualTo(db.query(around.replace(VIEW, "(" + HOURLY + " ORDER BY ts)")));
            assertThat(ViewReads.expand(onTables, db.store).plan()).isSameAs(onTables);
        }
    }

    /// The rows a view has yet to store come in time order, and are those of its query, whatever the query's order:
    /// of all time and of a range of it.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT ts, v FROM t",
            "SELECT ts, v FROM t WHERE v > 3",
            "SELECT ts, v FROM t ORDER BY ts LIMIT 100",
            "SELECT ts, v FROM t ORDER BY ts DESC LIMIT 100",
            "SELECT ts, v FROM t ORDER BY v, ts LIMIT 100",
            "SELECT timestamp_floor('1h', ts) AS ts, v FROM t",
            "SELECT later AS ts, v FROM t",
            "SELECT later AS ts, v FROM t ORDER BY ts DESC, v LIMIT 100",
            "SELECT DISTINCT ts, v FROM t",
            "SELECT ts, v FROM t UNION ALL SELECT ts, v + 1 AS v FROM t",
            "SELECT ts, k, v FROM t LATEST ON ts PARTITION BY k",
            "SELECT ts, sum(v) OVER (ORDER BY v, ts) AS s FROM t",
            "SELECT t.ts, t.v, o.name FROM t JOIN o ON t.k = o.k",
            "SELECT t.ts, t.v, o.name FROM o JOIN t ON t.k = o.k",
            "SELECT t.ts, t.v, i.value FROM t CROSS JOIN json_each('[3, 1, 2]') i",
            "SELECT t.ts, t.v, u.v AS before FROM t ASOF JOIN u ON (k)",
            "SELECT u.ts, t.v, u.v AS before FROM t ASOF JOIN u ON (k)"
    })
    void rowsYetToBeStoredComeInTimeOrder(final String query) {
        try (final Db db = open()) {
            db.run("CREATE MATERIALIZED VIEW w FULL REFRESH PARTITION BY DAY AS " + query);
            assertThat(db.query("SELECT * FROM w")).isNotEmpty();
            for (final String where : List.of("", " WHERE ts >= '2026-11-10T05:00:00Z' AND ts < '2026-11-11'")) {
                final String read = "SELECT * FROM w" + where;
                assertThat(pieces(db, read)).contains("0 stored, 1 computed");
                assertThat(times(db, read)).isSorted();
                assertThat(db.query(read)).isEqualTo(db.query("SELECT * FROM (" + query + ")" + where));
            }
        }
    }

    /// A read of a range that holds no time answers nothing and computes nothing, of a view of which nothing is
    /// stored too.
    @Test
    void aRangeWithNoTimeComputesNothing() {
        try (final Db db = open()) {
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            final String none = "SELECT * FROM w WHERE ts > '2026-11-11' AND ts < '2026-11-10'";

            assertThat(db.query(none)).isEmpty();
            assertThat(pieces(db, none)).doesNotContain("1 computed");
        }
    }

    private static String pieces(final Db db, final String sql) {
        return Executor.explain(db.plan(sql), db.store, Db.NOW_MICROS);
    }

    private static List<Long> times(final Db db, final String sql) {
        final ParallelRows.Answer rows = ParallelRows.drain(
                Executor.open(db.plan(sql), db.store, Db.NOW_MICROS, Db.context(null)));
        return Arrays.stream(rows.bits()[0]).boxed().toList();
    }

    // the table t of the views with a second time that falls as the first rises, its like u, and o with a row per key
    private Db open() {
        final Db db = new Db(root);
        try {
            db.run("CREATE TABLE t (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO t SELECT timestamp_sequence('2026-11-10', 660000000), CASE WHEN x % 3 = 0 THEN 'b'"
                    + " ELSE 'a' END, x % 7 FROM long_sequence(250)");
            db.run("ALTER TABLE t ADD COLUMN later TIMESTAMP");
            db.run("UPDATE t SET later = ts + (v * 3600000000)");
            db.run("CREATE TABLE u (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("INSERT INTO u SELECT ts, k, v FROM t WHERE v > 2");
            db.run("CREATE TABLE o (k SYMBOL, name VARCHAR, doc JSON)");
            db.run("INSERT INTO o VALUES ('a', 'first', '{\"items\": [2, 1]}'), ('b', 'second', '{\"items\": [3]}')");
            return db;
        } catch (final RuntimeException | Error e) {
            db.close();
            throw e;
        }
    }
}
