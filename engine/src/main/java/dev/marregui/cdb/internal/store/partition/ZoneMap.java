package dev.marregui.cdb.internal.store.partition;

import java.lang.foreign.MemorySegment;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.Uuids;

/**
 * The smallest and largest key of each block of {@link #BLOCK_ROWS} rows of one fixed-width column of a
 * {@link Version}, NULLs left out, so a scan's filter skips a block no row of which can match and keeps a block
 * every row of which does without reading it. Values are compared as keys: a LONG or TIMESTAMP is its own key; a
 * DOUBLE's key is {@link #doubleKey}, ordered as {@link Double#compare} orders the values; a UUID's is its high half,
 * which serves equality alone. Whether a block holds a NULL (a LONG's {@link Long#MIN_VALUE}, a DOUBLE's NaN) is
 * kept beside its bounds.
 * <p>
 * A block's bounds are read from the mapped column the first time a scan meets the block, so a scan of a few blocks
 * reads only those. One map serves every reader thread of its version: two threads that race on a block read equal
 * bounds, and either publication stands. A version that appends in place to another starts from the other's map:
 * the whole blocks below the other's row count hold the same rows, and only the rest are read again.
 */
final class ZoneMap {

    /** The keys of a column: what orders its values in the bounds, and which of them are NULL. */
    enum Keys {
        LONG,
        DOUBLE,
        /** The high halves of a UUID column, for equality alone: their order is not the order of the values. */
        UUID_HIGH
    }

    /** How far a filter can trust a block's bounds for one comparison. */
    enum Verdict {
        /** No row of the block is kept: it is skipped. */
        NONE,
        /** Some rows may be kept: each row is read. */
        SOME,
        /** Every row is kept: none is read. */
        ALL
    }

    /** Rows per block, a power of two; set by the design (4,096), its scan gain not measured on its own. */
    static final int BLOCK_SHIFT = 12;
    static final int BLOCK_ROWS = 1 << BLOCK_SHIFT;

    private static final long EXPONENT_BITS = 0x7FF0_0000_0000_0000L;

    private final long rows;
    private final Keys keys;
    // per block, null until the first scan that meets it; written by any reader thread, read by every one
    private final AtomicReferenceArray<Zone> zones;
    // the blocks taken built from the version this one appends to
    private final int carried;

    private ZoneMap(final long rows, final Keys keys, final AtomicReferenceArray<Zone> zones,
            final int carried) {
        this.rows = rows;
        this.keys = keys;
        this.zones = zones;
        this.carried = carried;
    }

    /** An empty zone map of the first {@code rows} rows of a column. */
    static ZoneMap of(final long rows, final Keys keys) {
        return new ZoneMap(rows, keys, new AtomicReferenceArray<>(blocks(rows)), 0);
    }

    /**
     * The zone map of the first {@code rows} rows of a column whose first {@code old.rows} rows are {@code old}'s:
     * each whole block of {@code old} it has built is taken as it is. {@code rows} is at least {@code old.rows}.
     */
    static ZoneMap carrying(final ZoneMap old, final long rows) {
        assert rows >= old.rows : "rows=" + rows + ", old=" + old.rows;
        final AtomicReferenceArray<Zone> zones = new AtomicReferenceArray<>(blocks(rows));
        int carried = 0;
        for (int b = 0; b < (int) (old.rows >>> BLOCK_SHIFT); b++) {
            final Zone zone = old.zones.get(b);
            if (zone != null) {
                zones.set(b, zone);
                carried++;
            }
        }
        return new ZoneMap(rows, old.keys, zones, carried);
    }

    /**
     * The key of a DOUBLE given its raw bits: keys order as {@link Double#compare} orders the values that are not NaN,
     * {@code -0.0} below {@code 0.0}.
     */
    static long doubleKey(final long bits) {
        return bits ^ ((bits >> 63) & Long.MAX_VALUE);
    }

    /** True when the raw bits of a DOUBLE are a NaN, of any sign or payload. */
    static boolean isNaN(final long bits) {
        return (bits & Long.MAX_VALUE) > EXPONENT_BITS;
    }

    /** The blocks this map read from its column, not counting those it carried. */
    @TestOnly
    int built() {
        int present = 0;
        for (int b = 0; b < zones.length(); b++) {
            present += zones.get(b) == null ? 0 : 1;
        }
        return present - carried;
    }

    /**
     * What a filter keeping the keys of {@code [low, high]} ({@code low > high}: none), or every key outside it
     * when {@code outside}, and every NULL when {@code nulls}, can conclude about {@code block} of {@code column},
     * the mapped column of this map.
     */
    Verdict verdict(final MemorySegment column, final int block, final long low, final long high,
            final boolean outside, final boolean nulls) {
        return zone(column, block).verdict(low, high, outside, nulls);
    }

    /**
     * What {@link #verdict(MemorySegment, int, long, long, boolean, boolean)} concludes about a block whose keys lie in
     * {@code [lo, hi]}, {@code lo > hi} when every row is NULL, and which holds a NULL when {@code hasNull}.
     */
    static Verdict verdict(final long lo, final long hi, final boolean hasNull, final long low, final long high,
            final boolean outside, final boolean nulls) {
        if (lo > hi) {
            return nulls ? Verdict.ALL : Verdict.NONE;
        }
        final boolean noneInside = low > high || hi < low || lo > high;
        final boolean allInside = !noneInside && low <= lo && hi <= high;
        if (outside ? noneInside : allInside) {
            return hasNull && !nulls ? Verdict.SOME : Verdict.ALL;
        }
        if (outside ? allInside : noneInside) {
            return hasNull && nulls ? Verdict.SOME : Verdict.NONE;
        }
        return Verdict.SOME;
    }

    /** The bounds of {@code block} of {@code column}, the mapped column of this map. */
    Zone zone(final MemorySegment column, final int block) {
        Zone zone = zones.get(block);
        if (zone == null) {
            zone = read(column, block);
            zones.set(block, zone);
        }
        return zone;
    }

    private Zone read(final MemorySegment column, final int block) {
        final long end = Math.min(rows, (long) (block + 1) << BLOCK_SHIFT);
        long low = Long.MAX_VALUE;
        long high = Long.MIN_VALUE;
        boolean nulls = false;
        final boolean doubles = keys == Keys.DOUBLE;
        final boolean uuids = keys == Keys.UUID_HIGH;
        final long width = uuids ? Uuids.BYTES : Long.BYTES;
        for (long row = (long) block << BLOCK_SHIFT; row < end; row++) {
            final long bits = column.get(Version.LONG_LE, row * width);
            if (doubles ? isNaN(bits) : bits == Long.MIN_VALUE
                    && (!uuids || column.get(Version.LONG_LE, row * width + Long.BYTES) == Uuids.NULL_HALF)) {
                nulls = true;
            } else {
                final long key = doubles ? doubleKey(bits) : bits;
                low = Math.min(low, key);
                high = Math.max(high, key);
            }
        }
        return new Zone(low, high, nulls);
    }

    private static int blocks(final long rows) {
        return (int) ((rows + BLOCK_ROWS - 1) >>> BLOCK_SHIFT);
    }

    /** One block's smallest and largest key, {@code min > max} when every row is NULL, and whether one is. */
    record Zone(long min, long max, boolean hasNull) {

        private Verdict verdict(final long low, final long high, final boolean outside, final boolean nulls) {
            return ZoneMap.verdict(min, max, hasNull, low, high, outside, nulls);
        }
    }
}
