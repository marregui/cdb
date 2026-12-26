package dev.marregui.cdb.internal.agg;

import dev.marregui.cdb.internal.vector.Vector;

/**
 * A percentile of DOUBLE values, NaN skipped, NULL for no value: the k-th smallest, k = {@code max(1, ceil(p * n))}.
 * This is {@code percentile_disc} exactly; for {@code approx_percentile} it is the exact value where QuestDB's
 * auto-ranging double histogram answers an approximation of it.
 */
final class DoublePercentileAccumulator implements Accumulator {

    private final double fraction;
    private final DoubleLists lists = new DoubleLists();
    // per group settled, the value its result is made of; null until openSettle
    private double[] settled;
    private boolean[] isSettled;

    DoublePercentileAccumulator(final double fraction) {
        this.fraction = fraction;
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        final double v = value.getDouble(row);
        if (!Double.isNaN(v)) {
            lists.add(group, v);
        }
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            final double v = value.getDouble(i);
            if (!Double.isNaN(v)) {
                lists.add(groups[i], v);
            }
        }
    }

    @Override
    public void addRange(final int group, final Vector value, final int from, final int to) {
        final double[] list = lists.room(group, to - from);
        int size = lists.used(group);
        for (int i = from; i < to; i++) {
            final double v = value.getDouble(i);
            if (!Double.isNaN(v)) {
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
        lists.merge(group, ((DoublePercentileAccumulator) from).lists, fromGroup);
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
        return Select.kthDouble(lists.joined(group), n, LongPercentileAccumulator.rank(fraction, n) - 1);
    }
}
