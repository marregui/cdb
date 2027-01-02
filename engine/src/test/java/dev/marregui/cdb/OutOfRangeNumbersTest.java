package dev.marregui.cdb;

import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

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

    /// A number made of numbers the statement writes is one it writes: a tie goes away from zero, as PostgreSQL counts
    /// them in decimal. One of a column goes to the even neighbour.
    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            round(1.25 * 2);                            3
            CAST(1.25 * 2 AS LONG);                     3
            coalesce(2.5, 1)::LONG;                     3
            (CASE WHEN true THEN 2.5 END)::LONG;        3
            (-1.25 * 2)::LONG;                          -3
            round(l * 2.5);                             2
            CAST(l * 2.5 AS LONG);                      2
            """)
    void aTieOfWrittenNumbersGoesAwayFromZero(final String expression, final double expected) {
        final CdbResult row = cdb.run("SELECT CAST(" + expression + " AS DOUBLE) FROM t WHERE l = 1");
        assertThat(row.getDouble(0, 0)).isEqualTo(expected);
    }

    /// A number the statement writes and gives the type DOUBLE rounds as one of a column does: a tie goes to the even
    /// neighbour. In an array each element rounds as it does alone.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', textBlock = """
            2.5::DOUBLE::LONG;                          2
            CAST(-2.5::DOUBLE AS LONG);                 -2
            '2.5'::DOUBLE::LONG;                        2
            (1.5 + 1::DOUBLE)::LONG;                    2
            (-(2.5::DOUBLE))::LONG;                     -2
            abs(2.5::DOUBLE)::LONG;                     2
            round(2.5::DOUBLE);                         2
            (CASE WHEN true THEN 2.5::DOUBLE END)::LONG;  2
            (CASE WHEN true THEN 2.5 ELSE 1::DOUBLE END)::LONG;  2
            (2.5 + 1::LONG - 1)::LONG;                  3
            (l::DOUBLE * 2.5)::LONG;                    2
            length((2.5::DOUBLE)::VARCHAR)::LONG;       3
            (ARRAY[2.5, 1]::LONG[])[1];                 3
            (ARRAY[2.5::DOUBLE, 1]::LONG[])[1];         2
            (ARRAY[2.5]::DOUBLE[]::LONG[])[1];          2
            (ARRAY[2.5]::DOUBLE[])[1]::LONG;            2
            (ARRAY[2.5, l * 1.5]::LONG[])[1];           2
            """)
    void aTieOfATypedDoubleGoesToTheEvenNumber(final String expression, final double expected) {
        final CdbResult row = cdb.run("SELECT CAST(" + expression + " AS DOUBLE) FROM t WHERE l = 1");
        assertThat(row.getDouble(0, 0)).isEqualTo(expected);
    }

    /// A value past the range is an error for a row that is asked for, so not for one past the limit, whichever
    /// operator computes it; the whole answer, the order of its values and the rows an offset skips ask for every row.
    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            SELECT l * 2 FROM t
            SELECT x - 1 FROM (SELECT l * 2 + 1 AS x FROM t) q
            SELECT x FROM (SELECT l * 2 AS x FROM t) q WHERE x > 0
            SELECT l * 2 FROM t UNION ALL SELECT l FROM t
            SELECT l + l FROM t WHERE l * 2 > 0
            SELECT array_sum(ARRAY[l, l]) FROM t
            SELECT dot_product(ARRAY[l, 0], ARRAY[2, 2]) FROM t
            SELECT (ARRAY[l] * 2)[1] FROM t
            """)
    void aLimitKeepsTheRowsPastItFromFailing(final String query) {
        cdb.run("INSERT INTO t VALUES ('2026-01-01T03:00:00Z', 9000000000000000000), ('2026-01-01T04:00:00Z', 4)");
        for (final String limit : new String[] {" LIMIT 2", " LIMIT 0, 2", " LIMIT 2 OFFSET 0"}) {
            final CdbResult rows = cdb.run(query + limit);
            assertThat(rows.rowCount()).as(limit).isEqualTo(2);
            assertThat(rows.getLong(0, 0)).as(limit).isEqualTo(2L);
            assertThat(rows.getLong(1, 0)).as(limit).isEqualTo(4L);
        }
        assertThatThrownBy(() -> cdb.run(query + " LIMIT 3")).isInstanceOfSatisfying(CdbException.class,
                e -> assertThat(e.isOutOfRange()).isTrue());
    }

    /// The same with the row that fails anywhere in a table of several pages and days, which more than one thread
    /// reads, in the order of time and against it; the condition reads the table's text beside the number or not.
    @Test
    void aLimitStopsBeforeTheRowAnywhere() {
        final int n = 40_000;
        for (final int bad : new int[] {1, 1_023, 1_024, 5_000, 39_999}) {
            cdb.run("CREATE TABLE b (ts TIMESTAMP, id LONG, k LONG, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO b SELECT dateadd('s', x * 10, '2026-01-01T00:00:00Z'), x - 1, CASE WHEN x - 1 = " + bad
                    + " THEN 9000000000000000000 ELSE 1 END, 'text ' || x FROM long_sequence(" + n + ")");
            for (final String query : new String[] {"SELECT id, s FROM b WHERE k * 2 > 0",
                    "SELECT id, s FROM b WHERE k * 2 > 0 AND s LIKE 'text%'", "SELECT id, k * 2 AS y FROM b"}) {
                assertStops(query, bad, 0, 1);
                assertStops(query + " ORDER BY ts DESC", n - 1 - bad, n - 1, -1);
            }
            cdb.run("DROP TABLE b");
        }
    }

    /// An operator that gathers rows hands on those before the row that fails, and fails for that row: under a limit of
    /// its own, in each kind of join by either side or by the condition, and for each element of a JSON value.
    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            SELECT id, y FROM (SELECT id, k * 2 AS y FROM b LIMIT 2000) q;                                      599
            SELECT id, y FROM (SELECT id, k * 2 AS y FROM b OFFSET 1) q;                                        598
            WITH q AS (SELECT id, k * 2 AS y FROM b LIMIT 2000) SELECT id, y FROM q;                            599
            SELECT id, y FROM (SELECT id, k * 2 AS y FROM b LIMIT 2000) q WHERE y = 2;                          599
            SELECT q.id FROM (SELECT id, k * 2 AS y FROM b) q JOIN r ON q.y = r.k;                              599
            SELECT q.id FROM (SELECT id, k * 2 AS y FROM b) q LEFT JOIN r ON q.y = r.k;                         599
            SELECT q.id FROM (SELECT id, k * 2 AS y FROM b) q CROSS JOIN r;                                     1198
            SELECT b.id FROM b JOIN r ON b.k * 2 = r.k;                                                         599
            SELECT b.id FROM b JOIN r ON b.k * r.k > 0;                                                         1198
            SELECT b.id FROM b LEFT JOIN r ON b.k * r.k > 5;                                                    599
            SELECT b.id FROM b JOIN f ON b.k * f.k > 0;                                                         1199
            SELECT q.id FROM (SELECT ts, id, k * 2 AS y FROM b) q JOIN r ON r.ts BETWEEN q.ts - 9 AND q.ts + 9; 1
            SELECT q.id FROM (SELECT ts, id, k * 2 AS y FROM b) q ASOF JOIN r;                                  599
            SELECT q.id, x.s FROM (SELECT ts, id, k * 2 AS y FROM b) q ASOF JOIN x;                             599
            SELECT b.id FROM b LEFT JOIN r ON b.k * 2 = r.k;                                                    599
            SELECT b.id FROM b JOIN b o ON o.id = b.id AND o.ts BETWEEN b.ts - b.k * 2 AND b.ts;                599
            SELECT b.id FROM b JOIN b o ON o.id = b.id AND o.ts BETWEEN b.ts - 1 AND b.ts AND b.k * o.k > 0;    599
            SELECT b.id FROM b LEFT JOIN b o ON o.id = b.id AND o.ts BETWEEN b.ts - 1 AND b.ts AND b.k * o.k > 5; 599
            SELECT q.id FROM (SELECT id, k * 2 AS y, '[1, 2]' AS a FROM b) q CROSS JOIN json_each(q.a) j;       1198
            SELECT b.id FROM b CROSS JOIN json_each('[' || (k * 2) || ']') j;                                   599
            """)
    void theRowsGatheredBeforeTheOneThatFailsAreHandedOn(final String query, final int rows) {
        cdb.run("CREATE TABLE b (ts TIMESTAMP, id LONG, k LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO b SELECT dateadd('s', x, '2026-01-01T00:00:00Z'), x, CASE WHEN x = 600 "
                + "THEN 9000000000000000000 ELSE 1 END FROM long_sequence(3000)");
        cdb.run("CREATE TABLE r (ts TIMESTAMP, k LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO r VALUES ('2026-01-01T00:00:01Z', 2), ('2026-01-01T02:00:00Z', 3)");
        cdb.run("CREATE TABLE f (k LONG)");
        cdb.run("INSERT INTO f VALUES (1), (2)");
        cdb.run("CREATE TABLE x (ts TIMESTAMP, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO x VALUES ('2026-01-01T00:00:01Z', 'a')");
        assertThat(cdb.run(query + " LIMIT 1").rowCount()).isOne();
        assertThat(cdb.run(query + " LIMIT " + rows).rowCount()).isEqualTo(rows);
        for (final String more : new String[] {" LIMIT " + (rows + 1), ""}) {
            assertThatThrownBy(() -> cdb.run(query + more)).as(more)
                    .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOutOfRange()).isTrue());
        }
    }

    /// A join on a key and a span of time reads its few left rows before a right of many. The end of a span that leaves
    /// its range there fails for its own row: the pairs before it come first, and where there are none the join does
    /// not end as if it had no rows.
    @ParameterizedTest
    @CsvSource({"1, 0, 0", "6, 0, 5", "6, 6, 0", "10, 3, 6"})
    void aSpanOutOfRangeBesideALargeTableFailsForItsRow(final int bad, final int firstPaired, final int pairs) {
        cdb.run("CREATE TABLE few (ts TIMESTAMP, id LONG, k LONG, g LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO few SELECT dateadd('s', x, '2026-01-01T00:00:00Z'), x, CASE WHEN x = " + bad
                + " THEN 9000000000000000000 ELSE 1 END, CASE WHEN x <= " + firstPaired + " THEN 5 ELSE 1 END "
                + "FROM long_sequence(10)");
        cdb.run("CREATE TABLE many (ts TIMESTAMP, v LONG, g LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO many SELECT dateadd('s', x, '2026-01-01T00:00:00Z'), x, 1 FROM long_sequence(300000)");
        final String join = " FROM few JOIN many ON many.g = few.g AND many.ts BETWEEN few.ts - few.k * 2 AND few.ts";
        if (pairs > 0) {
            final CdbResult rows = cdb.run("SELECT few.id, many.v" + join + " LIMIT " + pairs);
            assertThat(rows.rowCount()).isEqualTo(pairs);
            assertThat(rows.getLong(pairs - 1, 1)).isEqualTo(bad - 1L);
        }
        for (final String whole : new String[] {"SELECT few.id" + join + " LIMIT " + (pairs + 1),
                "SELECT few.id" + join, "SELECT count()" + join}) {
            assertThatThrownBy(() -> cdb.run(whole)).as(whole)
                    .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOutOfRange()).isTrue());
        }
    }

    // query answers rows, if any, with the ids from first on by step, and fails for one more
    private void assertStops(final String query, final int rows, final long first, final int step) {
        if (rows > 0) {
            final CdbResult answer = cdb.run(query + " LIMIT " + rows);
            assertThat(answer.rowCount()).as(query).isEqualTo(rows);
            assertThat(answer.getLong(0, 0)).as(query).isEqualTo(first);
            assertThat(answer.getLong(rows - 1, 0)).as(query).isEqualTo(first + (long) (rows - 1) * step);
        }
        assertThatThrownBy(() -> cdb.run(query + " LIMIT " + (rows + 1))).as("%s, one past %s", query, rows)
                .isInstanceOf(CdbException.class).hasMessageContaining("value out of range for LONG");
    }

    /// A time past its range in a condition is an error for a row that asks for it, and no reason to refuse the
    /// statement where none does.
    @Test
    void aBoundOutOfRangeFailsForARowOnly() {
        final String bound = "ts > dateadd('d', 300000000000, now())";
        assertThat(cdb.run("SELECT l FROM t WHERE l = 99 AND " + bound).rowCount()).isZero();
        assertThat(cdb.run("SELECT l FROM t WHERE false AND " + bound).rowCount()).isZero();
        assertThatThrownBy(() -> cdb.run("SELECT l FROM t WHERE l = 1 AND " + bound))
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isTimeOutOfRange()).isTrue());
    }

    /// What reads every row fails for the one out of range; the last rows alone are read from the end.
    @Test
    void theWholeAnswerAsksForEveryRow() {
        cdb.run("INSERT INTO t VALUES ('2026-01-01T03:00:00Z', 9000000000000000000), ('2026-01-01T04:00:00Z', 4)");
        assertThat(cdb.run("SELECT l * 2 AS x FROM t LIMIT -1").getLong(0, 0)).isEqualTo(8L);
        for (final String rest : new String[] {"", "LIMIT 3", "LIMIT -2", "LIMIT 1 OFFSET 3", "ORDER BY x LIMIT 1"}) {
            assertThatThrownBy(() -> cdb.run("SELECT l * 2 AS x FROM t " + rest)).as(rest)
                    .isInstanceOf(CdbException.class).hasMessageContaining("value out of range for LONG");
        }
    }

    /// The total of an array counts at its end, as `sum` of rows does: a step past the range on the way is none.
    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            array_sum(ARRAY[9223372036854775807, 1, -5]);                                   9223372036854775803
            array_sum(ARRAY[-9223372036854775807, -1, 5]);                                  -9223372036854775803
            array_sum(ARRAY[-9223372036854775807, NULL, -5, 9]);                            -9223372036854775803
            dot_product(ARRAY[9223372036854775807, 1, -5], ARRAY[1, 1, 1]);                 9223372036854775803
            array_sum(ARRAY[9223372036854775807, 1]);
            array_sum(ARRAY[-9223372036854775807, -1]);
            array_sum(ARRAY[9223372036854775807, 9223372036854775807, 2]);
            dot_product(ARRAY[9223372036854775807, 1], ARRAY[1, 1]);
            dot_product(ARRAY[9223372036854775807, 1], ARRAY[2, 1]);
            array_cum_sum(ARRAY[9223372036854775807, 1, -5])[3];
            """)
    void aTotalOfAnArrayCountsAtItsEnd(final String total, final Long expected) {
        if (expected == null) {
            assertThatThrownBy(() -> cdb.run("SELECT " + total)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("value out of range for LONG");
        } else {
            assertThat(cdb.run("SELECT " + total).getLong(0, 0)).isEqualTo(expected);
        }
    }

    /// Calls inside one another are compiled once each, so a deep statement is planned at once.
    @ParameterizedTest
    @CsvSource({"'round(', ')'", "'CAST(CAST(', ' AS LONG) AS DOUBLE)'"})
    void deepCallsArePlannedAtOnce(final String open, final String close) {
        final String query = "SELECT " + open.repeat(40) + "1e300" + close.repeat(40);
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> cdb.run(query));
    }

    /// A scale outside the range `round` takes gives NULL, up to the smallest and the largest long.
    @ParameterizedTest
    @ValueSource(longs = {16, -18, Long.MAX_VALUE - 2, Long.MAX_VALUE - 1, Long.MAX_VALUE, -Long.MAX_VALUE})
    void roundToAScaleOutOfRangeIsNull(final long scale) {
        assertThat(cdb.run("SELECT round(1.5, l / l * " + scale + ") FROM t LIMIT 1").isNull(0, 0)).isTrue();
    }

    /// A DOUBLE default of `lag` over a LONG makes the answer a DOUBLE, so it is neither out of range nor rounded.
    @ParameterizedTest
    @ValueSource(doubles = {1e300, -1e300, 1.5})
    void aWindowDefaultKeepsItsValue(final double value) {
        assertThat(cdb.run("SELECT lag(l, 1, " + value + ") OVER (ORDER BY ts) FROM t").getDouble(0, 0))
                .isEqualTo(value);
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
