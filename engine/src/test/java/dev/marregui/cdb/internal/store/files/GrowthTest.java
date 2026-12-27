package dev.marregui.cdb.internal.store.files;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// An array doubles up to the largest one, where a doubled int is negative.
class GrowthTest {

    /// A length doubles, stops at the largest array's, and is refused from there with a message that names what the
    /// array holds.
    @Test
    void doublesUpToTheLargestArray() {
        assertThat(Growth.doubled(16, "fields")).isEqualTo(32);
        assertThat(Growth.doubled(1 << 30, "fields")).isEqualTo(Integer.MAX_VALUE - 8);
        assertThatThrownBy(() -> Growth.doubled(Integer.MAX_VALUE - 8, "fields"))
                .isInstanceOf(CdbException.class).hasMessageContaining("refuse fields over the largest array");
    }
}
