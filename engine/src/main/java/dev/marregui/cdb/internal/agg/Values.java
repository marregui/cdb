package dev.marregui.cdb.internal.agg;

import java.util.Arrays;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.vector.Hashing;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * A growable column of one type, by index: the keys of a group table, the stored value of a group. NULL is the type's
 * sentinel, as in a {@link Vector}. The static helpers hash, compare and test values of a vector the same way.
 */
public final class Values {

    /** The bytes of a reference in an array, with the compressed references every heap under 32 GiB has. */
    static final int REFERENCE_BYTES = 4;
    // a String and its array of bytes: their headers and fields, padded, on a 64-bit JVM with compressed references
    private static final int TEXT_BYTES = 40;
    private static final int LIST_BYTES = 16; // an array's header
    private static final int INITIAL_CAPACITY = 16;
    // a percentile group's first value list; a sizing hint
    private static final int INITIAL_LIST = 8;
    // the largest array the JVM allocates on every collector, with the headroom ArrayList keeps
    private static final int MAX_CAPACITY = Integer.MAX_VALUE - 8;

    private final CdbType type;
    // the heap of the arrays in binaryValues, doubleArrays or longArrays
    private long arrayBytes;
    private byte[][] binaryValues;
    private boolean[] booleanValues;
    private int capacity;
    private double[][] doubleArrays;
    private double[] doubleValues;
    private long[][] longArrays;
    // the high halves of a UUID column, whose low halves are lowValues
    private long[] longValues;
    private long[] lowValues;
    // the bytes of the texts in textValues; 0 while a SYMBOL's texts are all its dictionary's
    private long textBytes;
    // false while every text is a dictionary's own, which this column does not add to the heap
    private boolean textsCopied;
    private String[] textValues;

    /** An empty column of {@code type}. */
    public Values(final CdbType type) {
        this.type = type;
        textsCopied = type != CdbType.SYMBOL;
        allocate(INITIAL_CAPACITY);
    }

    /** Values {@code a} and {@code b} of {@code v} compared: NULLs first, then ascending; BOOLEAN false first. */
    public static int compare(final Vector v, final int a, final int b) {
        return switch (v.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> Long.compare(v.getLong(a), v.getLong(b));
            case DOUBLE -> compareDoubles(v.getDouble(a), v.getDouble(b));
            case BOOLEAN -> Boolean.compare(v.getBoolean(a), v.getBoolean(b));
            case SYMBOL, VARCHAR, JSON -> compareTexts(v, a, b);
            case UUID -> compareUuids(v, a, b);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("order by", v.type, -1);
        };
    }

    /** NaN (DOUBLE's NULL) first, then ascending. */
    public static int compareDoubles(final double a, final double b) {
        final boolean nanA = Double.isNaN(a);
        final boolean nanB = Double.isNaN(b);
        if (nanA || nanB) {
            return Boolean.compare(nanB, nanA);
        }
        return Double.compare(a, b);
    }

    /** Null first, then by {@link String#compareTo}. */
    public static int compareTexts(final String a, final String b) {
        if (a == null || b == null) {
            return Boolean.compare(b == null, a == null);
        }
        return a.compareTo(b);
    }

    // the order of compareTexts(String, String), read through the vector's text accessors
    private static int compareTexts(final Vector v, final int a, final int b) {
        final boolean nullA = v.isNull(a);
        final boolean nullB = v.isNull(b);
        if (nullA || nullB) {
            return Boolean.compare(nullB, nullA);
        }
        return v.textCompare(a, v, b);
    }

    private static int compareUuids(final Vector v, final int a, final int b) {
        final boolean nullA = v.isNull(a);
        final boolean nullB = v.isNull(b);
        if (nullA || nullB) {
            return Boolean.compare(nullB, nullA);
        }
        return Uuids.compare(v.uuidHigh(a), v.uuidLow(a), v.uuidHigh(b), v.uuidLow(b));
    }

    /** The heap an array of {@code length} LONG or DOUBLE values takes. */
    static long listBytes(final int length) {
        return LIST_BYTES + (long) Long.BYTES * length;
    }

    /** The heap {@code text} takes, estimated at a byte a character; 0 for null. */
    public static long textBytes(final String text) {
        return text == null ? 0L : TEXT_BYTES + text.length();
    }

    /** True when values {@code a} and {@code b} of {@code v} are equal as {@link #sameAs} decides it. */
    public static boolean equal(final Vector v, final int a, final int b) {
        return switch (v.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> v.getLong(a) == v.getLong(b);
            case DOUBLE -> sameDouble(v.getDouble(a), v.getDouble(b));
            case BOOLEAN -> v.getBoolean(a) == v.getBoolean(b);
            case SYMBOL, VARCHAR, JSON -> sameText(v, a, v, b);
            case UUID -> v.uuidHigh(a) == v.uuidHigh(b) && v.uuidLow(a) == v.uuidLow(b);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("group by", v.type, -1);
        };
    }

