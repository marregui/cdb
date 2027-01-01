package dev.marregui.cdb.internal.plan;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;

/// What an expression reads, asked of each kind of expression: its columns and its subqueries.
class BoundTest {

    private static final Bound.Subquery FIRST = subquery(1);
    private static final Bound.Subquery SECOND = subquery(2);
    private static final Bound.Subquery THIRD = subquery(3);

    private static Bound.Subquery subquery(final int pos) {
        return new Bound.Subquery(new Plan.Source("each_rows", List.of(), List.of(new Field("x", CdbType.LONG))), pos);
    }

    private static Bound column(final int index) {
        return new Bound.Column(index, CdbType.LONG);
    }

    private static Bound in(final Bound operand, final Bound.Subquery query) {
        return new Bound.Call("in_query", List.of(operand, new Bound.Constant(query, CdbType.LONG)), CdbType.BOOLEAN);
    }

    private static int[] span(final Bound b) {
        final int[] span = {Integer.MAX_VALUE, -1};
        Bound.columns(b, span);
        return span;
    }

    private static boolean[] marks(final Bound b) {
        final boolean[] need = new boolean[8];
        ColumnUse.mark(b, need);
        return need;
    }

    /// An aggregate reads the columns of its arguments, and holds their subqueries.
    @Test
    void anAggregateReadsItsArguments() {
        final Bound agg = new Bound.Agg("count", List.of(in(column(5), FIRST), in(column(2), SECOND)), false,
                CdbType.LONG);
        assertThat(span(agg)).containsExactly(2, 5);
        assertThat(marks(agg)).containsExactly(false, false, true, false, false, true, false, false);
        assertThat(Bound.Subquery.of(agg)).containsExactly(FIRST, SECOND);
    }

    /// A window call reads its arguments, its PARTITION BY and its ORDER BY; its subqueries are those of the first two.
    @Test
    void aWindowCallReadsItsArgumentsPartitionAndOrder() {
        final Bound window = new Bound.WindowCall("lag", List.of(in(column(3), FIRST)),
                List.of(in(column(6), SECOND), in(column(4), THIRD)), List.of(new Plan.SortKey(3, false),
                        new Plan.SortKey(5, true)), CdbType.LONG);
        assertThat(span(window)).containsExactly(3, 6);
        assertThat(marks(window)).containsExactly(false, false, false, true, true, true, true, false);
        assertThat(Bound.Subquery.of(window)).containsExactly(FIRST, SECOND, THIRD);
    }

    /// A constant and a call without arguments read nothing, and the span stays as it was.
    @Test
    void aConstantReadsNothing() {
        for (final Bound b : List.of(new Bound.Constant(1L, CdbType.LONG),
                new Bound.Call("now", List.of(), CdbType.TIMESTAMP))) {
            assertThat(span(b)).containsExactly(Integer.MAX_VALUE, -1);
            assertThat(marks(b)).containsOnly(false);
            assertThat(Bound.Subquery.of(b)).isEmpty();
        }
    }
}
