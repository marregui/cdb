package dev.marregui.cdb.internal.plan;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;

/// What a join's condition asks of a right side in time order: the left has columns 0 (a key) and 1 and 2 (times), the
/// right 3 (its timestamp) and 4 (a key).
class KeySpanTest {

    private static final int WIDTH = 3;
    private static final Bound LOW = new Bound.Column(1, CdbType.TIMESTAMP);
    private static final Bound HIGH = new Bound.Column(2, CdbType.TIMESTAMP);
    private static final Bound TIME = new Bound.Column(WIDTH, CdbType.TIMESTAMP);
    private static final Bound KEY = key(CdbType.LONG, CdbType.LONG);

    private static Bound key(final CdbType left, final CdbType right) {
        return call("=", new Bound.Column(0, left), new Bound.Column(4, right));
    }

    private static Bound call(final String function, final Bound... args) {
        return new Bound.Call(function, List.of(args), CdbType.BOOLEAN);
    }

    private static KeySpan span(final Bound... terms) {
        return KeySpan.of(Bound.and(List.of(terms)), WIDTH, 0);
    }

    /// Each comparison gives the end it puts on the timestamp, from either side of the operator; a strict one leaves
    /// the end itself out.
    @Test
    void aComparisonGivesTheEndItPuts() {
        assertThat(span(KEY, call(">", TIME, LOW)).ends()).containsExactly(new KeySpan.Ends(LOW, null, true, false));
        assertThat(span(KEY, call(">=", TIME, LOW)).ends()).containsExactly(new KeySpan.Ends(LOW, null, false, false));
        assertThat(span(KEY, call("<", TIME, LOW)).ends()).containsExactly(new KeySpan.Ends(null, LOW, true, false));
        assertThat(span(KEY, call("<=", TIME, LOW)).ends()).containsExactly(new KeySpan.Ends(null, LOW, false, false));
        assertThat(span(KEY, call(">", LOW, TIME)).ends()).containsExactly(new KeySpan.Ends(null, LOW, true, false));
        assertThat(span(KEY, call("<=", LOW, TIME)).ends()).containsExactly(new KeySpan.Ends(LOW, null, false, false));
        assertThat(span(KEY, call("=", TIME, LOW)).ends()).containsExactly(new KeySpan.Ends(LOW, LOW, false, false));
        assertThat(span(KEY, call("between", TIME, LOW, HIGH)).ends())
                .containsExactly(new KeySpan.Ends(LOW, HIGH, false, false));
        assertThat(span(KEY, call("between_symmetric", TIME, LOW, HIGH)).ends())
                .containsExactly(new KeySpan.Ends(LOW, HIGH, false, true));
    }

    /// A join with no condition, or whose right side is in no time order, asks for no span.
    @Test
    void aJoinWithoutAConditionOrATimeOrderHasNoSpan() {
        final List<Field> sides = List.of(new Field("k", CdbType.LONG), new Field("lo", CdbType.TIMESTAMP),
                new Field("hi", CdbType.TIMESTAMP), new Field("ts", CdbType.TIMESTAMP), new Field("k", CdbType.LONG));
        final Plan left = new Plan.Source("l", List.of(), sides.subList(0, WIDTH));
        final Plan right = new Plan.Source("r", List.of(), sides.subList(WIDTH, sides.size()));
        final Bound on = Bound.and(List.of(KEY, call(">", TIME, LOW)));
        assertThat(KeySpan.of(new Plan.Join(left, right, "inner", on, 0, sides)).ends())
                .containsExactly(new KeySpan.Ends(LOW, null, true, false));
        assertThat(KeySpan.of(new Plan.Join(left, right, "cross", null, 0, sides))).isNull();
        // an end on the left's last column, which stands just before the right's first
        final Bound onLast = Bound.and(List.of(KEY, call(">", HIGH, LOW)));
        assertThat(KeySpan.of(new Plan.Join(left, right, "inner", onLast, -1, sides))).isNull();
    }

