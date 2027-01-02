package dev.marregui.cdb;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/// A total that needs the sum of a column alone, and a count of rows that pass two comparisons, read a stored table
/// without a copy of its values: they answer as the same query does with a part beside it that needs the values.
class SumsAndCountsInPlaceTest {

    private static final int ROWS = 200_000;

    private Cdb cdb;

    // a row every 30 s for 69 days; a has no NULL, b one in 50,000, c many, and n whole numbers with some
    @BeforeEach
    void open(@TempDir final Path root) {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, a DOUBLE, b DOUBLE, c DOUBLE, n LONG) TIMESTAMP(ts) PARTITION BY MONTH");
        cdb.run("INSERT INTO t SELECT (1767225600000000 + x * 30000000)::TIMESTAMP, (x * 7919 % 10007) / 7.0 - 300, "
                + "CASE WHEN x % 50000 = 77 THEN NULL ELSE x / 3.0 END, "
                + "CASE WHEN x % 3 = 0 THEN NULL ELSE x / 11.0 END, "
                + "CASE WHEN x % 101 = 0 THEN NULL ELSE x % 10 END FROM long_sequence(" + ROWS + ")");
    }

    @AfterEach
    void close() {
        cdb.close();
    }

    /// The bits of each total are those of the query that reads the values for a `min` beside it.
    @ParameterizedTest
    @ValueSource(strings = {"SELECT avg(a), sum(a), avg(b), sum(b), avg(c), sum(c), count()%s FROM t",
            "SELECT avg(a), sum(a), avg(b), sum(b), avg(c), sum(c), count()%s FROM t SAMPLE BY 20d",
            "SELECT avg(a), sum(a), avg(b), sum(b), avg(c), sum(c), count()%s FROM t SAMPLE BY 1h",
            "SELECT avg(a), sum(a), avg(b), sum(b), avg(c), sum(c), count()%s FROM t "
                    + "WHERE ts >= '2026-01-10' AND ts < '2026-02-20T11:00:00Z'"})
    void totalsAreThoseOfTheValuesRead(final String sql) {
        final CdbResult alone = cdb.run(sql.formatted(""));
        final CdbResult beside = cdb.run(sql.formatted(", min(a), min(b), min(c)"));
        assertThat(alone.rowCount()).isPositive().isEqualTo(beside.rowCount());
        for (int row = 0; row < alone.rowCount(); row++) {
            for (int c = 0; c < 6; c++) {
                assertThat(Double.doubleToRawLongBits(alone.getDouble(row, c))).as("row %d column %d", row, c)
                        .isEqualTo(Double.doubleToRawLongBits(beside.getDouble(row, c)));
            }
            assertThat(alone.getLong(row, 6)).isEqualTo(beside.getLong(row, 6));
        }
    }

    /// The count is the number of rows the same conditions give, when they keep few, most, all or none.
    @ParameterizedTest
    @ValueSource(strings = {"n = 3 AND a > 900", "a > 900 AND n = 3", "n >= 0 AND a > -1000", "a < 0 AND b < 1e9",
            "n != 3 AND a > 0", "n = 11 AND a > 0", "a > 1128 AND n = 3", "b > 66000 AND n = 3",
            "b > 10 AND c > 10", "n > 2 AND n < 5",
            "n <= 9223372036854775807 AND c > -1"})
    void countsAreTheRowsKept(final String condition) {
        final long counted = cdb.run("SELECT count() FROM t WHERE " + condition).getLong(0, 0);
        final CdbResult read = cdb.run("SELECT count(ts) FROM t WHERE " + condition);
        assertThat(counted).isEqualTo(read.getLong(0, 0));
        assertThat(counted).isEqualTo(cdb.run("SELECT sum(CASE WHEN " + condition + " THEN 1 ELSE 0 END) FROM t")
                .getLong(0, 0));
    }

    /// The only row of a table, which no full page holds.
    @Test
    void oneRowIsReadAsBefore() {
        cdb.run("CREATE TABLE one (ts TIMESTAMP, a DOUBLE) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO one VALUES ('2026-01-01T00:00:00Z', 1.5)");
        assertThat(cdb.run("SELECT avg(a) FROM one").getDouble(0, 0)).isEqualTo(1.5);
    }
}
