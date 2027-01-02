package dev.marregui.cdb.internal.expr;

import dev.marregui.cdb.internal.vector.Vector;

/**
 * The step {@code sum}, {@code avg}, {@code min} and {@code max} take for one more value, over the rows of a group or
 * the elements of an array. NULL, which is NaN or {@link Vector#NULL_LONG}, is skipped.
 */
public final class Folds {

    private Folds() {
    }

    /** {@code sum / count}, NaN for no value. */
    public static double average(final double sum, final long count) {
        return count == 0 ? Double.NaN : sum / count;
    }

    /** The larger of {@code current} and {@code value}, the smaller without {@code max}; a tie keeps the first. */
    public static double best(final double current, final double value, final boolean max) {
        return isValue(value) && (!isValue(current) || (max ? value > current : value < current)) ? value : current;
    }

    /** {@link #best(double, double, boolean)} of LONG values. */
    public static long best(final long current, final long value, final boolean max) {
        return isValue(value) && (!isValue(current) || (max ? value > current : value < current)) ? value : current;
    }

    /** True unless {@code value} is a DOUBLE's NULL. */
    public static boolean isValue(final double value) {
        return !Double.isNaN(value);
    }

    /** True unless {@code value} is a LONG's NULL. */
    public static boolean isValue(final long value) {
        return value != Vector.NULL_LONG;
    }

    /** {@code sum} with {@code value} added, unchanged for NULL. */
    public static double plus(final double sum, final double value) {
        return isValue(value) ? sum + value : sum;
    }

    /** {@code sum} with {@code value} added, unchanged for NULL; an error when the sum leaves the range of a LONG. */
    public static long plus(final long sum, final long value) {
        return isValue(value) ? Arithmetic.longOp(Arithmetic.ADD, sum, value) : sum;
    }
}
