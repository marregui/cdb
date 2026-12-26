package dev.marregui.cdb.internal.agg;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * A percentile of LONG or TIMESTAMP values, NULLs skipped, NULL for no value. Keeps each group's values and selects the
 * k-th in place at {@link #write}. With a precision ({@code approx_percentile}, {@code approx_median}) the result is
 * what QuestDB's HdrHistogram of that many significant digits answers: the highest value equivalent to the k-th
 * smallest, the lowest for percentile 0, values below 0 refused. Without one ({@code percentile_disc}) it is the k-th
 * smallest. Both take k as {@code max(1, ceil(p * n))}.
 */
final class LongPercentileAccumulator implements Accumulator {

    private final double fraction;
    // significant digits of the histogram, -1 for the exact value
    private final int precision;
    private final LongLists lists = new LongLists();
    // per group settled, the value its result is made of; null until openSettle
    private long[] settled;
    private boolean[] isSettled;

    LongPercentileAccumulator(final double fraction, final int precision) {
        this.fraction = fraction;
        this.precision = precision;
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        final long v = value.getLong(row);
        if (v != Vector.NULL_LONG) {
            lists.add(group, v);
        }
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            final long v = value.getLong(i);
            if (v != Vector.NULL_LONG) {
                lists.add(groups[i], v);
            }
        }
    }

    @Override
    public void addRange(final int group, final Vector value, final int from, final int to) {
        final long[] list = lists.room(group, to - from);
        int size = lists.used(group);
        for (int i = from; i < to; i++) {
            final long v = value.getLong(i);
            if (v != Vector.NULL_LONG) {
                list[size++] = v;
            }
        }
        lists.added(group, size);
    }

    @Override
    public void ensure(final int groups) {
        lists.ensure(groups);
    }

    @Override
    public long heapBytes() {
        return lists.heapBytes() + (settled == null ? 0L : (Long.BYTES + 1L) * settled.length);
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        lists.merge(group, ((LongPercentileAccumulator) from).lists, fromGroup);
    }

    @Override
    public long openSettle(final int groups, final int threads) {
        settled = new long[groups];
        isSettled = new boolean[groups];
        return lists.joinedBytes(groups, threads);
    }

    @Override
    public void settle(final int group) {
        // a value the percentile refuses fails the query when its group is written, not here
        if (lists.size(group) > 0 && (precision < 0 || lists.least(group) >= 0L)) {
            settled[group] = result(group);
            isSettled[group] = true;
            lists.free(group);
        }
    }

    @Override
    public void closeSettle() {
        lists.recount();
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        if (lists.size(group) == 0) {
            Aggregates.writeLong(Vector.NULL_LONG, out, row);
            return;
        }
        Aggregates.writeLong(settled != null && isSettled[group] ? settled[group] : checkedResult(group), out,
                row);
    }

    // the result of a group that has a value, or a failure for one its percentile refuses
    private long checkedResult(final int group) {
        final long least = precision < 0 ? 0L : lists.least(group);
        if (least < 0L) {
            throw new CdbException("cannot take an approximate percentile of a negative value [value=" + least + ']',
                    -1);
        }
        return result(group);
    }

    // the result of a group that has values, none of them refused
    private long result(final int group) {
        final int n = lists.size(group);
        final long[] list = lists.joined(group);
        if (precision < 0) {
            return Select.kthLong(list, n, rank(fraction, n) - 1);
        }
        final double percent = Math.min(Math.max(Math.nextAfter(fraction * 100.0, Double.NEGATIVE_INFINITY), 0.0),
                100.0);
        // multiplied before dividing, as HdrHistogram's getValueAtPercentile does: 1.7 / 100 * 3000 rounds past 51
        final int k = (int) Math.max(1, Math.ceil((percent * n) / 100.0));
        final long kth = Select.kthLong(list, n, k - 1);
        return fraction == 0.0 ? lowestEquivalent(kth, precision) : highestEquivalent(kth, precision);
    }

    /** The 1-based rank of percentile {@code p} among {@code n} sorted values. */
    static int rank(final double p, final int n) {
        return (int) Math.max(1, Math.min(n, Math.ceil(p * n)));
    }

    /** The lowest value HdrHistogram of {@code digits} significant digits holds in one bucket with {@code v}. */
    static long lowestEquivalent(final long v, final int digits) {
        final int bucket = bucketIndex(v, digits);
        return (v >>> bucket) << bucket;
    }

    /** The highest value HdrHistogram of {@code digits} significant digits holds in one bucket with {@code v}. */
    static long highestEquivalent(final long v, final int digits) {
        return lowestEquivalent(v, digits) + (1L << bucketIndex(v, digits)) - 1;
    }

    private static int bucketIndex(final long v, final int digits) {
        // HdrHistogram with a lowest discernible value of 1: sub-buckets resolve 2 * 10^digits values
        final long largestSingleUnitResolution = 2 * (long) Math.pow(10, digits);
        final int subBucketCountMagnitude = 64 - Long.numberOfLeadingZeros(largestSingleUnitResolution - 1);
        final int subBucketHalfCountMagnitude = Math.max(subBucketCountMagnitude, 1) - 1;
        final long subBucketMask = (1L << (subBucketHalfCountMagnitude + 1)) - 1;
        final int leadingZeroCountBase = 64 - subBucketHalfCountMagnitude - 1;
        return leadingZeroCountBase - Long.numberOfLeadingZeros(v | subBucketMask);
    }
}