    /**
     * {@code list}, or a longer copy when it holds fewer than {@code needed} values; a new one of at least
     * {@link #INITIAL_LIST} when it is null. A per-group value list of the percentile accumulators.
     */
    static double[] room(final double[] list, final long needed) {
        if (list == null) {
            return new double[grownCapacity(0, Math.max(INITIAL_LIST, needed))];
        }
        return needed > list.length ? Arrays.copyOf(list, grownCapacity(list.length, needed)) : list;
    }

    /** {@link #room(double[], long)} for LONG values. */
    static long[] room(final long[] list, final long needed) {
        if (list == null) {
            return new long[grownCapacity(0, Math.max(INITIAL_LIST, needed))];
        }
        return needed > list.length ? Arrays.copyOf(list, grownCapacity(list.length, needed)) : list;
    }

    // equality of two values of one type: NaN equals NaN and -0.0 is not 0.0, by their bits; NULL texts equal
    private static boolean sameDouble(final double a, final double b) {
        return Double.doubleToLongBits(a) == Double.doubleToLongBits(b);
    }

    private static boolean sameText(final String a, final String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static boolean sameText(final Vector v, final int a, final Vector w, final int b) {
        final boolean nullA = v.isNull(a);
        return nullA == w.isNull(b) && (nullA || v.textEquals(a, w, b));
    }

    private static boolean sameText(final String a, final Vector v, final int row) {
        return a == null ? v.isNull(row) : !v.isNull(row) && v.textEquals(row, a);
    }

    /** The hash of value {@code row}; equal values (the NULLs of a type among them) hash alike. */
    public static long hash(final Vector v, final int row) {
        return switch (v.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> Hashing.of(v.getLong(row));
            // folds every NaN into one and tells -0.0 from 0.0, as sameDouble does
            case DOUBLE -> Hashing.of(Double.doubleToLongBits(v.getDouble(row)));
            case BOOLEAN -> Hashing.of(v.getBoolean(row) ? 1L : 0L);
            case SYMBOL, VARCHAR, JSON -> v.isNull(row) ? Hashing.NULL : v.textHash(row);
            case UUID -> Hashing.of(v.uuidHigh(row), v.uuidLow(row));
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("group by", v.type, -1);
        };
    }

    /** The heap the column takes, estimated. */
    public long heapBytes() {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE -> (long) Long.BYTES * capacity;
            case UUID -> (long) Uuids.BYTES * capacity;
            case BOOLEAN -> capacity;
            case SYMBOL, VARCHAR, JSON -> textBytes + (long) REFERENCE_BYTES * capacity;
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> arrayBytes + (long) REFERENCE_BYTES * capacity;
        };
    }

    /** Makes room for indexes {@code [0, size)}. */
    public void ensure(final int size) {
        if (size > capacity) {
            allocate(grownCapacity(capacity, size));
        }
    }

