package dev.marregui.cdb.internal.agg;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * {@code percentile_cont(x, p)} as QuestDB answers it: with the n non-NULL values sorted, position {@code p * (n - 1)}
 * interpolated linearly between its two neighbours; NULL for no value. LONG and TIMESTAMP values are read as doubles.
 */
final class ContinuousPercentileAccumulator implements Accumulator {

    private final double fraction;
    private final DoubleLists lists = new DoubleLists();
    // per group settled, the value its result is made of; null until openSettle
    private double[] settled;
    private boolean[] isSettled;

    ContinuousPercentileAccumulator(final double fraction) {
        this.fraction = fraction;
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        if (value.type == CdbType.DOUBLE) {
            final double v = value.getDouble(row);
            if (!Double.isNaN(v)) {
                lists.add(group, v);
            }
        } else {
            final long v = value.getLong(row);
            if (v != Vector.NULL_LONG) {
                lists.add(group, v);
            }
        }
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            add(groups[i], value, i);
        }
    }

    @Override
    public void addRange(final int group, final Vector value, final int from, final int to) {
        final double[] list = lists.room(group, to - from);
        int size = lists.used(group);
        if (value.type == CdbType.DOUBLE) {
            for (int i = from; i < to; i++) {
                final double v = value.getDouble(i);
                if (!Double.isNaN(v)) {
                    list[size++] = v;
                }
            }
        } else {
            for (int i = from; i < to; i++) {
                final long v = value.getLong(i);
                if (v != Vector.NULL_LONG) {
                    list[size++] = v;
                }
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
        lists.merge(group, ((ContinuousPercentileAccumulator) from).lists, fromGroup);
    }

    @Override
    public long openSettle(final int groups, final int threads) {
        settled = new double[groups];
        isSettled = new boolean[groups];
        return lists.joinedBytes(groups, threads);
    }

    @Override
    public void settle(final int group) {
        if (lists.size(group) > 0) {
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
            Aggregates.writeDouble(Double.NaN, out, row);
            return;
        }
        Aggregates.writeDouble(settled != null && isSettled[group] ? settled[group] : result(group), out, row);
    }

    // the result of a group that has a value
    private double result(final int group) {
        final int n = lists.size(group);
        final double[] list = lists.joined(group);
        final double position = fraction * (n - 1);
        final int lo = (int) Math.floor(position);
        final int hi = (int) Math.ceil(position);
        // after the selection every value past lo is at least the low one, so the high one is their least
        final double low = Select.kthDouble(list, n, lo);
        final double high = hi == lo ? low : Select.minDouble(list, hi, n);
        return between(low, high, position - lo);
    }

    /**
     * The value {@code part} of the way, below 1, from {@code low} to {@code high}. From an infinity to itself or to a
     * finite value it stays that infinity; from one infinity to the other there is none: NaN. Between two finite
     * values it is finite.
     */
    static double between(final double low, final double high, final double part) {
        if (Double.isInfinite(low) && (low == high || Double.isFinite(high))) {
            return low;
        }
        final double range = high - low;
        // two finite values can lie further apart than the largest DOUBLE
        return Double.isInfinite(range) && Double.isFinite(low) && Double.isFinite(high)
                ? low * (1.0 - part) + high * part
                : low + part * range;
    }
}
