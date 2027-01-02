package dev.marregui.cdb.internal.agg;

import java.util.Arrays;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * {@code sum} of LONG or TIMESTAMP: NULL for a group with no non-NULL value. The total is exact, {@code sums} plus
 * {@code wraps} times 2^64, so neither the order of the rows nor that of the merges changes it: only a total no LONG
 * holds, or the one that stands for NULL, is refused, by {@link #write}.
 */
final class LongSumAccumulator implements Accumulator {

    private boolean[] seen = new boolean[16];
    private long[] sums = new long[16];
    // the times a group's sum went past the top of a LONG, less the times it went past the bottom
    private long[] wraps = new long[16];

    @Override
    public void add(final int group, final Vector value, final int row) {
        final long v = value.getLong(row);
        if (v != Vector.NULL_LONG) {
            plus(group, v);
            seen[group] = true;
        }
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            final long v = value.getLong(i);
            if (v != Vector.NULL_LONG) {
                plus(groups[i], v);
                seen[groups[i]] = true;
            }
        }
    }

    @Override
    public void addRange(final int group, final Vector value, final int from, final int to) {
        int i = from;
        while (i < to && value.getLong(i) == Vector.NULL_LONG) {
            i++;
        }
        if (i == to) {
            return;
        }
        long sum = 0L;
        // the sum of the values' upper halves, which no range is long enough to wrap: it tells how often sum did
        long upper = 0L;
        // two values a step: their halves are added to each other while the step before adds to upper
        for (; i < to - 1; i += 2) {
            final long a = orZero(value.getLong(i));
            final long b = orZero(value.getLong(i + 1));
            sum += a + b;
            upper += (a >> Integer.SIZE) + (b >> Integer.SIZE);
        }
        if (i < to) {
            final long last = orZero(value.getLong(i));
            sum += last;
            upper += last >> Integer.SIZE;
        }
        // the exact total, without its lower 32 bits: the upper halves and what the lower ones carry into them
        final long carried = upper + (sum - (upper << Integer.SIZE) >>> Integer.SIZE);
        plus(group, sum);
        wraps[group] += carried - (sum >> Integer.SIZE) >> Integer.SIZE;
        seen[group] = true;
    }

    @Override
    public void ensure(final int groups) {
        if (groups > sums.length) {
            final int capacity = Values.grownCapacity(sums.length, groups);
            sums = Arrays.copyOf(sums, capacity);
            wraps = Arrays.copyOf(wraps, capacity);
            seen = Arrays.copyOf(seen, capacity);
        }
    }

    @Override
    public long heapBytes() {
        return (long) (2 * Long.BYTES + 1) * sums.length;
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        final LongSumAccumulator other = (LongSumAccumulator) from;
        plus(group, other.sums[fromGroup]);
        wraps[group] += other.wraps[fromGroup];
        seen[group] |= other.seen[fromGroup];
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        final long sum = sums[group];
        if (seen[group] && (wraps[group] != 0 || sum == Vector.NULL_LONG)) {
            throw CdbException.numberOutOfRange("cannot sum past the range of a LONG [use=sum(x::double)]", -1);
        }
        Aggregates.writeLong(seen[group] ? sum : Vector.NULL_LONG, out, row);
    }

    private static long orZero(final long v) {
        return v == Vector.NULL_LONG ? 0L : v;
    }

    // true when next, the sum of a and b, left the range: both have the sign it has not
    private static boolean wraps(final long a, final long b, final long next) {
        return ((a ^ next) & (b ^ next)) < 0;
    }

    private void plus(final int group, final long v) {
        final long sum = sums[group];
        final long next = sum + v;
        if (wraps(sum, v, next)) {
            wraps[group] += v < 0 ? -1L : 1L;
        }
        sums[group] = next;
    }
}
