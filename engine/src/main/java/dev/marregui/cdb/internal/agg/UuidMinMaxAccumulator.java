package dev.marregui.cdb.internal.agg;

import java.util.Arrays;

import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.vector.Vector;

/** {@code min} or {@code max} of UUID, in the order of its text; NULLs skipped. */
final class UuidMinMaxAccumulator implements Accumulator {

    // both halves NULL's until a group's first value: no value equals it
    private long[] highs = filled(16);
    private long[] lows = filled(16);
    private final boolean max;

    UuidMinMaxAccumulator(final boolean max) {
        this.max = max;
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        accept(group, value.uuidHigh(row), value.uuidLow(row));
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            accept(groups[i], value.uuidHigh(i), value.uuidLow(i));
        }
    }

    @Override
    public void ensure(final int groups) {
        if (groups > highs.length) {
            final int old = highs.length;
            final int capacity = Values.grownCapacity(old, groups);
            highs = Arrays.copyOf(highs, capacity);
            Arrays.fill(highs, old, capacity, Uuids.NULL_HALF);
            lows = Arrays.copyOf(lows, capacity);
            Arrays.fill(lows, old, capacity, Uuids.NULL_HALF);
        }
    }

    @Override
    public long heapBytes() {
        return (long) Uuids.BYTES * highs.length;
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        final UuidMinMaxAccumulator other = (UuidMinMaxAccumulator) from;
        accept(group, other.highs[fromGroup], other.lows[fromGroup]);
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        out.setUuid(row, highs[group], lows[group]);
    }

    private static long[] filled(final int size) {
        final long[] a = new long[size];
        Arrays.fill(a, Uuids.NULL_HALF);
        return a;
    }

    private void accept(final int group, final long high, final long low) {
        if (Uuids.isNull(high, low)) {
            return;
        }
        final long bestHigh = highs[group];
        final long bestLow = lows[group];
        final int order = Uuids.compare(high, low, bestHigh, bestLow);
        if (Uuids.isNull(bestHigh, bestLow) || (max ? order > 0 : order < 0)) {
            highs[group] = high;
            lows[group] = low;
        }
    }
}
