package dev.marregui.cdb.internal.expr;

import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.expr.Exprs.call;
import static dev.marregui.cdb.internal.expr.Exprs.col;
import static dev.marregui.cdb.internal.expr.Exprs.eval;
import static dev.marregui.cdb.internal.expr.Exprs.lit;
import static dev.marregui.cdb.internal.expr.Exprs.nul;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// LONG and timestamp arithmetic at the ends of its range: an error, or the wrapped value of the functions a stored
/// view may still read; and a DOUBLE made whole by `round` and by a cast, as PostgreSQL makes it.
class ArithmeticTest {

    private static final CdbType D = CdbType.DOUBLE;
    private static final long MAX = Long.MAX_VALUE;
    private static final long[] EDGES = {0, 1, -1, 2, -2, MAX, -MAX, MAX - 1, 1L << 62, (1L << 62) - 1, -(1L << 62),
        -(1L << 62) - 1, 1L << 32, 1L << 31, (1L << 31) - 1, -(1L << 31), -(1L << 31) - 1, 3_037_000_499L,
        3_037_000_500L, -3_037_000_500L, Vector.NULL_LONG};
    private static final CdbType L = CdbType.LONG;
    private static final CdbType N = CdbType.TIMESTAMP_NS;
    private static final CdbType T = CdbType.TIMESTAMP;

    /// Every pair of edges, and random pairs around the square root of the range, answers as exact arithmetic does,
    /// with one row out of range or none; a NULL operand gives NULL beside any other.
    @Test
    void everyOperatorAnswersAsExactArithmetic() {
        final long seed = Long.getLong("cdb.expr.seed", System.nanoTime());
        System.out.println("ArithmeticTest seed=" + seed);
        final Random random = new Random(seed);
        for (final String operator : List.of("+", "-", "*")) {
            for (final long a : EDGES) {
                for (final long b : EDGES) {
                    assertAnswer(operator, a, b);
                }
            }
            for (int i = 0; i < 20_000; i++) {
                assertAnswer(operator, random.nextLong() >> random.nextInt(64),
                        random.nextLong() >> random.nextInt(64));
            }
        }
    }

    /// The row that left the range is found wherever it stands in a page, and the error names its operands.
    @Test
    void theErrorNamesTheFirstRowOutOfRange() {
        final Vector x = Vector.of(L, 5);
        final Vector y = Vector.of(L, 5);
        final long[] left = {1, Vector.NULL_LONG, 7, MAX, MAX};
        final long[] right = {2, MAX, MAX - 7, 3, 4};
        for (int i = 0; i < left.length; i++) {
            x.setLong(i, left[i]);
            y.setLong(i, right[i]);
        }
        final Vector[] columns = {x, y};
        final VectorFn sum = Functions.compile(call("+", L, col(0, L), col(1, L)), Exprs.NOW_MICROS);
        assertThat(sum.eval(new Page(columns, 3)).getLong(2)).isEqualTo(MAX);
        assertThatThrownBy(() -> sum.eval(new Page(columns, 5))).isInstanceOf(CdbException.class)
                .hasMessage("value out of range for LONG [operation=+, left=" + MAX + ", right=3]");
    }

    /// The wrapping functions give what the operators gave before they failed: a LONG and a TIMESTAMP wrap, and a
    /// TIMESTAMP_NS sum or difference is NULL.
    @Test
    void wrappingFunctionsKeepTheOldAnswers() {
        assertThat(eval(call("wrapping_add", L, lit(MAX), lit(2)))).isEqualTo("-9223372036854775807");
        assertThat(eval(call("wrapping_sub", L, lit(-MAX), lit(3)))).isEqualTo("9223372036854775806");
        assertThat(eval(call("wrapping_mul", L, lit(MAX), lit(2)))).isEqualTo("-2");
        assertThat(eval(call("wrapping_add", L, lit(3), lit(2)))).isEqualTo("5");
        assertThat(eval(call("wrapping_add", D, lit(3), lit(2.5)))).isEqualTo("5.5");
        assertThat(eval(call("wrapping_neg", L, lit(5)))).isEqualTo("-5");
        assertThat(eval(call("wrapping_neg", L, nul(L)))).isEqualTo("null");
        final Bound last = new Bound.Constant(MAX, T);
        assertThat(eval(call("wrapping_sub", L, call("wrapping_add", T, last, lit(1)), last))).isEqualTo("null");
        final Bound lastNanos = new Bound.Constant(MAX, N);
        assertThat(eval(call("wrapping_add", N, lastNanos, lit(3)))).isEqualTo("null");
        assertThat(eval(call("wrapping_sub", L, lastNanos, new Bound.Constant(-MAX, N)))).isEqualTo("null");
        assertThat(eval(call("wrapping_sub", L, new Bound.Constant(MAX, T), lastNanos))).isEqualTo("null");
        assertThat(eval(call("wrapping_sub", L, lastNanos, new Bound.Constant(MAX - 4, N)))).isEqualTo("4");
    }

