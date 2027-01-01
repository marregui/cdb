package dev.marregui.cdb.internal.expr;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [UuidSet] past its first table.
class UuidSetTest {

    private static final int COUNT = 1_000;

    /// Every UUID added is held after the table grew, one added twice takes no room, and its neighbours that differ in
    /// one half are not held.
    @Test
    void holdsWhatWasAddedAcrossGrowth() {
        final UuidSet set = new UuidSet();
        final long empty = set.heapBytes();
        for (int pass = 0; pass < 2; pass++) {
            for (long i = 0; i < COUNT; i++) {
                set.add(i, -i);
            }
        }
        for (long i = 0; i < COUNT; i++) {
            assertThat(set.contains(i, -i)).as("uuid %d", i).isTrue();
            assertThat(set.contains(i, 1 - i)).as("low half of %d", i).isFalse();
            assertThat(set.contains(i + COUNT, -i)).as("high half of %d", i).isFalse();
        }
        // 16 slots doubled until at most half of them are taken
        assertThat(set.heapBytes()).isEqualTo(empty * 2_048 / 16);
    }
}
