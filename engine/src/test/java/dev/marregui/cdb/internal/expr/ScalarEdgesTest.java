package dev.marregui.cdb.internal.expr;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Scalar SQL at its edges: NULL on either side, results out of range, units and texts a function does not know, and
/// a SYMBOL read where a text is. The table `t` has one row of values and one of NULLs, which stand in columns, as a
/// constant may be worked out before the function runs.
class ScalarEdgesTest {

    private static final String UUID = "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11";

    @TempDir
    private static Path root;
    private static Cdb cdb;

    /// One table for the class, which no test writes.
    @BeforeAll
    static void open() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (id LONG, l LONG, big LONG, d DOUBLE, b BOOLEAN, s SYMBOL, v VARCHAR, bad VARCHAR, "
                + "doc SYMBOL, j JSON, u UUID, us VARCHAR, ts TIMESTAMP, n TIMESTAMP_NS, old TIMESTAMP_NS, "
                + "la LONG[], da DOUBLE[], x BINARY)");
        cdb.run("INSERT INTO t VALUES (1, 42, 9223372036854775807, 1.5, true, 'sym', 'text', '{\"a\":', "
                + "'{\"a\":[1,2]}', JSON: {\"a\":[1,2]}, '" + UUID + "'::UUID, '" + UUID + "', "
                + "'2026-03-31T10:20:30.123456Z'::TIMESTAMP, '2026-03-31T10:20:30.123456789Z'::TIMESTAMP_NS, "
                + "'1700-01-01T00:00:00Z'::TIMESTAMP_NS, ARRAY[1, 2], ARRAY[1.5, 2.5], '\\x00ff'::BINARY)");
        cdb.run("INSERT INTO t (id) VALUES (2)");
    }

    /// Closes the class's database.
    @AfterAll
    static void close() {
        cdb.close();
    }

    /// The value of an expression over the row of values, as text.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', nullValues = "NULL", value = {
        // calendar months keep the nanoseconds and clamp the day
        "dateadd('M', -1, n) | 2026-02-28T10:20:30.123456789Z",
        "dateadd('y', 1, n) | 2027-03-31T10:20:30.123456789Z",
        "datediff('M', old, n) | 3914",
        "datediff('y', old, n) | 326",
        "datediff('y', n, old) | 326",
        "datediff('n', old, '2200-01-01T00:00:00Z'::TIMESTAMP_NS) | NULL",
        "date_trunc('nanosecond', n) | 2026-03-31T10:20:30.123456789Z",
        "timestamp_floor('15m', n) | 2026-03-31T10:15:00.000000000Z",
        // a zero divisor and a value without a number are NULL
        "l / 0 | NULL",
        "l % 0 | NULL",
        "d / 0.0 | NULL",
        "round(d / 0.0, 2) | NULL",
        "round(1.25, l) | NULL",
        "ts - n | -789",
        "ts - '2026-01-01T00:00:00Z'::TIMESTAMP_NS | 7726830123456000",
        "ts + l | 2026-03-31T10:20:30.123498Z",
        // a conversion reads the value, or gives NULL where it has none
        "d::BOOLEAN | true",
        "l::BOOLEAN | true",
        "v::BOOLEAN | NULL",
        "b::DOUBLE | 1.0",
        "b::LONG | 1",
        "v::LONG | NULL",
        "v::UUID | NULL",
        "v::DOUBLE | NULL",
        "u::SYMBOL | a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11",
        "x::SYMBOL | \\x00ff",
        "la::DOUBLE[] | [1.0,2.0]",
        "'[ 1.5 , 2 ]'::DOUBLE[] | [1.5,2.0]",
        "encode(concat(x, x), 'hex') | 00ff00ff",
        "json_scalar(l) | 42",
        "json_set(doc, '$.b', l) | {\"a\":[1,2],\"b\":42}",
        "concat(v, u) | texta0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11",
        "concat(v, b, l, d, ts) | texttrue421.52026-03-31T10:20:30.123456Z",
        "u = us | true",
        "us IN (u) | true",
        // a SYMBOL holds a document as a text does
        "json_array_length(doc -> 'a') | 2",
        "json_type(doc) | object",
        "json_contains(doc, j) | true",
        "json_contains(j, doc::JSON) | true",
        "json_contains(bad, '1') | false",
        "json_type(bad) | NULL",
        "json_extract(doc, '$.a[1]') | 2",
        "json_array(la, da, u, x::VARCHAR) | [[1,2],[1.5,2.5],\"a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11\",\"\\\\x00ff\"]",
        "j = u | false",
        "j IN (doc::JSON, NULL) | true",
        "j IN (NULL, JSON: 1) | NULL",
        "j NOT IN (NULL, JSON: 1) | NULL",
        "json_any('[\"a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11\"]', x => x = u) | true",
        "json_any(JSON: [[1,2]], x => x = la) | true",
        "json_any(JSON: [[1,3]], x => x = la) | false",
        "'[]'::LONG[] | []",
        "'[ ]'::DOUBLE[] | []",
        "round('Infinity'::DOUBLE, 2) | NULL",
        "round('Infinity'::DOUBLE) | NULL",
        "j IN (doc::JSON, j) | true",
        // one number however its exponent is written
        "'100e99'::JSON = '1e101'::JSON | true",
        "'0.1e10'::JSON = '1e9'::JSON | true",
        "'1e00'::JSON = '1'::JSON | true",
        "'100e99'::JSON = '1e100'::JSON | false",
        "length(x) | 2",
        "encode(x, 'hex') | 00ff",
        "decode('00ff', 'hex') | \\x00ff",
        "convert_from('\\x6162'::BINARY, 'UTF8') | ab",
        "convert_to('ab', 'UTF8') | \\x6162",
        "rnd_symbol('only') | only",
        "coalesce(v, 'other') | text",
        "json_project(doc, '$.a', '$.b') | {\"b\":[1,2]}",
        "dim_length(la, 1) | 2",
        "json_array(l, v)::DOUBLE[] | NULL",
        "json_array(l, d)::DOUBLE[] | [42.0,1.5]",
        "b IN (true, true, true, true, true, true, true, true, true, true, true, true) | true",
        "b IN (false, false, false, false, false, false, false, false, false, false, false, false) | false",
        "la[2] | 2",
        "la[3] | NULL",
        "da[1:2] | [1.5]",
        "array_sum(la) | 3",
        "array_avg(da) | 2.0",
        "array_min(da) | 1.5",
        "array_max(la) | 2",
        "array_count(la) | 2",
        "array_cum_sum(la) | [1,3]",
        "json_exists(doc, '$.a') | true",
        "json_exists(doc, '$.b') | false",
        "json_object('k', la) | {\"k\":[1,2]}",
        "array_position(da, 2.5) | 2",
        "array_position(la, 2.0) | 2",
        "array_position(la, 3) | NULL",
        "s LIKE NULL | NULL"
    })
    void valueOf(final String expression, final String expected) {
        assertThat(text(expression, 1)).as(expression).isEqualTo(expected);
    }

    /// The same of the row of NULLs: NULL, but for what reads a NULL as a value.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', nullValues = "NULL", value = {
        "dateadd('M', 1, n) | NULL",
        "dateadd('M', l, '2026-01-01'::TIMESTAMP_NS) | NULL",
        "datediff('M', n, '2026-01-01'::TIMESTAMP_NS) | NULL",
        "datediff('M', '2026-01-01'::TIMESTAMP_NS, n) | NULL",
        "datediff('d', ts, '2026-01-01'::TIMESTAMP) | NULL",
        "datediff('d', '2026-01-01'::TIMESTAMP, ts) | NULL",
        "ts + 1 | NULL",
        "ts - '2026-01-01'::TIMESTAMP_NS | NULL",
        "'2026-01-01'::TIMESTAMP_NS + l | NULL",
        "round(d, 2) | NULL",
        "concat('a', l, d, u, ts, b) | a",
        "round(1.25, l) | NULL",
        "substring('text', l, 1) | NULL",
        "substring('text', 1, l) | NULL",
        "replace('text', v, 'a') | NULL",
        "replace('text', 'a', v) | NULL",
        "d::BOOLEAN | NULL",
        "l::BOOLEAN | NULL",
        "v::BOOLEAN | NULL",
        "l::DOUBLE | NULL",
        "u::SYMBOL | NULL",
        "x::SYMBOL | NULL",
        "la::DOUBLE[] | NULL",
        "concat('x', la, 'y') | xy",
        "u = us | NULL",
        "json_array(l, d, u, la, x::VARCHAR) | [null,null,null,null,null]",
        "json_contains(j, '1') | false",
        "json_contains('1', j) | false",
        "j < l | NULL",
        "j >= l | NULL",
        "json_any(JSON: [1], x => x = l) | false",
        "j IN (NULL, JSON: 1) | NULL",
        "dim_length(la, 1) | NULL",
        "dim_length(ARRAY[1], l) | NULL",
        "array_position(la, 1) | NULL",
        "array_position(ARRAY[1, 2], l) | NULL"
    })
    void valueOfNull(final String expression, final String expected) {
        assertThat(text(expression, 2)).as(expression).isEqualTo(expected);
    }

    /// A unit, a text or an argument the function does not know fails the statement.
    @ParameterizedTest
    @ValueSource(strings = {
        "date_trunc('nanosecond', ts)", "date_trunc('fortnight', ts)", "date_trunc('fortnight', n)",
        "timestamp_floor('', ts)", "timestamp_floor('1x', ts)", "timestamp_floor('x1h', ts)",
        "timestamp_floor('-1h', ts)", "timestamp_floor('0h', ts)", "timestamp_floor('99999999999h', ts)",
        "'[1,]'::LONG[]", "'1, 2'::LONG[]", "j -> 'a' = la", "timestamp_floor('2147483647w', n)",
        "dateadd('xx', 1, ts)",
        "datediff('q', ts, ts)", "u = v", "ts = v", "n > v", "dim_length(la, 2)", "dot_product(la, ARRAY[1])",
        "json_schema_errors(bad, '{}')", "j -> d", "j -> v", "j -> l", "j -> v ->> 'a'", "'  '::LONG[]",
        "'['::LONG[]", "'[1'::LONG[]", "'1]'::LONG[]", "'[1,,2]'::LONG[]",
        "timestamp_floor('1d', (0 - big)::TIMESTAMP)",
        "timestamp_sequence(ts, l)", "encode(x, 'morse')",
        "json_array(x)", "concat(v, x)", "bad::JSON", "json_array(bad::JSON)",
        "json_scalar(x)", "json_set(doc, '$.b', x)", "substring(v, d)", "encode(v, 'hex')", "dateadd('d', d, ts)",
        "la[d]"
    })
    void refused(final String expression) {
        assertThatThrownBy(() -> text(expression, 1)).as(expression).isInstanceOf(CdbException.class)
                // a name misspelt here would be refused too
                .hasMessageNotContainingAny("unknown function [", "cannot find column");
    }

    /// A LONG or an instant that leaves the range of its type fails with the type's name, as in PostgreSQL.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "dateadd('M', 7201, n) | TIMESTAMP_NS",
        "dateadd('M', -7201, n) | TIMESTAMP_NS",
        "dateadd('y', big, n) | TIMESTAMP_NS",
        "dateadd('M', 7200, n) | TIMESTAMP_NS",
        "dateadd('d', big, n) | TIMESTAMP_NS",
        "dateadd('n', 1, big::TIMESTAMP_NS) | TIMESTAMP_NS",
        "dateadd('y', big, ts) | TIMESTAMP",
        "dateadd('M', 7014649, ts) | TIMESTAMP",
        "dateadd('M', -7014649, ts) | TIMESTAMP",
        "dateadd('M', 1, big::TIMESTAMP) | TIMESTAMP",
        "dateadd('M', -1, (0 - big)::TIMESTAMP) | TIMESTAMP",
        "dateadd('d', big, ts) | TIMESTAMP",
        "dateadd('s', 1, big::TIMESTAMP) | TIMESTAMP",
        "(0 - big)::TIMESTAMP - n | LONG",
        "n - (0 - big)::TIMESTAMP | LONG",
        "n - (0 - big)::TIMESTAMP_NS | LONG",
        "n + big | TIMESTAMP_NS",
        "ts + big | TIMESTAMP",
        "big::TIMESTAMP - '1969-12-31'::TIMESTAMP | LONG",
        "big + l | LONG",
        "0 - big - 2 | LONG",
        "0 - big - 1 | LONG",
        "big * l | LONG",
        "ARRAY[big] + 1 | LONG",
        "array_sum(ARRAY[big, l]) | LONG",
        "array_cum_sum(ARRAY[big, l]) | LONG",
        "dot_product(ARRAY[big], la[1:2]) + big | LONG",
        "dot_product(ARRAY[big, 1], la) | LONG"
    })
    void outOfRange(final String expression, final String type) {
        assertThatThrownBy(() -> text(expression, 1)).as(expression).isInstanceOf(CdbException.class)
                .hasMessageStartingWith("value out of range for " + type + " [");
    }

    /// A sequence of a start that is NULL stays NULL.
    @Test
    void sequenceOfNoStart() {
        assertThat(text("timestamp_sequence(ts, 1000000)", 2)).isNull();
        assertThat(text("timestamp_sequence(ts, 1000000)", 1)).isEqualTo("2026-03-31T10:20:30.123456Z");
    }

    /// Lists long enough to be read as a set answer as shorter ones do, a NULL operand and duplicates included.
    @Test
    void longListsOfEachType() {
        final StringBuilder uuids = new StringBuilder("'" + UUID + "'");
        final StringBuilder doubles = new StringBuilder("1.5");
        final StringBuilder texts = new StringBuilder("'text'");
        for (int i = 10; i < 30; i++) {
            uuids.append(", 'a0eebc99-9c0b-4ef8-bb6d-6bb9bd3800").append(i).append("'");
            doubles.append(", ").append(i).append(".5");
            texts.append(", 't").append(i).append("'");
        }
        for (final String in : List.of("u IN (" + uuids + ')', "d IN (" + doubles + ')', "v IN (" + texts + ')')) {
            assertThat(text(in, 1)).as(in).isEqualTo("true");
            assertThat(text(in, 2)).as(in).isNull();
            final String notIn = in.replace(" IN ", " NOT IN ");
            assertThat(text(notIn, 1)).as(notIn).isEqualTo("false");
            assertThat(text(notIn, 2)).as(notIn).isNull();
            assertThat(cdb.run("SELECT id FROM t WHERE id > 5 AND " + in).rowCount()).as(in).isZero();
        }
    }

    /// A subquery of more DOUBLE values than a page holds answers for the first of them and the last.
    @Test
    void subqueryOfManyDoubles() {
        assertThat(rows("d IN (SELECT x + 0.5 FROM long_sequence(3000))")).isEqualTo(1);
        assertThat(rows("d + 2999 IN (SELECT x + 0.5 FROM long_sequence(3000))")).isEqualTo(1);
        assertThat(rows("d + 3000 IN (SELECT x + 0.5 FROM long_sequence(3000))")).isZero();
    }

    /// JSON and a TIMESTAMP do not compare, on either side of a subquery and for either precision.
    @Test
    void jsonAgainstASubqueryOfTimestamps() {
        for (final String condition : List.of("j IN (SELECT ts FROM t)", "ts IN (SELECT j FROM t)",
                "j NOT IN (SELECT n FROM t)", "n IN (SELECT j FROM t)")) {
            assertThatThrownBy(() -> rows(condition)).as(condition).isInstanceOf(CdbException.class)
                    .hasMessageContaining("argument types");
        }
    }

    /// A text longer than the room first made for one changes its case whole.
    @Test
    void upperOfALongText() {
        assertThat(text("upper('" + "ab".repeat(100) + "' || v)", 1)).isEqualTo("AB".repeat(100) + "TEXT");
    }

    /// JSON nested deeper than its equality follows is still equal to the same text, and to no other.
    @Test
    void deepJsonIsComparedAsItsText() {
        final String deep = "[".repeat(400) + "]".repeat(400);
        final String other = "[".repeat(400) + "1" + "]".repeat(400);
        cdb.run("CREATE TABLE deep (id LONG, j JSON)");
        cdb.run("INSERT INTO deep VALUES (1, '" + deep + "'), (2, '" + other + "')");
        assertThat(cdb.run("SELECT id FROM deep WHERE j IN (SELECT j FROM deep WHERE id = 1)").rowCount())
                .isEqualTo(1);
        assertThat(cdb.run("SELECT id FROM deep WHERE j IN ('" + other + "'::JSON, JSON: 1)").rowCount())
                .isEqualTo(1);
    }

    private static long rows(final String condition) {
        return cdb.run("SELECT id FROM t WHERE " + condition).rowCount();
    }

    private static String text(final String expression, final int id) {
        final CdbResult result = cdb.run("SELECT (" + expression + ")::VARCHAR FROM t WHERE id = " + id);
        assertThat(result.rowCount()).isEqualTo(1);
        return result.isNull(0, 0) ? null : result.getText(0, 0);
    }
}