    /// A page with NULLs and rows in and out of range wraps each row alone; a product of a TIMESTAMP_NS wraps as well,
    /// and arithmetic over arrays wraps by element.
    @Test
    void wrappingAPage() {
        final long[] left = {MAX, Vector.NULL_LONG, MAX, 7};
        final long[] right = {2, 2, Vector.NULL_LONG, 2};
        final Vector x = Vector.of(N, left.length);
        final Vector y = Vector.of(L, left.length);
        for (int i = 0; i < left.length; i++) {
            x.setLong(i, left[i]);
            y.setLong(i, right[i]);
        }
        final Page page = new Page(new Vector[] {x, y}, left.length);
        final Vector sum = Functions.compile(call("wrapping_add", N, col(0, N), col(1, L)), 0L).eval(page);
        final Vector product = Functions.compile(call("wrapping_mul", L, col(0, N), col(1, L)), 0L).eval(page);
        final long[] sums = {Vector.NULL_LONG, Vector.NULL_LONG, Vector.NULL_LONG, 9};
        final long[] products = {-2, Vector.NULL_LONG, Vector.NULL_LONG, 14};
        for (int i = 0; i < left.length; i++) {
            assertThat(sum.getLong(i)).as("sum %s", i).isEqualTo(sums[i]);
            assertThat(product.getLong(i)).as("product %s", i).isEqualTo(products[i]);
        }
        final CdbType longs = CdbType.LONG_ARRAY;
        final Bound array = call("cast", longs, lit("[" + MAX + ",1]"));
        assertThat(eval(call("cast", CdbType.VARCHAR, call("wrapping_add", longs, array, lit(2)))))
                .isEqualTo("[-9223372036854775807,3]");
        assertThatThrownBy(() -> eval(call("+", longs, array, lit(2)))).isInstanceOf(CdbException.class)
                .hasMessageStartingWith("value out of range for LONG");
    }

    /// A quotient and a remainder are NULL for a NULL operand or a zero divisor, and always in range.
    @Test
    void divisionNeverLeavesTheRange() {
        for (final String operator : List.of("/", "%")) {
            assertThat(eval(call(operator, L, lit(5), nul(L)))).isEqualTo("null");
            assertThat(eval(call(operator, L, nul(L), lit(5)))).isEqualTo("null");
            assertThat(eval(call(operator, L, lit(5), lit(0)))).isEqualTo("null");
        }
        assertThat(eval(call("/", L, lit(-MAX), lit(-1)))).isEqualTo(Long.toString(MAX));
        assertThat(eval(call("%", L, lit(-7), lit(5)))).isEqualTo("-2");
    }

    /// A DOUBLE is made whole with a tie to the even neighbour, and one the statement writes with a tie away from zero.
    @ParameterizedTest
    @CsvSource({"2.5, 2, 3", "3.5, 4, 4", "-2.5, -2, -3", "-0.5, 0, -1", "0.49999999999999994, 0, 0", "2.7, 3, 3",
        "-3.9, -4, -4", "4503599627370495.5, 4503599627370496, 4503599627370496",
        "9007199254740993, 9007199254740992, 9007199254740992"})
    void tiesOfAValueAndOfAConstant(final double value, final long even, final long away) {
        final Vector in = Vector.of(D, 1);
        in.setDouble(0, value);
        final Page page = new Page(new Vector[] {in}, 1);
        final Bound column = col(0, D);
        assertThat(Functions.compile(call("round", D, column), 0L).eval(page).getDouble(0)).isEqualTo((double) even);
        assertThat(Functions.compile(call("cast", L, column), 0L).eval(page).getLong(0)).isEqualTo(even);
        assertThat(eval(call("round", D, lit(value)))).isEqualTo(Double.toString(away));
        assertThat(eval(call("cast", L, lit(value)))).isEqualTo(Long.toString(away));
    }