    /** True when value {@code index} equals value {@code row} of {@code source}, of this type; NULL equals NULL. */
    public boolean sameAs(final int index, final Vector source, final int row) {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> longValues[index] == source.getLong(row);
            case DOUBLE -> sameDouble(doubleValues[index], source.getDouble(row));
            case BOOLEAN -> booleanValues[index] == source.getBoolean(row);
            case SYMBOL, VARCHAR, JSON -> sameText(textValues[index], source, row);
            case UUID -> longValues[index] == source.uuidHigh(row) && lowValues[index] == source.uuidLow(row);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("keep in a group", type, -1);
        };
    }

    /**
     * True when value {@code index} equals value {@code sourceIndex} of {@code source}, a column of this type, as
     * {@link #sameAs(int, Vector, int)} decides it.
     */
    public boolean sameAs(final int index, final Values source, final int sourceIndex) {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> longValues[index] == source.longValues[sourceIndex];
            case DOUBLE -> sameDouble(doubleValues[index], source.doubleValues[sourceIndex]);
            case BOOLEAN -> booleanValues[index] == source.booleanValues[sourceIndex];
            case SYMBOL, VARCHAR, JSON -> sameText(textValues[index], source.textValues[sourceIndex]);
            case UUID -> longValues[index] == source.longValues[sourceIndex]
                    && lowValues[index] == source.lowValues[sourceIndex];
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("keep in a group", type, -1);
        };
    }

    /** Sets value {@code index}, below the size last ensured, to value {@code row} of {@code source}, of this type. */
    public void set(final int index, final Vector source, final int row) {
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> longValues[index] = source.getLong(row);
            case DOUBLE -> doubleValues[index] = source.getDouble(row);
            case BOOLEAN -> booleanValues[index] = source.getBoolean(row);
            // a String of its own, as the page's backing may be bytes it does not keep
            case SYMBOL, VARCHAR, JSON -> setText(index, source.textAt(row),
                    // a copied text has bytes in its vector, but for the empty one, which takes no heap of its own
                    textsCopied || source.textBytes() > 0L);
            case UUID -> {
                longValues[index] = source.uuidHigh(row);
                lowValues[index] = source.uuidLow(row);
            }
            case DOUBLE_ARRAY -> setArray(index, source.doubleArrayAt(row));
            case LONG_ARRAY -> setArray(index, source.longArrayAt(row));
            case BINARY -> setBinary(index, source.arrayBytes(row));
        }
    }

    /**
     * Sets value {@code index}, below the size last ensured, to value {@code sourceIndex} of {@code source}, a column
     * of this type.
     */
    public void set(final int index, final Values source, final int sourceIndex) {
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> longValues[index] = source.longValues[sourceIndex];
            case DOUBLE -> doubleValues[index] = source.doubleValues[sourceIndex];
            case BOOLEAN -> booleanValues[index] = source.booleanValues[sourceIndex];
            case SYMBOL, VARCHAR, JSON -> setText(index, source.textValues[sourceIndex], source.textsCopied);
            case UUID -> {
                longValues[index] = source.longValues[sourceIndex];
                lowValues[index] = source.lowValues[sourceIndex];
            }
            // the array itself, which nothing changes once it is kept
            case DOUBLE_ARRAY -> setArray(index, source.doubleArrays[sourceIndex]);
            case LONG_ARRAY -> setArray(index, source.longArrays[sourceIndex]);
            case BINARY -> setBinary(index, source.binaryValues[sourceIndex]);
        }
    }

    public CdbType type() {
        return type;
    }

    /** Writes value {@code index} to value {@code row} of {@code out}, a vector of this type. */
    public void write(final int index, final Vector out, final int row) {
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> out.setLong(row, longValues[index]);
            case DOUBLE -> out.setDouble(row, doubleValues[index]);
            case BOOLEAN -> out.setBoolean(row, booleanValues[index]);
            case SYMBOL, VARCHAR, JSON -> out.setText(row, textValues[index]);
            case UUID -> out.setUuid(row, longValues[index], lowValues[index]);
            case DOUBLE_ARRAY -> out.setDoubleArray(row, doubleArrays[index]);
            case LONG_ARRAY -> out.setLongArray(row, longArrays[index]);
            case BINARY -> out.setBinary(row, binaryValues[index]);
        }
    }

    /** The capacity to grow to for {@code needed} values: {@code current} doubled, at least {@code needed}. */
    static int grownCapacity(final int current, final long needed) {
        if (needed < 0 || needed > MAX_CAPACITY) {
            throw new CdbException("cannot hold more values [needed=" + needed + ", limit=" + MAX_CAPACITY + ']', -1);
        }
        final int doubled = current > MAX_CAPACITY / 2 ? MAX_CAPACITY : current * 2;
        return Math.max(doubled, (int) needed);
    }

    private void allocate(final int newCapacity) {
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> longValues = longValues == null
                    ? new long[newCapacity]
                    : Arrays.copyOf(longValues, newCapacity);
            case DOUBLE -> doubleValues = doubleValues == null
                    ? new double[newCapacity]
                    : Arrays.copyOf(doubleValues, newCapacity);
            case BOOLEAN -> booleanValues = booleanValues == null
                    ? new boolean[newCapacity]
                    : Arrays.copyOf(booleanValues, newCapacity);
            case SYMBOL, VARCHAR, JSON -> textValues = textValues == null
                    ? new String[newCapacity]
                    : Arrays.copyOf(textValues, newCapacity);
            case DOUBLE_ARRAY -> doubleArrays = doubleArrays == null
                    ? new double[newCapacity][]
                    : Arrays.copyOf(doubleArrays, newCapacity);
            case LONG_ARRAY -> longArrays = longArrays == null
                    ? new long[newCapacity][]
                    : Arrays.copyOf(longArrays, newCapacity);
            case BINARY -> binaryValues = binaryValues == null
                    ? new byte[newCapacity][]
                    : Arrays.copyOf(binaryValues, newCapacity);
            case UUID -> {
                longValues = longValues == null ? new long[newCapacity] : Arrays.copyOf(longValues, newCapacity);
                lowValues = lowValues == null ? new long[newCapacity] : Arrays.copyOf(lowValues, newCapacity);
            }
        }
        capacity = newCapacity;
    }

    // values is null for NULL
    private void setArray(final int index, final double[] values) {
        arrayBytes += values == null ? 0 : listBytes(values.length);
        arrayBytes -= doubleArrays[index] == null ? 0 : listBytes(doubleArrays[index].length);
        doubleArrays[index] = values;
    }

    // values is null for NULL
    private void setArray(final int index, final long[] values) {
        arrayBytes += values == null ? 0 : listBytes(values.length);
        arrayBytes -= longArrays[index] == null ? 0 : listBytes(longArrays[index].length);
        longArrays[index] = values;
    }

    // value is null for NULL
    private void setBinary(final int index, final byte[] value) {
        arrayBytes += value == null ? 0 : LIST_BYTES + (long) value.length;
        arrayBytes -= binaryValues[index] == null ? 0 : LIST_BYTES + (long) binaryValues[index].length;
        binaryValues[index] = value;
    }

    // copied: text is not a dictionary's own. From the first such text on, every text counts, the dictionary's too
    private void setText(final int index, final String text, final boolean copied) {
        if (copied && !textsCopied) {
            textsCopied = true;
            for (final String held : textValues) {
                textBytes += textBytes(held);
            }
        }
        if (textsCopied) {
            textBytes += textBytes(text) - textBytes(textValues[index]);
        }
        textValues[index] = text;
    }
}
