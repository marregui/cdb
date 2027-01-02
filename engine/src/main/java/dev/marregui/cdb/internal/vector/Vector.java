package dev.marregui.cdb.internal.vector;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;

/**
 * One column of a {@link Page}, read and written through its accessors: {@link #getLong} for LONG and TIMESTAMP,
 * {@link #getDouble} for DOUBLE, {@link #getBoolean} for BOOLEAN, the text accessors for SYMBOL, VARCHAR and JSON,
 * {@link #uuidHigh} and {@link #uuidLow} for UUID, the array accessors for DOUBLE_ARRAY and LONG_ARRAY,
 * {@link #setBinary} and {@link #arrayBytes} for BINARY.
 * NULL is the type's sentinel ({@link CdbType}): {@link #NULL_LONG}, NaN, a null text, a null array. Values past the
 * page's size are unspecified. Text is held as UTF-8 bytes, and a SYMBOL value set by key as the key of the vector's
 * one {@link SymbolDictionary} ({@link TextColumn}); it compares and hashes as {@link String} does (the sign of
 * {@link String#compareTo}, {@link String#hashCode}). An array is held as the bytes of its elements
 * ({@link ArrayColumn}), a BINARY value as its bytes ({@link BinaryColumn}).
 */
public final class Vector {

    /** A NULL BOOLEAN's byte: a second bit beside true's, read by AND, OR and NOT. */
    public static final byte NULL_BOOLEAN = 3;
    /** The NULL of LONG and TIMESTAMP. */
    public static final long NULL_LONG = Long.MIN_VALUE;
    /** {@link #symbolKey} of a value whose dictionary key the vector does not carry. */
    public static final int NO_KEY = -1;
    // what poison writes: a LONG no column holds by chance, a NaN whose payload no arithmetic produces
    public static final long POISON_LONG = Long.MIN_VALUE + 1L;
    static final double POISON_DOUBLE = Double.longBitsToDouble(0x7FF4_DEAD_BEEF_0001L);
    private static final ValueLayout.OfLong LONG_BE =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfDouble DOUBLE_LE =
            ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    public final CdbType type;
    private final ArrayColumn arrays;
    private final BinaryColumn binaries;
    private final byte[] booleans;
    private final double[] doubles;
    // a UUID takes two: value i's high half at 2i, its low half at 2i + 1
    private final long[] longs;
    private final TextColumn texts;
    // texts, arrays or binaries, for what does not depend on what the bytes mean; null for a fixed-width type
    private final VariableColumn variable;
    // the values [0, summed) are not here, only their sum; 0 when the vector holds its values
    private int summed;
    private double total;

