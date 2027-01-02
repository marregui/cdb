package dev.marregui.cdb.internal.expr;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Bound expressions no statement gives the compiler, as the binder or the planner takes them out before: each is
/// refused, or answered as the same value of another form is, and none is said to be safe to move.
class CompiledEdgesTest {

    private static final String UUID = "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11";
    private static final Bound.Agg AGGREGATE = new Bound.Agg("sum", List.of(Exprs.lit(1L)), false, CdbType.LONG);
    private static final Bound RANDOM = Exprs.call("rnd_double", CdbType.DOUBLE);

    /// An aggregate has no value at a row, and its arguments alone decide whether its operator may split the rows.
    @Test
    void aggregateIsNoScalar() {
        assertThatThrownBy(() -> Exprs.eval(AGGREGATE)).isInstanceOf(CdbException.class);
        assertThat(Functions.rowLocal(AGGREGATE)).isFalse();
        assertThat(Functions.neverFails(AGGREGATE)).isFalse();
        assertThat(Functions.splittable(AGGREGATE)).isTrue();
        assertThat(Functions.splittable(new Bound.Agg("sum", List.of(RANDOM), false, CdbType.DOUBLE))).isFalse();
    }

    /// A subquery its executor has not run, and a function or a number of arguments nothing knows, are refused.
    @Test
    void callsNothingRuns() {
        final Bound one = Exprs.lit(1L);
        for (final Bound call : List.of(
                Exprs.call("in_query", CdbType.BOOLEAN, one, one),
                Exprs.call("each_query", CdbType.LONG, one),
                Exprs.call("no_such_function", CdbType.LONG, one),
                Exprs.call("not", CdbType.BOOLEAN),
                Exprs.call("neg", CdbType.LONG, one, one),
                Exprs.call("json_any", CdbType.BOOLEAN, Exprs.nul(CdbType.JSON), one))) {
            assertThatThrownBy(() -> Exprs.eval(call)).as(call.toString()).isInstanceOf(CdbException.class);
        }
        assertThat(Functions.neverFails(Exprs.call("no_such_function", CdbType.LONG, one))).isFalse();
    }

    /// Only values that meet without a conversion that can fail make a comparison safe to move, and only a constant
    /// list an `in`.
    @Test
    void comparisonsThatNeverFail() {
        final Bound number = Exprs.col(0, CdbType.LONG);
        final Bound text = Exprs.col(1, CdbType.VARCHAR);
        final Bound time = Exprs.col(2, CdbType.TIMESTAMP);
        assertThat(never("=", number, Exprs.lit(1.5))).isTrue();
        assertThat(never("=", text, Exprs.nul(CdbType.SYMBOL))).isTrue();
        assertThat(never("=", time, text)).isFalse();
        assertThat(never("=", number)).isFalse();
        assertThat(never("distinct_from", number, Exprs.lit(1.5))).isTrue();
        assertThat(never("not_distinct_from", text, Exprs.nul(CdbType.SYMBOL))).isTrue();
        assertThat(never("not_distinct_from", time, text)).isFalse();
        assertThat(never("between_symmetric", number, number, Exprs.lit(1.5))).isTrue();
        assertThat(never("between_symmetric", number, number, text)).isFalse();
        assertThat(never("between", number, number, Exprs.lit(1.5))).isTrue();
        assertThat(never("between", number, number, text)).isFalse();
        assertThat(never("between", number, number)).isFalse();
        assertThat(never("in", number, Exprs.lit(1L), Exprs.lit(2.5))).isTrue();
        assertThat(never("in", number, Exprs.lit(1L), number)).isFalse();
        assertThat(never("not_in", time, Exprs.lit("2026"))).isFalse();
        assertThat(never("like", text, Exprs.nul(CdbType.VARCHAR))).isTrue();
        assertThat(never("like", text, text)).isTrue();
        assertThat(never("like", text, Exprs.lit("a\\"))).isFalse();
        assertThat(never("like", text)).isFalse();
        assertThat(Functions.neverFails(Exprs.call("cast", CdbType.VARCHAR, Exprs.col(0, CdbType.BINARY)))).isFalse();
        assertThat(Functions.neverFails(Exprs.call("cast", CdbType.TIMESTAMP_NS, time))).isFalse();
        assertThat(Functions.neverFails(Exprs.call("cast", CdbType.TIMESTAMP, number))).isTrue();
        assertThat(Functions.neverFails(Exprs.call("cast", CdbType.JSON, text))).isFalse();
    }

    /// `dateadd` is safe over a constant unit it takes, but not said to be for a TIMESTAMP_NS.
    @Test
    void dateaddThatNeverFails() {
        final Bound time = Exprs.col(0, CdbType.TIMESTAMP);
        final Bound one = Exprs.lit(1L);
        assertThat(dateadd(Exprs.lit("d"), one, time)).isTrue();
        assertThat(dateadd(Exprs.lit("dd"), one, time)).isFalse();
        assertThat(dateadd(Exprs.lit("q"), one, time)).isFalse();
        assertThat(dateadd(Exprs.nul(CdbType.VARCHAR), one, time)).isFalse();
        assertThat(dateadd(Exprs.col(1, CdbType.VARCHAR), one, time)).isFalse();
        assertThat(dateadd(Exprs.lit("d"), one)).isFalse();
        assertThat(Functions.neverFails(Exprs.call("dateadd", CdbType.TIMESTAMP_NS, Exprs.lit("M"), one,
                Exprs.col(0, CdbType.TIMESTAMP_NS)))).isFalse();
    }

