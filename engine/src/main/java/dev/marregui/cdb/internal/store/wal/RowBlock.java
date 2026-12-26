package dev.marregui.cdb.internal.store.wal;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.schema.ColumnDef;

/**
 * The rows of a commit held in native memory by column while a commit merges them, NULL as in {@link CdbType}; {@link
 * #size} rows are valid. The block's memory comes from the epoch of {@link BlockArenas} it joined (filled on a request
 * thread, written by the applier), tagged with its table and counted in bytes, and is given back by {@link #close},
 * which first points every column at a one-byte segment of a closed arena, so a read or write after the close throws
 * ({@link IllegalStateException}, or {@link IndexOutOfBoundsException} for an offset past that byte) rather than reach
 * bytes given back, which the epoch hands to its next block. Fixed-width columns are one segment each; a column whose
 * values vary in length (SYMBOL, VARCHAR, JSON, BINARY and the array types) holds their bytes, UTF-8, as given or
 * little-endian elements, in one segment that grows by doubling, the outgrown one given back, and per row their start
 * and byte length ({@code -1} for NULL), and for text their UTF-16 length. Not safe for concurrent use: one thread uses
 * a block at a time, and none while another closes it.
 * <p>
 * A segment the epoch reuses is not zeroed: a row not yet set reads NULL in a variable-length column, and in a
 * fixed-width column whatever bytes the segment's last block left, so its writer sets every column of each row before
 * a read of it. The readers read rows below {@link #size}, all set; a resize copies the row at the size too, the one
 * being written, and a variable-length row's start, UTF-16 length and bytes are read only once its length is set.
 */
public final class RowBlock implements AutoCloseable {

    // native bytes of every block not yet closed, across the process
    private static final AtomicLong LIVE_BYTES = new AtomicLong();
    // a segment whose arena is closed: every access throws IllegalStateException, as the block's own arena's did
    private static final MemorySegment CLOSED = closedSegment();
    private static final int NULL_LENGTH = -1;
    // the first segment of a variable-length column, per row of capacity; grown by doubling from there
    private static final long VALUE_BYTES_PER_ROW = 8L;
    // the most elements whose bytes fit the byte array of a vector: every JVM allocates Integer.MAX_VALUE - 8 bytes
    private static final int MAX_ELEMENTS = (Integer.MAX_VALUE - 8) / Long.BYTES;
    private static final ValueLayout.OfDouble DOUBLE_LE =
            ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG_LE =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    public final CdbType[] types;
    /**
     * The rows set so far, at most the capacity: only the writer that fills the block sets it, before it hands it on.
     */
    public int size;
    private final String tag;
    private final BlockArenas arenas;
    private final BlockArenas.Epoch epoch;
    // per column: the values of a fixed-width column, the bytes of the values of a variable-length one
    private final MemorySegment[] values;
    // per variable-length column, per row: start in values (long), byte length (int); of text, UTF-16 length (int)
    private final MemorySegment[] starts;
    private final MemorySegment[] lengths;
    private final MemorySegment[] chars;
    // per variable-length column: the bytes of values used
    private final long[] used;
    // the writer's scanner for setJson, made at its first JSON value
    private Json json;
    private long bytes;
    private boolean closed;

    public RowBlock(final List<ColumnDef> columns, final int capacity) {
        this("rows", columns, capacity);
    }

    /** A block of {@code capacity} rows of {@code columns}, its native memory tagged {@code tag} (its table). */
    public RowBlock(final String tag, final List<ColumnDef> columns, final int capacity) {
        if (capacity < 0) {
            throw new IllegalArgumentException("refuse negative capacity [tag=" + tag + ", capacity=" + capacity + ']');
        }
        final int n = columns.size();
        final CdbType[] columnTypes = new CdbType[n];
        for (int c = 0; c < n; c++) {
            columnTypes[c] = columns.get(c).type();
        }
        this(tag, columnTypes, BlockArenas.shared(), null);
        try {
            for (int c = 0; c < n; c++) {
                allocateColumn(c, capacity, capacity * VALUE_BYTES_PER_ROW);
            }
        } catch (final RuntimeException | Error e) {
            close();
            throw e;
        }
    }

