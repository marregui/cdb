package dev.marregui.cdb.internal.vector;

import java.util.Arrays;

/**
 * The BINARY values of one {@link Vector}: each value the bytes it was given, which mean nothing to the column. A NULL
 * value and one of no bytes differ. Two values are equal when they hold the same bytes; they have no order.
 */
final class BinaryColumn extends VariableColumn {

    BinaryColumn(final int capacity, final boolean full, final boolean kept) {
        super(capacity, full, kept);
    }

    /** True when the non-NULL values {@code i} and {@code j} of {@code other} hold the same bytes. */
    boolean binaryEquals(final int i, final BinaryColumn other, final int j) {
        return Arrays.equals(bytes, starts[i], starts[i] + lengths[i], other.bytes, other.starts[j],
                other.starts[j] + other.lengths[j]);
    }

    /** The number of bytes of value {@code i}, -1 when it is NULL. */
    int binaryLength(final int i) {
        return isNull(i) ? NULL_LENGTH : lengths[i];
    }
}
