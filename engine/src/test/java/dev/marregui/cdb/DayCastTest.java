package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.internal.request.WireTexts;
import dev.marregui.cdb.internal.sql.Parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `ts::DATE` is the day at midnight. Compared with a midnight it is planned as a comparison of `ts` itself, which a
/// scan is pruned by, and which answers as the day does.
class DayCastTest {

    private static final List<String> CONSTANTS = List.of("'2026-06-02'", "'2026-06-02'::DATE",
            "'2026-06-02T07:00:00Z'", "'2026-06-02'::TIMESTAMP_NS", "'2026-06-02T07:00:00Z'::TIMESTAMP_NS",
            "'1969-12-31'", "'1969-12-30'",
            "1780358400000000", "NULL::TIMESTAMP", "ts");

    private Cdb cdb;

    @BeforeEach
    void open(@TempDir final Path root) {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, u TIMESTAMP, n TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
        for (final String time : List.of("1969-12-30T23:59:59.999999Z", "1969-12-31T00:00:00Z",
                "1969-12-31T23:00:00Z", "2026-06-01T00:00:00Z", "2026-06-01T23:59:59.999999Z", "2026-06-02T00:00:00Z",
                "2026-06-02T07:00:00Z", "2026-06-02T23:59:59.999999Z", "2026-06-03T00:00:00Z")) {
            cdb.run("INSERT INTO t VALUES ('" + time + "', '" + time + "', '" + time + "')");
        }
        cdb.run("INSERT INTO t VALUES ('2026-06-04T01:00:00Z', NULL, NULL)");
    }

    @AfterEach
    void close() {
        cdb.close();
    }

    /// Each comparison of a column's day answers as that of the same day computed, which is planned as it is written:
    /// as a value, as a condition and under NOT, with the constant on either side.
    @ParameterizedTest
    @ValueSource(strings = {"=", "!=", "<", "<=", ">", ">=", "IS DISTINCT FROM", "IS NOT DISTINCT FROM"})
    void aComparisonAnswersAsTheDayDoes(final String operator) {
        for (final String column : List.of("ts", "u", "n")) {
            for (final String constant : CONSTANTS) {
                same(column, "%s " + operator + ' ' + constant);
                same(column, constant + ' ' + operator + " %s");
            }
        }
    }

    /// So do BETWEEN and IN.
    @ParameterizedTest
    @ValueSource(strings = {"%s BETWEEN '2026-06-01' AND '2026-06-02'", "%s NOT BETWEEN '2026-06-01' AND '2026-06-02'",
        "%s BETWEEN '2026-06-02' AND '2026-06-01'", "%s BETWEEN SYMMETRIC '2026-06-02' AND '2026-06-01'",
        "%s BETWEEN '2026-06-01' AND '2026-06-02T01:00:00Z'", "%s BETWEEN NULL AND '2026-06-02'",
        "%s BETWEEN '2026-06-01'::TIMESTAMP_NS AND '2026-06-02'::TIMESTAMP_NS", "%s IN ('2026-06-01', '2026-06-03')",
        "%s NOT IN ('2026-06-01', '2026-06-03')", "%s IN ('2026-06')", "%s IN ('2026-06-02T07')"})
    void aRangeAnswersAsTheDayDoes(final String test) {
        for (final String column : List.of("ts", "u", "n")) {
            same(column, test);
        }
    }

    /// `date_trunc` by a day is that day too, and by another unit it is compared as it is written.
    @ParameterizedTest
    @CsvSource({"day, ts, 3", "day, n, 3", "hour, ts, 1", "week, ts, 0"})
    void aTruncatedTimeIsComparedByItsUnit(final String unit, final String column, final long expected) {
        assertThat(cdb.run("SELECT count(*) FROM t WHERE date_trunc('" + unit + "', " + column + ") = '2026-06-02'")
                .getLong(0, 0)).isEqualTo(expected);
    }

    /// A change takes the rows of its days alone, with a constant in nanoseconds too.
    @Test
    void aDeleteTakesItsDaysAlone() {
        cdb.run("DELETE FROM t WHERE ts::DATE <= '2026-06-01'::TIMESTAMP_NS");
        assertThat(cdb.run("SELECT count(*) FROM t").getLong(0, 0)).isEqualTo(5L);
        cdb.run("DELETE FROM t WHERE ts::DATE = '2026-06-02'");
        assertThat(cdb.run("SELECT count(*) FROM t").getLong(0, 0)).isEqualTo(2L);
    }

