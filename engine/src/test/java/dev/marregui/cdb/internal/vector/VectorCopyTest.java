package dev.marregui.cdb.internal.vector;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What takes many values of a vector at once answers as the accessor of one value does, whatever the values.
class VectorCopyTest {

    private static final int CAPACITY = 100;

    /// Any run of random values, NULLs of every form among them, is copied as its accessors give it, and nothing beside
    /// it is written. The seed is printed and is replayed through `cdb.vector.copy`.
    @ParameterizedTest
    @EnumSource(value = CdbType.class, names = {"LONG", "TIMESTAMP", "TIMESTAMP_NS", "DOUBLE", "UUID"})
    void copiesWhatTheAccessorsGive(final CdbType type) {
        final long seed = Long.getLong("cdb.vector.copy", System.nanoTime());
        System.out.println("VectorCopyTest type=" + type + " seed=" + seed);
        final Random random = new Random(seed);
        final Vector values = filled(type, random);
        final int width = type == CdbType.UUID ? 2 * Long.BYTES : Long.BYTES;
        for (int round = 0; round < 50; round++) {
            final int from = random.nextInt(CAPACITY);
            final int count = random.nextInt(CAPACITY - from + 1);
            final int at = random.nextInt(20);
            final ByteBuffer expected = ByteBuffer.allocate(at + count * width + 5).order(ByteOrder.LITTLE_ENDIAN);
            expected.position(at);
            for (int i = from; i < from + count; i++) {
                if (type == CdbType.UUID) {
                    expected.order(ByteOrder.BIG_ENDIAN).putLong(values.uuidHigh(i)).putLong(values.uuidLow(i));
                } else if (type == CdbType.DOUBLE) {
                    expected.putLong(Double.doubleToRawLongBits(values.getDouble(i)));
                } else {
                    expected.putLong(values.getLong(i));
                }
            }

            final byte[] copied = new byte[expected.capacity()];
            values.copyTo(copied, at, from, count);

            assertThat(copied).as("seed %d, from %d, count %d", seed, from, count).isEqualTo(expected.array());
        }
    }

    /// The NULLs of any run of any type are counted as `isNull` tells them.
    @ParameterizedTest
    @EnumSource(CdbType.class)
    void countsTheNullsOfEveryType(final CdbType type) {
        final Random random = new Random(type.ordinal());
        final Vector values = filled(type, random);
        for (int from = 0; from < CAPACITY; from += 7) {
            for (int count = 0; count <= CAPACITY - from; count += 9) {
                int nulls = 0;
                for (int i = from; i < from + count; i++) {
                    nulls += values.isNull(i) ? 1 : 0;
                }
                assertThat(values.nullCount(from, count)).as("from %d, count %d", from, count).isEqualTo(nulls);
            }
        }
        assertThat(values.nullCount(0, CAPACITY)).isBetween(1, CAPACITY - 1);
    }

    /// A type whose values take no 8 or 16 bytes is refused.
    @Test
    void refusesToCopyOtherTypes() {
        for (final CdbType type : new CdbType[] {CdbType.BOOLEAN, CdbType.VARCHAR, CdbType.LONG_ARRAY}) {
            final Vector values = Vector.of(type, 1);
            assertThatThrownBy(() -> values.copyTo(new byte[16], 0, 0, 1)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    // about one value in four is NULL, a DOUBLE's as any NaN
    private static Vector filled(final CdbType type, final Random random) {
        final Vector values = Vector.of(type, CAPACITY);
        for (int i = 0; i < CAPACITY; i++) {
            final boolean isNull = random.nextInt(4) == 0;
            switch (type) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> values.setLong(i, isNull ? Vector.NULL_LONG : random.nextLong());
                case DOUBLE -> values.setDouble(i, isNull
                        ? Double.longBitsToDouble(0x7FF8_0000_0000_0000L | random.nextInt()) : random.nextGaussian());
                case UUID -> {
                    values.setUuid(i, random.nextLong(), random.nextLong());
                    if (isNull) {
                        values.setNull(i);
                    }
                }
                case BOOLEAN -> {
                    values.setBoolean(i, random.nextBoolean());
                    if (isNull) {
                        values.setNull(i);
                    }
                }
                case SYMBOL, VARCHAR, JSON -> values.setText(i, isNull ? null : "t" + random.nextInt(9));
                case DOUBLE_ARRAY -> values.setDoubleArray(i, isNull ? null : new double[random.nextInt(3)]);
                case LONG_ARRAY -> values.setLongArray(i, isNull ? null : new long[random.nextInt(3)]);
                case BINARY -> values.setBinary(i, isNull ? null : new byte[random.nextInt(3)]);
            }
        }
        return values;
    }
}
