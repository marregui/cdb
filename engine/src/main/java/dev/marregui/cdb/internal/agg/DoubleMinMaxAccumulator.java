package dev.marregui.cdb.internal.agg;

import java.util.Arrays;

import dev.marregui.cdb.internal.vector.Vector;

/** {@code min} or {@code max} of DOUBLE; NaN skipped. */
final class DoubleMinMaxAccumulator implements Accumulator {

    private final boolean max;
    // NaN until a group's first value
    private double[] best = filled(16);

    DoubleMinMaxAccumulator(final boolean max) {
        this.max = max;
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        accept(group, value.getDouble(row));
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            accept(groups[i], value.getDouble(i));
        }
    }

    @Override
    public void addRange(final int group, final Vector value, final int from, final int to) {
        double current = best[group];
        for (int i = from; i < to; i++) {
            final double v = value.getDouble(i);
            if (!Double.isNaN(v) && (Double.isNaN(current) || (max ? v > current : v < current))) {
                current = v;
            }
        }
        best[group] = current;
    }

    @Override
    public void ensure(final int groups) {
        if (groups > best.length) {
            final int old = best.length;
            best = Arrays.copyOf(best, Values.grownCapacity(old, groups));
            Arrays.fill(best, old, best.length, Double.NaN);
        }
    }

    @Override
    public long heapBytes() {
        return (long) Double.BYTES * best.length;
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        // a tie keeps this group's value, the one seen first, as accept does per row
        accept(group, ((DoubleMinMaxAccumulator) from).best[fromGroup]);
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        Aggregates.writeDouble(best[group], out, row);
    }

    private static double[] filled(final int size) {
        final double[] a = new double[size];
        Arrays.fill(a, Double.NaN);
        return a;
    }

    private void accept(final int group, final double v) {
        if (!Double.isNaN(v)) {
            final double current = best[group];
            if (Double.isNaN(current) || (max ? v > current : v < current)) {
                best[group] = v;
            }
        }
    }
}
