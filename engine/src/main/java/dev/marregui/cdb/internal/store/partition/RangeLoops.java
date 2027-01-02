package dev.marregui.cdb.internal.store.partition;

import java.lang.foreign.MemorySegment;

/**
 * The loops of a filter over the rows of one block of a LONG, TIMESTAMP or DOUBLE column: each keeps the rows whose key
 * ({@link ZoneMap}) is in a range, or out of it, and either every NULL and NaN or none, and writes their offsets in
 * ascending order.
 *
 * <p>While few rows are kept, 64 at a time become the bits of a {@code long}, with no write for a row that is dropped.
 * What the block's {@link ZoneMap.Zone} says leaves one comparison a row in most blocks: a bound that no value of the
 * block passes is not tested. Once more rows of a group are kept, the rest goes row by row, without a jump, so that the
 * time does not depend on how many are kept.
 *
 * <p>Nanoseconds a row on one thread of an Apple M2 Max, 2027-01-02, against one bound, by the share of the rows kept:
 *
 * <pre>
 *                            1 %   10 %   50 %   99 %
 * LONG, 64 at a time        0.37   1.16   3.84   1.71
 * LONG, row by row          0.83   0.83   0.83   0.83
 * DOUBLE, 64 at a time      0.43   1.38   4.78   1.71
 * DOUBLE, row by row        1.05   1.05   1.05   1.05
 * </pre>
 */
final class RangeLoops {

    /** Rows to a mask. */
    private static final int GROUP = Long.SIZE;
    // the rows kept of a group after which the rest goes row by row: that is faster from 7 % on, and a group of a
    // column that keeps 5 % has this many seldom enough. With 4 such a column took 20 % longer
    private static final int MANY = GROUP / 8;

    private RangeLoops() {
    }

    /**
     * Writes the offsets from {@code from} of the rows of {@code [row, end)} that are kept to {@code sel} from
     * {@code kept} on, and answers how many it then holds. The rows lie in one block, whose bounds {@code zone} has;
     * {@code sel} has room for the rows. A NULL or NaN is kept when {@code nulls} is set.
     */
    static int keep(
            final MemorySegment segment,
            final ZoneMap.Zone zone,
            final boolean doubles,
            final long from,
            final long row,
            final long end,
            final long lo,
            final long hi,
            final boolean outside,
            final boolean nulls,
            final int[] sel,
            final int kept
    ) {
        final Test test = test(zone, doubles, lo, hi, outside, nulls);
        // an open end is no double: its key is that of a NaN
        final double low = doubles && zone.min() < lo ? value(lo) : Double.NEGATIVE_INFINITY;
        final double high = doubles && zone.max() > hi ? value(hi) : Double.POSITIVE_INFINITY;
        long next = row;
        int out = kept;
        while (test != Test.EACH && next + GROUP <= end) {
            final long at = next * Long.BYTES;
            long mask = switch (test) {
                case LONG_FROM -> longsFrom(segment, at, lo);
                case LONG_TO -> longsTo(segment, at, hi - 1L);
                case LONG_BETWEEN -> longsBetween(segment, at, lo, hi - lo + Long.MIN_VALUE);
                case LONG_EQUAL -> longsEqual(segment, at, lo);
                case DOUBLE_FROM -> doublesFrom(segment, at, low);
                case DOUBLE_TO -> doublesTo(segment, at, high);
                case DOUBLE_BETWEEN -> doublesFrom(segment, at, low) & doublesTo(segment, at, high);
                case EACH -> throw new AssertionError(test);
            };
            if (Long.bitCount(mask) >= MANY) {
                break;
            }
            final int base = (int) (next - from);
            while (mask != 0L) {
                sel[out++] = base + Long.numberOfTrailingZeros(mask);
                mask &= mask - 1L;
            }
            next += GROUP;
        }
        if (next == end) {
            // a loop often called for no row is compiled as one that hardly turns, and then takes 1.9 times as long
            return out;
        }
        final int first = (int) (next - from);
        final int count = (int) (end - next);
        final long at = next * Long.BYTES;
        final Range range = Range.of(zone, doubles, lo, hi, outside, nulls);
        return doubles ? eachDouble(segment, at, count, range, sel, first, out)
                : eachLong(segment, at, count, range, sel, first, out);
    }

