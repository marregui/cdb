package dev.marregui.cdb.internal.agg;

import java.util.Arrays;

import dev.marregui.cdb.internal.vector.Vector;

/**
 * Welford's online second moment and Chan's parallel merge. The mean is kept relative to the first value, so
 * neighbouring LONGs still differ even when conversion to DOUBLE would round them to the same value.
 */
final class VarianceAccumulator implements Accumulator {

    // At exponent 450, a squared difference and a LONG count still fit in a DOUBLE.
    private static final int UNSCALED_EXPONENT = 450;
    // Math.getExponent returns at least -1023 for a nonzero finite double.
    private static final int ZERO_EXPONENT = -1024;

    private final boolean integer;
    private final boolean sample;
    private final boolean deviation;
    private long[] counts = new long[16];
    private long[] origins = new long[16];
    private double[] means = new double[16];
    private double[] moments = new double[16];
    private int[] exponents = new int[16];

    VarianceAccumulator(final boolean integer, final boolean sample, final boolean deviation) {
        this.integer = integer;
        this.sample = sample;
        this.deviation = deviation;
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        if (integer) {
            final long v = value.getLong(row);
            if (v != Vector.NULL_LONG) {
                accumulate(group, v, 0);
            }
        } else {
            final double v = value.getDouble(row);
            if (!Double.isNaN(v)) {
                accumulate(group, Double.doubleToRawLongBits(v), exponent(v));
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
    public void ensure(final int groups) {
        if (groups > counts.length) {
            final int capacity = Values.grownCapacity(counts.length, groups);
            counts = Arrays.copyOf(counts, capacity);
            origins = Arrays.copyOf(origins, capacity);
            means = Arrays.copyOf(means, capacity);
            moments = Arrays.copyOf(moments, capacity);
            exponents = Arrays.copyOf(exponents, capacity);
        }
    }

    @Override
    public long heapBytes() {
        return (2L * Long.BYTES + 2L * Double.BYTES + Integer.BYTES) * counts.length;
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        final VarianceAccumulator other = (VarianceAccumulator) from;
        final long right = other.counts[fromGroup];
        if (right == 0L) {
            return;
        }
        final long left = counts[group];
        if (left == 0L) {
            counts[group] = right;
            origins[group] = other.origins[fromGroup];
            means[group] = other.means[fromGroup];
            moments[group] = other.moments[fromGroup];
            exponents[group] = other.exponents[fromGroup];
            return;
        }
        final long combined = left + right;
        final int exponent = Math.max(exponents[group], other.exponents[fromGroup]);
        scale(group, exponent);
        final int rightShift = other.exponents[fromGroup] - exponent;
        final double rightMean = shifted(other.means[fromGroup], rightShift);
        final double delta = difference(other.origins[fromGroup], origins[group], exponent) + rightMean - means[group];
        final double weight = (double) right / combined;
        moments[group] += shifted(other.moments[fromGroup], 2 * rightShift) + delta * delta * (left * weight);
        means[group] += delta * weight;
        counts[group] = combined;
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        final long divisor = counts[group] - (sample ? 1 : 0);
        final double variance = divisor <= 0L ? Double.NaN : Math.max(0.0, moments[group]) / divisor;
        final int exponent = exponents[group];
        final double value = deviation ? shifted(Math.sqrt(variance), exponent) : shifted(variance, 2 * exponent);
        Aggregates.writeDouble(value, out, row);
    }

    private static double shifted(final double value, final int exponent) {
        return exponent == 0 ? value : Math.scalb(value, exponent);
    }

    private static int exponent(final double value) {
        if (value == 0.0) {
            return ZERO_EXPONENT;
        }
        final int exponent = Math.getExponent(value);
        return Math.abs(exponent) > UNSCALED_EXPONENT ? exponent : 0;
    }

    private void accumulate(final int group, final long value, final int exponent) {
        final long n = ++counts[group];
        if (n == 1L) {
            origins[group] = value;
            exponents[group] = exponent;
        } else if (exponent > exponents[group]) {
            scale(group, exponent);
        }
        final double centred = difference(value, origins[group], exponents[group]);
        final double delta = centred - means[group];
        means[group] += delta / n;
        moments[group] += delta * (centred - means[group]);
    }

    private double difference(final long value, final long origin, final int exponent) {
        if (!integer) {
            return shifted(Double.longBitsToDouble(value), -exponent)
                    - shifted(Double.longBitsToDouble(origin), -exponent);
        }
        final long difference = value - origin;
        // Convert after subtraction unless the exact difference overflows a LONG.
        return ((value ^ origin) & (value ^ difference)) < 0L ? (double) value - origin : difference;
    }

    private void scale(final int group, final int exponent) {
        final int adjustment = exponents[group] - exponent;
        means[group] = shifted(means[group], adjustment);
        moments[group] = shifted(moments[group], 2 * adjustment);
        exponents[group] = exponent;
    }
}
