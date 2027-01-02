package dev.marregui.cdb.internal.planner;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.sql.Parser;

import static org.assertj.core.api.Assertions.assertThat;

/// The place of NULL in the sort key of an order item, for a query and for a view of a release that ordered it in
/// another way.
class SortKeyTest {

    /// A query takes what the item says. Such a view keeps NULL as the smallest value, and as the largest DOUBLE,
    /// whatever its text leaves out; a plan names the place where it is not that of the largest value.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "x; '$0'; '$0 NULLS FIRST'", "x DESC; '$0 desc'; '$0 desc NULLS LAST'", "d; '$1'; '$1'",
        "d DESC; '$1 desc'; '$1 desc'", "x NULLS FIRST; '$0 NULLS FIRST'; '$0 NULLS FIRST'",
        "x DESC NULLS LAST; '$0 desc NULLS LAST'; '$0 desc NULLS LAST'"})
    void aViewOfAnOlderReleaseKeepsItsOrder(final String item, final String query, final String view) {
        final String from = " FROM (SELECT x, x / 2.0 d FROM long_sequence(3))";
        final String sql = "SELECT x, d" + from + " ORDER BY " + item;
        assertThat(plan(sql)).contains("Sort [" + query + ']');
        assertThat(ScopedValue.where(NullAsFalse.RULE, new NullAsFalse()).call(() -> plan(sql)))
                .contains("Sort [" + view + ']');
        final String window = "SELECT row_number() OVER (ORDER BY " + item + ") r" + from;
        assertThat(ScopedValue.where(NullAsFalse.RULE, new NullAsFalse()).call(() -> plan(window)))
                .contains("order=[" + view + ']');
    }

    private static String plan(final String sql) {
        return PlanText.of(Planner.planned(Parser.parse(sql), _ -> null, 0L).plan());
    }
}