    /// The first key is the equality, every other term is unpaired, and a term that is neither a key nor an end is the
    /// rest: another operator on the timestamp, a BETWEEN of another column or by the right's own, a column alone.
    @Test
    void whatIsNeitherAKeyNorAnEndIsTheRest() {
        final Bound end = call(">", TIME, LOW);
        final Bound flag = new Bound.Column(0, CdbType.BOOLEAN);
        for (final Bound other : List.of(call("!=", TIME, LOW), call("between", LOW, TIME, HIGH),
                call("between", TIME, TIME, HIGH), call("between", TIME, LOW, TIME), call("is_null", TIME),
                call(">", TIME, TIME), call(">", LOW, HIGH), call("<", new Bound.Column(0, CdbType.LONG), TIME),
                flag)) {
            final KeySpan span = span(end, KEY, other);
            assertThat(span.leftKeys()).containsExactly(0);
            assertThat(span.rightKeys()).containsExactly(1);
            assertThat(span.equality()).isSameAs(KEY);
            assertThat(span.unpaired()).isEqualTo(call("and", end, other));
            assertThat(span.rest()).isEqualTo(other);
        }
        assertThat(span(end, KEY).rest()).isNull();
    }

    /// There is no span without both a key and an end.
    @Test
    void aSpanNeedsAKeyAndAnEnd() {
        assertThat(span(KEY)).isNull();
        assertThat(span(call(">", TIME, LOW))).isNull();
    }

    /// A key is an equality of a left and a right column: two columns of one side, a value, another operator, or
    /// columns of two types give none, but two kinds of text do.
    @Test
    void aKeyIsAnEqualityOfOneColumnOfEachSide() {
        final Bound end = call(">", TIME, LOW);
        final Bound left = new Bound.Column(0, CdbType.LONG);
        final Bound right = new Bound.Column(4, CdbType.LONG);
        assertThat(span(end, call("=", right, left)).rightKeys()).containsExactly(1);
        assertThat(span(end, key(CdbType.SYMBOL, CdbType.VARCHAR))).isNotNull();
        for (final Bound none : List.of(call("=", left, left), call("=", right, right), call("<", left, right),
                call("=", left, new Bound.Constant(1L, CdbType.LONG)),
                call("=", new Bound.Constant(1L, CdbType.LONG), right), key(CdbType.LONG, CdbType.DOUBLE),
                key(CdbType.SYMBOL, CdbType.LONG), key(CdbType.LONG, CdbType.SYMBOL))) {
            assertThat(span(end, none)).as("%s", none).isNull();
        }
    }

    /// Each key has its own rule for NULL, in the order of the terms, and the first is the equality; the
    /// timestamp itself is a key and no end when NULL would match it.
    @Test
    void eachKeySaysWhetherNullMatches() {
        final Bound end = call(">", TIME, LOW);
        final Bound same = call("not_distinct_from", new Bound.Column(4, CdbType.SYMBOL),
                new Bound.Column(0, CdbType.VARCHAR));
        assertThat(span(KEY, end).nullMatches()).containsExactly(false);
        assertThat(span(same, end).nullMatches()).containsExactly(true);
        assertThat(span(same, end).leftKeys()).containsExactly(0);
        assertThat(span(same, end).rightKeys()).containsExactly(1);
        assertThat(span(KEY, end, same).nullMatches()).containsExactly(false, true);
        assertThat(span(same, end, KEY).nullMatches()).containsExactly(true, false);
        assertThat(span(same, end, KEY).equality()).isSameAs(same);
        final Bound instant = call("not_distinct_from", TIME, LOW);
        assertThat(span(KEY, instant)).isNull();
        assertThat(span(instant, end).rightKeys()).containsExactly(0);
        assertThat(span(call("distinct_from", new Bound.Column(0, CdbType.LONG),
                new Bound.Column(4, CdbType.LONG)), end)).isNull();
    }

    /// JSON, whose equal values hash apart, is no key.
    @Test
    void jsonIsNoKey() {
        assertThat(span(call(">", TIME, LOW), key(CdbType.JSON, CdbType.JSON))).isNull();
    }

    /// A BOOLEAN is a key like the others.
    @Test
    void aBooleanIsAKey() {
        assertThat(span(call(">", TIME, LOW), key(CdbType.BOOLEAN, CdbType.BOOLEAN))).isNotNull();
    }

    /// JSON beside text compares by value, whichever side it is on.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void jsonBesideTextIsNoKey(final boolean onLeft) {
        assertThat(span(call(">", TIME, LOW), onLeft ? key(CdbType.JSON, CdbType.VARCHAR)
                : key(CdbType.VARCHAR, CdbType.JSON))).isNull();
    }
}