    // a block of columns with no memory yet: each throws when touched until allocateColumn; it joins the epoch of
    // beside, an open block of the same arenas, when there is one
    private RowBlock(final String tag, final CdbType[] types, final BlockArenas arenas, final RowBlock beside) {
        final int n = types.length;
        this.tag = tag;
        this.types = types;
        this.arenas = arenas;
        values = new MemorySegment[n];
        starts = new MemorySegment[n];
        lengths = new MemorySegment[n];
        chars = new MemorySegment[n];
        used = new long[n];
        for (final MemorySegment[] segments : List.of(values, starts, lengths, chars)) {
            Arrays.fill(segments, CLOSED);
        }
        epoch = beside == null ? arenas.join() : arenas.join(beside.epoch);
    }

    /** Native bytes of every block not yet closed. */
    @TestOnly
    public static long liveBytes() {
        return LIVE_BYTES.get();
    }

    /** Native bytes this block holds; 0 once closed. */
    @TestOnly
    long bytes() {
        return bytes;
    }

    public String tag() {
        return tag;
    }

    public long getLong(final int column, final int row) {
        return values[column].getAtIndex(ValueLayout.JAVA_LONG, row);
    }

    public void setLong(final int column, final int row, final long value) {
        values[column].setAtIndex(ValueLayout.JAVA_LONG, row, value);
    }

    public double getDouble(final int column, final int row) {
        return values[column].getAtIndex(ValueLayout.JAVA_DOUBLE, row);
    }

    public void setDouble(final int column, final int row, final double value) {
        values[column].setAtIndex(ValueLayout.JAVA_DOUBLE, row, value);
    }

    public boolean getBoolean(final int column, final int row) {
        return values[column].get(ValueLayout.JAVA_BYTE, row) != 0;
    }

    public void setBoolean(final int column, final int row, final boolean value) {
        values[column].set(ValueLayout.JAVA_BYTE, row, value ? (byte) 1 : (byte) 0);
    }

    public long uuidHigh(final int column, final int row) {
        return values[column].getAtIndex(ValueLayout.JAVA_LONG, 2L * row);
    }

    public long uuidLow(final int column, final int row) {
        return values[column].getAtIndex(ValueLayout.JAVA_LONG, 2L * row + 1L);
    }

    public void setUuid(final int column, final int row, final long high, final long low) {
        values[column].setAtIndex(ValueLayout.JAVA_LONG, 2L * row, high);
        values[column].setAtIndex(ValueLayout.JAVA_LONG, 2L * row + 1L, low);
    }

    /** Text value {@code row} of {@code column} as a String, null when NULL. */
    public String textAt(final int column, final int row) {
        final int length = lengths[column].getAtIndex(ValueLayout.JAVA_INT, row);
        if (length == NULL_LENGTH) {
            return null;
        }
        final long start = starts[column].getAtIndex(ValueLayout.JAVA_LONG, row);
        final byte[] utf8 = new byte[length];
        MemorySegment.copy(values[column], ValueLayout.JAVA_BYTE, start, utf8, 0, length);
        return new String(utf8, StandardCharsets.UTF_8);
    }

    /** True for a column whose values vary in length: text, SYMBOL included, arrays or BINARY. */
    public boolean isVariable(final int column) {
        return types[column].isText() || types[column].isVariable();
    }

    /** The byte length of value {@code row} of the variable-length {@code column}, {@code -1} when NULL. */
    public int valueLength(final int column, final int row) {
        return lengths[column].getAtIndex(ValueLayout.JAVA_INT, row);
    }

    /**
     * The most bytes value {@code row} of the variable-length {@code column} takes in a file, 0 for NULL: an array's
     * or a BINARY value's own; for text 3 per UTF-16 char, the most one encodes to.
     */
    public long valueBytesAtMost(final int column, final int row) {
        return types[column].isText() ? 3L * textChars(column, row) : Math.max(0, valueLength(column, row));
    }

