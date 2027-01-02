package dev.marregui.cdb.internal.planner;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;

/// Which values the planner knows before a row is read, and which it leaves to the filter: a scan is narrowed only by
/// one that the filter would compute alike for every row.
class PlanTimeValueTest {

    private static final long NOW = 1_000_000L;
    private static final Bound COLUMN = new Bound.Column(0, CdbType.TIMESTAMP);
    private static final Bound MAX = new Bound.Agg("max", List.of(COLUMN), false, CdbType.TIMESTAMP);
    private static final Bound LAG = new Bound.WindowCall("lag", List.of(COLUMN), List.of(), List.of(),
            CdbType.TIMESTAMP);
    private static final Bound NULL_LONG = number(Long.MIN_VALUE);

    // one column of each type a scan compares, by its index
    private static final List<Field> FIELDS = List.of(new Field("n", CdbType.LONG), new Field("d", CdbType.DOUBLE),
            new Field("s", CdbType.SYMBOL), new Field("v", CdbType.VARCHAR), new Field("j", CdbType.JSON));
    private static final int LONG = 0;
    private static final int DOUBLE = 1;
    private static final int SYMBOL = 2;
    private static final int VARCHAR = 3;
    private static final int JSON = 4;

    private static Bound number(final long value) {
        return new Bound.Constant(value, CdbType.LONG);
    }

    private static Bound text(final String value) {
        return new Bound.Constant(value, CdbType.VARCHAR);
    }

    private static Bound column(final int index) {
        return new Bound.Column(index, FIELDS.get(index).type());
    }

    private static Bound test(final String function, final Bound... args) {
        return new Bound.Call(function, List.of(args), CdbType.BOOLEAN);
    }

    private static Long value(final CdbType type, final String function, final Bound... args) {
        return Pruning.longValue(type, new Bound.Call(function, List.of(args), type), NOW);
    }

    private static List<Plan.ScanTerm> terms(final Bound condition) {
        return ScanTerms.of(condition, FIELDS, -1, NOW);
    }

    private static boolean exact(final Bound condition) {
        return ScanTerms.exact(condition, terms(condition), FIELDS);
    }

    private static List<Plan.ScanTerm> ranges(final Bound condition) {
        return ScanTerms.textRanges(List.of(condition), FIELDS);
    }

    /// A step from a known instant is known: `now()`, `dateadd` and a whole number added or taken away.
    @ParameterizedTest
    @EnumSource(names = {"TIMESTAMP", "TIMESTAMP_NS"})
    void aStepFromAKnownInstantIsKnown(final CdbType type) {
        final Bound at = new Bound.Constant(5_000L, type);
        final long second = type == CdbType.TIMESTAMP ? 1_000_000L : 1_000_000_000L;
        assertThat(Pruning.longValue(CdbType.TIMESTAMP, new Bound.Call("now", List.of(), CdbType.TIMESTAMP), NOW))
                .isEqualTo(NOW);
        assertThat(value(type, "dateadd", text("s"), number(2), at)).isEqualTo(5_000L + 2 * second);
        assertThat(value(type, "+", at, number(7))).isEqualTo(5_007L);
        assertThat(value(type, "-", at, number(7))).isEqualTo(4_993L);
    }