    /// A value that is no LONG is NULL in a cast to one, and infinities and NaN are NULL in `round`.
    @ParameterizedTest
    @ValueSource(doubles = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY})
    void noWholeNumberOfNoNumber(final double value) {
        assertThat(eval(call("round", D, lit(value)))).isEqualTo("null");
        assertThat(eval(call("cast", L, lit(value)))).isEqualTo("null");
        assertThat(eval(call("cast", L, lit(1e19)))).isEqualTo("null");
    }

    /// `truncating_cast` cuts the fraction of a DOUBLE and reads a text other than `true` as false; every other
    /// conversion is a cast's.
    @Test
    void truncatingCastKeepsTheOldReading() {
        final CdbType b = CdbType.BOOLEAN;
        final CdbType v = CdbType.VARCHAR;
        assertThat(eval(call("truncating_cast", L, lit(2.9)))).isEqualTo("2");
        assertThat(eval(call("truncating_cast", L, lit(-2.9)))).isEqualTo("-2");
        assertThat(eval(call("truncating_cast", L, nul(D)))).isEqualTo("null");
        assertThat(eval(call("truncating_cast", T, lit(2.9)))).isEqualTo("1970-01-01T00:00:00.000002Z");
        assertThat(eval(call("truncating_cast", b, lit("TRUE")))).isEqualTo("true");
        assertThat(eval(call("truncating_cast", b, lit("yes")))).isEqualTo("false");
        assertThat(eval(call("truncating_cast", b, nul(v)))).isEqualTo("null");
        assertThat(eval(call("truncating_cast", b, lit(2.5)))).isEqualTo("true");
        assertThat(eval(call("truncating_cast", v, lit(2.5)))).isEqualTo("2.5");
        assertThat(eval(call("truncating_cast", L, lit("12")))).isEqualTo("12");
    }

    /// `||` of a NULL is NULL, of bytes as of texts, where `concat` leaves it out.
    @Test
    void joiningANull() {
        final CdbType v = CdbType.VARCHAR;
        final CdbType x = CdbType.BINARY;
        final Bound bytes = call("cast", x, lit("\\x00ff"));
        assertThat(eval(call("||", v, nul(v), lit("a")))).isEqualTo("null");
        assertThat(eval(call("||", v, lit("a"), nul(L)))).isEqualTo("null");
        assertThat(eval(call("||", v, lit("a"), lit(1)))).isEqualTo("a1");
        assertThat(eval(call("concat", v, lit("a"), nul(v), lit("b")))).isEqualTo("ab");
        assertThat(eval(call("cast", v, call("||", x, bytes, call("cast", x, nul(v)))))).isEqualTo("null");
        assertThat(eval(call("cast", v, call("||", x, bytes, bytes)))).isEqualTo("\\x00ff00ff");
        assertThat(eval(call("cast", v, call("concat", x, bytes, call("cast", x, nul(v)))))).isEqualTo("\\x00ff");
        assertThat(eval(call("length", L, call("cast", x, nul(v))))).isEqualTo("null");
    }

    private static void assertAnswer(final String operator, final long a, final long b) {
        final Bound sum = call(operator, L, lit(a), lit(b));
        if (a == Vector.NULL_LONG || b == Vector.NULL_LONG) {
            assertThat(eval(sum)).isEqualTo("null");
            return;
        }
        long exact;
        try {
            exact = switch (operator) {
                case "+" -> Math.addExact(a, b);
                case "-" -> Math.subtractExact(a, b);
                default -> Math.multiplyExact(a, b);
            };
        } catch (final ArithmeticException _) {
            exact = Vector.NULL_LONG;
        }
        if (exact == Vector.NULL_LONG) {
            assertThatThrownBy(() -> eval(sum)).as(a + operator + b).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("value out of range for LONG");
        } else {
            assertThat(eval(sum)).as(a + operator + b).isEqualTo(Long.toString(exact));
        }
    }
}
