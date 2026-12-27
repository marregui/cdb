package dev.marregui.cdb.internal.agg;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The lengths a percentile group's value list grows to near the largest array, where a sum of two sizes is negative.
class ValueListGrowthTest {

    private static final int HALF = 1 << 30;

    /// A group's first list holds 8 values and a full one doubles; from 2^30 values it still grows, to a length an
    /// int holds.
    @Test
    void growsByDoublingToTheLargestLength() {
        assertThat(Values.room((long[]) null, 1L)).hasSize(8);
        assertThat(Values.grownCapacity(8, 9L)).isEqualTo(16);
        assertThat(Values.grownCapacity(HALF, HALF + 1L)).isBetween(HALF + 1, Integer.MAX_VALUE);
    }

    /// A merge to 2^31 values is refused for either kind of list, and for a group that has no list yet.
    @Test
    void refusesMoreValuesThanAnArrayHolds() {
        final long merged = 2L * HALF;
        assertThatThrownBy(() -> Values.room(new double[0], merged))
                .isInstanceOf(CdbException.class).hasMessageContaining("cannot hold more values");
        assertThatThrownBy(() -> Values.room(new long[0], merged))
                .isInstanceOf(CdbException.class).hasMessageContaining("cannot hold more values");
        assertThatThrownBy(() -> Values.room((long[]) null, merged))
                .isInstanceOf(CdbException.class).hasMessageContaining("cannot hold more values");
    }
}
