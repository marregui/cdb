package dev.marregui.cdb.internal.agg;

import java.util.Arrays;

import dev.marregui.cdb.internal.expr.Folds;
import dev.marregui.cdb.internal.vector.Vector;

/** {@code min} or {@code max} of LONG or TIMESTAMP; NULLs skipped. */
final class LongMinMaxAccumulator implements Accumulator {

    private final boolean max;
    // NULL_LONG until a group's first value: no value equals it, as it is the type's NULL
    private long[] best = filled(16);

    LongMinMaxAccumulator(final boolean max) {
        this.max = max;
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        accept(group, value.getLong(row));
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            accept(groups[i], value.getLong(i));
        }
    }

    @Override
    public void addRange(final int group, final Vector value, final int from, final int to) {
        long current = best[group];
        for (int i = from; i < to; i++) {
            current = Folds.best(current, value.getLong(i), max);
        }
        best[group] = current;
    }

    @Override
    public void ensure(final int groups) {
        if (groups > best.length) {
            final int old = best.length;
            best = Arrays.copyOf(best, Values.grownCapacity(old, groups));
            Arrays.fill(best, old, best.length, Vector.NULL_LONG);
        }
    }

    @Override
    public long heapBytes() {
        return (long) Long.BYTES * best.length;
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        accept(group, ((LongMinMaxAccumulator) from).best[fromGroup]);
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        Aggregates.writeLong(best[group], out, row);
    }

    private static long[] filled(final int size) {
        final long[] a = new long[size];
        Arrays.fill(a, Vector.NULL_LONG);
        return a;
    }

    private void accept(final int group, final long v) {
        best[group] = Folds.best(best[group], v, max);
    }
}
