package dev.marregui.cdb.internal.expr;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonValue;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Mixed timestamp comparisons agree on one nanosecond domain before comparing raw values.
class TimestampNsCompareTest {

    @TempDir
    private Path root;

    /// Both timestamp units reject JSON operands while describing an empty table.
    @ParameterizedTest
    @ValueSource(strings = {
        "%s = doc",
        "doc <> %s",
        "%s < doc",
        "%s IN (doc)",
        "%s BETWEEN doc AND doc",
        "CASE %s WHEN doc THEN 1 ELSE 0 END",
        "CASE WHEN true THEN %s ELSE doc END",
        "coalesce(%s, doc)",
        "%s = JSON: \"2026-01-01\"",
        "%s IN (JSON: \"2026-01-01\")",
        "%s IN (1, JSON: 42)",
        "label IN (%s, doc)",
        "label IN (%s, JSON: 42)",
        "label BETWEEN %s AND doc",
        "lag(%s, 1, JSON: 42) OVER ()",
        "lead(%s, 1, JSON: 42) OVER ()"
    })
    void refusesTimestampAndJsonAtBind(final String expression) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE instants (n TIMESTAMP_NS, u TIMESTAMP, doc JSON, label VARCHAR)");
            for (final String timestamp : List.of("n", "u")) {
                final String sql = "SELECT " + expression.formatted(timestamp) + " FROM instants";
                assertThatThrownBy(() -> cdb.describe(sql)).as(sql)
                        .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.position()).isNotNegative())
                        .hasMessageStartingWith("cannot apply function to argument types");
            }
        }
    }

    /// Timestamp comparison lists cannot choose DOUBLE as their common domain through a LONG subject.
    @ParameterizedTest
    @ValueSource(strings = {"TIMESTAMP", "TIMESTAMP_NS"})
    void refusesDoubleWhenOnlyABoundIsTimestamp(final String timestamp) {
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String expression : List.of(
                    "9007199254740993 IN (9007199254740992::%s, 0.0)",
                    "9007199254740993 BETWEEN 0.0 AND 9007199254740992::%s")) {
                assertThatThrownBy(() -> cdb.describe("SELECT " + expression.formatted(timestamp)))
                        .isInstanceOf(CdbException.class)
                        .hasMessageStartingWith("cannot apply function to argument types");
            }
        }
    }

    /// A timestamp argument lets a LONG and SQL text meet in the timestamp's unit.
    @ParameterizedTest
    @ValueSource(strings = {"TIMESTAMP", "TIMESTAMP_NS"})
    void comparesLongSubjectAndTextInTimestampDomain(final String timestamp) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE instants (x LONG, ts " + timestamp + ", label VARCHAR)");
            final String literal = "TIMESTAMP".equals(timestamp) ? "1970-01-01T00:00:00.000001Z"
                    : "1970-01-01T00:00:00.000000001Z";
            cdb.run("INSERT INTO instants VALUES (1, 2, '" + literal + "')");
            final CdbResult result = cdb.run("SELECT x IN (ts, label), x BETWEEN label AND ts FROM instants");
            checkRow(result, 0, true, true);
        }
    }

    /// A JSON window value refuses a timestamp default while ordinary SQL NULL remains valid.
    @Test
    void refusesTimestampDefaultForJsonWindow() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE instants (n TIMESTAMP_NS, doc JSON)");
            cdb.run("INSERT INTO instants VALUES (0, JSON: 42)");
            assertThat(cdb.run("SELECT lag(n, 1, NULL) OVER () FROM instants").isNull(0, 0)).isTrue();
            for (final String expression : List.of(
                    "lag(doc, 1, '1970-01-01'::TIMESTAMP)",
                    "lead(doc, 1, NULL::TIMESTAMP_NS)")) {
                assertThatThrownBy(() -> cdb.describe("SELECT " + expression + " OVER () FROM instants"))
                        .isInstanceOf(CdbException.class)
                        .hasMessageStartingWith("cannot apply function to argument types");
            }
        }
    }

    /// Join keys cannot compare JSON with either timestamp unit, even on empty tables.
    @Test
    void refusesTimestampAndJsonJoinKeysAtBind() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE instants (ts TIMESTAMP, n TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE documents (ts TIMESTAMP, doc JSON) TIMESTAMP(ts) PARTITION BY DAY");
            for (final String timestamp : List.of("a.n", "a.ts")) {
                final String sides = " documents b ON " + timestamp + " = b.doc";
                assertThatThrownBy(() -> cdb.describe("SELECT a.ts FROM instants a JOIN" + sides))
                        .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.position()).isNotNegative())
                        .hasMessageStartingWith("cannot apply function to argument types");
                assertThatThrownBy(() -> cdb.describe("SELECT a.ts FROM instants a ASOF JOIN" + sides))
                        .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.position()).isNotNegative())
                        .hasMessageStartingWith("incompatible ASOF key");
            }
        }
    }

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
            checkNull(result, 2, 0, 12);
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
                final String columns = "n BETWEEN %s AND %s, n IN (%s, NULL) IS NULL".formatted(rhs, rhs, rhs);
                final String expressions = String.join(", ", operators.stream().map(op -> "n " + op + ' ' + rhs)
                        .toList());
                final CdbResult result = cdb.run("SELECT " + expressions + ", " + columns + " FROM instants");
                checkRow(result, 0, false, true, true, true, false, false, false, true);
                checkRow(result, 1, !clock, clock, clock, true, false, !clock, !clock, clock);
                checkRow(result, 2, false, true, clock, clock, !clock, !clock, false, true);
                checkNull(result, 3, 0, 7);
                assertThat(result.getBoolean(3, 7)).isTrue();
            }
            final CdbResult intervals = cdb.run("""
                    SELECT n IN '1969-12-31T23:59:59.999999Z', n IN '1969-12-31T23:59:59.999999000Z'
                    FROM instants
                    """);
            checkRow(intervals, 0, false, false);
            checkRow(intervals, 1, true, true);
            checkRow(intervals, 2, true, false);
            checkNull(intervals, 3, 0, 2);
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

    /// Mixed subtraction checks the exact difference, including when a timestamp is outside the nanosecond range.
    @Test
    void subtractsMixedPrecisionWithoutClampingAnOperand() {
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult result = cdb.run("""
                    SELECT 9223372036854776::TIMESTAMP - 9223372036854775807::TIMESTAMP_NS,
                           9223372036854775807::TIMESTAMP_NS - 9223372036854776::TIMESTAMP,
                           (-9223372036854776)::TIMESTAMP - (-9223372036854775807)::TIMESTAMP_NS,
                           (-9223372036854775807)::TIMESTAMP_NS - (-9223372036854776)::TIMESTAMP,
                           9223372036854776::TIMESTAMP - 193::TIMESTAMP_NS,
                           193::TIMESTAMP_NS - 9223372036854776::TIMESTAMP,
                           0::TIMESTAMP - NULL::TIMESTAMP_NS,
                           NULL::TIMESTAMP - 0::TIMESTAMP_NS
                    """);
            final long[] values = {193, -193, -193, 193, Long.MAX_VALUE, -Long.MAX_VALUE, Vector.NULL_LONG,
                Vector.NULL_LONG};
            for (int c = 0; c < values.length; c++) {
                assertThat(result.getLong(0, c)).as("column %s", c).isEqualTo(values[c]);
            }
            for (final String difference : List.of("9223372036854776::TIMESTAMP - 1::TIMESTAMP_NS",
                    "192::TIMESTAMP_NS - 9223372036854776::TIMESTAMP")) {
                assertOutOfRange(cdb, "SELECT " + difference);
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

    /// Unrepresentable timestamp values and durations fail a SELECT and an UPDATE, which changes nothing.
    @Test
    void overflowingNanosecondArithmeticFails() {
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String value : List.of("9223372036854775807::TIMESTAMP_NS + 2",
                    "(-9223372036854775807)::TIMESTAMP_NS - 2",
                    "9223372036854775807::TIMESTAMP_NS - (-9223372036854775807)::TIMESTAMP_NS")) {
                assertOutOfRange(cdb, "SELECT " + value);
            }
            cdb.run("CREATE TABLE a (v TIMESTAMP_NS)");
            cdb.run("INSERT INTO a VALUES (9223372036854775807)");
            assertOutOfRange(cdb, "UPDATE a SET v = v + 2");
            assertThat(cdb.run("SELECT v FROM a").getLong(0, 0)).isEqualTo(Long.MAX_VALUE);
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
                    .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isTimeOutOfRange()).isTrue());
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
            checkNull(nullable, 0, 0, 6);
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

    private static void checkNull(final CdbResult result, final int row, final int from, final int to) {
        for (int c = from; c < to; c++) {
            assertThat(result.isNull(row, c)).as("row %s column %s", row, c).isTrue();
        }
    }

    private static void checkRow(final CdbResult result, final int row, final boolean... expected) {
        for (int c = 0; c < expected.length; c++) {
            assertThat(result.getBoolean(row, c)).as("row %s column %s", row, c).isEqualTo(expected[c]);
        }
    }

    private static void assertOutOfRange(final Cdb cdb, final String sql) {
        assertThatThrownBy(() -> cdb.run(sql)).as(sql).isInstanceOf(CdbException.class)
                .hasMessageStartingWith("value out of range for ");
    }
}
