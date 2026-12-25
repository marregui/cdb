package dev.marregui.cdb.internal.vector;

import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Random;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.ReferenceCursors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The array values of a [Vector]: a value reads back whichever way it arrived, NULL, an empty array and an array of a
/// NULL element stay apart, and equality is that of the elements.
class ArrayColumnTest {

    private static final int SLOTS = 8;
    private static final int STEPS = 20_000;
    // the 8-byte elements that fit in a byte array of 2^31 - 9 bytes, the longest the JVM makes
    private static final int MOST_ELEMENTS = 268_435_454;

    /// Random arrays set whole, element by element, as stored bytes and as copies of other rows, with rows written
    /// over, read back as the arrays a plain array of them holds.
    @Test
    void randomWritesReadBack() {
        final Random random = ReferenceCursors.random("randomWritesReadBack");
        for (final CdbType type : new CdbType[]{CdbType.DOUBLE_ARRAY, CdbType.LONG_ARRAY}) {
            final Vector vector = Vector.of(type, SLOTS);
            final Vector other = Vector.of(type, SLOTS);
            final String[] model = new String[SLOTS];
            for (int row = 0; row < SLOTS; row++) {
                vector.setNull(row);
            }
            for (int step = 0; step < STEPS; step++) {
                final int row = random.nextInt(SLOTS);
                final Object value = ArraySamples.next(random, type);
                switch (random.nextInt(4)) {
                    case 0 -> ArraySamples.set(vector, row, value);
                    case 1 -> append(vector, row, value);
                    case 2 -> {
                        ArraySamples.set(other, 0, value);
                        final byte[] stored = other.arrayBytes(0);
                        if (stored == null) {
                            vector.setNull(row);
                        } else {
                            vector.setBytes(row, MemorySegment.ofArray(stored), 0L, stored.length);
                        }
                    }
                    default -> {
                        ArraySamples.set(other, 0, value);
                        vector.copy(other, 0, row);
                    }
                }
                model[row] = ArraySamples.text(value);
                final int read = random.nextInt(SLOTS);
                assertThat(ArraySamples.at(vector, read)).isEqualTo(model[read]);
                assertThat(vector.isNull(read)).isEqualTo(model[read] == null);
            }
        }
    }

    /// The length of NULL is -1 and that of an empty array 0; an element is read by its place from 0, and one outside
    /// the array is refused.
    @Test
    void lengthAndElements() {
        final Vector doubles = Vector.of(CdbType.DOUBLE_ARRAY, 3);
        doubles.setDoubleArray(0, null);
        doubles.setDoubleArray(1, new double[0]);
        doubles.setDoubleArray(2, new double[]{1.5, Double.NaN});
        final Vector longs = Vector.of(CdbType.LONG_ARRAY, 1);
        longs.setLongArray(0, new long[]{7L, Long.MIN_VALUE});

        assertThat(doubles.arrayLength(0)).isEqualTo(-1);
        assertThat(doubles.arrayLength(1)).isZero();
        assertThat(doubles.arrayLength(2)).isEqualTo(2);
        assertThat(doubles.arrayDouble(2, 0)).isEqualTo(1.5);
        assertThat(doubles.arrayDouble(2, 1)).isNaN();
        assertThat(longs.arrayLong(0, 0)).isEqualTo(7L);
        assertThat(longs.arrayLong(0, 1)).isEqualTo(Long.MIN_VALUE);
        for (final int outside : new int[]{-1, 2}) {
            assertThatThrownBy(() -> doubles.arrayDouble(2, outside))
                    .isInstanceOf(ArrayIndexOutOfBoundsException.class);
        }
        assertThatThrownBy(() -> doubles.arrayDouble(1, 0)).isInstanceOf(ArrayIndexOutOfBoundsException.class);
    }

    /// Two arrays are equal when their lengths and elements are: a NULL element equals a NULL one, NaN of any payload
    /// among them, and the two zeros are equal as they are in a DOUBLE column.
    @Test
    void equalityIsThatOfTheElements() {
        final double payload = Double.longBitsToDouble(0x7ff8_0000_0000_0123L);
        final Vector doubles = Vector.of(CdbType.DOUBLE_ARRAY, 5);
        doubles.setDoubleArray(0, new double[]{0.0, Double.NaN});
        doubles.setDoubleArray(1, new double[]{-0.0, payload});
        doubles.setDoubleArray(2, new double[]{0.0});
        doubles.setDoubleArray(3, new double[]{0.0, 1.0});
        doubles.setDoubleArray(4, new double[0]);
        assertThat(doubles.arrayEquals(0, doubles, 1)).isTrue();
        for (final int row : new int[]{2, 3, 4}) {
            assertThat(doubles.arrayEquals(0, doubles, row)).as("row %d", row).isFalse();
        }
        assertThat(doubles.arrayEquals(4, doubles, 4)).isTrue();

        final Vector longs = Vector.of(CdbType.LONG_ARRAY, 3);
        longs.setLongArray(0, new long[]{1L, Long.MIN_VALUE});
        longs.setLongArray(1, new long[]{1L, Long.MIN_VALUE});
        longs.setLongArray(2, new long[]{1L, 0L});
        assertThat(longs.arrayEquals(0, longs, 1)).isTrue();
        assertThat(longs.arrayEquals(0, longs, 2)).isFalse();
    }

    /// The bytes of the elements count in the vector's memory, as those of text do.
    @Test
    void elementsCountAsMemory() {
        final Vector vector = Vector.of(CdbType.LONG_ARRAY, 1);
        vector.setLongArray(0, new long[1]);
        final long before = vector.heapBytes();
        vector.setLongArray(0, new long[100_000]);
        assertThat(vector.heapBytes() - before).isGreaterThanOrEqualTo(700_000L);
    }

    /// An array of more elements than a byte array holds is refused by its size, before any memory is taken for it.
    @Test
    void anArrayPastTheMostElementsIsRefused() {
        for (final int elements : new int[]{MOST_ELEMENTS + 1, Integer.MAX_VALUE}) {
            final ArrayColumn column = new ArrayColumn(CdbType.LONG_ARRAY, 1, true, false);
            assertThatThrownBy(() -> column.start(0, elements)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("needed=" + elements * 8L);
            assertThat(column.isNull(0)).isTrue();
        }
    }

    private static void append(final Vector vector, final int row, final Object value) {
        switch (value) {
            case null -> vector.setNull(row);
            case double[] doubles -> {
                vector.startArray(row);
                Arrays.stream(doubles).forEach(element -> vector.appendDouble(row, element));
            }
            case long[] longs -> {
                vector.startArray(row);
                Arrays.stream(longs).forEach(element -> vector.appendLong(row, element));
            }
            default -> throw new IllegalArgumentException("unexpected array [value=" + value + ']');
        }
    }
}