    /// A step from NULL or by NULL is not known, so it narrows nothing, nor does one whose unit, count or start comes
    /// from a row.
    @ParameterizedTest
    @EnumSource(names = {"TIMESTAMP", "TIMESTAMP_NS"})
    void aStepWithNullOrARowsValueIsNotKnown(final CdbType type) {
        final Bound at = new Bound.Constant(5_000L, type);
        final Bound nothing = new Bound.Constant(Long.MIN_VALUE, type);
        final Bound row = new Bound.Column(0, type);
        final Bound count = new Bound.Column(1, CdbType.LONG);
        assertThat(value(type, "dateadd", text("s"), number(2), nothing)).isNull();
        assertThat(value(type, "dateadd", text("s"), NULL_LONG, at)).isNull();
        assertThat(value(type, "dateadd", text("s"), number(2), row)).isNull();
        assertThat(value(type, "dateadd", text("s"), count, at)).isNull();
        assertThat(value(type, "dateadd", text("s"), new Bound.Constant(2.0, CdbType.DOUBLE), at)).isNull();
        assertThat(value(type, "dateadd", new Bound.Column(2, CdbType.VARCHAR), number(2), at)).isNull();
        assertThat(value(type, "dateadd", new Bound.Constant(null, CdbType.VARCHAR), number(2), at)).isNull();
        for (final String step : List.of("+", "-")) {
            assertThat(value(type, step, nothing, number(7))).as(step).isNull();
            assertThat(value(type, step, at, NULL_LONG)).as(step).isNull();
            assertThat(value(type, step, row, number(7))).as(step).isNull();
            assertThat(value(type, step, at, count)).as(step).isNull();
            assertThat(value(type, step, at, new Bound.Constant(null, CdbType.LONG))).as(step).isNull();
            assertThat(value(type, step, at, at)).as(step).isNull();
            assertThat(value(type, step, number(7), at)).as(step).isNull();
        }
        assertThat(value(CdbType.LONG, "+", number(1), number(2))).isNull();
    }

    /// A cast between the two precisions is known from a known instant: micros become nanos, nanos the micro they fall
    /// in, a number of nanos stays; NULL and a row's value are not known.
    @Test
    void aCastOfAKnownInstantIsKnown() {
        final Bound micros = new Bound.Constant(5L, CdbType.TIMESTAMP);
        final Bound nanos = new Bound.Constant(-1L, CdbType.TIMESTAMP_NS);
        assertThat(value(CdbType.TIMESTAMP_NS, "cast", micros)).isEqualTo(5_000L);
        assertThat(value(CdbType.TIMESTAMP, "cast", nanos)).isEqualTo(-1L);
        assertThat(value(CdbType.TIMESTAMP, "cast", new Bound.Constant(-1_001L, CdbType.TIMESTAMP_NS))).isEqualTo(-2L);
        assertThat(value(CdbType.LONG, "cast", nanos)).isEqualTo(-1L);
        assertThat(value(CdbType.TIMESTAMP_NS, "cast", number(7))).isEqualTo(7L);
        assertThat(value(CdbType.TIMESTAMP_NS, "cast", new Bound.Constant(Long.MIN_VALUE, CdbType.TIMESTAMP)))
                .isNull();
        assertThat(value(CdbType.TIMESTAMP_NS, "cast", COLUMN)).isNull();
    }

    /// The value of a row, of a group or of a window is not known, and a comparison with one narrows no range.
    @Test
    void aValueOfRowsIsNotKnown() {
        for (final Bound value : List.of(COLUMN, MAX, LAG, text("2026-01-01"),
                new Bound.Constant(1.5, CdbType.DOUBLE), new Bound.Constant(1L, CdbType.BOOLEAN))) {
            assertThat(Pruning.longValue(CdbType.TIMESTAMP, value, NOW)).as("%s", value).isNull();
            final long[] range = {Long.MIN_VALUE, Long.MAX_VALUE};
            Pruning.narrow(range, test(">", COLUMN, value), 0, CdbType.TIMESTAMP, NOW);
            assertThat(range).as("%s", value).containsExactly(Long.MIN_VALUE, Long.MAX_VALUE);
        }
    }

    /// A range stands for a term only when the term's value is a constant of the column's own type and not the last
    /// instant, which a range cannot leave out.
    @Test
    void aRangeStandsForATermByAConstantOnly() {
        assertThat(held(new Bound.Constant(5L, CdbType.TIMESTAMP))).isTrue();
        for (final Bound value : List.of(COLUMN, MAX, text("2026-01-01"), number(5),
                new Bound.Constant(null, CdbType.TIMESTAMP), new Bound.Constant(5L, CdbType.TIMESTAMP_NS),
                new Bound.Constant(Long.MIN_VALUE, CdbType.TIMESTAMP),
                new Bound.Constant(Long.MAX_VALUE - 1, CdbType.TIMESTAMP))) {
            assertThat(held(value)).as("%s", value).isFalse();
        }
    }