    /// The scan reads the days asked for and no other partition.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            ts::DATE = '2026-06-02'                          | [2026-06-02T00:00:00Z, 2026-06-03T00:00:00Z)
            '2026-06-02' = ts::DATE                          | [2026-06-02T00:00:00Z, 2026-06-03T00:00:00Z)
            ts::DATE >= '2026-06-02'                         | [2026-06-02T00:00:00Z, +inf)
            ts::DATE > '2026-06-02'                          | [2026-06-03T00:00:00Z, +inf)
            ts::DATE < '2026-06-02'                          | [-inf, 2026-06-02T00:00:00Z)
            '2026-06-02' >= ts::DATE                         | [-inf, 2026-06-03T00:00:00Z)
            ts::DATE BETWEEN '2026-06-01' AND '2026-06-02'   | [2026-06-01T00:00:00Z, 2026-06-03T00:00:00Z)
            ts::DATE IN ('2026-06-02')                       | [2026-06-02T00:00:00Z, 2026-06-03T00:00:00Z)
            """)
    void aScanReadsTheDaysAskedFor(final String condition, final String range) {
        final CdbResult plan = cdb.run("EXPLAIN SELECT count(*) FROM t WHERE " + condition);
        final StringBuilder text = new StringBuilder();
        for (int row = 0; row < plan.rowCount(); row++) {
            text.append(plan.getText(row, 0)).append('\n');
        }
        assertThat(text).contains(range);
    }

    /// A date with a zone and no time, as Java's drivers write one, is the day it names, in a cast to DATE and compared
    /// with one; a zone that is none is refused, and another operator takes the text as it is.
    @Test
    void aDateWithAZoneIsTheDayItNames() {
        final String day = "'2026-06-02 +14'";
        final CdbResult row = cdb.run("SELECT " + day + "::DATE = '2026-06-02'::DATE, CASE ts::DATE WHEN " + day
                + " THEN 1 ELSE 2 END, " + day + " || ts::DATE FROM t WHERE ts = '2026-06-02T07:00:00Z'");
        assertThat(row.getBoolean(0, 0)).isTrue();
        assertThat(row.getLong(0, 1)).isEqualTo(1L);
        assertThat(row.getText(0, 2)).isEqualTo("2026-06-02 +142026-06-02T00:00:00.000000Z");
        assertThatThrownBy(() -> cdb.run("SELECT '2026-06-02 +99'::DATE")).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> cdb.run("SELECT ts::DATE = '2026-02-30 +02' FROM t"))
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.position()).isEqualTo(18));
    }

    /// A wire that tells no parameter from a constant leaves both as the statement writes them: a text is read as a
    /// day, and a number with a fraction rounds as a decimal.
    @Test
    void aWireWithoutParametersChangesNoConstant() {
        final WireTexts none = (_, _) -> null;
        ScopedValue.where(Parser.WIRE_TEXTS, none).run(() -> {
            final CdbResult row = cdb.run("SELECT '2026-06-02T07:00:00Z'::DATE = '2026-06-02'::DATE, 2.5::LONG");
            assertThat(row.getBoolean(0, 0)).isTrue();
            assertThat(row.getLong(0, 1)).isEqualTo(3L);
        });
    }

    private void same(final String column, final String test) {
        final String day = String.format(test, column + "::DATE");
        final String computed = String.format(test, "coalesce(" + column + "::DATE, NULL::TIMESTAMP)");
        assertThat(answers("SELECT " + day + " FROM t")).as(day).isEqualTo(answers("SELECT " + computed + " FROM t"));
        for (final String where : List.of("", "NOT ")) {
            assertThat(answers("SELECT ts = ts FROM t WHERE " + where + '(' + day + ')')).as(where + day)
                    .isEqualTo(answers("SELECT ts = ts FROM t WHERE " + where + '(' + computed + ')'));
        }
    }

    private String answers(final String query) {
        final CdbResult rows = cdb.run(query);
        final StringBuilder all = new StringBuilder();
        for (int row = 0; row < rows.rowCount(); row++) {
            all.append(rows.isNull(row, 0) ? "null" : rows.getBoolean(row, 0)).append(' ');
        }
        return all.toString();
    }
}
