package dev.marregui.cdb.internal.agg;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Aggregate;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/// Every aggregate [Aggregates#cannotFail] answers true for is created, takes a value and a NULL, and writes a full
/// and an empty group without failing, over every function, input type, output type and DISTINCT. The planner moves
/// a WHERE term below an aggregate's join on that answer, so an aggregate it is wrong about fails, or stops failing,
/// on rows the term no longer lets through.
class AggregatesCannotFailTest {

    private static final List<String> FUNCTIONS = Stream.concat(
            Arrays.stream(Aggregate.values()).map(Aggregate::sqlName), Stream.of("no_such_aggregate")).toList();

    /// Each aggregate answered true runs its whole life on a value and a NULL; the grid holds at least one of each
    /// answer for every function the true list names.
    @Test
    void aggregateThatCannotFailRunsOnEveryInput() {
        int accepted = 0;
        for (final Bound.Agg agg : grid()) {
            if (Aggregates.cannotFail(agg)) {
                accepted++;
                assertThatCode(() -> run(agg)).as(agg.toString()).doesNotThrowAnyException();
            }
        }
        assertThat(accepted).isGreaterThan(0);
    }

    /// An average of any number or timestamp is answered true, the nanosecond one included, and a sum of DOUBLEs; a
    /// sum kept as a LONG is not, as its total can leave the range of one.
    @Test
    void anAverageOfEveryNumberIsAccepted() {
        for (final CdbType in : List.of(CdbType.LONG, CdbType.DOUBLE, CdbType.TIMESTAMP, CdbType.TIMESTAMP_NS)) {
            final List<Bound> args = List.of(new Bound.Column(0, in));
            assertThat(Aggregates.cannotFail(new Bound.Agg("avg", args, false, CdbType.DOUBLE))).as("avg of %s", in)
                    .isTrue();
            assertThat(Aggregates.cannotFail(new Bound.Agg("sum", args, false, CdbType.DOUBLE))).as("sum of %s", in)
                    .isEqualTo(in == CdbType.DOUBLE);
        }
    }

    /// The aggregates with a failing path, on their type, their constants or DISTINCT, are answered false.
    @Test
    void aggregateThatCanFailIsNot() {
        final Bound value = new Bound.Column(0, CdbType.DOUBLE);
        final Bound text = new Bound.Column(0, CdbType.VARCHAR);
        final Bound flag = new Bound.Column(0, CdbType.BOOLEAN);
        final Bound fraction = new Bound.Constant(2.0, CdbType.DOUBLE);
        assertThat(Aggregates.cannotFail(new Bound.Agg("sum", List.of(text), false, CdbType.DOUBLE))).isFalse();
        assertThat(Aggregates.cannotFail(new Bound.Agg("min", List.of(flag), false, CdbType.BOOLEAN))).isFalse();
        assertThat(Aggregates.cannotFail(new Bound.Agg("count", List.of(value), false, CdbType.VARCHAR))).isFalse();
        assertThat(Aggregates.cannotFail(new Bound.Agg("count", List.of(value), true, CdbType.LONG))).isFalse();
        assertThat(Aggregates.cannotFail(new Bound.Agg("sum", List.of(), false, CdbType.DOUBLE))).isFalse();
        assertThat(Aggregates.cannotFail(new Bound.Agg("approx_percentile", List.of(value, fraction), false,
                CdbType.DOUBLE))).isFalse();
    }

    private static List<Bound.Agg> grid() {
        final List<Bound.Agg> aggs = new ArrayList<>();
        for (final String function : FUNCTIONS) {
            for (final CdbType out : CdbType.values()) {
                for (final boolean distinct : new boolean[] {false, true}) {
                    aggs.add(new Bound.Agg(function, List.of(), distinct, out));
                    for (final CdbType in : CdbType.values()) {
                        aggs.add(new Bound.Agg(function, List.of(new Bound.Column(0, in)), distinct, out));
                    }
                }
            }
        }
        return aggs;
    }

    private static void run(final Bound.Agg agg) {
        final Accumulator acc = Aggregates.create(agg);
        acc.ensure(2);
        final Vector in = agg.args().isEmpty() ? null : values(agg.args().getFirst().type());
        acc.add(0, in, 0);
        acc.add(0, in, 1);
        final Vector out = Vector.of(agg.type(), 2);
        acc.write(0, out, 0);
        acc.write(1, out, 1);
    }

    // row 0 a value of the type, row 1 NULL
    private static Vector values(final CdbType type) {
        final Vector v = Vector.of(type, 2);
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> v.setLong(0, 42L);
            case DOUBLE -> v.setDouble(0, 1.5);
            case BOOLEAN -> v.setBoolean(0, true);
            case SYMBOL, VARCHAR, JSON -> v.setText(0, "{}");
            case UUID -> v.setUuid(0, 1L, 2L);
            case DOUBLE_ARRAY, LONG_ARRAY -> v.startArray(0);
            case BINARY -> v.setBinary(0, new byte[] {-1, 0});
        }
        v.setNull(1);
        return v;
    }
}