    private static boolean held(final Bound value) {
        final boolean left = Pruning.held(test(">=", COLUMN, value), 0, CdbType.TIMESTAMP);
        assertThat(Pruning.held(test("between", COLUMN, value, value), 0, CdbType.TIMESTAMP)).isEqualTo(left);
        return left;
    }

    /// A DOUBLE column is compared with a number known as the filter reads it: a DOUBLE, or a LONG that is not NULL.
    @Test
    void aDoubleTermNeedsANumber() {
        assertThat(terms(test(">", column(DOUBLE), number(3)))).containsExactly(
                new Plan.ScanTerm(DOUBLE, Compare.GT, Long.MIN_VALUE, 3.0, null));
        for (final Bound value : List.of(NULL_LONG, new Bound.Constant(3L, CdbType.TIMESTAMP),
                new Bound.Constant(3.0, CdbType.VARCHAR), new Bound.Constant(null, CdbType.DOUBLE), text("3"),
                column(DOUBLE), new Bound.Call("rnd_double", List.of(), CdbType.DOUBLE), MAX, LAG)) {
            assertThat(terms(test(">", column(DOUBLE), value))).as("%s", value).isEmpty();
        }
    }

    /// A BETWEEN gives a term for each end only when both are known; a LONG column meets a nanosecond end in
    /// nanoseconds, as the filter does, and its ends swap for SYMMETRIC only.
    @Test
    void aBetweenNeedsBothEnds() {
        final Bound none = new Bound.Constant(null, CdbType.LONG);
        final Bound nanos = new Bound.Constant(9L, CdbType.TIMESTAMP_NS);
        final Bound micros = new Bound.Constant(2L, CdbType.TIMESTAMP);
        for (final int column : new int[] {LONG, DOUBLE}) {
            assertThat(terms(test("between", column(column), none, number(3)))).isEmpty();
            assertThat(terms(test("between", column(column), number(3), none))).isEmpty();
            assertThat(terms(test("between", column(column), number(3), number(1)))).hasSize(2);
        }
        assertThat(terms(test("between", column(LONG), micros, nanos))).containsExactly(
                new Plan.ScanTerm(LONG, Compare.GE, 2_000L, Double.NaN, null),
                new Plan.ScanTerm(LONG, Compare.LE, 9L, Double.NaN, null));
        for (final Bound between : List.of(test("between", column(LONG), nanos, micros),
                test("between_symmetric", column(LONG), micros, nanos))) {
            assertThat(terms(between)).containsExactly(
                    new Plan.ScanTerm(LONG, Compare.GE, 9L, Double.NaN, null),
                    new Plan.ScanTerm(LONG, Compare.LE, 2_000L, Double.NaN, null));
        }
    }

    /// A term against constants keeps the rows its condition holds for and no other, so the filter loses the condition:
    /// for each comparison and a BETWEEN, a LONG ordered against a DOUBLE and the designated timestamp's `!=` included.
    /// A computed value, a value the scan has no term for, a second column, and a TIMESTAMP met by nanoseconds or by a
    /// LONG leave it in the filter.
    @Test
    void aTermAgainstConstantsIsExact() {
        for (final String op : List.of("=", "!=", "<", "<=", ">", ">=")) {
            assertThat(exact(test(op, column(LONG), number(3)))).as(op).isTrue();
            assertThat(exact(test(op, number(3), column(DOUBLE)))).as(op).isTrue();
            assertThat(exact(test(op, column(LONG), NULL_LONG))).as(op).isFalse();
            assertThat(exact(test(op, column(DOUBLE), new Bound.Constant(-0.0, CdbType.DOUBLE)))).as(op).isFalse();
            assertThat(exact(test(op, column(LONG), new Bound.Call("now", List.of(), CdbType.TIMESTAMP)))).as(op)
                    .isFalse();
            assertThat(exact(test(op, column(LONG), new Bound.Constant(3L, CdbType.TIMESTAMP)))).as(op).isFalse();
            assertThat(exact(test(op, column(LONG), column(LONG)))).as(op).isFalse();
        }
        assertThat(exact(test("between", column(LONG), number(1), number(3)))).isTrue();
        assertThat(exact(test("between", column(DOUBLE), number(1), number(3)))).isTrue();
        assertThat(exact(test("between", column(DOUBLE), number(0), number(3)))).isFalse();
        assertThat(exact(ScanTerms.comparison(test("<", column(LONG), new Bound.Constant(2.5, CdbType.DOUBLE)),
                FIELDS))).isTrue();
        final List<Field> times = List.of(new Field("ts", CdbType.TIMESTAMP), new Field("ns", CdbType.TIMESTAMP_NS));
        final Bound micros = new Bound.Constant(3L, CdbType.TIMESTAMP);
        final Bound other = test("!=", COLUMN, micros);
        assertThat(ScanTerms.exact(other, ScanTerms.of(other, times, 0, NOW), times)).isTrue();
        final Bound nanos = test("<", new Bound.Column(1, CdbType.TIMESTAMP_NS), micros);
        assertThat(ScanTerms.of(nanos, times, 0, NOW)).hasSize(1);
        assertThat(ScanTerms.exact(nanos, ScanTerms.of(nanos, times, 0, NOW), times)).isFalse();
    }

