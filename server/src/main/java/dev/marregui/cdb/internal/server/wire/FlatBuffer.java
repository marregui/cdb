package dev.marregui.cdb.internal.server.wire;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Builds one FlatBuffers message, the encoding of Arrow's metadata, from its end to its start: what a table points to
 * is written before the table, and a position is the count of bytes from the end. Every number is little-endian and
 * aligned to its own size. Reused after {@link #clear}. A table's fields are named by their place in the schema file.
 */
final class FlatBuffer {

    private static final VarHandle INT_LE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8; // the largest array size every JVM allocates
    private static final VarHandle SHORT_LE =
            MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);

    // the message fills the array from its end; what is before the message is zero
    private byte[] bytes = new byte[1_024];
    private int fieldCount;
    // the open table's fields: the position of each, 0 for one not written
    private int[] fields = new int[8];
    private int length;
    private int tableEnd;

    void addBoolean(final int field, final boolean value) {
        addByte(field, value ? 1 : 0);
    }

    /** A field of one byte, the low 8 bits of {@code value}. */
    void addByte(final int field, final int value) {
        reserve(1);
        length++;
        bytes[bytes.length - length] = (byte) value;
        fields[field] = length;
    }

    void addInt(final int field, final int value) {
        align(Integer.BYTES, 0);
        putInt(value);
        fields[field] = length;
    }

    void addLong(final int field, final long value) {
        align(Long.BYTES, 0);
        putLong(value);
        fields[field] = length;
    }

    /** A field that points to the string, table or vector at {@code position}. */
    void addOffset(final int field, final int position) {
        align(Integer.BYTES, 0);
        putOffset(position);
        fields[field] = length;
    }

    void addShort(final int field, final int value) {
        align(Short.BYTES, 0);
        putShort(value);
        fields[field] = length;
    }

    /** The array that holds the message, valid until it is next written. */
    byte[] array() {
        return bytes;
    }

    /** Forgets the message, for the next one. */
    void clear() {
        Arrays.fill(bytes, start(), bytes.length, (byte) 0);
        length = 0;
    }

    /** Ends the open table; answers its position. */
    int endTable() {
        align(Integer.BYTES, 0);
        putInt(0);
        final int table = length;
        for (int field = fieldCount - 1; field >= 0; field--) {
            putShort(fields[field] == 0 ? 0 : table - fields[field]);
        }
        putShort(table - tableEnd);
        putShort((fieldCount + 2) * Short.BYTES);
        // the table begins with the distance back to the list of its fields just written
        INT_LE.set(bytes, bytes.length - table, length - table);
        return table;
    }

    /** Ends the message with its root; its length is then a multiple of 8. */
    void finish(final int root) {
        align(Long.BYTES, Integer.BYTES);
        putOffset(root);
    }

    /** The bytes written so far. */
    int length() {
        return length;
    }

    /** Writes a one-element vector of longs and returns its position. */
    int longVector(final long value) {
        align(Long.BYTES, 0);
        putLong(value);
        putInt(1);
        return length;
    }

    /**
     * Writes a vector of structs of two longs each, the first {@code count} pairs of {@code pairs}; answers its
     * position.
     */
    int longPairs(final long[] pairs, final int count) {
        align(Long.BYTES, 0);
        for (int i = 2 * count - 1; i >= 0; i--) {
            putLong(pairs[i]);
        }
        putInt(count);
        return length;
    }

    /** Writes a vector of pointers to {@code positions}, the first {@code count} of them; answers its position. */
    int offsets(final int[] positions, final int count) {
        align(Integer.BYTES, Math.multiplyExact(count, Integer.BYTES));
        for (int i = count - 1; i >= 0; i--) {
            putOffset(positions[i]);
        }
        putInt(count);
        return length;
    }

    /** Where the message starts in {@link #array}. */
    int start() {
        return bytes.length - length;
    }

    /** Starts a table of {@code count} fields; no other table is open. */
    void startTable(final int count) {
        if (fields.length < count) {
            fields = new int[count];
        }
        Arrays.fill(fields, 0, count, 0);
        fieldCount = count;
        tableEnd = length;
    }

    /** Writes a string; answers its position. */
    int string(final byte[] utf8) {
        // a zero byte ends the text, and its length comes before it
        align(Integer.BYTES, Math.addExact(utf8.length, 1));
        length += 1 + utf8.length;
        System.arraycopy(utf8, 0, bytes, start(), utf8.length);
        putInt(utf8.length);
        return length;
    }

    // pads so that what is written next, `after` bytes and then a value of `size`, leaves the value aligned
    private void align(final int size, final int after) {
        // below size, as the mask leaves no more
        final int padding = (int) (-((long) length + after) & (size - 1));
        reserve(Math.addExact(Math.addExact(padding, after), size));
        length += padding;
    }

    private void putInt(final int value) {
        reserve(Integer.BYTES);
        length += Integer.BYTES;
        INT_LE.set(bytes, start(), value);
    }

    private void putLong(final long value) {
        reserve(Long.BYTES);
        length += Long.BYTES;
        LONG_LE.set(bytes, start(), value);
    }

    // a pointer counts from itself forward to what it points to
    private void putOffset(final int position) {
        putInt(length + Integer.BYTES - position);
    }

    private void putShort(final int value) {
        if (value < 0 || value > 0xFFFF) {
            throw new IllegalArgumentException("refuse a number over 16 bits [value=" + value + ']');
        }
        reserve(Short.BYTES);
        length += Short.BYTES;
        SHORT_LE.set(bytes, start(), (short) value);
    }

    private void reserve(final int more) {
        final long needed = (long) length + more;
        if (needed <= bytes.length) {
            return;
        }
        if (needed > MAX_ARRAY_SIZE) {
            throw new IllegalStateException("cannot hold message [neededBytes=" + needed + ", maxBytes="
                    + MAX_ARRAY_SIZE + ']');
        }
        final byte[] grown = new byte[(int) Math.min(MAX_ARRAY_SIZE, Math.max(needed, 2L * bytes.length))];
        System.arraycopy(bytes, start(), grown, grown.length - length, length);
        bytes = grown;
    }
}
