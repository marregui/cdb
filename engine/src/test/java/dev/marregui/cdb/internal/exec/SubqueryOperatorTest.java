package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// An IN subquery is run wherever its filter stands: beneath each operator, and in a query used twice. The answer is
/// that of the same statement with the subquery's values written out.
class SubqueryOperatorTest {

    private static final String LIST = "('a', 'c')";
    private static final String QUERY = "(SELECT k FROM picked WHERE n > 0)";

    @TempDir
    static Path root;

    private static Cdb cdb;

    /// Writes `t`, six rows of three keys over two days, `picked`, whose rows above zero hold two of them, and `docs`.
    @BeforeAll
    static void write() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, k SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("""
                INSERT INTO t VALUES ('2026-11-15T10:00:00Z', 'a', 1), ('2026-11-15T10:20:00Z', 'b', 2),
                ('2026-11-15T11:00:00Z', 'c', 3), ('2026-11-16T10:00:00Z', 'a', 4), ('2026-11-16T10:30:00Z', 'b', 5),
                ('2026-11-16T12:00:00Z', 'c', 6)""");
        cdb.run("CREATE TABLE picked (ts TIMESTAMP, k SYMBOL, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("""
                INSERT INTO picked VALUES ('2026-11-15T10:00:00Z', 'a', 1), ('2026-11-15T10:00:01Z', 'c', 2),
                ('2026-11-15T10:00:02Z', 'b', 0)""");
        cdb.run("CREATE TABLE docs (ts TIMESTAMP, k SYMBOL, doc JSON) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("""
                INSERT INTO docs VALUES ('2026-11-15T10:00:00Z', 'a', '[1,2]'), ('2026-11-15T10:00:01Z', 'b', '[3]'),
                ('2026-11-15T10:00:02Z', 'c', '[4]')""");
    }

    @AfterAll
    static void close() {
        cdb.close();
    }

    /// Each operator over a filter with the subquery.
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT ts, sum(v) AS s FROM t WHERE k IN %s SAMPLE BY 1h",
        "SELECT * FROM t WHERE k IN %s LATEST ON ts PARTITION BY k",
        "SELECT * FROM t WHERE k IN %s ORDER BY v DESC",
        "SELECT * FROM t WHERE k IN %s LIMIT 2",
        "SELECT DISTINCT k FROM t WHERE k IN %s",
        "SELECT k FROM t WHERE k IN %s UNION SELECT 'z'",
        "SELECT k FROM t WHERE v = 2 UNION ALL SELECT k FROM t WHERE k IN %s",
        "SELECT k, v FROM t WHERE k IN %s EXCEPT SELECT k, v FROM t WHERE v = 1",
        "SELECT a.v, b.n FROM (SELECT * FROM t WHERE k IN %s) a ASOF JOIN picked b ON (k)",
        "SELECT d.k, e.value FROM (SELECT * FROM docs WHERE k IN %s) d CROSS JOIN json_each(d.doc) e",
        "SELECT v, sum(v) OVER (PARTITION BY k) AS s FROM t WHERE k IN %s",
        "WITH w AS (SELECT * FROM t WHERE k IN %s) SELECT a.v, b.v AS o FROM w a JOIN w b ON a.v = b.v"})
    void theSubqueryAnswersAsItsValuesWrittenOut(final String sql) {
        assertThat(rows(cdb.run(sql.replace("%s", QUERY))))
                .isNotEmpty()
                .containsExactlyElementsOf(rows(cdb.run(sql.replace("%s", LIST))));
    }
}
