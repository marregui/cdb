package dev.marregui.cdb.exec.expr;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.exec.Vector;
import dev.marregui.cdb.json.Json;
import dev.marregui.cdb.json.JsonValue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Mixed timestamp comparisons agree on one nanosecond domain before comparing raw values.
class TimestampNsCompareTest {

    @TempDir
    private Path root;

    /// Micros, raw longs and six- or nine-digit texts produce the corresponding precise order.
    @Test
    void comparesInNanoseconds() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE instants (n TIMESTAMP_NS, u TIMESTAMP)");
            cdb.run("INSERT INTO instants VALUES (-1000, -1), (-999, -1), (NULL, NULL)");
            final CdbResult result = cdb.run("""
                    SELECT n = u, n != u, n < u, n <= u, n > u, n >= u,
                           n BETWEEN u AND -998, n IN (u, -998), n IN '1969-12-31T23:59:59.999999Z',
                           n = '1969-12-31T23:59:59.999999001Z', n > -1000, n < now()
                    FROM instants
                    """);
            checkRow(result, 0, true, false, false, true, false, true, true, true, true, false, false, true);
            checkRow(result, 1, false, true, false, false, true, true, true, false, true, true, true, true);
            assertThat(result.getBoolean(2, 0)).isTrue();
            assertThat(result.getBoolean(2, 1)).isFalse();
        }
    }

    /// Every comparison operator against a mixed timestamp, raw long, ISO text and the execution clock.
    @Test
    void comparesEachRightHandTypeWithEachOperator() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE instants (n TIMESTAMP_NS, u TIMESTAMP)");
            cdb.run("INSERT INTO instants VALUES (-1001,-1), (-1000,-1), (-999,-1), (NULL,NULL)");
            final List<String> operators = List.of("=", "!=", "<", "<=", ">", ">=");
            for (final String rhs : List.of("u", "'1969-12-31T23:59:59.999999Z'",
                    "'1969-12-31T23:59:59.999999000Z'", "-1000", "now()")) {
                final boolean clock = "now()".equals(rhs);
                final boolean nullable = "u".equals(rhs);
                final String columns = "n BETWEEN %s AND %s, n IN (%s, NULL)".formatted(rhs, rhs, rhs);
                final String expressions = String.join(", ", operators.stream().map(op -> "n " + op + ' ' + rhs)
                        .toList());
                final CdbResult result = cdb.run("SELECT " + expressions + ", " + columns + " FROM instants");
                checkRow(result, 0, false, true, true, true, false, false, false, false);
                checkRow(result, 1, !clock, clock, clock, true, false, !clock, !clock, !clock);
                checkRow(result, 2, false, true, clock, clock, !clock, !clock, false, false);
                checkRow(result, 3, nullable, !nullable, false, nullable, false, nullable, false, true);
            }
            final CdbResult intervals = cdb.run("""
                    SELECT n IN '1969-12-31T23:59:59.999999Z', n IN '1969-12-31T23:59:59.999999000Z'
                    FROM instants
                    """);
            checkRow(intervals, 0, false, false);
            checkRow(intervals, 1, true, true);
            checkRow(intervals, 2, true, false);
            checkRow(intervals, 3, false, false);
        }
    }

    /// Time functions and arithmetic use the nanosecond type and keep negative sub-microsecond values distinct.
    @Test
    void evaluatesTimeFunctionsAndArithmeticInTheColumnUnit() {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult result = cdb.run("""
                    SELECT dateadd('n', 1, (-2)::TIMESTAMP_NS),
                           dateadd('u', 1, (-2)::TIMESTAMP_NS),
                           datediff('n', (-1)::TIMESTAMP, (-999)::TIMESTAMP_NS),
                           timestamp_floor('2n', (-1)::TIMESTAMP_NS),
                           timestamp_floor('U', (-1)::TIMESTAMP_NS),
                           date_trunc('nanosecond', (-1)::TIMESTAMP_NS),
                           hour((-1)::TIMESTAMP_NS),
                           (-1)::TIMESTAMP_NS + 1,
                           (-1)::TIMESTAMP_NS - 1,
                           (-1)::TIMESTAMP_NS - (-1)::TIMESTAMP
                    """);
            final long[] values = {-1, 998, 1, -2, -1000, -1, 23, 0, -2, 999};
            for (int c = 0; c < values.length; c++) {
                assertThat(result.getLong(0, c)).as("column %s", c).isEqualTo(values[c]);
            }
        }
    }

    /// Implicit comparisons clamp at the endpoints. Explicit conversions check range and floor negative values.
    @Test
    void clampingIsOnlyForImplicitConversions() {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult result = cdb.run("""
                    SELECT '2262-04-11T23:47:16.854775807Z'::TIMESTAMP_NS = '2300'::TIMESTAMP,
                           '1677-09-21T00:12:43.145224193Z'::TIMESTAMP_NS = '1600'::TIMESTAMP,
                           ((-1)::TIMESTAMP_NS)::TIMESTAMP::LONG
                    """);
            assertThat(result.getBoolean(0, 0)).isTrue();
            assertThat(result.getBoolean(0, 1)).isTrue();
            assertThat(result.getLong(0, 2)).isEqualTo(-1);
            assertThatThrownBy(() -> cdb.run("SELECT '2300'::TIMESTAMP::TIMESTAMP_NS"))
                    .isInstanceOf(CdbException.class);
        }
    }

    /// Unrepresentable timestamp values and durations become NULL in SELECT and UPDATE.
    @Test
    void overflowingNanosecondArithmeticReturnsNull() {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult row = cdb.run("""
                    SELECT 9223372036854775807::TIMESTAMP_NS + 2,
                           (-9223372036854775807)::TIMESTAMP_NS - 2,
                           9223372036854775807::TIMESTAMP_NS - (-9223372036854775807)::TIMESTAMP_NS
                    """);
            for (int i = 0; i < row.columnCount(); i++) {
                assertThat(row.isNull(0, i)).as("column %s", i).isTrue();
            }
            cdb.run("CREATE TABLE a (v TIMESTAMP_NS)");
            cdb.run("INSERT INTO a VALUES (9223372036854775807)");
            cdb.run("UPDATE a SET v = v + 2");
            assertThat(cdb.run("SELECT v FROM a").isNull(0, 0)).isTrue();
        }
    }

    /// Fixed timestamp_floor strides that overflow their calculation are rejected by name.
    @Test
    void rejectsUnrepresentableFloorStrides() {
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String stride : List.of("200000000d", "200000000w")) {
                assertThatThrownBy(() -> cdb.run("SELECT timestamp_floor('" + stride + "', (-1)::TIMESTAMP_NS)"))
                        .isInstanceOf(CdbException.class).hasMessageContaining(stride);
            }
        }
    }

    /// Partition drops refuse an overflowing constant bound instead of folding it to a valid instant.
    @Test
    void doesNotFoldWrappedPartitionBounds() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO a VALUES (0)");
            assertThatThrownBy(() -> cdb.run(
                    "ALTER TABLE a DROP PARTITION WHERE ts >= 9223372036854775807::TIMESTAMP_NS + 2"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("time range");
            assertThat(cdb.run("SELECT ts FROM a").rowCount()).isOne();
        }
    }

    /// Valid far-out text compares at the appropriate endpoint, with invalid input still refused.
    @Test
    void comparesFarTimestampTextAtTheEndpoints() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO a VALUES (-9223372036854775807), (0), (9223372036854775807)");
            assertThat(cdb.run("SELECT count() FROM a WHERE ts < '9999-01-01'").getLong(0, 0)).isEqualTo(2);
            assertThat(cdb.run("SELECT count() FROM a WHERE ts > '0001-01-01'").getLong(0, 0)).isEqualTo(2);
            assertThat(cdb.run("SELECT count() FROM a WHERE ts = '9999-01-01'").getLong(0, 0)).isOne();
            assertThatThrownBy(() -> cdb.run("SELECT ts FROM a WHERE ts < '9999-02-31'"))
                    .isInstanceOf(CdbException.class);
        }
    }

    /// Mixed comparisons match a filter without timestamp pruning, including saturation and a typed NULL.
    @Test
    void designatedScanAgreesWithUnprunedMixedComparisons() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP_NS, u TIMESTAMP, id LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("""
                    INSERT INTO a VALUES (-9223372036854775807, -9223373036854776, 1), (-999, -1, 2),
                        (0, NULL, 3), (1, 0, 4), (9223372036854775807, 9223373036854776, 5)
                    """);
            final List<String> values = List.of("u", "'0001'::TIMESTAMP", "'9999'::TIMESTAMP",
                    "'1969-12-31T23:59:59.999999Z'", "'1969-12-31T23:59:59.999999001Z'",
                    "0", "now()", "NULL::TIMESTAMP");
            for (final String value : values) {
                for (final String op : List.of("=", "!=", "<", "<=", ">", ">=")) {
                    compareScans(cdb, "%s " + op + ' ' + value);
                    compareScans(cdb, value + ' ' + op + " %s");
                }
                compareScans(cdb, "%s BETWEEN " + value + " AND " + value);
                compareScans(cdb, "%s IN (" + value + ", NULL::TIMESTAMP)");
            }
            final CdbResult nullable = cdb.run("SELECT ts = u, ts != u, ts < u, ts <= u, ts > u, ts >= u"
                    + " FROM a WHERE id = 3");
            checkRow(nullable, 0, false, true, false, false, false, false);
        }
    }

    /// A timestamp loaded as a JSON operand is refused with its own type in the message.
    @Test
    void refusesATimestampAsAJsonOperandByType() {
        final Vector in = Vector.of(CdbType.TIMESTAMP_NS, 1);
        in.setLong(0, 1);
        assertThatThrownBy(() -> JsonFns.load(new JsonValue(), in, 0, new Utf8Span(), new Json()))
                .isInstanceOf(CdbException.class).hasMessageContaining("[type=TIMESTAMP_NS]");
    }

    private static void compareScans(final Cdb cdb, final String predicate) {
        final String prefix = "SELECT id FROM a WHERE ";
        final CdbResult pruned = cdb.run(prefix + predicate.formatted("ts") + " ORDER BY id");
        final CdbResult unpruned = cdb.run(prefix + predicate.formatted("ts::LONG::TIMESTAMP_NS") + " ORDER BY id");
        assertThat(pruned.rowCount()).as("%s", predicate).isEqualTo(unpruned.rowCount());
        for (int i = 0; i < pruned.rowCount(); i++) {
            assertThat(pruned.getLong(i, 0)).as("%s", predicate).isEqualTo(unpruned.getLong(i, 0));
        }
    }

    private static void checkRow(final CdbResult result, final int row, final boolean... expected) {
        for (int c = 0; c < expected.length; c++) {
            assertThat(result.getBoolean(row, c)).as("row %s column %s", row, c).isEqualTo(expected[c]);
        }
    }
}
