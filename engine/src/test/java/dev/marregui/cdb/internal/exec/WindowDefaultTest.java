package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The default of `lag` and `lead`, the value of a row that has none that far away: a constant of any type a column
/// has, taken in the type it has in common with the column, and a refusal when there is none.
class WindowDefaultTest {

    @TempDir
    static Path root;

    private static Cdb cdb;

    /// Writes one row of every scalar type: each window function's row is then the default.
    @BeforeAll
    static void write() {
        cdb = Cdb.open(root);
        cdb.run("""
                CREATE TABLE t (ts TIMESTAMP, x LONG, d DOUBLE, b BOOLEAN, s VARCHAR, k SYMBOL, u UUID,
                n TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY""");
        cdb.run("""
                INSERT INTO t VALUES ('2026-11-15T10:00:00Z', 7, 7.5, true, 'text', 'sym',
                '11111111-1111-1111-1111-111111111111', '2026-11-15T10:00:00.000000001Z')""");
    }

    @AfterAll
    static void close() {
        cdb.close();
    }

    /// The default in the type it has in common with the column: a fraction makes a LONG a DOUBLE, a whole number
    /// beside a DOUBLE is one, a text is the column's, and a NULL is as it is.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', value = {
        "x; 1.5; 1.5", "x; 1e300; 1.0E300", "x; -3; -3", "x; NULL; \"\"", "d; 2; 2.0",
        "d; 2.25; 2.25", "b; false; false", "s; 'none'; none", "k; 'none'; none"})
    void aDefaultIsTakenInTheCommonType(final String column, final String fallback, final String expected) {
        for (final String function : List.of("lag", "lead")) {
            assertThat(rows(cdb.run("SELECT " + function + '(' + column + ", 1, " + fallback
                    + ") OVER (ORDER BY ts) AS o FROM t"))).containsExactly(expected);
            assertThat(rows(cdb.run("SELECT " + function + '(' + column + ", 1, " + fallback
                    + ") OVER (PARTITION BY k ORDER BY ts) AS o FROM t"))).containsExactly(expected);
        }
    }

    /// The rows that have a value show it in the type it has in common with the default too: a LONG beside 1.5 is a
    /// DOUBLE, and a TIMESTAMP beside a TIMESTAMP_NS has its nanoseconds.
    @Test
    void aValueIsTakenInTheCommonType() {
        for (final String order : List.of("lag; x", "lead; x DESC")) {
            final String[] parts = order.split("; ");
            final CdbResult result = cdb.run("SELECT " + parts[0] + "(x, 1, 1.5) OVER (ORDER BY " + parts[1]
                    + ") v FROM long_sequence(3) ORDER BY x");
            assertThat(result.type(0)).isEqualTo(CdbType.DOUBLE);
            assertThat(rows(result)).containsExactly("1.5", "1.0", "2.0");
        }
        final CdbResult nanos = cdb.run("SELECT lag(ts, 1, '2026-11-15T10:00:00.000000001Z'::TIMESTAMP_NS)"
                + " OVER (ORDER BY ts) v FROM (SELECT ts FROM t UNION ALL SELECT ts + 1 FROM t)");
        assertThat(nanos.type(0)).isEqualTo(CdbType.TIMESTAMP_NS);
        assertThat(rows(nanos)).containsExactly("2026-11-15T10:00:00.000000001Z", "2026-11-15T10:00:00Z");
    }

    /// An offset no window reaches, up to the largest there is, answers the default.
    @Test
    void anOffsetPastEveryRowAnswersTheDefault() {
        for (final String function : List.of("lag", "lead")) {
            assertThat(rows(cdb.run("SELECT " + function + "(x, 9223372036854775807, -1) OVER (ORDER BY ts) AS o"
                    + " FROM (SELECT ts, x FROM t UNION ALL SELECT ts + 1, x FROM t)"))).containsExactly("-1", "-1");
        }
    }

    /// The default of a UUID, and that of an array or a BINARY, which has no literal: a call on constants.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', value = {
        "u; '22222222-2222-2222-3333-333333333333'::UUID; 22222222-2222-2222-3333-333333333333",
        "ARRAY[d]; ARRAY[1.5]; [1.5]", "ARRAY[x]::LONG[]; ARRAY[3]::LONG[]; [3]", "s::BINARY; '\\x00'::BINARY; \\x00"})
    void aDefaultWithoutALiteralIsTaken(final String argument, final String fallback, final String expected) {
        for (final String function : List.of("lag", "lead")) {
            assertThat(rows(cdb.run("SELECT o::VARCHAR FROM (SELECT " + function + '(' + argument + ", 1, " + fallback
                    + ") OVER (ORDER BY ts) AS o FROM t)"))).containsExactly(expected);
        }
    }

    /// An offset of 0 answers the row's own value, whatever the default.
    @Test
    void anOffsetOfZeroIsTheRowItself() {
        assertThat(rows(cdb.run("SELECT lag(u, 0) OVER (ORDER BY ts) AS a, lead(n, 0) OVER (ORDER BY ts) AS b,"
                + " lag(b, 0, false) OVER (ORDER BY ts) AS c FROM t")))
                .containsExactly("11111111-1111-1111-1111-111111111111|2026-11-15T10:00:00.000000001Z|true");
    }

    /// The operator refuses an argument it cannot use: none at all, a column where one value for every row is asked, a
    /// negative offset, and a default of another kind than the column.
    @Test
    void anArgumentTheOperatorCannotUseIsRefused() {
        final Bound x = new Bound.Column(0, CdbType.LONG);
        final Bound one = new Bound.Constant(1L, CdbType.LONG);
        refused(List.of(), "cannot run a window function without its argument");
        refused(List.of(x, x), "cannot take a non-constant window argument [type=LONG]");
        refused(List.of(x, new Bound.Constant(-1L, CdbType.LONG)), "cannot shift by a negative offset");
        refused(List.of(x, one, new Bound.Constant("text", CdbType.VARCHAR)),
                "cannot use this window default [value=text, type=LONG]");
    }

    /// A constant of another kind than the column is refused, whichever the two are, never read as some value of it.
    @Test
    void aDefaultOfAnotherKindIsRefused() {
        final Bound one = new Bound.Constant(1L, CdbType.LONG);
        for (final Bound.Constant other : List.of(new Bound.Constant(true, CdbType.BOOLEAN),
                new Bound.Constant(new UUID(1L, 2L), CdbType.UUID))) {
            refused(List.of(new Bound.Column(0, CdbType.LONG), one, other),
                    "cannot use this window default [value=" + other.value() + ", type=LONG]");
        }
        for (final Bound.Constant other : List.of(new Bound.Constant(1.5, CdbType.DOUBLE), new Bound.Constant(1L,
                CdbType.LONG))) {
            refused(CdbType.BOOLEAN, List.of(new Bound.Column(0, CdbType.BOOLEAN), one, other),
                    "cannot use this window default [value=" + other.value() + ", type=BOOLEAN]");
        }
    }

    /// An array's default is a call on constants: a column, a call that reads one or a subquery, and a call of another
    /// type are refused, as their value may differ by row.
    @Test
    void anArrayDefaultThatIsNotConstantIsRefused() {
        final CdbType type = CdbType.DOUBLE_ARRAY;
        final Bound one = new Bound.Constant(1L, CdbType.LONG);
        final Bound column = new Bound.Column(0, type);
        final Bound subquery = new Bound.Constant(new Bound.Subquery(null, 0), CdbType.DOUBLE);
        for (final Bound fallback : List.of(column, new Bound.Call("array", List.of(column), type),
                new Bound.Call("array", List.of(subquery), type),
                new Bound.Call("array", List.of(new Bound.Call("rnd_double", List.of(), CdbType.DOUBLE)), type),
                new Bound.Call("array", List.of(one), CdbType.LONG_ARRAY))) {
            refused(type, List.of(column, one, fallback),
                    "cannot take a non-constant window argument [type=DOUBLE[]]");
        }
    }

    /// An instant given in microseconds is the same instant in a column of nanoseconds; a plain number is the column's
    /// own unit.
    @Test
    void anInstantIsTakenInTheColumnsUnit() {
        assertThat(nanosDefault(new Bound.Constant(1L, CdbType.TIMESTAMP))).isEqualTo(1_000L);
        assertThat(nanosDefault(new Bound.Constant(1L, CdbType.TIMESTAMP_NS))).isOne();
        assertThat(nanosDefault(new Bound.Constant(1L, CdbType.LONG))).isOne();
    }

    private static long nanosDefault(final Bound fallback) {
        try (final Cursor cursor = lag(CdbType.TIMESTAMP_NS, List.of(new Bound.Column(0, CdbType.TIMESTAMP_NS),
                new Bound.Constant(1L, CdbType.LONG), fallback))) {
            return cursor.next().columns[1].getLong(0);
        }
    }

    private static void refused(final List<Bound> args, final String message) {
        refused(CdbType.LONG, args, message);
    }

    private static void refused(final CdbType type, final List<Bound> args, final String message) {
        try (final Cursor cursor = lag(type, args)) {
            assertThatThrownBy(cursor::next).isInstanceOf(CdbException.class).hasMessageStartingWith(message);
        }
    }

    /// `lag` of `args` over three rows of one NULL column of `type`.
    private static Cursor lag(final CdbType type, final List<Bound> args) {
        final Bound.WindowCall lag = new Bound.WindowCall("lag", args, List.of(), List.of(), type);
        final List<Field> in = List.of(RowsFakes.field("x", type));
        final Plan.Window window = new Plan.Window(null, List.of(lag),
                List.of(in.getFirst(), RowsFakes.field("o", type)));
        return new WindowCursor(RowsFakes.cursor(in, 3, 3, _ -> new Object[1]), window, 0L);
    }
}
