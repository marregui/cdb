package dev.marregui.cdb.internal.store.partition;

import java.lang.foreign.MemorySegment;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.Uuids;

import static org.assertj.core.api.Assertions.assertThat;

/// The zone map of a UUID column: its keys are the high halves, and it rules a block out for an equality.
class ZoneMapUuidTest {

    private static final int ROWS = 2 * ZoneMap.BLOCK_ROWS;

    /// A block none of whose high halves is the wanted one is skipped; one that spans it is read.
    @Test
    void skipsABlockWithoutTheHighHalf() {
        final MemorySegment column = column();
        final ZoneMap map = ZoneMap.of(ROWS, ZoneMap.Keys.UUID_HIGH);
        assertThat(verdict(map, column, 0, ZoneMap.BLOCK_ROWS)).isEqualTo(ZoneMap.Verdict.NONE);
        assertThat(verdict(map, column, 1, ZoneMap.BLOCK_ROWS)).isEqualTo(ZoneMap.Verdict.SOME);
        assertThat(verdict(map, column, 1, 7L)).isEqualTo(ZoneMap.Verdict.NONE);
    }

    /// Only a value with both halves reserved is NULL, which no constant equals: a block with one is skipped, a block
    /// with the reserved high half beside another low half has that half as a key.
    @Test
    void takesOnlyBothReservedHalvesAsNull() {
        final MemorySegment column = column();
        set(column, 3, Uuids.NULL_HALF, Uuids.NULL_HALF);
        assertThat(verdict(ZoneMap.of(ROWS, ZoneMap.Keys.UUID_HIGH), column, 0, Uuids.NULL_HALF))
                .isEqualTo(ZoneMap.Verdict.NONE);
        set(column, 3, Uuids.NULL_HALF, 1L);
        final ZoneMap map = ZoneMap.of(ROWS, ZoneMap.Keys.UUID_HIGH);
        assertThat(verdict(map, column, 0, ROWS)).isEqualTo(ZoneMap.Verdict.NONE);
        assertThat(verdict(map, column, 0, Uuids.NULL_HALF)).isEqualTo(ZoneMap.Verdict.SOME);
    }

    /// A column whose high halves are the row numbers and whose low halves are far outside them.
    private static MemorySegment column() {
        final MemorySegment column = MemorySegment.ofArray(new long[2 * ROWS]);
        for (int row = 0; row < ROWS; row++) {
            set(column, row, row, -1L - row);
        }
        return column;
    }

    private static void set(final MemorySegment column, final int row, final long high, final long low) {
        column.set(Version.LONG_LE, (long) row * Uuids.BYTES, high);
        column.set(Version.LONG_LE, (long) row * Uuids.BYTES + Long.BYTES, low);
    }

    private static ZoneMap.Verdict verdict(final ZoneMap map, final MemorySegment column, final int block,
            final long high) {
        return map.verdict(column, block, high, high, false, false);
    }
}