    /// A JSON column is compared by its bytes with a text, and by its value, which is the filter's to do, with JSON; a
    /// SYMBOL's `in` of one JSON value stays an `in`.
    @Test
    void jsonIsComparedByValueInTheFilter() {
        final Bound json = new Bound.Constant("{}", CdbType.JSON);
        assertThat(terms(test("=", column(JSON), text("{}")))).containsExactly(
                new Plan.ScanTerm(JSON, Compare.EQ, Long.MIN_VALUE, Double.NaN, "{}"));
        assertThat(exact(test("=", column(JSON), text("{}")))).isTrue();
        assertThat(terms(test("=", column(JSON), json))).isEmpty();
        assertThat(exact(test("=", column(JSON), json))).isFalse();
        assertThat(terms(test("=", column(VARCHAR), json))).hasSize(1);
        // a lone surrogate has no bytes of its own, and a number's text is no text
        assertThat(terms(test("=", column(VARCHAR), text("\ud800")))).isEmpty();
        assertThat(terms(test("=", column(VARCHAR), new Bound.Constant("1", CdbType.LONG)))).isEmpty();
        final Bound in = test("in", column(SYMBOL), json);
        assertThat(ScanTerms.comparison(in, FIELDS)).isSameAs(in);
        assertThat(ScanTerms.comparison(test("in", column(SYMBOL), text("a")), FIELDS))
                .isEqualTo(test("=", column(SYMBOL), text("a")));
    }

    /// An ordering of a SYMBOL or VARCHAR column and an ASCII text, either way round, bounds the parts of a file.
    @Test
    void anOrderingWithAsciiTextBoundsAFile() {
        for (final int column : new int[] {SYMBOL, VARCHAR}) {
            for (final Bound value : List.of(text("k"), new Bound.Constant("k", CdbType.SYMBOL))) {
                assertThat(ranges(test("<", column(column), value))).containsExactly(
                        new Plan.ScanTerm(column, Compare.LT, Long.MIN_VALUE, Double.NaN, "k"));
                assertThat(ranges(test("<", value, column(column)))).containsExactly(
                        new Plan.ScanTerm(column, Compare.GT, Long.MIN_VALUE, Double.NaN, "k"));
            }
        }
    }

    /// Anything else gives a file no text bound: another operator or type, NULL, a row's text, and a text past ASCII,
    /// which files and the filter order differently.
    @Test
    void whatIsNotAnAsciiOrderingBoundsNoFile() {
        final Bound s = column(SYMBOL);
        for (final Bound condition : List.of(test("=", s, text("k")), test("!=", s, text("k")),
                test("like", s, text("k")), new Bound.Column(0, CdbType.BOOLEAN), test("<", column(LONG), text("k")),
                test("<", column(JSON), text("k")), test("<", s, new Bound.Constant(null, CdbType.VARCHAR)),
                test("<", s, new Bound.Constant("k", CdbType.JSON)), test("<", s, column(VARCHAR)),
                test("<", s, text("k\u00e9")), test("<", text("j"), text("k")))) {
            assertThat(ranges(condition)).as("%s", condition).isEmpty();
        }
    }
}