    /**
     * {@link #keep} of the rows at the offsets {@code sel[start, end)} from {@code from}, which {@code zone}'s block
     * holds: writes those kept from {@code sel[kept]} on. {@code kept} is at most {@code start}, so that no offset is
     * lost before it is read.
     */
    static int keepOf(
            final MemorySegment segment,
            final ZoneMap.Zone zone,
            final boolean doubles,
            final long from,
            final int[] sel,
            final int start,
            final int end,
            final long lo,
            final long hi,
            final boolean outside,
            final boolean nulls,
            final int kept
    ) {
        final Range range = Range.of(zone, doubles, lo, hi, outside, nulls);
        return doubles ? survivingDoubles(segment, from, sel, start, end, range, kept)
                : survivingLongs(segment, from, sel, start, end, range, kept);
    }

    /**
     * How many of {@code count} rows from byte {@code at} on have a LONG of {@code a} from {@code lowA} to
     * {@code spanA} above it, and a DOUBLE of {@code b} whose key is from {@code lowB} to {@code spanB} above it. Both
     * spans are at least 0, and no NULL's key is in either range. A distance below 0, or above its span, has a sign
     * bit in one of the two terms: of a distance of at least 0, less a span of at least 0, nothing overflows. Both
     * columns are read for every row, without a comparison, so the time does not depend on how many are kept.
     */
    static int countLongDouble(
            final MemorySegment a,
            final long lowA,
            final long spanA,
            final MemorySegment b,
            final long lowB,
            final long spanB,
            final long at,
            final int count
    ) {
        long dropped = 0L;
        for (int i = 0; i < count; i++) {
            final long x = a.get(Version.LONG_LE, at + (long) i * Long.BYTES) - lowA;
            final long y = ZoneMap.doubleKey(b.get(Version.LONG_LE, at + (long) i * Long.BYTES)) - lowB;
            dropped += (x | spanA - x | y | spanB - y) >>> 63;
        }
        return count - (int) dropped;
    }

    /** {@link #countLongDouble} of two DOUBLE columns. */
    static int countDoubles(
            final MemorySegment a,
            final long lowA,
            final long spanA,
            final MemorySegment b,
            final long lowB,
            final long spanB,
            final long at,
            final int count
    ) {
        long dropped = 0L;
        for (int i = 0; i < count; i++) {
            final long x = ZoneMap.doubleKey(a.get(Version.LONG_LE, at + (long) i * Long.BYTES)) - lowA;
            final long y = ZoneMap.doubleKey(b.get(Version.LONG_LE, at + (long) i * Long.BYTES)) - lowB;
            dropped += (x | spanA - x | y | spanB - y) >>> 63;
        }
        return count - (int) dropped;
    }

    /** {@link #countLongDouble} of two LONG or TIMESTAMP columns. */
    static int countLongs(
            final MemorySegment a,
            final long lowA,
            final long spanA,
            final MemorySegment b,
            final long lowB,
            final long spanB,
            final long at,
            final int count
    ) {
        long dropped = 0L;
        for (int i = 0; i < count; i++) {
            final long x = a.get(Version.LONG_LE, at + (long) i * Long.BYTES) - lowA;
            final long y = b.get(Version.LONG_LE, at + (long) i * Long.BYTES) - lowB;
            dropped += (x | spanA - x | y | spanB - y) >>> 63;
        }
        return count - (int) dropped;
    }

    /**
     * 1 when {@code key} is one of the {@code span + 1} keys from {@code low} on, else 0: the borrow of {@code span}
     * less the distance, both unsigned. It has no comparison, which the JIT may compile to a jump: one taken for half
     * the rows costs 3 ns a row.
     */
    static int within(final long key, final long low, final long span) {
        final long distance = key - low;
        return 1 ^ (int) ((~span & distance | (~span | distance) & span - distance) >>> 63);
    }

    // one small method per loop, so that an uncommon trap in one discards only its own compiled code. Each counts in
    // int from a byte offset: over long rows the JIT leaves a bounds check in the loop