    /** The UTF-16 length of text value {@code row} of {@code column}, as {@link String#length()}; 0 when set NULL. */
    public int textChars(final int column, final int row) {
        return chars[column].getAtIndex(ValueLayout.JAVA_INT, row);
    }

    /** Copies the bytes of value {@code row} of the variable-length {@code column}, not NULL, to {@code dst}. */
    public void copyValue(final int column, final int row, final byte[] dst, final int at) {
        final int length = lengths[column].getAtIndex(ValueLayout.JAVA_INT, row);
        final long start = starts[column].getAtIndex(ValueLayout.JAVA_LONG, row);
        MemorySegment.copy(values[column], ValueLayout.JAVA_BYTE, start, dst, at, length);
    }

    /**
     * Copies the bytes {@code [from, from + n)} of value {@code row} of the variable-length {@code column}, not NULL,
     * to {@code dst} at {@code at}.
     */
    public void copyValue(final int column, final int row, final int from, final byte[] dst, final int at,
            final int n) {
        final long start = starts[column].getAtIndex(ValueLayout.JAVA_LONG, row);
        MemorySegment.copy(values[column], ValueLayout.JAVA_BYTE, start + from, dst, at, n);
    }

    /** True when text values {@code a} and {@code b} of {@code column} are equal, both NULL included. */
    public boolean textEquals(final int column, final int a, final int b) {
        final int length = lengths[column].getAtIndex(ValueLayout.JAVA_INT, a);
        if (length != lengths[column].getAtIndex(ValueLayout.JAVA_INT, b)) {
            return false;
        }
        if (length == NULL_LENGTH) {
            return true;
        }
        final long sa = starts[column].getAtIndex(ValueLayout.JAVA_LONG, a);
        final long sb = starts[column].getAtIndex(ValueLayout.JAVA_LONG, b);
        return MemorySegment.mismatch(values[column], sa, sa + length, values[column], sb, sb + length) < 0L;
    }

    /** A hash of text value {@code row} of {@code column} over its UTF-8 bytes; 0 for NULL. */
    public int textHash(final int column, final int row) {
        final int length = lengths[column].getAtIndex(ValueLayout.JAVA_INT, row);
        if (length == NULL_LENGTH) {
            return 0;
        }
        final long start = starts[column].getAtIndex(ValueLayout.JAVA_LONG, row);
        int h = 1;
        for (long i = start; i < start + length; i++) {
            h = 31 * h + values[column].get(ValueLayout.JAVA_BYTE, i);
        }
        return h;
    }

    /**
     * Sets a JSON column's value when {@code utf8} is one JSON text: returns
     * {@link Json#VALID}, else the UTF-8 offset that breaks it, the row's value left unset.
     */
    public int setJson(final int column, final int row, final byte[] utf8, final int chars) {
        if (utf8 == null) {
            setText(column, row, null, 0);
            return Json.VALID;
        }
        if (json == null) {
            json = new Json();
        }
        final int invalidAt = json.invalidAt(utf8, 0, utf8.length);
        if (invalidAt == Json.VALID) {
            setUtf8(column, row, utf8, chars);
        }
        return invalidAt;
    }

    public String setCheckedJson(
            final int column,
            final int row,
            final byte[] utf8,
            final int chars,
            final JsonSchema schema
    ) {
        if (json == null) {
            json = new Json();
        }
        final String failure = schema.violation(json, utf8, 0, utf8.length);
        if (failure == null) {
            setUtf8(column, row, utf8, chars);
        }
        return failure;
    }

    public void setText(final int column, final int row, final String value) {
        setText(column, row, value == null ? null : value.getBytes(StandardCharsets.UTF_8),
                value == null ? 0 : value.length());
    }

    public void setText(final int column, final int row, final byte[] utf8, final int chars) {
        if (utf8 == null) {
            lengths[column].setAtIndex(ValueLayout.JAVA_INT, row, NULL_LENGTH);
            this.chars[column].setAtIndex(ValueLayout.JAVA_INT, row, 0);
            return;
        }
        setUtf8(column, row, utf8, chars);
    }