    private Vector(final CdbType type, final int capacity, final boolean full, final boolean kept,
            final boolean keyed) {
        this.type = type;
        longs = switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> new long[capacity];
            case UUID -> new long[2 * capacity];
            case BOOLEAN, DOUBLE, SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> null;
        };
        doubles = type == CdbType.DOUBLE ? new double[capacity] : null;
        booleans = type == CdbType.BOOLEAN ? new byte[capacity] : null;
        texts = type.isText() ? new TextColumn(capacity, keyed, full, kept) : null;
        arrays = type.isArray() ? new ArrayColumn(type, capacity, full, kept) : null;
        binaries = type == CdbType.BINARY ? new BinaryColumn(capacity, full, kept) : null;
        variable = texts != null ? texts : arrays != null ? arrays : binaries;
    }

    /**
     * The refusal of {@code operation} over a value of {@code type}, an array type or BINARY, at the statement's
     * {@code position}.
     */
    public static CdbException arrayRefused(final String operation, final CdbType type, final int position) {
        return new CdbException("cannot " + operation + (type.isArray() ? " an array" : " a BINARY value") + " [type="
                + type + ']', position);
    }

    /**
     * True for a type whose values have an order and a hash, so that they sort, group, join and are the key of a table:
     * every type but the arrays and BINARY, whose values are only equal or not.
     */
    public static boolean isKeyType(final CdbType type) {
        return !type.isArray() && type != CdbType.BINARY;
    }

    /** A vector of {@code type} for up to {@code capacity} values. */
    public static Vector of(final CdbType type, final int capacity) {
        return new Vector(type, capacity, false, false, type == CdbType.SYMBOL);
    }

    /**
     * {@link #of} for a text {@code type} whose values may be set by {@link #setSymbol} and carried as keys, as a
     * SYMBOL's are: the VARCHAR column of a file that stores its texts in a dictionary. Only for a reader of
     * {@link #symbolKey}: others take a VARCHAR value with no {@link #utf8} for NULL.
     */
    public static Vector ofKeyed(final CdbType type, final int capacity) {
        if (!type.isText()) {
            throw new IllegalArgumentException("refuse keys for a type that is not text [type=" + type + ']');
        }
        return new Vector(type, capacity, false, false, true);
    }

    /** {@link #of}, for a vector whose owner keeps it and counts its {@link #heapBytes} in the query's memory. */
    public static Vector ofKept(final CdbType type, final int capacity) {
        return new Vector(type, capacity, false, true, type == CdbType.SYMBOL);
    }

    /**
     * {@link #of}, the arrays of its variable-length values sized for all {@code capacity} values at once rather than
     * grown from a few: for a vector that is filled, as a page a scan lends.
     */
    static Vector ofFull(final CdbType type, final int capacity) {
        return new Vector(type, capacity, true, false, type == CdbType.SYMBOL);
    }

    /** The number of values the vector has room for. */
    public int capacity() {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> longs.length;
            case UUID -> longs.length / 2;
            case DOUBLE -> doubles.length;
            case BOOLEAN -> booleans.length;
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> variable.capacity();
        };
    }

    /** The heap the first {@code n} values take; the rest of the arrays is room not used. */
    long usedBytes(final int n) {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE -> (long) Long.BYTES * n;
            case UUID -> (long) Uuids.BYTES * n;
            case BOOLEAN -> n;
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> variable.usedBytes(n);
        };
    }

    /** The heap the vector's values take, a SYMBOL's dictionary aside: the store keeps it for every query. */
    public long heapBytes() {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS, UUID -> (long) Long.BYTES * longs.length;
            case DOUBLE -> (long) Double.BYTES * doubles.length;
            case BOOLEAN -> booleans.length;
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> variable.heapBytes();
        };
    }

    /**
     * Copies {@code n} little-endian LONG or TIMESTAMP values of {@code src} from byte {@code offset} to indexes
     * {@code at} on, one bulk copy; the store's NULL is {@link #NULL_LONG}, as here.
     */
    public void readLongs(final int at, final MemorySegment src, final long offset, final int n) {
        MemorySegment.copy(src, LONG_LE, offset, longs, at, n);
    }

    /** {@link #readLongs(int, MemorySegment, long, int)} of the rows {@code [from, from + n)} of {@code src}. */
    public void readLongs(final int at, final ColumnSource src, final long from, final int n) {
        src.longs(from, n, longs, at);
    }

    /** {@link #readLongs} for UUID: the store keeps a value's halves in the order they have here. */
    public void readUuids(final int at, final MemorySegment src, final long offset, final int n) {
        MemorySegment.copy(src, LONG_LE, offset, longs, 2 * at, 2 * n);
    }

    /** {@link #readLongs} for DOUBLE: NaN is NULL in both. */
    public void readDoubles(final int at, final MemorySegment src, final long offset, final int n) {
        MemorySegment.copy(src, DOUBLE_LE, offset, doubles, at, n);
    }

    /**
     * {@link #sum} of the {@code n} little-endian DOUBLE values of {@code src} from byte {@code offset} on, the same
     * bits, without a copy of them.
     */
    public static double sum(final MemorySegment src, final long offset, final int n) {
        double s0 = 0.0;
        double s1 = 0.0;
        double s2 = 0.0;
        double s3 = 0.0;
        double s4 = 0.0;
        double s5 = 0.0;
        double s6 = 0.0;
        double s7 = 0.0;
        int i = 0;
        for (; i <= n - 8; i += 8) {
            final long at = offset + (long) i * Double.BYTES;
            s0 += src.get(DOUBLE_LE, at);
            s1 += src.get(DOUBLE_LE, at + Double.BYTES);
            s2 += src.get(DOUBLE_LE, at + 2 * Double.BYTES);
            s3 += src.get(DOUBLE_LE, at + 3 * Double.BYTES);
            s4 += src.get(DOUBLE_LE, at + 4 * Double.BYTES);
            s5 += src.get(DOUBLE_LE, at + 5 * Double.BYTES);
            s6 += src.get(DOUBLE_LE, at + 6 * Double.BYTES);
            s7 += src.get(DOUBLE_LE, at + 7 * Double.BYTES);
        }
        double sum = s0 + s1 + (s2 + s3) + (s4 + s5 + (s6 + s7));
        for (; i < n; i++) {
            sum += src.get(DOUBLE_LE, offset + (long) i * Double.BYTES);
        }
        return sum;
    }

    /** {@link #readDoubles(int, MemorySegment, long, int)} of the rows {@code [from, from + n)} of {@code src}. */
    public void readDoubles(final int at, final ColumnSource src, final long from, final int n) {
        src.doubles(from, n, doubles, at);
    }

    /** {@link #readLongs} for BOOLEAN, a byte a value: {@link #repairBooleans} of what it copied. */
    public void readBooleans(
            final int at,
            final MemorySegment src,
            final long offset,
            final int n,
            final boolean nullable
    ) {
        MemorySegment.copy(src, ValueLayout.JAVA_BYTE, offset, booleans, at, n);
        repairBooleans(booleans, at, n, nullable);
    }

    /**
     * Makes true of every byte of {@code values[at, at + n)}, read from a file, that no BOOLEAN has: a damaged one,
     * and {@link #NULL_BOOLEAN} unless {@code nullable}.
     */
    public static void repairBooleans(final byte[] values, final int at, final int n, final boolean nullable) {
        // one pass without a branch, as nearly every page is sound: 2 is the one byte below 4 no BOOLEAN has
        int bad = 0;
        if (nullable) {
            for (int i = at; i < at + n; i++) {
                final int b = values[i];
                bad |= (b & ~NULL_BOOLEAN) | (b & 2 & ~(b << 1));
            }
        } else {
            for (int i = at; i < at + n; i++) {
                bad |= values[i] & ~1;
            }
        }
        if (bad == 0) {
            return;
        }
        for (int i = at; i < at + n; i++) {
            values[i] = repairBoolean(values[i], nullable);
        }
    }

    /** {@link #repairBooleans} of one byte. */
    public static byte repairBoolean(final byte value, final boolean nullable) {
        return value == 0 || (nullable && value == NULL_BOOLEAN) ? value : 1;
    }

    /**
     * Copies {@code n} little-endian int keys of {@code dictionary} from byte {@code offset} of {@code src} to indexes
     * {@code at} on, a negative key as NULL: as {@link #setSymbol} per value, in one bulk copy when the vector's
     * dictionary is {@code dictionary} or not yet bound. False when a key is neither -1 nor below {@code size}, the
     * keys {@code dictionary} had given when they were written: the values copied are then of no use.
     */
    public boolean readSymbols(
            final int at,
            final MemorySegment src,
            final long offset,
            final int n,
            final SymbolDictionary dictionary,
            final int size
    ) {
        return texts.readSymbols(at, src, offset, n, dictionary, size);
    }

    /**
     * {@link #readSymbols(int, MemorySegment, long, int, SymbolDictionary, int)} of the rows {@code [from, from + n)}
     * of {@code src}.
     */
    public boolean readSymbols(
            final int at,
            final ColumnSource src,
            final long from,
            final int n,
            final SymbolDictionary dictionary,
            final int size
    ) {
        return texts.readSymbols(at, src, from, n, dictionary, size);
    }

    /**
     * Copies the first {@code n} values, of a fixed-width type, to {@code dst} from byte {@code offset} on in the
     * machine's byte order: a UUID its high half, then its low one, a BOOLEAN one byte, 1 for true.
     */
    public void copyTo(final MemorySegment dst, final long offset, final int n) {
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> MemorySegment.copy(longs, 0, dst, ValueLayout.JAVA_LONG, offset, n);
            case UUID -> MemorySegment.copy(longs, 0, dst, ValueLayout.JAVA_LONG, offset, 2 * n);
            case DOUBLE -> MemorySegment.copy(doubles, 0, dst, ValueLayout.JAVA_DOUBLE, offset, n);
            case BOOLEAN -> MemorySegment.copy(booleans, 0, dst, ValueLayout.JAVA_BYTE, offset, n);
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw new IllegalArgumentException(
                    "refuse bulk copy of values that vary in length [type=" + type + ']');
        }
    }

    /**
     * Copies {@code n} values from {@code from} on to {@code dst} from {@code at} on: a LONG, a timestamp and a DOUBLE
     * as 8 little-endian bytes, a UUID as its 16 in the order it prints.
     */
    public void copyTo(final byte[] dst, final int at, final int from, final int n) {
        final MemorySegment bytes = MemorySegment.ofArray(dst);
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> MemorySegment.copy(longs, from, bytes, LONG_LE, at, n);
            case UUID -> MemorySegment.copy(longs, 2 * from, bytes, LONG_BE, at, 2 * n);
            case DOUBLE -> MemorySegment.copy(doubles, from, bytes, DOUBLE_LE, at, n);
            case BOOLEAN, SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY ->
                    throw new IllegalArgumentException("refuse bulk copy of values that take no 8 or 16 bytes [type="
                            + type + ']');
        }
    }

    /** How many of the {@code n} values from {@code from} on are NULL. */
    public int nullCount(final int from, final int n) {
        int nulls = 0;
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                for (int i = from; i < from + n; i++) {
                    nulls += longs[i] == NULL_LONG ? 1 : 0;
                }
            }
            case DOUBLE -> {
                for (int i = from; i < from + n; i++) {
                    nulls += Double.isNaN(doubles[i]) ? 1 : 0;
                }
            }
            case UUID, BOOLEAN, SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> {
                for (int i = from; i < from + n; i++) {
                    nulls += isNull(i) ? 1 : 0;
                }
            }
        }
        return nulls;
    }

    /** Empties the vector for a refill: variable-length bytes let go, the dictionary unbound, the arrays kept. */
    public void clear() {
        summed = 0;
        if (variable != null) {
            variable.clear();
        }
    }

    /** Overwrites values {@code 0} to {@code n - 1} with the poison of {@link Page#poison}. */
    void poison(final int n) {
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> Arrays.fill(longs, 0, n, POISON_LONG);
            case UUID -> Arrays.fill(longs, 0, 2 * n, POISON_LONG);
            case DOUBLE -> Arrays.fill(doubles, 0, n, POISON_DOUBLE);
            case BOOLEAN -> Arrays.fill(booleans, 0, n, (byte) 1);
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> variable.poison(n);
        }
    }

    public long getLong(final int i) {
        return longs[i];
    }

    public void setLong(final int i, final long value) {
        longs[i] = value;
    }

    /**
     * The sum of DOUBLE values {@code [from, to)}, eight sums side by side added at the end, so its last digits can
     * differ from those of one addition after another. NaN when one of them is NaN; NaN or an infinity when one of the
     * eight sums passes the range of a DOUBLE, also where the values in order would not.
     *
     * @throws IllegalStateException when the vector holds the sum of other values alone ({@link #setSum})
     */
    public double sum(final int from, final int to) {
        if (summed > 0) {
            if (from != 0 || to != summed) {
                throw new IllegalStateException("refuse sum of values not held [from=" + from + ", to=" + to
                        + ", summed=" + summed + ']');
            }
            return total;
        }
        final double[] d = doubles;
        double s0 = 0.0;
        double s1 = 0.0;
        double s2 = 0.0;
        double s3 = 0.0;
        double s4 = 0.0;
        double s5 = 0.0;
        double s6 = 0.0;
        double s7 = 0.0;
        int i = from;
        for (; i <= to - 8; i += 8) {
            s0 += d[i];
            s1 += d[i + 1];
            s2 += d[i + 2];
            s3 += d[i + 3];
            s4 += d[i + 4];
            s5 += d[i + 5];
            s6 += d[i + 6];
            s7 += d[i + 7];
        }
        double sum = s0 + s1 + (s2 + s3) + (s4 + s5 + (s6 + s7));
        for (; i < to; i++) {
            sum += d[i];
        }
        return sum;
    }

    /**
     * Makes {@code sum}, that of the first {@code n} values of a DOUBLE vector, {@code n} above 0, all it holds until
     * the next {@link #clear}: for a reader that asks {@link #sum} of those and nothing else. Under {@code -ea} any
     * other read of them finds poison.
     */
    public void setSum(final int n, final double sum) {
        summed = n;
        total = sum;
        if (Page.POISONS) {
            poison(n);
        }
    }

    public double getDouble(final int i) {
        return doubles[i];
    }

    public void setDouble(final int i, final double value) {
        doubles[i] = value;
    }

    public boolean getBoolean(final int i) {
        return booleans[i] == 1;
    }

    public void setBoolean(final int i, final boolean value) {
        booleans[i] = value ? (byte) 1 : (byte) 0;
    }

    /** A BOOLEAN's byte: 0 false, 1 true, {@link #NULL_BOOLEAN} NULL. */
    public byte getBits(final int i) {
        return booleans[i];
    }

    public void setBits(final int i, final byte value) {
        booleans[i] = value;
    }

    /** The high half of UUID value {@code i}. */
    public long uuidHigh(final int i) {
        return longs[2 * i];
    }

    /** The low half of UUID value {@code i}. */
    public long uuidLow(final int i) {
        return longs[2 * i + 1];
    }

    public void setUuid(final int i, final long high, final long low) {
        longs[2 * i] = high;
        longs[2 * i + 1] = low;
    }

    /** Text value {@code i} as a String, null when NULL; it decodes the value's bytes, so call it at output. */
    public String textAt(final int i) {
        return texts.textAt(i);
    }

    /**
     * Writes the UTF-8 bytes of text value {@code i} to {@code out}, nothing for NULL; always valid UTF-8, an unpaired
     * surrogate as {@code ?}, as {@link String#getBytes(java.nio.charset.Charset)} writes it.
     */
    public void writeText(final int i, final OutputStream out) throws IOException {
        final byte[] bytes = utf8(i);
        if (bytes != null && !hasSurrogate(bytes, utf8Start(i), utf8Length(i))) {
            out.write(bytes, utf8Start(i), utf8Length(i));
        } else if (!isNull(i)) {
            out.write(textAt(i).getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Sets text value {@code i}; null sets NULL. */
    public void setText(final int i, final String value) {
        texts.setText(i, value);
    }

    /** Sets text value {@code i} to a copy of the {@code length} UTF-8 bytes of {@code data} at {@code start}. */
    public void setText(final int i, final byte[] data, final int start, final int length) {
        texts.setText(i, data, start, length);
    }

    /**
     * The array holding text value {@code i}'s UTF-8 bytes, valid until this vector is next written; null when the
     * value is NULL or held as a SYMBOL key, which {@link #textAt} reads.
     */
    public byte[] utf8(final int i) {
        return texts.utf8(i);
    }

    /** The offset of text value {@code i}'s bytes in {@link #utf8}. */
    public int utf8Start(final int i) {
        return texts.utf8Start(i);
    }

    /** The length of text value {@code i}'s bytes in {@link #utf8}. */
    public int utf8Length(final int i) {
        return texts.utf8Length(i);
    }

    /**
     * Sets variable-length value {@code i} to a copy of the {@code length} stored bytes of {@code data} at
     * {@code start}: a text's UTF-8, an array's elements, a BINARY value's bytes.
     */
    public void setBytes(final int i, final MemorySegment data, final long start, final int length) {
        variable.setBytes(i, data, start, length);
    }

    /** Array or BINARY value {@code i} as the store keeps it, in a new array; null when NULL. */
    public byte[] arrayBytes(final int i) {
        return variable.bytesAt(i);
    }

    /** True when the non-NULL BINARY values {@code i} of this and {@code j} of {@code other} hold the same bytes. */
    public boolean binaryEquals(final int i, final Vector other, final int j) {
        return binaries.binaryEquals(i, other.binaries, j);
    }

    /** The number of bytes of BINARY value {@code i}, -1 when it is NULL. */
    public int binaryLength(final int i) {
        return binaries.binaryLength(i);
    }

    /** Sets BINARY value {@code i} to a copy of {@code value}; null sets NULL. */
    public void setBinary(final int i, final byte[] value) {
        if (value == null) {
            binaries.setNull(i);
        } else {
            binaries.setBytes(i, value, 0, value.length);
        }
    }

    /** The number of elements of array value {@code i}, -1 when it is NULL. */
    public int arrayLength(final int i) {
        return arrays.arrayLength(i);
    }

    /** Element {@code k}, from 0, of the non-NULL DOUBLE_ARRAY value {@code i}; NaN when the element is NULL. */
    public double arrayDouble(final int i, final int k) {
        return Double.longBitsToDouble(arrays.elementBits(i, k));
    }

    /** Element {@code k}, from 0, of the non-NULL LONG_ARRAY value {@code i}; {@link #NULL_LONG} when NULL. */
    public long arrayLong(final int i, final int k) {
        return arrays.elementBits(i, k);
    }

    /** True when the non-NULL arrays {@code i} of this and {@code j} of {@code other}, of the same type, are equal. */
    public boolean arrayEquals(final int i, final Vector other, final int j) {
        return arrays.arrayEquals(i, other.arrays, j);
    }

    /** DOUBLE_ARRAY value {@code i} as a new array, null when NULL. */
    public double[] doubleArrayAt(final int i) {
        return arrays.doublesAt(i);
    }

    /** LONG_ARRAY value {@code i} as a new array, null when NULL. */
    public long[] longArrayAt(final int i) {
        return arrays.longsAt(i);
    }

    /** Sets DOUBLE_ARRAY value {@code i} to a copy of {@code values}; null sets NULL. */
    public void setDoubleArray(final int i, final double[] values) {
        arrays.setDoubles(i, values);
    }

    /** Sets LONG_ARRAY value {@code i} to a copy of {@code values}; null sets NULL. */
    public void setLongArray(final int i, final long[] values) {
        arrays.setLongs(i, values);
    }

    /** Sets array value {@code i} to an empty array, which {@link #appendDouble} or {@link #appendLong} fills. */
    public void startArray(final int i) {
        arrays.start(i, 0);
    }

    /** Adds an element to the started DOUBLE_ARRAY value {@code i}; fill one value before the next. */
    public void appendDouble(final int i, final double value) {
        arrays.append(i, Double.doubleToRawLongBits(value));
    }

    /** Adds an element to the started LONG_ARRAY value {@code i}; fill one value before the next. */
    public void appendLong(final int i, final long value) {
        arrays.append(i, value);
    }

    /**
     * Sets SYMBOL value {@code i} to {@code key} of {@code dictionary}: carried as the key when the vector's dictionary
     * is {@code dictionary} or not yet bound (the first such call binds it), else held as the value's bytes.
     */
    public void setSymbol(final int i, final SymbolDictionary dictionary, final int key) {
        texts.setSymbol(i, dictionary, key);
    }

    /** True when the non-NULL text values {@code i} of this and {@code j} of {@code other} are equal. */
    public boolean textEquals(final int i, final Vector other, final int j) {
        return texts.textEquals(i, other.texts, j);
    }

    /** True when the non-NULL text value {@code i} equals the non-null {@code value}. */
    public boolean textEquals(final int i, final String value) {
        return texts.textEquals(i, value);
    }

    /** The sign of {@link String#compareTo} of non-NULL text values {@code i} of this, {@code j} of {@code other}. */
    public int textCompare(final int i, final Vector other, final int j) {
        return texts.textCompare(i, other.texts, j);
    }

    /** The sign of {@link String#compareTo} of the non-NULL text value {@code i} and the non-null {@code value}. */
    public int textCompare(final int i, final String value) {
        return texts.textCompare(i, value);
    }

    /** The {@link Hashing} hash of the non-NULL text value {@code i}. */
    public long textHash(final int i) {
        return texts.textHash(i);
    }

    /** The dictionary key of SYMBOL value {@code i}, {@link #NO_KEY} when the vector does not carry it. */
    public int symbolKey(final int i) {
        return texts == null ? NO_KEY : texts.symbolKey(i);
    }

    /**
     * The dictionary the keys of {@link #symbolKey} come from, null when the vector carries none; the keys of two
     * vectors compare as ints only when this is the same object for both.
     */
    public SymbolDictionary symbolDictionary() {
        return texts == null ? null : texts.symbolDictionary();
    }

    /** True when value {@code i} is NULL. */
    public boolean isNull(final int i) {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> longs[i] == NULL_LONG;
            case UUID -> Uuids.isNull(longs[2 * i], longs[2 * i + 1]);
            case DOUBLE -> Double.isNaN(doubles[i]);
            case BOOLEAN -> booleans[i] == NULL_BOOLEAN;
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> variable.isNull(i);
        };
    }

    // whether the text holds the 3 bytes of a lone surrogate, U+D800 to U+DFFF: 0xED, then 0xA0 or more
    private static boolean hasSurrogate(final byte[] bytes, final int start, final int length) {
        for (int i = start, last = start + length - 1; i < last; i++) {
            if (bytes[i] == (byte) 0xED && (bytes[i + 1] & 0xFF) >= 0xA0) {
                return true;
            }
        }
        return false;
    }

    /** Puts values {@code [at, at + n)} in reverse order, in place; a variable-length value's bytes stay put. */
    public void reverse(final int at, final int n) {
        for (int i = at, j = at + n - 1; i < j; i++, j--) {
            switch (type) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                    final long t = longs[i];
                    longs[i] = longs[j];
                    longs[j] = t;
                }
                case UUID -> {
                    final long high = uuidHigh(i);
                    final long low = uuidLow(i);
                    setUuid(i, uuidHigh(j), uuidLow(j));
                    setUuid(j, high, low);
                }
                case DOUBLE -> {
                    final double t = doubles[i];
                    doubles[i] = doubles[j];
                    doubles[j] = t;
                }
                case BOOLEAN -> {
                    final byte t = booleans[i];
                    booleans[i] = booleans[j];
                    booleans[j] = t;
                }
                case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> variable.swap(i, j);
            }
        }
    }

    /**
     * Makes room for the {@code more} bytes of the values set next, so that they grow no array. No room is made for
     * more than twice {@link Page#TEXT_BYTES}: a page holds that much only with a long value, which the array grows
     * for as it comes, once its length is checked.
     */
    public void makeTextRoom(final long more) {
        if (more > 0L && more <= 2L * Page.TEXT_BYTES) {
            variable.makeRoom((int) more);
        }
    }

    /** Copies value {@code from} of {@code source}, of the same type, to index {@code to} of this vector. */
    public void copy(final Vector source, final int from, final int to) {
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> longs[to] = source.longs[from];
            case UUID -> setUuid(to, source.uuidHigh(from), source.uuidLow(from));
            case DOUBLE -> doubles[to] = source.doubles[from];
            case BOOLEAN -> booleans[to] = source.booleans[from];
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> variable.copy(source.variable, from, to);
        }
    }

    /**
     * Copies {@code n} values of {@code source}, of the same type, from {@code from} to this vector at {@code to}; the
     * ranges may overlap when {@code source} is this vector.
     */
    public void copy(final Vector source, final int from, final int to, final int n) {
        copy(source, -1, from, to, n);
    }

    /**
     * {@link #copy(Vector, int, int, int)} from another vector, when {@code to - 1} is a copy of its value
     * {@code last}: one that shares the bytes of that value there shares them here. {@code last} is negative when
     * there is none.
     */
    public void copy(final Vector source, final int last, final int from, final int to, final int n) {
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> System.arraycopy(source.longs, from, longs, to, n);
            case UUID -> System.arraycopy(source.longs, 2 * from, longs, 2 * to, 2 * n);
            case DOUBLE -> System.arraycopy(source.doubles, from, doubles, to, n);
            case BOOLEAN -> System.arraycopy(source.booleans, from, booleans, to, n);
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY ->
                    variable.copy(source.variable, last, from, to, n);
        }
    }

    /** What {@link #copy} of {@code n} values of {@code source}, another vector, adds to {@link #textBytes}. */
    public long copyBytes(final Vector source, final int from, final int n) {
        return copyBytes(source, -1, from, n);
    }

    /** {@link #copyBytes(Vector, int, int)} after a copy of value {@code last}; negative when there is none. */
    public long copyBytes(final Vector source, final int last, final int from, final int n) {
        if (texts != null) {
            return texts.copyBytes(source.texts, last, from, n);
        }
        return variable == null ? 0L : VariableColumn.copyBytes(source.variable, last, from, n);
    }

    /**
     * No {@link #copy} of {@code n} values of {@code source}, another vector, adds more to {@link #textBytes}: known
     * without a look at them, so {@link Long#MAX_VALUE} when only a look can tell.
     */
    long mostCopyBytes(final Vector source, final int n) {
        return texts == null ? (long) n * source.variable.longestValue() : texts.mostCopyBytes(source.texts, n);
    }

    /**
     * The most bytes {@link #copy} of value {@code i} adds to another vector: cheaper than {@link #copyBytes},
     * and more for a dictionary's value, which the other vector may take by its key alone.
     */
    public long mostTextBytes(final int i) {
        if (texts != null) {
            return texts.mostBytes(i);
        }
        return variable == null || variable.isNull(i) ? 0L : variable.lengths[i];
    }

    /**
     * No variable-length value written since the last {@link #clear} takes more bytes than this; 0 for a type of fixed
     * size.
     * A dictionary's value does not count.
     */
    public int longestText() {
        return variable == null ? 0 : variable.longestValue();
    }

    /**
     * The bytes of variable-length values written since the last {@link #clear}: 0 for other types and dictionary
     * keys.
     */
    public long textBytes() {
        return variable == null ? 0L : variable.writtenBytes();
    }

    /** Sets value {@code i} to NULL. */
    public void setNull(final int i) {
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> longs[i] = NULL_LONG;
            case UUID -> setUuid(i, Uuids.NULL_HALF, Uuids.NULL_HALF);
            case DOUBLE -> doubles[i] = Double.NaN;
            case BOOLEAN -> booleans[i] = NULL_BOOLEAN;
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> variable.setNull(i);
        }
    }
}