    private static long doublesFrom(final MemorySegment segment, final long at, final double low) {
        long mask = 0L;
        for (int i = 0; i < GROUP; i++) {
            mask |= (segment.get(Version.DOUBLE_LE, at + (long) i * Double.BYTES) >= low ? 1L : 0L) << i;
        }
        return mask;
    }

    private static long doublesTo(final MemorySegment segment, final long at, final double high) {
        long mask = 0L;
        for (int i = 0; i < GROUP; i++) {
            mask |= (segment.get(Version.DOUBLE_LE, at + (long) i * Double.BYTES) <= high ? 1L : 0L) << i;
        }
        return mask;
    }

    // `count` rows from byte `at`, the first at offset `first`
    private static int eachDouble(
            final MemorySegment segment,
            final long at,
            final int count,
            final Range range,
            final int[] sel,
            final int first,
            final int kept
    ) {
        final long low = range.low();
        final long span = range.span();
        final int flip = range.flip();
        final boolean nullsDiffer = range.nullsDiffer();
        int out = kept;
        for (int i = 0; i < count; i++) {
            final long bits = segment.get(Version.LONG_LE, at + (long) i * Double.BYTES);
            sel[out] = first + i;
            final int keep = within(ZoneMap.doubleKey(bits), low, span) ^ flip;
            out += nullsDiffer && ZoneMap.isNaN(bits) ? keep ^ 1 : keep;
        }
        return out;
    }

    // eachDouble of a LONG or TIMESTAMP column
    private static int eachLong(
            final MemorySegment segment,
            final long at,
            final int count,
            final Range range,
            final int[] sel,
            final int first,
            final int kept
    ) {
        final long low = range.low();
        final long span = range.span();
        final int flip = range.flip();
        final boolean nullsDiffer = range.nullsDiffer();
        int out = kept;
        for (int i = 0; i < count; i++) {
            final long v = segment.get(Version.LONG_LE, at + (long) i * Long.BYTES);
            sel[out] = first + i;
            final int keep = within(v, low, span) ^ flip;
            out += nullsDiffer && v == Long.MIN_VALUE ? keep ^ 1 : keep;
        }
        return out;
    }

    private static boolean isZero(final long key) {
        return value(key) == 0.0;
    }

    // the values from `low` to `low` and `span`, which is given less 2^63 so that a signed comparison orders distances
    private static long longsBetween(final MemorySegment segment, final long at, final long low, final long span) {
        long mask = 0L;
        for (int i = 0; i < GROUP; i++) {
            final long distance = segment.get(Version.LONG_LE, at + (long) i * Long.BYTES) - low;
            mask |= (distance + Long.MIN_VALUE <= span ? 1L : 0L) << i;
        }
        return mask;
    }

    private static long longsEqual(final MemorySegment segment, final long at, final long value) {
        long mask = 0L;
        for (int i = 0; i < GROUP; i++) {
            mask |= (segment.get(Version.LONG_LE, at + (long) i * Long.BYTES) == value ? 1L : 0L) << i;
        }
        return mask;
    }

    // NULL is the smallest long, below every bound
    private static long longsFrom(final MemorySegment segment, final long at, final long low) {
        long mask = 0L;
        for (int i = 0; i < GROUP; i++) {
            mask |= (segment.get(Version.LONG_LE, at + (long) i * Long.BYTES) >= low ? 1L : 0L) << i;
        }
        return mask;
    }

    // the values up to the one after `before`, and not NULL, which less one is the largest long
    private static long longsTo(final MemorySegment segment, final long at, final long before) {
        long mask = 0L;
        for (int i = 0; i < GROUP; i++) {
            mask |= (segment.get(Version.LONG_LE, at + (long) i * Long.BYTES) - 1L <= before ? 1L : 0L) << i;
        }
        return mask;
    }

    private static int survivingDoubles(
            final MemorySegment segment,
            final long from,
            final int[] sel,
            final int start,
            final int end,
            final Range range,
            final int kept
    ) {
        final long low = range.low();
        final long span = range.span();
        final int flip = range.flip();
        final boolean nullsDiffer = range.nullsDiffer();
        int out = kept;
        for (int k = start; k < end; k++) {
            final int offset = sel[k];
            final long bits = segment.get(Version.LONG_LE, (from + offset) * Double.BYTES);
            sel[out] = offset;
            final int keep = within(ZoneMap.doubleKey(bits), low, span) ^ flip;
            out += nullsDiffer && ZoneMap.isNaN(bits) ? keep ^ 1 : keep;
        }
        return out;
    }