    /// A constant of a type no statement writes one of is refused, and NULL of it is NULL.
    @ParameterizedTest
    @EnumSource(value = CdbType.class, names = {"DOUBLE_ARRAY", "LONG_ARRAY", "BINARY"})
    void constantOfAnArray(final CdbType type) {
        assertThatThrownBy(() -> Exprs.eval(new Bound.Constant(new Object(), type))).isInstanceOf(CdbException.class);
        assertThat(Exprs.eval(Exprs.nul(type))).isEqualTo("null");
    }

    /// A conversion the binder refuses fails on a value rather than answer one, and every other gives NULL for NULL.
    @Test
    void conversionsAgreeWithTheBinder() {
        for (final CdbType from : CdbType.values()) {
            for (final CdbType to : CdbType.values()) {
                if (Signatures.castable(from, to)) {
                    assertThat(Exprs.eval(Exprs.call("cast", to, Exprs.nul(from)))).as("%s to %s", from, to)
                            .isEqualTo("null");
                }
            }
        }
        final Bound uuid = cast(UUID, CdbType.UUID);
        final Bound array = cast("[1]", CdbType.LONG_ARRAY);
        final Bound binary = cast("\\x00", CdbType.BINARY);
        for (final CdbType to : List.of(CdbType.LONG, CdbType.DOUBLE, CdbType.BOOLEAN)) {
            for (final Bound from : List.of(uuid, array, binary)) {
                assertThatThrownBy(() -> Exprs.eval(Exprs.call("cast", to, from))).as("%s to %s", from, to)
                        .isInstanceOfAny(CdbException.class, IllegalStateException.class);
            }
        }
    }

    /// BINARY is written as text by its own form alone, and an array meets a number nowhere.
    @Test
    void binaryAndArraysWhereNoneIsTaken() {
        final Bound binary = cast("\\x00", CdbType.BINARY);
        final Bound array = cast("[1]", CdbType.LONG_ARRAY);
        for (final Bound call : List.of(Exprs.call("cast", CdbType.UUID, binary),
                Exprs.call("=", CdbType.BOOLEAN, array, Exprs.lit(1L)))) {
            assertThatThrownBy(() -> Exprs.eval(call)).as(call.toString()).isInstanceOf(CdbException.class);
        }
    }

    /// Arithmetic answers in the type its call is given, whichever its operands have.
    @Test
    void arithmeticInTheTypeOfItsCall() {
        final Bound seven = Exprs.lit(7L);
        final Bound half = Exprs.lit(0.5);
        assertThat(Exprs.eval(Exprs.call("/", CdbType.DOUBLE, seven, Exprs.lit(2L)))).isEqualTo("3.5");
        assertThat(Exprs.eval(Exprs.call("+", CdbType.LONG, half, half))).isEqualTo("1");
        assertThat(Exprs.eval(Exprs.call("*", CdbType.LONG, Exprs.lit(4L), half))).isEqualTo("2");
        assertThat(Exprs.eval(Exprs.call("+", CdbType.VARCHAR, seven, seven))).isEqualTo("14");
        assertThat(Exprs.eval(Exprs.call("neg", CdbType.VARCHAR, seven))).isEqualTo("-7");
    }

    /// A key that is no constant is refused on the inner of two arrows as it is on one.
    @Test
    void innerArrowWithAKeyThatIsNoConstant() {
        final Bound doc = cast("{\"a\":{\"b\":1}}", CdbType.JSON);
        final Bound inner = Exprs.call("->", CdbType.JSON, doc, Exprs.col(0, CdbType.VARCHAR));
        assertThatThrownBy(() -> Exprs.eval(Exprs.call("->>", CdbType.VARCHAR, inner, Exprs.lit("b"))))
                .isInstanceOf(CdbException.class).hasMessageContaining("function=->");
    }