    /** Sets a text value, or a checked JSON text, from the UTF-8 bytes {@code utf8[from, from + length)}. */
    public void setText(final int column, final int row, final byte[] utf8, final int from, final int length) {
        int utf16Length = 0;
        for (int i = from; i < from + length; i++) {
            final int b = utf8[i] & 0xff;
            // a continuation byte adds none, the first byte of four a surrogate pair
            utf16Length += b >= 0xf0 ? 2 : (b & 0xc0) == 0x80 ? 0 : 1;
        }
        setUtf8(column, row, utf8, from, length, utf16Length);
    }

    /** Sets the value to NULL, {@code false} in a BOOLEAN column. */
    public void setNull(final int column, final int row) {
        switch (types[column]) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> setLong(column, row, Long.MIN_VALUE);
            case UUID -> setUuid(column, row, Uuids.NULL_HALF, Uuids.NULL_HALF);
            case DOUBLE -> setDouble(column, row, Double.NaN);
            case BOOLEAN -> setBoolean(column, row, false);
            case SYMBOL, VARCHAR, JSON -> setText(column, row, null);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> setArray(column, row, null);
        }
    }

    private void setUtf8(final int column, final int row, final byte[] utf8, final int chars) {
        setUtf8(column, row, utf8, 0, utf8.length, chars);
    }

    private void setUtf8(
            final int column,
            final int row,
            final byte[] utf8,
            final int from,
            final int length,
            final int chars
    ) {
        setBytes(column, row, utf8, from, length);
        this.chars[column].setAtIndex(ValueLayout.JAVA_INT, row, chars);
    }

    // value row of the variable-length column, not NULL, from its bytes
    private void setBytes(final int column, final int row, final byte[] value, final int from, final int length) {
        final long start = reserve(column, row, length);
        MemorySegment.copy(value, from, values[column], ValueLayout.JAVA_BYTE, start, length);
    }

    /**
     * Sets an array or BINARY value to a copy of the bytes the store keeps: an array's elements as 8 little-endian
     * bytes each, a BINARY value's own; null for NULL.
     */
    public void setArray(final int column, final int row, final byte[] stored) {
        if (stored == null) {
            lengths[column].setAtIndex(ValueLayout.JAVA_INT, row, NULL_LENGTH);
        } else {
            setBytes(column, row, stored, 0, stored.length);
        }
    }

    /** Sets a DOUBLE_ARRAY column's value to a copy of {@code value}, null for NULL. */
    public void setDoubleArray(final int column, final int row, final double[] value) {
        if (value == null) {
            setArray(column, row, null);
            return;
        }
        final long start = reserve(column, row, arrayBytes(value.length));
        MemorySegment.copy(value, 0, values[column], DOUBLE_LE, start, value.length);
    }

    /** Sets a LONG_ARRAY column's value to a copy of {@code value}, null for NULL. */
    public void setLongArray(final int column, final int row, final long[] value) {
        if (value == null) {
            setArray(column, row, null);
            return;
        }
        final long start = reserve(column, row, arrayBytes(value.length));
        MemorySegment.copy(value, 0, values[column], LONG_LE, start, value.length);
    }

    /** BINARY value {@code row} as a new array, null when NULL. */
    public byte[] binaryAt(final int column, final int row) {
        final int length = valueLength(column, row);
        if (length == NULL_LENGTH) {
            return null;
        }
        return values[column].asSlice(starts[column].getAtIndex(ValueLayout.JAVA_LONG, row), length)
                .toArray(ValueLayout.JAVA_BYTE);
    }

    /** The elements of array {@code row} of a DOUBLE_ARRAY column, null when NULL. */
    public double[] doubleArrayAt(final int column, final int row) {
        final int length = valueLength(column, row);
        if (length == NULL_LENGTH) {
            return null;
        }
        final double[] value = new double[length / Double.BYTES];
        MemorySegment.copy(values[column], DOUBLE_LE, starts[column].getAtIndex(ValueLayout.JAVA_LONG, row), value, 0,
                value.length);
        return value;
    }

    /** The elements of array {@code row} of a LONG_ARRAY column, null when NULL. */
    public long[] longArrayAt(final int column, final int row) {
        final int length = valueLength(column, row);
        if (length == NULL_LENGTH) {
            return null;
        }
        final long[] value = new long[length / Long.BYTES];
        MemorySegment.copy(values[column], LONG_LE, starts[column].getAtIndex(ValueLayout.JAVA_LONG, row), value, 0,
                value.length);
        return value;
    }

    /** The bytes {@code elements} elements take; refused past the most one value holds. */
    static int arrayBytes(final int elements) {
        if (elements > MAX_ELEMENTS) {
            throw new CdbException("refuse array over 2 GB [elements=" + elements + ", limit=" + MAX_ELEMENTS + ']',
                    -1);
        }
        return elements * Long.BYTES;
    }

    /** Copies row {@code from} of {@code source}, of the same columns, to row {@code to} of this block. */
    public void copyRow(final RowBlock source, final int from, final int to) {
        copyRows(source, from, to, 1);
    }

    /**
     * Copies rows {@code [from, from + n)} of {@code source} to rows from {@code to}; the columns of {@code source}
     * are the first of this block's, the others left as they are.
     */
    public void copyRows(final RowBlock source, final int from, final int to, final int n) {
        copyRows(source, from, to, n, source.types.length);
    }

    /** Copies only the leading {@code columns} shared by both blocks. */
    public void copyRows(final RowBlock source, final int from, final int to, final int n, final int columns) {
        for (int c = 0; c < columns; c++) {
            copyColumn(source, c, from, to, n);
        }
    }

    /**
     * A block of this one's rows with only {@code columns}, to be kept once this one is closed: its memory is given
     * back with that of {@code beside}, an open copy the caller closes together with it, null for the first. Its other
     * columns throw when read or written. The caller closes both.
     */
    public RowBlock copyOf(final int[] columns, final RowBlock beside) {
        final RowBlock copy = new RowBlock(tag, types, BlockArenas.kept(), beside);
        try {
            for (final int c : columns) {
                copy.allocateColumn(c, size, used[c]);
                copy.copyColumn(this, c, 0, 0, size);
            }
        } catch (final RuntimeException | Error e) {
            copy.close();
            throw e;
        }
        copy.size = size;
        return copy;
    }

    /** Frees the block's native memory; idempotent, safe on a half-built block. */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        final long freed = bytes;
        bytes = 0L;
        // detach, then give back: no column reaches the epoch's bytes once the block left it, nor a segment the epoch
        // hands to its next block
        free(values);
        free(starts);
        free(lengths);
        free(chars);
        arenas.leave(epoch);
        LIVE_BYTES.addAndGet(-freed);
    }

    private void copyColumn(final RowBlock source, final int c, final int from, final int to, final int n) {
        switch (types[c]) {
            case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE -> MemorySegment.copy(source.values[c],
                    (long) from * Long.BYTES, values[c], (long) to * Long.BYTES, (long) n * Long.BYTES);
            case UUID -> MemorySegment.copy(source.values[c], (long) from * Uuids.BYTES,
                    values[c], (long) to * Uuids.BYTES, (long) n * Uuids.BYTES);
            case BOOLEAN -> MemorySegment.copy(source.values[c], from, values[c], to, n);
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> {
                if (n > 0) {
                    copyValues(source, c, from, to, n);
                }
            }
        }
    }

    // the values of variable-length column c, those that lie one after another in source copied at once
    private void copyValues(final RowBlock source, final int c, final int from, final int to, final int n) {
        long total = 0L;
        for (int i = 0; i < n; i++) {
            total += Math.max(0, source.lengths[c].getAtIndex(ValueLayout.JAVA_INT, from + i));
        }
        final boolean isText = types[c].isText();
        long at = room(c, total);
        // the run of source bytes [runFrom, runTo) not yet copied, which goes to runAt
        long runFrom = 0L;
        long runTo = 0L;
        long runAt = at;
        for (int i = 0; i < n; i++) {
            final int length = source.lengths[c].getAtIndex(ValueLayout.JAVA_INT, from + i);
            lengths[c].setAtIndex(ValueLayout.JAVA_INT, to + i, length);
            if (isText) {
                chars[c].setAtIndex(ValueLayout.JAVA_INT, to + i,
                        length == NULL_LENGTH ? 0 : source.chars[c].getAtIndex(ValueLayout.JAVA_INT, from + i));
            }
            if (length == NULL_LENGTH) {
                continue;
            }
            final long start = source.starts[c].getAtIndex(ValueLayout.JAVA_LONG, from + i);
            if (start != runTo) {
                MemorySegment.copy(source.values[c], runFrom, values[c], runAt, runTo - runFrom);
                runFrom = start;
                runAt = at;
            }
            starts[c].setAtIndex(ValueLayout.JAVA_LONG, to + i, at);
            runTo = start + length;
            at += length;
        }
        MemorySegment.copy(source.values[c], runFrom, values[c], runAt, runTo - runFrom);
        used[c] = at;
    }

    // makes value row of variable-length column c one of length bytes, free ones in its segment; returns their start,
    // for the caller to write
    private long reserve(final int c, final int row, final int length) {
        final long start = room(c, length);
        used[c] = start + length;
        starts[c].setAtIndex(ValueLayout.JAVA_LONG, row, start);
        lengths[c].setAtIndex(ValueLayout.JAVA_INT, row, length);
        return start;
    }

    // where the next length bytes of variable-length column c go in its segment, which grows by doubling when they do
    // not fit
    private long room(final int c, final long length) {
        if (closed) {
            // the columns are detached, but a grow would take memory from an epoch the block left
            throw new IllegalStateException("refuse a write to a closed row block [tag=" + tag + ']');
        }
        final long start = used[c];
        final long need = start + length;
        final MemorySegment old = values[c];
        if (need > old.byteSize()) {
            final long doubled = old.byteSize() > Long.MAX_VALUE / 2L ? Long.MAX_VALUE : old.byteSize() * 2L;
            final MemorySegment grown = allocate(Math.max(need, doubled), 1L);
            MemorySegment.copy(old, 0L, grown, 0L, start);
            values[c] = grown;
            // the column reaches only the grown segment now, so the old one goes back to the epoch for its next block
            epoch.free(old);
            bytes -= old.byteSize();
            LIVE_BYTES.addAndGet(-old.byteSize());
        }
        return start;
    }

    // a shared arena, so an access from any thread throws IllegalStateException; a confined one would throw
    // WrongThreadException on every thread but the one that loaded this class
    private static MemorySegment closedSegment() {
        final Arena arena = Arena.ofShared();
        final MemorySegment segment = arena.allocate(1L);
        arena.close();
        return segment;
    }

    // the memory of column c for capacity rows, the values of a variable-length one starting at valueBytes
    private void allocateColumn(final int c, final int capacity, final long valueBytes) {
        switch (types[c]) {
            case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE ->
                    values[c] = allocate((long) capacity * Long.BYTES, Long.BYTES);
            case UUID -> values[c] = allocate((long) capacity * Uuids.BYTES, Long.BYTES);
            case BOOLEAN -> values[c] = allocate(capacity, 1L);
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> {
                values[c] = allocate(valueBytes, 1L);
                starts[c] = allocate((long) capacity * Long.BYTES, Long.BYTES);
                lengths[c] = allocate((long) capacity * Integer.BYTES, Integer.BYTES);
                if (types[c].isText()) {
                    chars[c] = allocate((long) capacity * Integer.BYTES, Integer.BYTES);
                }
                // every row NULL until set, as a fresh String[] was: a length of -1 is all one bits
                lengths[c].fill((byte) -1);
            }
        }
    }

    private MemorySegment allocate(final long byteSize, final long alignment) {
        final MemorySegment segment = epoch.allocate(byteSize, alignment);
        bytes += byteSize;
        LIVE_BYTES.addAndGet(byteSize);
        return segment;
    }

    // points each column at CLOSED, then gives its segment back to the epoch
    private void free(final MemorySegment[] segments) {
        for (int c = 0; c < segments.length; c++) {
            final MemorySegment segment = segments[c];
            segments[c] = CLOSED;
            if (segment != CLOSED) {
                epoch.free(segment);
            }
        }
    }
}
