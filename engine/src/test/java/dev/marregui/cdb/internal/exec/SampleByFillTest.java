package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Field;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `SAMPLE BY … FILL(…)` at its edges: what a fill gives an aggregate of each type, a key with no data around a gap,
/// and the fills that are refused.
class SampleByFillTest {

    private static final String SAMPLE = " SAMPLE BY 1h FILL(";

    @TempDir
    static Path root;

    private static Cdb cdb;

    /// Writes `t`: key `a` at 10:00 and 13:00, `b` at 11:00 alone, `c` at 11:00 and 12:00; and `far`, two rows ten
    /// years apart. `line` has key `a` at 10:00 alone, `b` at 10:00 and 12:00, `c` at 14:00; `epoch` has two rows four
    /// nanoseconds apart around it.
    @BeforeAll
    static void write() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, k SYMBOL, x LONG, d DOUBLE, s VARCHAR, f BOOLEAN, at TIMESTAMP)"
                + " TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("""
                INSERT INTO t VALUES
                ('2026-11-15T10:00:00Z', 'a', 10, 1.0, 'p', true, '2026-01-01T00:00:00Z'),
                ('2026-11-15T11:00:00Z', 'b', 7, 7.0, 'q', false, '2026-01-07T00:00:00Z'),
                ('2026-11-15T11:00:00Z', 'c', 2, 2.0, 'r', true, '2026-01-02T00:00:00Z'),
                ('2026-11-15T12:00:00Z', 'c', 4, NULL, 't', true, NULL),
                ('2026-11-15T13:00:00Z', 'a', 40, 4.0, 'u', false, '2026-01-04T00:00:00Z')""");
        cdb.run("CREATE TABLE far (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY YEAR");
        cdb.run("INSERT INTO far VALUES ('2016-01-01T00:00:00Z', 1), ('2026-01-01T00:00:00Z', 2)");
        cdb.run("CREATE TABLE line (ts TIMESTAMP, k SYMBOL, at TIMESTAMP, u UUID, v DOUBLE[]) TIMESTAMP(ts) "
                + "PARTITION BY DAY");
        cdb.run("""
                INSERT INTO line VALUES
                ('2026-11-15T10:00:00Z', 'a', '2026-01-01T00:00:00Z', '11111111-1111-1111-1111-111111111111',
                 ARRAY[1.5, 2.5]),
                ('2026-11-15T10:00:00Z', 'b', '2026-01-01T00:00:00Z', NULL, NULL),
                ('2026-11-15T12:00:00Z', 'b', '2026-01-03T00:00:00Z', NULL, NULL),
                ('2026-11-15T14:00:00Z', 'c', NULL, NULL, NULL)""");
        cdb.run("CREATE TABLE epoch (ts TIMESTAMP_NS, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO epoch VALUES ('1969-12-31T23:59:59.999999998Z', 0),"
                + " ('1970-01-01T00:00:00.000000002Z', 4)");
    }

    @AfterAll
    static void close() {
        cdb.close();
    }

    /// A key's line goes through its two values nearest the gap, before its first and after its last too; a key with
    /// one bucket of data has no line, and a NULL end gives NULL.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "a; sum(x); 10,20,30,40", "b; sum(x); ,7,,", "c; sum(x); 0,2,4,6",
        "a; sum(d); 1.0,2.0,3.0,4.0", "b; sum(d); ,7.0,,", "c; last(d); ,2.0,,",
        "a; last(at); 2026-01-01T00:00:00Z,2026-01-02T00:00:00Z,2026-01-03T00:00:00Z,2026-01-04T00:00:00Z",
        "b; last(at); ,2026-01-07T00:00:00Z,,"})
    void aLineGoesThroughTheKeysNearestValues(final String key, final String aggregate, final String expected) {
        assertThat(String.join(",", column(aggregate, "LINEAR", key))).isEqualTo(expected);
    }

    /// A text or a BOOLEAN has no line and takes no number: its gap is NULL.
    @Test
    void aTypeWithoutALineIsNullInTheGap() {
        assertThat(column("last(s)", "LINEAR", "a")).containsExactly("p", "", "", "u");
        assertThat(column("last(f)", "LINEAR", "a")).containsExactly("true", "", "", "false");
        assertThat(column("last(s)", "5", "a")).containsExactly("p", "", "", "u");
    }

    /// A number fills each type as that type: a whole one truncated, an instant in its unit.
    @Test
    void aNumberFillsInTheColumnsType() {
        assertThat(column("sum(x)", "5.9", "a")).containsExactly("10", "5", "5", "40");
        assertThat(column("sum(d)", "5.5", "a")).containsExactly("1.0", "5.5", "5.5", "4.0");
        assertThat(column("last(at)", "1000000", "a")).containsExactly("2026-01-01T00:00:00Z", "1970-01-01T00:00:01Z",
                "1970-01-01T00:00:01Z", "2026-01-04T00:00:00Z");
    }

    /// A fill beyond what the column or the answer can hold is refused, never wrapped or cut.
    @Test
    void aFillThatDoesNotFitIsRefused() {
        refused("SELECT ts, sum(x) FROM t" + SAMPLE + "1e19)",
                "cannot fill a LONG with a value out of its range [fill=1e19]");
        refused("SELECT ts, sum(x), sum(d) FROM t" + SAMPLE + "NONE, PREV)",
                "cannot mix FILL(NONE) with other fills [fill=[none, prev]]");
        refused("SELECT ts, sum(x) FROM far SAMPLE BY 1s FILL(NULL)", "cannot fill this many buckets");
    }

    /// A key with one bucket of data has no line in an instant either, a line goes on past its last value over every
    /// empty bucket after it, and a UUID or an array has none.
    @Test
    void aLineOfInstantsGoesOnPastTheLastValue() {
        final String from = " FROM line SAMPLE BY 1h FILL(LINEAR)) WHERE k = '";
        assertThat(rows(cdb.run("SELECT v FROM (SELECT ts, k, last(at) AS v" + from + "a'")))
                .containsExactly("2026-01-01T00:00:00Z", "", "", "", "");
        assertThat(rows(cdb.run("SELECT v FROM (SELECT ts, k, last(at) AS v" + from + "b'")))
                .containsExactly("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z", "2026-01-03T00:00:00Z",
                        "2026-01-04T00:00:00Z", "2026-01-05T00:00:00Z");
        assertThat(rows(cdb.run("SELECT v FROM (SELECT ts, k, last(u) AS v" + from + "a'")))
                .containsExactly("11111111-1111-1111-1111-111111111111", "", "", "", "");
        assertThat(rows(cdb.run("SELECT v FROM (SELECT ts, k, last(v) AS v" + from + "a'")))
                .containsExactly("[1.5, 2.5]", "", "", "", "");
    }

    /// A line over the epoch, one bucket a nanosecond: its instants have opposite signs.
    @Test
    void aLineCrossesTheEpoch() {
        assertThat(rows(cdb.run("SELECT v FROM (SELECT ts, sum(x) AS v FROM epoch SAMPLE BY 1n FILL(LINEAR))")))
                .containsExactly("0", "1", "2", "3", "4");
    }

    /// A row without a timestamp is in no bucket, whatever the unit of the column and the stride.
    @ParameterizedTest
    @CsvSource({"TIMESTAMP, h", "TIMESTAMP, M", "TIMESTAMP_NS, h", "TIMESTAMP_NS, M", "TIMESTAMP_NS, n"})
    void aRowWithoutATimestampIsInNoBucket(final CdbType type, final String unit) {
        final Object[][] instants = {{null}, {0L}, {null}, {0L}};
        final Plan.SampleBy spec = counts(type, unit, List.of());
        final List<List<Object>> sampled = RowsFakes.drain(new SampleByCursor(
                RowsFakes.cursor(List.of(new Field("ts", type)), instants.length, 2, r -> instants[r]), spec, 0L))
                .rows();
        assertThat(sampled).containsExactly(List.of(0L, 2L));
    }

    /// A fill that is no number is refused when the operator is built.
    @Test
    void aFillThatIsNoNumberIsRefused() {
        final RowsFakes.ListCursor child = RowsFakes.cursor(List.of(new Field("ts", CdbType.TIMESTAMP)), 1, 1,
                _ -> new Object[] {0L});
        assertThatThrownBy(() -> new SampleByCursor(child, counts(CdbType.TIMESTAMP, "h", List.of("abc")), 0L))
                .isInstanceOf(CdbException.class).hasMessageStartingWith("cannot fill with this value [fill=abc]");
        assertThat(child.closed()).isTrue();
    }

    private static Plan.SampleBy counts(final CdbType type, final String unit, final List<String> fill) {
        return new Plan.SampleBy(null, 0, 1, unit, List.of(),
                List.of(new Bound.Agg("count", List.of(), false, CdbType.LONG)), fill,
                List.of(new Field("ts", type), new Field("n", CdbType.LONG)));
    }

    private static List<String> column(final String aggregate, final String fill, final String key) {
        return rows(cdb.run("SELECT v FROM (SELECT ts, k, " + aggregate + " AS v FROM t" + SAMPLE + fill
                + ")) WHERE k = '" + key + '\''));
    }

    private static void refused(final String sql, final String message) {
        assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class).hasMessageStartingWith(message);
    }
}
