package dev.marregui.cdb;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Every kind of statement that keeps rows is held to the memory budget: refused with a small one, answered with a
/// large one, and the budget empty after either. A statement that keeps little runs with the small one.
class QueryMemoryLimitTest {

    private static final int ROWS = 150_000;
    /// Every statement below keeps several times this.
    private static final long SMALL_BYTES = 2L << 20;
    private static final long LARGE_BYTES = 4L << 30;

    @TempDir
    private static Path root;
    private static Cdb cdb;

    @BeforeAll
    static void open() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE w (ts TIMESTAMP, id LONG, g SYMBOL, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO w SELECT timestamp_sequence('2026-01-01', 1000000), x, 'g' || (x % 5), 'text of row ' || x"
                + " FROM long_sequence(" + ROWS + ")");
        cdb.run("CREATE TABLE copy (ts TIMESTAMP, id LONG, g SYMBOL, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
    }

    @AfterAll
    static void close() {
        cdb.close();
    }

    /// Statements whose operators keep the rows, their groups or their values, and answer a few rows.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT count() FROM (SELECT * FROM w ORDER BY s LIMIT 140000)",
            "SELECT count() FROM (SELECT s, count() c FROM w GROUP BY s)",
            "SELECT count() FROM (SELECT DISTINCT s FROM w)",
            "SELECT count() FROM (SELECT s, id FROM w UNION SELECT s, id + 1 FROM w)",
            "SELECT count() FROM (SELECT s FROM w EXCEPT SELECT s FROM w)",
            "SELECT count() FROM w a JOIN w b ON a.s = b.s",
            "SELECT max(r) FROM (SELECT row_number() OVER (ORDER BY s) r, s FROM w)",
            "SELECT max(length(l)) FROM (SELECT lag(s) OVER (PARTITION BY g ORDER BY ts) l FROM w)",
            "SELECT count() FROM (SELECT * FROM w LATEST ON ts PARTITION BY s)",
            "SELECT count() FROM (SELECT ts, s, count() c FROM w SAMPLE BY 1h)",
            "SELECT count() FROM (SELECT ts, count() c FROM w SAMPLE BY 1s FILL(NULL))",
            "SELECT count_distinct(s) FROM w",
            "SELECT count_distinct(id) FROM w",
            "SELECT percentile_cont(id, 0.5), percentile_disc(id, 0.5) FROM w",
            "SELECT length(json_array_agg(s)) FROM w",
            "SELECT count() FROM w WHERE s IN (SELECT s FROM w)",
            "SELECT max(s), max(id) FROM (SELECT * FROM w LIMIT -140000)",
            "SELECT count() FROM w a ASOF JOIN w b ON (s)"})
    void anOperatorIsHeldToTheBudget(final String sql) {
        refusedWithASmallBudget(sql);
        assertThat(rowsWith(LARGE_BYTES, sql)).isEqualTo(1);
    }

    /// The table of the distinct keys counts beside the rows: each budget, in MiB, holds the rows and not the table.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            16 | SELECT max(r) FROM (SELECT row_number() OVER (PARTITION BY s) r FROM w)
            25 | SELECT count() FROM (SELECT ts, s, count() c FROM w SAMPLE BY 7d FILL(NULL))
            35.1 | SELECT count() FROM (SELECT ts, s, count() c FROM w SAMPLE BY 12h FILL(NULL))
            6.7 | SELECT count() FROM w a ASOF JOIN w b ON (s)""")
    void aTableOfKeysIsHeldToTheBudget(final double mebibytes, final String sql) {
        refusedWith((long) (mebibytes * (1L << 20)), sql);
        assertThat(rowsWith(LARGE_BYTES, sql)).isEqualTo(1);
    }

    /// The rows of the answer count too, as they are held until they are sent.
    @Test
    void aResultIsHeldToTheBudget() {
        refusedWithASmallBudget("SELECT * FROM w");
        assertThat(rowsWith(LARGE_BYTES, "SELECT * FROM w")).isEqualTo(ROWS);
    }

    /// An INSERT keeps its rows until it commits: refused, it adds none.
    @Test
    void anInsertIsHeldToTheBudget() {
        refusedWithASmallBudget("INSERT INTO copy SELECT * FROM w");
        assertThat(cdb.run("SELECT count() FROM copy").getLong(0, 0)).isZero();
        final QueryMemory.Budget large = new QueryMemory.Budget(LARGE_BYTES);
        QueryMemory.scoped(large, () -> cdb.run("INSERT INTO copy SELECT * FROM w"));
        assertThat(cdb.run("SELECT count() FROM copy").getLong(0, 0)).isEqualTo(ROWS);
        cdb.run("TRUNCATE TABLE copy");
    }

    /// A REFRESH keeps a bucket's rows until it commits: refused, it stores none of them, and the next stores all.
    @Test
    void aRefreshIsHeldToTheBudget() {
        cdb.run("CREATE MATERIALIZED VIEW v PARTITION BY DAY AS SELECT ts, s, count() c FROM w SAMPLE BY 1d");
        refusedWithASmallBudget("REFRESH MATERIALIZED VIEW v");
        final QueryMemory.Budget large = new QueryMemory.Budget(LARGE_BYTES);
        assertThat(QueryMemory.scoped(large, () -> cdb.run("REFRESH MATERIALIZED VIEW v")).updateCount())
                .isEqualTo(ROWS);
        assertThat(large.usedBytes()).isZero();
        cdb.run("DROP MATERIALIZED VIEW v");
    }

    /// Statements that read every row and keep few run however small the budget.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT g, count(), sum(id), max(s) FROM w GROUP BY g",
            "SELECT * FROM w ORDER BY s DESC LIMIT 10",
            "SELECT * FROM w LATEST ON ts PARTITION BY g",
            "SELECT ts, avg(id) FROM w SAMPLE BY 1d",
            "SELECT * FROM w WHERE id = 77"})
    void aSmallQueryRuns(final String sql) {
        assertThat(rowsWith(SMALL_BYTES, sql)).isPositive();
    }

    /// After a run, what stays counted is the answer's rows alone: every operator's rows were given back.
    @Test
    void onlyTheAnswerStaysCounted() {
        final QueryMemory.Budget budget = new QueryMemory.Budget(LARGE_BYTES);
        QueryMemory.scoped(budget, () -> {
            cdb.run("SELECT s, count() c FROM w GROUP BY s ORDER BY s LIMIT 5");
            assertThat(QueryMemory.current().heldBytes()).isPositive().isLessThan(200_000L);
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
    }

    private static void refusedWithASmallBudget(final String sql) {
        refusedWith(SMALL_BYTES, sql);
    }

    private static void refusedWith(final long bytes, final String sql) {
        final QueryMemory.Budget budget = new QueryMemory.Budget(bytes);
        assertThatThrownBy(() -> QueryMemory.scoped(budget, () -> cdb.run(sql)))
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOverMemory()).isTrue());
        assertThat(budget.usedBytes()).isZero();
        assertThat(budget.refused()).isPositive();
    }

    private static int rowsWith(final long bytes, final String sql) {
        final QueryMemory.Budget budget = new QueryMemory.Budget(bytes);
        final int rows = QueryMemory.scoped(budget, () -> cdb.run(sql)).rowCount();
        assertThat(budget.usedBytes()).isZero();
        assertThat(budget.refused()).isZero();
        return rows;
    }
}
