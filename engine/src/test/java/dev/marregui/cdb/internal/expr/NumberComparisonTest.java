package dev.marregui.cdb.internal.expr;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;

/// Comparisons of two numbers of one type, over every pair of edge values, against the rule written out here: two
/// NULLs are equal, one NULL only differs, and -0.0 equals 0.0.
class NumberComparisonTest {

    private static final Double[] DOUBLES = {null, Double.NEGATIVE_INFINITY, -1.5, -0.0, 0.0, Double.MIN_VALUE, 1.5,
            Double.POSITIVE_INFINITY};
    private static final Long[] LONGS = {null, Long.MIN_VALUE + 1, -1L, 0L, 1L, Long.MAX_VALUE};
    private static final List<String> OPERATORS = List.of("=", "!=", "<", "<=", ">", ">=");

    /// BETWEEN over DOUBLE, the same.
    @Test
    void boundsDoubles() {
        bounds(CdbType.DOUBLE, DOUBLES);
    }

    /// BETWEEN over a LONG and both timestamps takes its bounds in either order; a NULL among the three holds in none.
    @ParameterizedTest
    @EnumSource(value = CdbType.class, names = {"LONG", "TIMESTAMP", "TIMESTAMP_NS"})
    void boundsLongs(final CdbType type) {
        bounds(type, LONGS);
    }

    /// The six operators over DOUBLE, whose NULL is NaN.
    @Test
    void comparesDoubles() {
        compares(CdbType.DOUBLE, DOUBLES);
    }

    /// The six operators over a LONG and both timestamps, whose NULL is the smallest long.
    @ParameterizedTest
    @EnumSource(value = CdbType.class, names = {"LONG", "TIMESTAMP", "TIMESTAMP_NS"})
    void comparesLongs(final CdbType type) {
        compares(type, LONGS);
    }

    private static void bounds(final CdbType type, final Number[] values) {
        final int n = values.length;
        final Page page = new Page(new Vector[] {Vector.of(type, Page.CAPACITY), Vector.of(type, Page.CAPACITY),
                Vector.of(type, Page.CAPACITY)}, n * n * n);
        assertThat(page.size).isLessThanOrEqualTo(Page.CAPACITY);
        for (int i = 0; i < page.size; i++) {
            set(page.columns[0], i, values[i / n / n]);
            set(page.columns[1], i, values[i / n % n]);
            set(page.columns[2], i, values[i % n]);
        }
        final Vector out = eval("between", type, page);
        for (int i = 0; i < page.size; i++) {
            final Number x = values[i / n / n];
            final Number low = values[i / n % n];
            final Number high = values[i % n];
            final boolean expected = x != null && low != null && high != null
                    && (order(low, x) <= 0 && order(x, high) <= 0 || order(high, x) <= 0 && order(x, low) <= 0);
            assertThat(out.getBoolean(i)).as("%s between %s and %s", x, low, high).isEqualTo(expected);
        }
    }

    private static void compares(final CdbType type, final Number[] values) {
        final int n = values.length;
        final Page page = new Page(
                new Vector[] {Vector.of(type, Page.CAPACITY), Vector.of(type, Page.CAPACITY)}, n * n);
        for (int i = 0; i < n * n; i++) {
            set(page.columns[0], i, values[i / n]);
            set(page.columns[1], i, values[i % n]);
        }
        for (final String operator : OPERATORS) {
            final Vector out = eval(operator, type, page);
            for (int i = 0; i < n * n; i++) {
                final Number a = values[i / n];
                final Number b = values[i % n];
                assertThat(out.getBoolean(i)).as("%s %s %s", a, operator, b).isEqualTo(holds(operator, a, b));
            }
        }
    }

    private static Vector eval(final String function, final CdbType type, final Page page) {
        final Bound[] args = new Bound[page.columns.length];
        for (int c = 0; c < args.length; c++) {
            args[c] = Exprs.col(c, type);
        }
        return Functions.compile(Exprs.call(function, CdbType.BOOLEAN, args), Exprs.NOW_MICROS).eval(page);
    }

    private static boolean holds(final String operator, final Number a, final Number b) {
        if (a == null || b == null) {
            final boolean same = a == b;
            return operator.equals("!=") ? !same : same && operator.endsWith("=");
        }
        final int order = order(a, b);
        return switch (operator) {
            case "=" -> order == 0;
            case "!=" -> order != 0;
            case "<" -> order < 0;
            case "<=" -> order <= 0;
            case ">" -> order > 0;
            default -> order >= 0;
        };
    }

    /// The order of two values, adding 0.0 to a double so that -0.0 becomes 0.0.
    private static int order(final Number a, final Number b) {
        return a instanceof Double
                ? Double.compare(a.doubleValue() + 0.0, b.doubleValue() + 0.0)
                : Long.compare(a.longValue(), b.longValue());
    }

    private static void set(final Vector v, final int i, final Number value) {
        if (value == null) {
            v.setNull(i);
        } else if (v.type == CdbType.DOUBLE) {
            v.setDouble(i, value.doubleValue());
        } else {
            v.setLong(i, value.longValue());
        }
    }
}
