package dev.marregui.cdb.internal.agg;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What [Aggregates] refuses to run: arguments the binder should have refused before, and constants only it reads.
class AggregatesRefusalTest {

    private static final Bound NUMBER = new Bound.Column(0, CdbType.LONG);

    /// A type the aggregate has no accumulator for names the function and the type.
    @ParameterizedTest
    @CsvSource({
        "sum, VARCHAR", "avg, UUID", "stddev, TIMESTAMP", "min, BOOLEAN", "max, LONG_ARRAY", "array_elem_sum, LONG",
        "approx_median, VARCHAR", "count_distinct, DOUBLE_ARRAY"
    })
    void typeWithoutAnAccumulator(final String function, final CdbType type) {
        assertRefused(function, false, "[function=" + function + ", type=" + type + ']', new Bound.Column(0, type));
    }

    /// The continuous percentile of a text is refused though its fraction is sound.
    @Test
    void continuousPercentileOfText() {
        assertRefused("percentile_cont", false, "type=VARCHAR", new Bound.Column(0, CdbType.VARCHAR), constant(0.5));
    }

    /// DISTINCT is for `count` alone, and only `count` takes no argument.
    @Test
    void distinctAndMissingArgument() {
        assertRefused("sum", true, "DISTINCT", NUMBER);
        assertRefused("sum", false, "without its argument");
    }

    /// A percentile's fraction is a constant number in [0, 1].
    @ParameterizedTest
    @ValueSource(strings = {"approx_percentile", "percentile_disc", "percentile_cont"})
    void fraction(final String function) {
        assertRefused(function, false, "without its fraction", NUMBER);
        assertRefused(function, false, "non-constant", NUMBER, NUMBER);
        assertRefused(function, false, "non-constant", NUMBER, new Bound.Constant("0.5", CdbType.VARCHAR));
        assertRefused(function, false, "percentile=-0.1", NUMBER, constant(-0.1));
        assertRefused(function, false, "percentile=1.1", NUMBER, constant(1.1));
        assertRefused(function, false, "percentile=NaN", NUMBER, constant(Double.NaN));
    }

    /// A precision is a whole number from 0 to 5, the significant digits kept.
    @ParameterizedTest
    @ValueSource(doubles = {-1.0, 1.5, 6.0})
    void precision(final double precision) {
        assertRefused("approx_median", false, "precision=" + precision, NUMBER, constant(precision));
        assertRefused("approx_percentile", false, "precision=" + precision, NUMBER, constant(0.5),
                constant(precision));
    }

    /// A number is written only as a number or a time.
    @ParameterizedTest
    @EnumSource(value = CdbType.class, names = {"VARCHAR", "BOOLEAN", "UUID", "LONG_ARRAY"})
    void numberIsNotWrittenAsAnotherType(final CdbType type) {
        final Vector out = Vector.of(type, 1);
        assertThatThrownBy(() -> Aggregates.writeLong(1L, out, 0)).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> Aggregates.writeDouble(1.0, out, 0)).isInstanceOf(CdbException.class);
    }

    /// A number written as the other numeric type keeps its NULL.
    @Test
    void numberIsConvertedWithItsNull() {
        final Vector doubles = Vector.of(CdbType.DOUBLE, 2);
        Aggregates.writeLong(3L, doubles, 0);
        Aggregates.writeLong(Vector.NULL_LONG, doubles, 1);
        assertThat(doubles.getDouble(0)).isEqualTo(3.0);
        assertThat(doubles.isNull(1)).isTrue();
        final Vector longs = Vector.of(CdbType.LONG, 2);
        Aggregates.writeDouble(3.9, longs, 0);
        Aggregates.writeDouble(Double.NaN, longs, 1);
        assertThat(longs.getLong(0)).isEqualTo(3L);
        assertThat(longs.isNull(1)).isTrue();
    }

    private static void assertRefused(
            final String function,
            final boolean distinct,
            final String fragment,
            final Bound... args
    ) {
        assertThatThrownBy(() -> Aggregates.create(new Bound.Agg(function, List.of(args), distinct, CdbType.DOUBLE)))
                .as(function).isInstanceOf(CdbException.class).hasMessageContaining(fragment);
    }

    private static Bound constant(final double value) {
        return new Bound.Constant(value, CdbType.DOUBLE);
    }
}
