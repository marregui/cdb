package dev.marregui.cdb.internal.json;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The lengths JSON's arrays grow to near the largest array, where a doubled int is negative.
class JsonGrowthTest {

    private static final int HALF = 1 << 30;

    /// The array doubles, or takes the length asked for when that is more; past 2^30 it takes the largest length.
    @Test
    void aNameOrDigitArrayGrowsToTheLargestLength() {
        assertThat(JsonNameScope.grow(16, 17)).isEqualTo(32);
        assertThat(JsonNameScope.grow(16, 100)).isEqualTo(100);
        assertThat(JsonNameScope.grow(HALF, HALF + 1)).isEqualTo(Integer.MAX_VALUE - 8);
    }

    /// An edited value's array doubles, still grows from 2^30, and is refused at 2^31.
    @Test
    void anEditedValueGrowsToTheLargestLengthAndIsRefusedPastIt() {
        assertThat(JsonEdit.grow(16, 17L)).isEqualTo(32);
        assertThat(JsonEdit.grow(HALF, HALF + 1L)).isBetween(HALF + 1, Integer.MAX_VALUE);
        assertThatThrownBy(() -> JsonEdit.grow(HALF, 1L << 31))
                .isInstanceOf(CdbException.class).hasMessageContaining("over the largest array");
    }
}
