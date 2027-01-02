package dev.marregui.cdb.internal.vector;

import java.lang.foreign.MemorySegment;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A vector that holds the sum of its values in their place.
class VectorSumTest {

    /// It answers the sum of those values and refuses any other, and a read of one finds poison, until it is cleared.
    @Test
    void aSumStandsForItsValuesAlone() {
        final Vector values = Vector.of(CdbType.DOUBLE, 64);
        values.setSum(40, 12.5);
        assertThat(values.sum(0, 40)).isEqualTo(12.5);
        assertThatThrownBy(() -> values.sum(1, 40)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> values.sum(0, 39)).isInstanceOf(IllegalStateException.class);
        assertThat(Double.doubleToRawLongBits(values.getDouble(39)))
                .isEqualTo(Double.doubleToRawLongBits(Vector.POISON_DOUBLE));

        values.clear();
        for (int i = 0; i < 64; i++) {
            values.setDouble(i, 1.0);
        }
        assertThat(values.sum(1, 40)).isEqualTo(39.0);
    }

    /// The sum of stored values has the bits of the sum of the values read, for every length up to three groups of
    /// eight and for values whose order of addition shows.
    @Test
    void storedValuesSumToTheSameBits() {
        final Vector values = Vector.of(CdbType.DOUBLE, 24);
        final byte[] stored = new byte[24 * Double.BYTES];
        for (int i = 0; i < 24; i++) {
            values.setDouble(i, Math.pow(-7.3, i % 19) + 0.1 * i);
        }
        values.copyTo(stored, 0, 0, 24);
        for (int n = 0; n <= 24; n++) {
            final double sum = Vector.sum(MemorySegment.ofArray(Arrays.copyOf(stored, n * 8)), 0L, n);
            assertThat(Double.doubleToRawLongBits(sum)).as("n=%d", n)
                    .isEqualTo(Double.doubleToRawLongBits(values.sum(0, n)));
        }
    }
}
