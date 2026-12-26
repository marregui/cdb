package dev.marregui.cdb.internal.vector;

import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Random;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.ReferenceCursors;

import static org.assertj.core.api.Assertions.assertThat;

/// The BINARY values of a [Vector]: the bytes read back whichever way they arrived, NULL and no bytes stay apart, and
/// equality is that of the bytes.
class BinaryColumnTest {

    private static final int SLOTS = 8;
    private static final int STEPS = 20_000;

    /// Every byte value is kept, and the vector keeps a copy: neither the array given nor the one read is its own.
    @Test
    void everyByteIsCopied() {
        final byte[] all = new byte[256];
        for (int i = 0; i < all.length; i++) {
            all[i] = (byte) i;
        }
        final byte[] given = all.clone();
        final Vector vector = Vector.of(CdbType.BINARY, 1);
        vector.setBinary(0, given);
        Arrays.fill(given, (byte) 1);
        final byte[] read = vector.arrayBytes(0);
        assertThat(read).containsExactly(all);
        Arrays.fill(read, (byte) 2);
        assertThat(vector.arrayBytes(0)).containsExactly(all);
    }

    /// Two values are equal when they hold the same bytes, whatever row of whatever vector holds them.
    @Test
    void equalityIsThatOfTheBytes() {
        final Vector left = Vector.of(CdbType.BINARY, 3);
        left.setBinary(0, new byte[]{9, 9, 9});
        left.setBinary(1, new byte[]{0, -1});
        left.setBinary(2, new byte[0]);
        final Vector right = Vector.of(CdbType.BINARY, 5);
        right.setBinary(0, new byte[]{0, -1});
        right.setBinary(1, new byte[]{0});
        right.setBinary(2, new byte[]{0, -1, 0});
        right.setBinary(3, new byte[]{0, 1});
        right.setBinary(4, new byte[0]);
        assertThat(left.binaryEquals(1, right, 0)).isTrue();
        for (int row = 1; row < 5; row++) {
            assertThat(left.binaryEquals(1, right, row)).as("row %d", row).isFalse();
        }
        assertThat(left.binaryEquals(2, right, 4)).isTrue();
    }

    /// The length is the number of bytes, 0 for no bytes and -1 for NULL.
    @Test
    void lengthCountsBytes() {
        final Vector vector = Vector.of(CdbType.BINARY, 3);
        vector.setBinary(0, null);
        vector.setBinary(1, new byte[0]);
        vector.setBinary(2, new byte[]{-61, -87});
        assertThat(vector.binaryLength(0)).isEqualTo(-1);
        assertThat(vector.binaryLength(1)).isZero();
        assertThat(vector.binaryLength(2)).isEqualTo(2);
    }

    /// Random values set whole, as stored bytes and as copies of other rows, with rows written over, read back as the
    /// values a plain array of them holds.
    @Test
    void randomWritesReadBack() {
        final Random random = ReferenceCursors.random("binaryRandomWritesReadBack");
        final Vector vector = Vector.of(CdbType.BINARY, SLOTS);
        final Vector other = Vector.of(CdbType.BINARY, SLOTS);
        final String[] model = new String[SLOTS];
        for (int row = 0; row < SLOTS; row++) {
            vector.setNull(row);
        }
        for (int step = 0; step < STEPS; step++) {
            final int row = random.nextInt(SLOTS);
            final byte[] value = (byte[]) ArraySamples.next(random, CdbType.BINARY);
            switch (random.nextInt(3)) {
                case 0 -> vector.setBinary(row, value);
                case 1 -> {
                    if (value == null) {
                        vector.setNull(row);
                    } else {
                        vector.setBytes(row, MemorySegment.ofArray(value), 0L, value.length);
                    }
                }
                default -> {
                    other.setBinary(0, value);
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
