package dev.marregui.cdb;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.random.RandomGenerator;

import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.vector.Vector;

/// Arrays a test draws, as `double[]` or `long[]`, null for a NULL array: empty ones, short ones, NULL elements and the
/// elements at the edges of their type. The values of a BINARY column are drawn the same way, as `byte[]`. Two of them
/// are compared by their [#text].
public final class ArraySamples {

    private static final double[] DOUBLES = {Double.NaN, 0.0, -0.0, 1.5, Double.MIN_VALUE, -Double.MAX_VALUE,
            Double.NEGATIVE_INFINITY};
    private static final long[] LONGS = {Long.MIN_VALUE, Long.MIN_VALUE + 1L, -1L, 0L, 1L, Long.MAX_VALUE};

    private ArraySamples() {
    }

    /// Row `row` of an array or BINARY vector as its text, null for NULL.
    public static String at(final Vector vector, final int row) {
        return text(switch (vector.type) {
            case BINARY -> vector.arrayBytes(row);
            case DOUBLE_ARRAY -> vector.doubleArrayAt(row);
            default -> vector.longArrayAt(row);
        });
    }

    /// Row `row` of an array or BINARY column of a result as its text, null for NULL.
    public static String at(final CdbResult result, final int row, final int column) {
        return text(switch (result.type(column)) {
            case BINARY -> result.getBinary(row, column);
            case DOUBLE_ARRAY -> result.getDoubleArray(row, column);
            default -> result.getLongArray(row, column);
        });
    }

    /// NULL, an empty value, or up to 8 elements of `type`, an array type or BINARY.
    public static Object next(final RandomGenerator random, final CdbType type) {
        return switch (random.nextInt(6)) {
            case 0 -> null;
            case 1 -> of(random, type, 0);
            default -> of(random, type, 1 + random.nextInt(8));
        };
    }

    /// `length` random elements of `type`, an array type: some NULL, some at an edge, the rest any number; or as many
    /// random bytes for BINARY.
    public static Object of(final RandomGenerator random, final CdbType type, final int length) {
        if (type == CdbType.BINARY) {
            final byte[] value = new byte[length];
            random.nextBytes(value);
            return value;
        }
        if (type == CdbType.DOUBLE_ARRAY) {
            final double[] values = new double[length];
            for (int i = 0; i < length; i++) {
                values[i] = random.nextInt(3) == 0 ? DOUBLES[random.nextInt(DOUBLES.length)]
                        : random.nextGaussian() * 1e6;
            }
            return values;
        }
        final long[] values = new long[length];
        for (int i = 0; i < length; i++) {
            values[i] = random.nextInt(3) == 0 ? LONGS[random.nextInt(LONGS.length)] : random.nextLong();
        }
        return values;
    }

    /// Writes `value`, null or an array of the column's element type, into column `column` of the row `writer` is at.
    public static void put(final TableWriter writer, final int column, final Object value) {
        switch (writer.def().columns().get(column).type()) {
            case BINARY -> writer.putBinary(column, (byte[]) value);
            case DOUBLE_ARRAY -> writer.putDoubleArray(column, (double[]) value);
            default -> writer.putLongArray(column, (long[]) value);
        }
    }

    /// Writes `value`, null or an array of the vector's element type, into row `row` of an array or BINARY vector.
    public static void set(final Vector vector, final int row, final Object value) {
        switch (vector.type) {
            case BINARY -> vector.setBinary(row, (byte[]) value);
            case DOUBLE_ARRAY -> vector.setDoubleArray(row, (double[]) value);
            default -> vector.setLongArray(row, (long[]) value);
        }
    }

    /// The elements of `value`, null, a `double[]` or a `long[]`, in brackets, or a `byte[]` as cdb writes it, `\x` and
    /// its digits; null for NULL.
    public static String text(final Object value) {
        return switch (value) {
            case null -> null;
            case byte[] bytes -> "\\x" + HexFormat.of().formatHex(bytes);
            case double[] doubles -> Arrays.toString(doubles);
            case long[] longs -> Arrays.toString(longs);
            default -> throw new IllegalArgumentException("unexpected array [value=" + value + ']');
        };
    }
}
