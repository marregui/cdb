package dev.marregui.cdb.internal.agg;

import java.util.Arrays;

import dev.marregui.cdb.internal.vector.Vector;

/** {@code sum} of LONG or TIMESTAMP: NULL for a group with no non-NULL value; wraps on overflow, as a long does. */
final class LongSumAccumulator implements Accumulator {

    private boolean[] seen = new boolean[16];
    private long[] sums = new long[16];

    @Override
    public void add(final int group, final Vector value, final int row) {
        final long v = value.getLong(row);
        if (v != Vector.NULL_LONG) {
            sums[group] += v;
            seen[group] = true;
        }
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            final long v = value.getLong(i);
            if (v != Vector.NULL_LONG) {
                sums[groups[i]] += v;
                seen[groups[i]] = true;
            }
        }
    }

    @Override
    public void addRange(final int group, final Vector value, final int from, final int to) {
        long sum = sums[group];
        boolean any = false;
        for (int i = from; i < to; i++) {
            final long v = value.getLong(i);
            if (v != Vector.NULL_LONG) {
                sum += v;
                any = true;
            }
        }
        sums[group] = sum;
        seen[group] |= any;
    }

    @Override
    public void ensure(final int groups) {
        if (groups > sums.length) {
            final int capacity = Values.grownCapacity(sums.length, groups);
            sums = Arrays.copyOf(sums, capacity);
            seen = Arrays.copyOf(seen, capacity);
        }
    }

    @Override
    public long heapBytes() {
        return (long) (Long.BYTES + 1) * sums.length;
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        final LongSumAccumulator other = (LongSumAccumulator) from;
        // wraps as the per-row additions do: addition modulo 2^64 is associative, so the sum is the serial one
        sums[group] += other.sums[fromGroup];
        seen[group] |= other.seen[fromGroup];
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        Aggregates.writeLong(seen[group] ? sums[group] : Vector.NULL_LONG, out, row);
    }
}
