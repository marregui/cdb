package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A call [Functions#cannotFail] answers true for evaluates without failing on rows chosen to break it: NULLs, zero
/// divisors, the extreme LONGs and DOUBLEs, empty text and text that reads as no number nor timestamp. The planner
/// moves a WHERE term below a join or onto a scan on that answer, so a call it is wrong about fails, or stops
/// failing, on rows the term no longer sees.
class CannotFailTest {

    private static final long NOW = Times.parse("2026-12-15T12:00:00", 0);

    @TempDir
    private Path root;

    static Stream<String> cannotFail() {
        return Stream.of(
                "now()", "-x", "x - y", "x * y", "x / y", "x % y", "d / 0", "d % 0", "abs(x)", "abs(d)",
                "round(d)", "round(d, 2)", "b AND b", "b OR b", "NOT b", "x IS NULL", "v IS NOT NULL",
                "CASE WHEN b THEN x ELSE y END", "coalesce(x, y)", "cast(v AS LONG)", "cast(v AS DOUBLE)",
                "cast(v AS TIMESTAMP)", "cast(d AS LONG)", "cast(x AS VARCHAR)", "v || s", "concat(v, s, x)",
                "replace(v, 'g', 'x')", "length(v)", "upper(v)", "lower(s)", "hour(at)", "v LIKE 'g%'",
                "v ILIKE '%A_'", "v LIKE 'o\\_%'", "dateadd('d', 1, at)", "dateadd('M', 1, at)",
                "dateadd('y', -1, ts)");
    }

    /// The call is one [Functions#cannotFail] answers true for, and evaluating it on every row fails on none.
    @ParameterizedTest(name = "{0}")
    @MethodSource("cannotFail")
    void callThatCannotFailEvaluatesOnEveryRow(final String expr) {
        try (final Store store = store()) {
            final String sql = "SELECT " + expr + " FROM t";
            assertThat(Functions.cannotFail(call(store, sql))).as(sql).isTrue();
            assertThat(count(store, sql)).as(sql).isEqualTo(4);
        }
    }

    /// Arithmetic is such a call too, and yet one of these rows takes it out of its type's range: a condition still
    /// moves, and a row another condition would have dropped may raise the error, as in PostgreSQL.
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"x + y", "dateadd('h', x, ts)"})
    void arithmeticFailsOnlyOutOfRange(final String expr) {
        try (final Store store = store()) {
            final String sql = "SELECT " + expr + " FROM t";
            assertThat(Functions.cannotFail(call(store, sql))).as(sql).isTrue();
            assertThatThrownBy(() -> count(store, sql)).as(sql).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("value out of range for ");
        }
    }

    /// A call with a failing path is not one [Functions#cannotFail] answers true for, and these rows make it fail.
    @Test
    void callThatCanFailIsNot() {
        try (final Store store = store()) {
            for (final String expr : new String[] {"substring(v, 1, y)", "dateadd(v, 1, ts)"}) {
                final String sql = "SELECT " + expr + " FROM t";
                assertThat(Functions.cannotFail(call(store, sql))).as(sql).isFalse();
                assertThatThrownBy(() -> count(store, sql)).as(sql).isInstanceOf(CdbException.class);
            }
        }
    }

    private Store store() {
        final Store store = Store.open(root);
        run(store, "CREATE TABLE t (ts TIMESTAMP, x LONG, y LONG, d DOUBLE, v VARCHAR, s SYMBOL, at TIMESTAMP,"
                + " b BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY");
        run(store, "INSERT INTO t VALUES"
                + " ('2026-12-14T00:00:00Z', 9223372036854775807, 0, 0.0, 'garbage', 'g', NULL, true),"
                + " ('2026-12-14T01:00:00Z', -9223372036854775807, -1, NULL, '', NULL, '2026-01-31T00:00:00Z', false),"
                + " ('2026-12-14T02:00:00Z', NULL, NULL, -1.5, NULL, '', NULL, NULL),"
                + " ('2026-12-14T03:00:00Z', 0, 3, 1e308, '2026-02-01', 's', '1970-01-01T00:00:00Z', true)");
        return store;
    }

    private static void run(final Store store, final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    private static Bound.Call call(final Store store, final String sql) {
        final Plan plan = Planner.plan(Parser.parse(sql), store::def, NOW);
        return (Bound.Call) ScanTermsTest.find(plan, Plan.Project.class).exprs().getFirst();
    }

    private static int count(final Store store, final String sql) {
        int rows = 0;
        try (final Cursor cursor = Executor.open(Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW)) {
            Page page;
            while ((page = cursor.next()) != null) {
                rows += page.size;
            }
        }
        return rows;
    }
}
