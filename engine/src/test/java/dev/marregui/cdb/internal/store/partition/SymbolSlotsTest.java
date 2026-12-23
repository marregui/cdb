package dev.marregui.cdb.internal.store.partition;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The hash slots of a dictionary: a power of two over twice its keys, up to the largest array length.
class SymbolSlotsTest {

    @Test
    void slotsAreAPowerOfTwoOverTwiceTheKeys() {
        assertThat(SymbolTable.slotsFor(0)).isEqualTo(64);
        assertThat(SymbolTable.slotsFor(16)).isEqualTo(64);
        assertThat(SymbolTable.slotsFor(32)).isEqualTo(128);
        assertThat(SymbolTable.slotsFor((1 << 28) - 1)).isEqualTo(1 << 29);
        assertThat(SymbolTable.slotsFor(1 << 28)).isEqualTo(1 << 30);
        assertThat(SymbolTable.slotsFor(1 << 29)).isEqualTo(1 << 30);
    }

    @Test
    void refusesMoreKeysThanItHasSlotsFor() {
        assertThatThrownBy(() -> SymbolTable.slotsFor((1 << 29) + 1))
                .isInstanceOf(CdbException.class).hasMessageContaining("over capacity");
        assertThatThrownBy(() -> SymbolTable.slotsFor(Integer.MAX_VALUE))
                .isInstanceOf(CdbException.class).hasMessageContaining("over capacity");
    }
}
