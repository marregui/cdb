package dev.marregui.cdb.internal.agg;

import java.util.Arrays;

import dev.marregui.cdb.internal.vector.Vector;

/**
 * A percentile of DOUBLE values, NaN skipped, NULL for no value: the k-th smallest, k = {@code max(1, ceil(p * n))}.
 * This is {@code percentile_disc} exactly; for {@code approx_percentile} it is the exact value where QuestDB's
 * auto-ranging double histogram answers an approximation of it.
 */
final class DoublePercentileAccumulator implements Accumulator {


    private final double fraction;
    // the bytes of every group's list
    private long listBytes;
    private int[] sizes = new int[16];
    private double[][] values = new double[16][];

    DoublePercentileAccumulator(final double fraction) {
        this.fraction = fraction;
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        final double v = value.getDouble(row);
        if (!Double.isNaN(v)) {
            append(group, v);
        }
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            final double v = value.getDouble(i);
            if (!Double.isNaN(v)) {
                append(groups[i], v);
            }
        }
    }

    @Override
    public void addRange(final int group, final Vector value, final int from, final int to) {
        final double[] list = reserve(group, to - from);
        int size = sizes[group];
        for (int i = from; i < to; i++) {
            final double v = value.getDouble(i);
            if (!Double.isNaN(v)) {
                list[size++] = v;
            }
        }
        sizes[group] = size;
    }

    @Override
    public void ensure(final int groups) {
        if (groups > sizes.length) {
            final int capacity = Values.grownCapacity(sizes.length, groups);
            sizes = Arrays.copyOf(sizes, capacity);
            values = Arrays.copyOf(values, capacity);
        }
    }

    @Override
    public long heapBytes() {
        return listBytes + (long) (Integer.BYTES + Values.REFERENCE_BYTES) * sizes.length;
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        final DoublePercentileAccumulator other = (DoublePercentileAccumulator) from;
        final int n = other.sizes[fromGroup];
        if (n > 0) {
            System.arraycopy(other.values[fromGroup], 0, reserve(group, n), sizes[group], n);
            sizes[group] += n;
        }
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        final int n = sizes[group];
        if (n == 0) {
            Aggregates.writeDouble(Double.NaN, out, row);
            return;
        }
        Aggregates.writeDouble(Select.kthDouble(values[group], n, LongPercentileAccumulator.rank(fraction, n) - 1),
                out, row);
    }

    private void append(final int group, final double v) {
        reserve(group, 1)[sizes[group]++] = v;
    }

    /** The list of {@code group}, with room for {@code extra} more values. */
    private double[] reserve(final int group, final int extra) {
        final double[] list = Values.room(values[group], (long) sizes[group] + extra);
        if (list != values[group]) {
            listBytes += Values.listBytes(list.length) - (values[group] == null ? 0L
                    : Values.listBytes(values[group].length));
            values[group] = list;
        }
        return list;
    }
}
