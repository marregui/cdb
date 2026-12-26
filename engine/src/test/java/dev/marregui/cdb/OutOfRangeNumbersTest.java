package dev.marregui.cdb;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A number that does not fit where a query puts it is kept exact, answered as NULL as a cast answers it, or refused:
/// it never comes back as another number.
class OutOfRangeNumbersTest {

    private Cdb cdb;

    @BeforeEach
    void open(@TempDir final Path root) {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, l LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO t VALUES ('2026-01-01T00:00:00Z', 1), ('2026-01-01T02:00:00Z', 2)");
    }

    @AfterEach
    void close() {
        cdb.close();
    }

    /// `round` of a value with no digit beyond the asked scale is the value itself, however large; one with such digits
    /// is rounded half up.
    @ParameterizedTest
    @CsvSource({"'round(123456.789, 15)', 123456.789", "'round(-123456.789, 15)', -123456.789",
            "'round(1e15, 5)', 1e15", "'round(1e300, 2)', 1e300",
            "'round(45035996273704.98, 2)', 45035996273704.98", "'round(4503599627370.498, 3)', 4503599627370.498",
            "'round(4503599627370.125, 2)', 4503599627370.13", "'round(9007199254740991.0, 0)', 9007199254740991",
            "'round(1e20, -1)', 1e20", "'round(-1e20, -1)', -1e20", "'round(1e19)', 1e19", "'round(-1e19)', -1e19",
            "'round(4503599627370497.0)', 4503599627370497", "'round(2.5)', 3", "'round(2.345, 2)', 2.35",
            "'round(-2.345, 2)', -2.35", "'round(1254.0, -2)', 1300"})
    void roundKeepsWhatALongCannotHold(final String call, final double expected) {
        assertThat(cdb.run("SELECT " + call).getDouble(0, 0)).isEqualTo(expected);
    }

    /// A scale outside the range `round` takes gives NULL, up to the smallest and the largest long.
    @ParameterizedTest
    @ValueSource(longs = {16, -18, Long.MAX_VALUE - 2, Long.MAX_VALUE - 1, Long.MAX_VALUE, -Long.MAX_VALUE})
    void roundToAScaleOutOfRangeIsNull(final long scale) {
        assertThat(cdb.run("SELECT round(1.5, l * " + scale + ") FROM t LIMIT 1").isNull(0, 0)).isTrue();
    }

    /// A DOUBLE default of `lag` over a LONG is cast: NULL outside the range, truncated within it.
    @Test
    void aWindowDefaultIsCastToTheColumn() {
        assertThat(cdb.run("SELECT lag(l, 1, 1e300) OVER (ORDER BY ts) FROM t").isNull(0, 0)).isTrue();
        assertThat(cdb.run("SELECT lag(l, 1, -1e300) OVER (ORDER BY ts) FROM t").isNull(0, 0)).isTrue();
        assertThat(cdb.run("SELECT lag(l, 1, 1.5) OVER (ORDER BY ts) FROM t").getLong(0, 0)).isEqualTo(1L);
    }

    /// A FILL number a LONG aggregate cannot hold is refused; one it can hold fills the empty bucket.
    @Test
    void aFillOutsideTheColumnsRangeIsRefused() {
        for (final String fill : new String[] {"1e300", "-1e300", "9223372036854775808"}) {
            assertThatThrownBy(() -> cdb.run("SELECT ts, sum(l) FROM t SAMPLE BY 1h FILL(" + fill + ")"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("out of its range");
        }
        for (final long fill : new long[] {7L, 9_007_199_254_740_993L, Long.MAX_VALUE, -Long.MAX_VALUE}) {
            assertThat(cdb.run("SELECT ts, sum(l) FROM t SAMPLE BY 1h FILL(" + fill + ")").getLong(1, 1))
                    .isEqualTo(fill);
        }
        assertThat(cdb.run("SELECT ts, sum(l) FROM t SAMPLE BY 1h FILL(1.9)").getLong(1, 1)).isEqualTo(1L);
        assertThat(cdb.run("SELECT ts, avg(l) FROM t SAMPLE BY 1h FILL(1e300)").getDouble(1, 1)).isEqualTo(1e300);
    }

    /// `substring` with a length past the end, up to the largest long, gives the rest of the text.
    @Test
    void substringTakesTheRestHoweverLargeTheLength() {
        assertThat(cdb.run("SELECT substring('hello', 2, 9223372036854775807)").getText(0, 0)).isEqualTo("ello");
        assertThat(cdb.run("SELECT substring('hello', 9, 9223372036854775807)").getText(0, 0)).isEmpty();
        assertThat(cdb.run("SELECT substring('hello', -1, 4)").getText(0, 0)).isEqualTo("he");
    }

    /// `tables()` lists the timestamps of a nanosecond table in microseconds, `wal_max_timestamp` among them.
    @Test
    void tablesListsNanosecondTablesInMicroseconds() {
        cdb.run("CREATE TABLE n (ts TIMESTAMP_NS, l LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO n VALUES ('2026-01-01T00:00:00Z', 1)");
        final CdbResult listed = cdb.run("SELECT wal_max_timestamp, table_max_timestamp FROM tables()"
                + " WHERE table_name = 'n'");
        assertThat(listed.getLong(0, 0)).isEqualTo(1_767_225_600_000_000L).isEqualTo(listed.getLong(0, 1));
    }
}
