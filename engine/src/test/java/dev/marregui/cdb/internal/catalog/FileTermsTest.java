package dev.marregui.cdb.internal.catalog;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A part of a file is skipped only when its smallest and largest value show that no row of it meets a term.
class FileTermsTest {

    private static final int COLUMN = 1;

    /// A part with values from 10 to 20 against each comparison with a constant below, at and above its ends.
    @ParameterizedTest
    @CsvSource({
            "EQ, 9, false", "EQ, 10, true", "EQ, 20, true", "EQ, 21, false",
            "LT, 10, false", "LT, 11, true", "LE, 9, false", "LE, 10, true",
            "GT, 20, false", "GT, 19, true", "GE, 21, false", "GE, 20, true",
            "NE, 10, true", "NE, 99, true"
    })
    void aPartIsReadWhenItsRangeMayMeetTheTerm(final Compare op, final long constant, final boolean read) {
        final Vector range = Vector.of(CdbType.LONG, 2);
        range.setLong(0, 10L);
        range.setLong(1, 20L);

        assertThat(terms(op, constant).mayMatch(COLUMN, range)).isEqualTo(read);
        assertThat(terms(op, constant).mayMatch(COLUMN + 1, range)).as("another column").isTrue();
    }

    /// A part without a range holds only NULLs, which no comparison keeps, so each comparison asks for the range.
    @ParameterizedTest
    @EnumSource(Compare.class)
    void aPartOfNullsIsNeverRead(final Compare op) {
        assertThat(terms(op, 1L).bounds(COLUMN)).isTrue();
        assertThat(terms(op, 1L).bounds(COLUMN + 1)).isFalse();
        assertThat(terms(op, 1L).mayMatch(COLUMN, null)).isFalse();
        assertThat(terms(op, 1L).mayMatch(COLUMN + 1, null)).as("another column").isTrue();
    }

    /// The range of a BOOLEAN column excludes nothing, and a type without an order is refused.
    @Test
    void typesWithoutARangeSkipNothing() {
        assertThat(terms(Compare.EQ, 1L).mayMatch(COLUMN, Vector.of(CdbType.BOOLEAN, 2))).isTrue();
        assertThatThrownBy(() -> terms(Compare.EQ, 1L).mayMatch(COLUMN, Vector.of(CdbType.LONG_ARRAY, 2)))
                .isInstanceOf(CdbException.class).hasMessage("cannot order by an array [type=LONG[]]");
    }

    private static FileTerms terms(final Compare op, final long constant) {
        return new FileTerms(List.of(new Plan.ScanTerm(COLUMN, op, constant, 0.0, null)));
    }
}
