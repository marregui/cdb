package dev.marregui.cdb.internal.vector;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

import dev.marregui.cdb.CdbType;

/**
 * The array values of one {@link Vector}, DOUBLE_ARRAY or LONG_ARRAY: the elements as 8 little-endian bytes each, the
 * bytes the store keeps. A NULL array and an empty one differ; a NULL element is the element type's sentinel. Two
 * arrays are equal when they have the same length and equal elements, a NULL element equal to a NULL one.
 */
final class ArrayColumn extends VariableColumn {

    private static final VarHandle LONG_AT = MethodHandles.byteArrayViewVarHandle(long[].class,
            ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfDouble DOUBLE_LE =
            ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private final boolean isDouble;

    ArrayColumn(final CdbType type, final int capacity, final boolean full, final boolean kept) {
        super(capacity, full, kept);
        isDouble = type == CdbType.DOUBLE_ARRAY;
    }

    /**
     * Adds an element to the non-NULL array {@code i}. The array written last grows in place; another is first moved to
     * the end of the bytes, so arrays are filled one after the other.
     */
    void append(final int i, final long bits) {
        final int length = lengths[i];
        assert length != NULL_LENGTH : "an element is added to a started array";
        int at = reserve(Long.BYTES);
        if (starts[i] + length != at) {
            // read the start after the reserve, which may have moved the live values
            final int moved = reserve((long) length + Long.BYTES);
            System.arraycopy(bytes, starts[i], bytes, moved, length);
            starts[i] = moved;
            at = moved + length;
        }
        LONG_AT.set(bytes, at, bits);
        lengths[i] = length + Long.BYTES;
        grown(i);
    }

    /** True when the non-NULL arrays {@code i} and {@code j} of {@code other}, of the same type, are equal. */
    boolean arrayEquals(final int i, final ArrayColumn other, final int j) {
        final int length = lengths[i];
        if (length != other.lengths[j]) {
            return false;
        }
        final int start = starts[i];
        final int otherStart = other.starts[j];
        if (Arrays.equals(bytes, start, start + length, other.bytes, otherStart, otherStart + length)) {
            return true;
        }
        if (!isDouble) {
            return false;
        }
        // the two zeros are equal, as is NaN of any payload, so bytes that differ do not decide
        for (int k = 0, n = length / Long.BYTES; k < n; k++) {
            final double a = Double.longBitsToDouble(elementBits(i, k));
            final double b = Double.longBitsToDouble(other.elementBits(j, k));
            if (a != b && !(Double.isNaN(a) && Double.isNaN(b))) {
                return false;
            }
        }
        return true;
    }

    /** The stored bytes of array {@code i} as a new array, null when NULL. */
    byte[] arrayBytes(final int i) {
        return isNull(i) ? null : Arrays.copyOfRange(bytes, starts[i], starts[i] + lengths[i]);
    }

    /** The number of elements of array {@code i}, -1 when it is NULL. */
    int arrayLength(final int i) {
        return isNull(i) ? NULL_LENGTH : lengths[i] / Long.BYTES;
    }

    /** Array {@code i} of a DOUBLE_ARRAY column, null when NULL. */
    double[] doublesAt(final int i) {
        if (isNull(i)) {
            return null;
        }
        final double[] values = new double[lengths[i] / Long.BYTES];
        MemorySegment.copy(MemorySegment.ofArray(bytes), DOUBLE_LE, starts[i], values, 0, values.length);
        return values;
    }

    /**
     * What {@link #copy} of {@code n} values of {@code source}, another column, adds to {@link #writtenBytes}, when
     * value {@code last} of {@code source} was copied just before them; {@code last} is negative when none was.
     */
    long copyBytes(final ArrayColumn source, final int last, final int from, final int n) {
        long total = 0L;
        int before = last;
        for (int i = from, end = Math.min(from + n, source.lengths.length); i < end; i++) {
            total += copyBytes(source, before, i);
            before = i;
        }
        return total;
    }

    /** The 8 bytes of element {@code k}, from 0, of the non-NULL array {@code i}. */
    long elementBits(final int i, final int k) {
        if (k < 0 || k >= lengths[i] / Long.BYTES) {
            throw new ArrayIndexOutOfBoundsException("element past the array [index=" + k + ", length="
                    + lengths[i] / Long.BYTES + ']');
        }
        return (long) LONG_AT.get(bytes, starts[i] + k * Long.BYTES);
    }

    /** Array {@code i} of a LONG_ARRAY column, null when NULL. */
    long[] longsAt(final int i) {
        if (isNull(i)) {
            return null;
        }
        final long[] values = new long[lengths[i] / Long.BYTES];
        MemorySegment.copy(MemorySegment.ofArray(bytes), LONG_LE, starts[i], values, 0, values.length);
        return values;
    }

    /** Sets array {@code i} to a copy of {@code values}; null sets NULL. */
    void setDoubles(final int i, final double[] values) {
        setNull(i);
        if (values != null) {
            final int at = start(i, values.length);
            MemorySegment.copy(values, 0, MemorySegment.ofArray(bytes), DOUBLE_LE, at, values.length);
        }
    }

    /** Sets array {@code i} to a copy of {@code values}; null sets NULL. */
    void setLongs(final int i, final long[] values) {
        setNull(i);
        if (values != null) {
            final int at = start(i, values.length);
            MemorySegment.copy(values, 0, MemorySegment.ofArray(bytes), LONG_LE, at, values.length);
        }
    }

    /** Sets array {@code i} to {@code elements} elements, their bytes at the returned offset left for the caller. */
    int start(final int i, final int elements) {
        setNull(i);
        final int at = reserve((long) elements * Long.BYTES);
        starts[i] = at;
        lengths[i] = elements * Long.BYTES;
        return at;
    }
}