    /// An operator that is none of arithmetic's is refused, with whole numbers and with others.
    @Test
    void unknownOperator() {
        assertThatThrownBy(() -> Arithmetic.longOp(-1, 1L, 2L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Arithmetic.doubleOp(-1, 1.0, 2.0)).isInstanceOf(IllegalArgumentException.class);
    }

    /// An `in` over a long list answers a page without rows before it reads the page's columns.
    @Test
    void longListsOverAnEmptyPage() {
        final Bound[] numbers = new Bound[21];
        final Bound[] doubles = new Bound[21];
        final Bound[] texts = new Bound[21];
        numbers[0] = Exprs.col(0, CdbType.LONG);
        doubles[0] = Exprs.col(0, CdbType.DOUBLE);
        texts[0] = Exprs.col(0, CdbType.VARCHAR);
        for (int i = 1; i < numbers.length; i++) {
            numbers[i] = Exprs.lit(3L * i);
            doubles[i] = Exprs.lit(i + 0.5);
            texts[i] = Exprs.lit("t" + i);
        }
        for (final Bound[] args : List.of(numbers, doubles, texts)) {
            final Vector out = Functions.compile(Exprs.call("in", CdbType.BOOLEAN, args), Exprs.NOW_MICROS)
                    .eval(new Page(new Vector[0], 0));
            assertThat(out.type).as("%s", args[0]).isEqualTo(CdbType.BOOLEAN);
        }
    }

    /// An array compares with JSON as the JSON it is written as, and a number and a BOOLEAN by
    /// their value.
    @Test
    void valuesComparedWithJson() {
        assertThat(equalsJson("[1, 2]", cast("[1,2]", CdbType.LONG_ARRAY))).isEqualTo("true");
        assertThat(equalsJson("[1.5]", cast("[1.5]", CdbType.DOUBLE_ARRAY))).isEqualTo("true");
        assertThat(equalsJson("[1]", cast("[2]", CdbType.LONG_ARRAY))).isEqualTo("false");
        assertThat(equalsJson("1", Exprs.lit(1.0))).isEqualTo("true");
        assertThat(equalsJson("true", Exprs.lit(true))).isEqualTo("true");
    }

    /// A BOOLEAN meets a LONG as 0 or 1, and a window call has no value of its own at a row, while its arguments and
    /// partitions say whether the rows may be split.
    @Test
    void mixedOperandsAndWindowCalls() {
        assertThat(Exprs.eval(Exprs.call("=", CdbType.BOOLEAN, Exprs.lit(1L), Exprs.lit(true)))).isEqualTo("true");
        assertThat(Exprs.eval(Exprs.call("=", CdbType.BOOLEAN, Exprs.lit(1L), Exprs.lit(false)))).isEqualTo("false");
        final Bound one = Exprs.lit(1L);
        final Bound window = window(one, one);
        assertThatThrownBy(() -> Exprs.eval(window)).isInstanceOf(CdbException.class);
        assertThat(Functions.rowLocal(window)).isFalse();
        assertThat(Functions.neverFails(window)).isFalse();
        assertThat(Functions.splittable(window)).isTrue();
        assertThat(Functions.splittable(window(RANDOM, one))).isFalse();
        assertThat(Functions.splittable(window(one, RANDOM))).isFalse();
        assertThat(Functions.splittable(Exprs.call("neg", CdbType.DOUBLE, RANDOM))).isFalse();
    }

    /// A text read into a vector says whether it was one of the vector's type, where a cast gives NULL or false.
    @Test
    void textReadIntoAVector() {
        assertThat(read("7", CdbType.LONG)).isEqualTo("7");
        assertThat(read("x", CdbType.LONG)).isNull();
        assertThat(read("1.5", CdbType.DOUBLE)).isEqualTo("1.5");
        assertThat(read(" NaN ", CdbType.DOUBLE)).isEqualTo("null");
        assertThat(read("x", CdbType.DOUBLE)).isNull();
        assertThat(read("true", CdbType.BOOLEAN)).isEqualTo("true");
        assertThat(read("FALSE", CdbType.BOOLEAN)).isEqualTo("false");
        assertThat(read("no", CdbType.BOOLEAN)).isNull();
        assertThat(read(UUID, CdbType.UUID)).isEqualTo(UUID);
        assertThat(read("x", CdbType.UUID)).isNull();
        assertThat(read("x", CdbType.VARCHAR)).isEqualTo("x");
        assertThat(read("{}", CdbType.JSON)).isEqualTo("{}");
        assertThat(read("x", CdbType.LONG_ARRAY)).isNull();
        assertThat(read("xy", CdbType.BINARY)).isNull();
    }

    private static Bound cast(final String text, final CdbType type) {
        return Exprs.call("cast", type, Exprs.lit(text));
    }

    private static boolean dateadd(final Bound... args) {
        return Functions.neverFails(Exprs.call("dateadd", CdbType.TIMESTAMP, args));
    }

    private static String equalsJson(final String json, final Bound value) {
        return Exprs.eval(Exprs.call("=", CdbType.BOOLEAN, cast(json, CdbType.JSON), value));
    }

    private static boolean never(final String function, final Bound... args) {
        return Functions.neverFails(Exprs.call(function, CdbType.BOOLEAN, args));
    }

    /// The value `text` is read as, null when it is none of `type`.
    private static String read(final String text, final CdbType type) {
        final Vector out = Vector.of(type, 1);
        return Cast.read(text, out, 0) ? Exprs.render(out, 0) : null;
    }

    private static Bound window(final Bound arg, final Bound partition) {
        return new Bound.WindowCall("sum", List.of(arg), List.of(partition), List.of(), CdbType.DOUBLE);
    }
}