    private static int survivingLongs(
            final MemorySegment segment,
            final long from,
            final int[] sel,
            final int start,
            final int end,
            final Range range,
            final int kept
    ) {
        final long low = range.low();
        final long span = range.span();
        final int flip = range.flip();
        final boolean nullsDiffer = range.nullsDiffer();
        int out = kept;
        for (int k = start; k < end; k++) {
            final int offset = sel[k];
            final long v = segment.get(Version.LONG_LE, (from + offset) * Long.BYTES);
            sel[out] = offset;
            final int keep = within(v, low, span) ^ flip;
            out += nullsDiffer && v == Long.MIN_VALUE ? keep ^ 1 : keep;
        }
        return out;
    }

    private static Test test(
            final ZoneMap.Zone zone,
            final boolean doubles,
            final long lo,
            final long hi,
            final boolean outside,
            final boolean nulls
    ) {
        // what is out of a range is most of the rows; the smallest long is NULL, which no range of values holds
        if (outside || lo > hi || hi == Long.MIN_VALUE || nulls && zone.hasNull()) {
            return Test.EACH;
        }
        final boolean below = zone.min() < lo;
        final boolean above = zone.max() > hi;
        if (doubles) {
            // a comparison of doubles takes the two zeros for one, where their keys are not
            if (below && isZero(lo) || above && isZero(hi)) {
                return Test.EACH;
            }
            if (below && above) {
                return Test.DOUBLE_BETWEEN;
            }
            if (below) {
                return Test.DOUBLE_FROM;
            }
            return Test.DOUBLE_TO;
        }
        if (lo == hi) {
            return Test.LONG_EQUAL;
        }
        if (below && above) {
            return Test.LONG_BETWEEN;
        }
        if (below) {
            return Test.LONG_FROM;
        }
        return Test.LONG_TO;
    }

    // the double of a key: ZoneMap.doubleKey is its own inverse
    private static double value(final long key) {
        return Double.longBitsToDouble(ZoneMap.doubleKey(key));
    }

    /**
     * The rows to keep, for the loops without a jump: those whose key is one of the {@code span + 1} from {@code low}
     * on, or the others when {@code flip} is 1. No NULL's key is among those, so a NULL is kept with the others,
     * unless {@code nullsDiffer}.
     */
    record Range(long low, long span, int flip, boolean nullsDiffer) {

        private static final long LEAST_DOUBLE =
                ZoneMap.doubleKey(Double.doubleToRawLongBits(Double.NEGATIVE_INFINITY));
        private static final long MOST_DOUBLE = ZoneMap.doubleKey(Double.doubleToRawLongBits(Double.POSITIVE_INFINITY));

        /** The range for keys of {@code [least, most]}, among which no NULL's is. */
        static Range of(
                final long least,
                final long most,
                final long lo,
                final long hi,
                final boolean hasNull,
                final boolean outside,
                final boolean nulls
        ) {
            final long low = Math.max(lo, least);
            final long high = Math.min(hi, most);
            // no key is within an empty range: every one is within the whole range, turned round
            final boolean empty = low > high;
            final boolean others = outside != empty;
            return new Range(empty ? least : low, empty ? most - least : high - low, others ? 1 : 0,
                    hasNull && others != nulls);
        }

        private static Range of(
                final ZoneMap.Zone zone,
                final boolean doubles,
                final long lo,
                final long hi,
                final boolean outside,
                final boolean nulls
        ) {
            return of(doubles ? LEAST_DOUBLE : Long.MIN_VALUE + 1L, doubles ? MOST_DOUBLE : Long.MAX_VALUE, lo, hi,
                    zone.hasNull(), outside, nulls);
        }
    }

    /** What keeps a row of the block. */
    private enum Test {
        DOUBLE_BETWEEN,
        DOUBLE_FROM,
        DOUBLE_TO,
        /** Any range, row by row. */
        EACH,
        LONG_BETWEEN,
        LONG_EQUAL,
        LONG_FROM,
        LONG_TO
    }
}
