package dev.marregui.cdb.internal.server.wire;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * A query's rows in Arrow's IPC streaming format: a schema message, record batch messages, one for each
 * {@link #batch} with rows, and the end marker {@link #end} writes. The marker does not tell a whole stream from a cut
 * one, as a batch can end in the same bytes: the end of the HTTP answer does.
 *
 * <p>A message is its metadata, a FlatBuffers table, then its body: each column's buffers one after another, each
 * padded to 8 bytes. A SQL NULL is a 0 bit in its column's validity buffer; a column without one in the batch has an
 * empty validity buffer. An array is a list, whose elements are a column of their own with a validity buffer and
 * nullable, as the NULL of an array's element is a null too. The values are little-endian, but a UUID's 16 bytes, which
 * are in the order it prints.
 *
 * <p>One batch at a time is held, in buffers kept for the next and counted in the query's {@link QueryMemory}; rows
 * that take much more than {@link #SPLIT_BYTES} go out in several batches of about that. The elements of the one array
 * and the bytes of the one binary being written are held as well, and not counted. Used by one thread.
 */
public final class ArrowWriter {

    /** The media type of the stream. */
    public static final String CONTENT_TYPE = "application/vnd.apache.arrow.stream";
    /**
     * What a batch's buffers hold, over all columns, once no more rows go in: 1,024 rows of 1 KiB each stay whole, and
     * a value longer than this goes whole too. Not measured: it bounds what a stream holds beside the engine's page.
     */
    static final int SPLIT_BYTES = 1 << 20;

    // the name Arrow's own libraries give a list's elements
    private static final String ELEMENT_NAME = "item";
    // the numbers here are those of the format's Message.fbs and Schema.fbs: a union's tag or an enum's value
    private static final int CONTINUATION = 0xFFFF_FFFF;
    private static final int HEADER_RECORD_BATCH = 3;
    private static final int HEADER_SCHEMA = 1;
    // what the buffers may take between two batches: a batch's bytes in buffers that double as they grow
    private static final int KEPT_BYTES = 2 * SPLIT_BYTES;
    private static final byte[] PADDING = new byte[Long.BYTES];
    private static final int PRECISION_DOUBLE = 2;
    private static final int TYPE_BINARY = 4;
    private static final int TYPE_BOOL = 6;
    private static final int TYPE_FIXED_SIZE_BINARY = 15;
    private static final int TYPE_FLOATING_POINT = 3;
    private static final int TYPE_INT = 2;
    private static final int TYPE_LIST = 12;
    private static final int TYPE_TIMESTAMP = 10;
    private static final int TYPE_UTF8 = 5;
    private static final int UNIT_MICROSECOND = 2;
    private static final int UNIT_NANOSECOND = 3;
    private static final int VERSION_5 = 4;

    private final FlatBuffer message = new FlatBuffer();
    private final OutputStream out;
    private final Buffer prefix = new Buffer();
    // each buffer's place and length in the body: two numbers apiece
    private long[] buffers;
    // null until the first batch tells them
    private Column[] columns;
    // each column's rows and NULLs, after an array column's those of its elements: two numbers apiece
    private long[] nodes;
    // what a row takes in the buffers beside its texts, binaries and arrays
    private int rowBits;

    /** Writes to {@code out}, which it neither flushes nor closes. */
    public ArrowWriter(final OutputStream out) {
        this.out = out;
    }

    /**
     * Writes one batch of the rows from {@code from} on, as many as it takes, and answers the row after them: the rest
     * go in the next call. The rows have the same columns in every call; the first call writes the schema before them.
     */
    public int batch(final Rows rows, final int from) throws IOException {
        if (columns == null) {
            schema(rows);
        }
        final int count = rows.rowCount();
        return from < count ? batch(rows, from, count) : count;
    }

    /** Writes the end marker, after at least one {@link #batch}. */
    public void end() throws IOException {
        prefix.clear();
        prefix.putInt(CONTINUATION);
        prefix.putInt(0);
        prefix.writeTo(out);
    }

    private static int padding(final int bytes) {
        return -bytes & (Long.BYTES - 1);
    }

    // writes the rows from `from` on that one record batch takes; answers the row after them
    private int batch(final Rows rows, final int from, final int count) throws IOException {
        final int to = variable(rows, from, count);
        final int size = to - from;
        long body = 0L;
        int buffer = 0;
        int node = 0;
        for (int c = 0; c < columns.length; c++) {
            final Column column = columns[c];
            if (!column.isVariable()) {
                column.values(rows, c, from, to);
            }
            final int nulls = column.validity(rows, c, from, to);
            nodes[node++] = size;
            nodes[node++] = nulls;
            body = place(buffer++, body, column.validity.length);
            if (column.isVariable()) {
                body = place(buffer++, body, column.offsets.length);
            }
            if (column.type.isArray()) {
                nodes[node++] = column.data.length / Long.BYTES;
                nodes[node++] = column.elementValidity();
                body = place(buffer++, body, column.elements.length);
            }
            body = place(buffer++, body, column.data.length);
        }
        message.clear();
        final int bufferVector = message.longPairs(buffers, buffer);
        final int nodeVector = message.longPairs(nodes, node / 2);
        // RecordBatch: 0 length, 1 nodes, 2 buffers
        message.startTable(3);
        message.addLong(0, size);
        message.addOffset(1, nodeVector);
        message.addOffset(2, bufferVector);
        header(HEADER_RECORD_BATCH, message.endTable(), body);
        for (final Column column : columns) {
            column.validity.writeTo(out);
            if (column.isVariable()) {
                column.offsets.writeTo(out);
            }
            column.elements.writeTo(out);
            column.data.writeTo(out);
        }
        return to;
    }

    // the metadata that names an extension type, one the format's own list of them defines
    private int extension(final String name) {
        final int[] pairs = {pair("ARROW:extension:name", name), pair("ARROW:extension:metadata", "")};
        return message.offsets(pairs, pairs.length);
    }

    private int field(final String name, final CdbType type) {
        final int nameAt = message.string(name.getBytes(StandardCharsets.UTF_8));
        final int children = switch (type) {
            case DOUBLE_ARRAY -> message.offsets(new int[] {field(ELEMENT_NAME, CdbType.DOUBLE)}, 1);
            case LONG_ARRAY -> message.offsets(new int[] {field(ELEMENT_NAME, CdbType.LONG)}, 1);
            case LONG, DOUBLE, BOOLEAN, TIMESTAMP, TIMESTAMP_NS, SYMBOL, VARCHAR, JSON, UUID, BINARY ->
                    message.offsets(new int[0], 0);
        };
        final int metadata = switch (type) {
            case JSON -> extension("arrow.json");
            case UUID -> extension("arrow.uuid");
            case LONG, DOUBLE, BOOLEAN, TIMESTAMP, TIMESTAMP_NS, SYMBOL, VARCHAR, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> 0;
        };
        final int tag = switch (type) {
            case LONG -> TYPE_INT;
            case DOUBLE -> TYPE_FLOATING_POINT;
            case BOOLEAN -> TYPE_BOOL;
            case TIMESTAMP, TIMESTAMP_NS -> TYPE_TIMESTAMP;
            case SYMBOL, VARCHAR, JSON -> TYPE_UTF8;
            case UUID -> TYPE_FIXED_SIZE_BINARY;
            case DOUBLE_ARRAY, LONG_ARRAY -> TYPE_LIST;
            case BINARY -> TYPE_BINARY;
        };
        final int typeAt = type(type);
        // Field: 0 name, 1 nullable, 2 the type's tag, 3 type, 4 dictionary, 5 children, 6 custom_metadata
        message.startTable(7);
        message.addOffset(0, nameAt);
        message.addOffset(3, typeAt);
        message.addOffset(5, children);
        if (metadata != 0) {
            message.addOffset(6, metadata);
        }
        message.addBoolean(1, true);
        message.addByte(2, tag);
        return message.endTable();
    }

    // the message's metadata, from its header table on, behind its length
    private void header(final int type, final int table, final long bodyBytes) throws IOException {
        // Message: 0 version, 1 the header's tag, 2 header, 3 bodyLength
        message.startTable(4);
        message.addLong(3, bodyBytes);
        message.addOffset(2, table);
        message.addShort(0, VERSION_5);
        message.addByte(1, type);
        message.finish(message.endTable());
        prefix.clear();
        prefix.putInt(CONTINUATION);
        prefix.putInt(message.length());
        prefix.writeTo(out);
        out.write(message.array(), message.start(), message.length());
    }

    private int pair(final String key, final String value) {
        final int keyAt = message.string(key.getBytes(StandardCharsets.UTF_8));
        final int valueAt = message.string(value.getBytes(StandardCharsets.UTF_8));
        // KeyValue: 0 key, 1 value
        message.startTable(2);
        message.addOffset(0, keyAt);
        message.addOffset(1, valueAt);
        return message.endTable();
    }

    // notes a buffer of `bytes` at `offset` of the body; answers the next one's offset
    private long place(final int buffer, final long offset, final int bytes) {
        buffers[2 * buffer] = offset;
        buffers[2 * buffer + 1] = bytes;
        return offset + bytes + padding(bytes);
    }

    private void schema(final Rows rows) throws IOException {
        final int count = rows.columnCount();
        columns = new Column[count];
        // an array column has two nodes and four buffers, a text column one and three, any other one and two
        nodes = new long[2 * 2 * count];
        buffers = new long[2 * 4 * count];
        final int[] fields = new int[count];
        for (int c = 0; c < count; c++) {
            columns[c] = new Column(rows.type(c));
            // a bit of validity each
            rowBits += columns[c].valueBits() + 1;
            fields[c] = field(rows.columnName(c), rows.type(c));
        }
        final int fieldVector = message.offsets(fields, count);
        // Schema: 0 endianness, little when absent, 1 fields
        message.startTable(2);
        message.addOffset(1, fieldVector);
        header(HEADER_SCHEMA, message.endTable(), 0L);
    }

    // writes the texts, binaries and arrays of the rows from `from` on, a row at a time, until the batch's buffers are
    // full; answers the row after the last, at least one after `from`
    private int variable(final Rows rows, final int from, final int count) throws IOException {
        long kept = 0L;
        for (final Column column : columns) {
            kept += column.capacity();
        }
        for (final Column column : columns) {
            if (kept > KEPT_BYTES) {
                column.release();
            }
            column.clear();
        }
        int row = from;
        long bits = 0L;
        do {
            for (int c = 0; c < columns.length; c++) {
                if (columns[c].type.isArray()) {
                    bits += columns[c].array(rows, c, row);
                } else if (columns[c].isVariable()) {
                    bits += (long) Byte.SIZE * columns[c].bytes(rows, c, row);
                }
            }
            bits += rowBits;
            row++;
        } while (row < count && bits < (long) Byte.SIZE * SPLIT_BYTES);
        return row;
    }

    // the table of the type's own numbers
    private int type(final CdbType type) {
        final int zone = type.isTimestamp() ? message.string("UTC".getBytes(StandardCharsets.UTF_8)) : 0;
        message.startTable(2);
        switch (type) {
            case LONG -> {
                message.addInt(0, Long.SIZE);
                // signed
                message.addBoolean(1, true);
            }
            case DOUBLE -> message.addShort(0, PRECISION_DOUBLE);
            case TIMESTAMP, TIMESTAMP_NS -> {
                message.addOffset(1, zone);
                message.addShort(0, type == CdbType.TIMESTAMP ? UNIT_MICROSECOND : UNIT_NANOSECOND);
            }
            case UUID -> message.addInt(0, Uuids.BYTES);
            case BOOLEAN, SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> {
                // the tag says all there is
            }
        }
        return message.endTable();
    }

    /** Bytes that grow as they are written, counted in the query's memory, and are kept for the next batch. */
    private static final class Buffer extends OutputStream {

        private static final VarHandle INT_LE =
                MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
        private static final VarHandle LONG_LE =
                MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
        private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8; // the largest every JVM allocates

        private final QueryMemory.Holding held = QueryMemory.hold();
        private byte[] bytes = new byte[Long.BYTES];
        private int length;

        @Override
        public void write(final byte[] source, final int start, final int count) {
            reserve(count);
            System.arraycopy(source, start, bytes, length, count);
            length += count;
        }

        /** Writes the low 8 bits of {@code value}. */
        @Override
        public void write(final int value) {
            reserve(1);
            bytes[length++] = (byte) value;
        }

        private void clear() {
            length = 0;
        }

        // whether the 8 bytes at `at` are the NULL of a DOUBLE, any NaN, or that of a LONG
        private boolean isNull(final int at, final boolean isDouble) {
            final long bits = (long) LONG_LE.get(bytes, at);
            return isDouble ? Double.isNaN(Double.longBitsToDouble(bits)) : bits == Long.MIN_VALUE;
        }

        private void putInt(final int value) {
            reserve(Integer.BYTES);
            INT_LE.set(bytes, length, value);
            length += Integer.BYTES;
        }

        private void putLong(final long value) {
            reserve(Long.BYTES);
            LONG_LE.set(bytes, length, value);
            length += Long.BYTES;
        }

        private void release() {
            bytes = new byte[Long.BYTES];
            held.release();
        }

        private void reserve(final int more) {
            final long needed = (long) length + more;
            if (needed <= bytes.length) {
                return;
            }
            if (needed > MAX_ARRAY_SIZE) {
                throw new CdbException("cannot hold a batch's values [neededBytes=" + needed + ", maxBytes="
                        + MAX_ARRAY_SIZE + ']', -1);
            }
            // doubles up to a batch's bytes, then grows by a quarter, so that a full batch leaves little unused
            final long next = bytes.length < SPLIT_BYTES ? Math.min(SPLIT_BYTES, 2L * bytes.length)
                    : bytes.length + (bytes.length >> 2);
            final int capacity = (int) Math.min(MAX_ARRAY_SIZE, Math.max(needed, next));
            held.set(capacity);
            bytes = Arrays.copyOf(bytes, capacity);
        }

        // writes the bytes, padded to 8
        private void writeTo(final OutputStream target) throws IOException {
            target.write(bytes, 0, length);
            target.write(PADDING, 0, padding(length));
        }
    }

    /** One column's buffers for the batch being written. */
    private static final class Column {

        private final Buffer data = new Buffer();
        // of an array column: the validity of the elements in data
        private final Buffer elements = new Buffer();
        // of a text or binary column: where each value starts in data, and where the last one ends; of an array column
        // the same, as a count of elements
        private final Buffer offsets = new Buffer();
        private final CdbType type;
        private final Buffer validity = new Buffer();

        private Column(final CdbType type) {
            this.type = type;
        }

        // adds the row's array to those of the batch; answers the bits it takes, one of validity for each element
        private long array(final Rows rows, final int column, final int row) {
            final int before = data.length;
            if (!rows.isNull(row, column)) {
                if (type == CdbType.DOUBLE_ARRAY) {
                    for (final double value : rows.getDoubleArray(row, column)) {
                        data.putLong(Double.doubleToRawLongBits(value));
                    }
                } else {
                    for (final long value : rows.getLongArray(row, column)) {
                        data.putLong(value);
                    }
                }
            }
            offsets.putInt(data.length / Long.BYTES);
            return (data.length - before) / Long.BYTES * (Long.SIZE + 1L);
        }

        private void bits(final Rows rows, final int column, final int from, final int to) {
            int bits = 0;
            for (int row = from; row < to; row++) {
                final int bit = row - from & 7;
                if (rows.getBoolean(row, column)) {
                    bits |= 1 << bit;
                }
                if (bit == 7 || row == to - 1) {
                    data.write(bits);
                    bits = 0;
                }
            }
        }

        // adds the row's text or binary to those of the batch; answers its bytes
        private int bytes(final Rows rows, final int column, final int row) throws IOException {
            final int before = data.length;
            if (type.isText()) {
                rows.writeText(row, column, data);
            } else if (!rows.isNull(row, column)) {
                final byte[] value = rows.getBinary(row, column);
                data.write(value, 0, value.length);
            }
            offsets.putInt(data.length);
            return data.length - before;
        }

        private long capacity() {
            return (long) data.bytes.length + elements.bytes.length + offsets.bytes.length + validity.bytes.length;
        }

        private void clear() {
            data.clear();
            elements.clear();
            offsets.clear();
            if (isVariable()) {
                offsets.putInt(0);
            }
        }

        // the validity of the elements in data, kept only when one is NULL; answers the count of NULLs
        private int elementValidity() {
            final int count = data.length / Long.BYTES;
            int nulls = 0;
            int bits = 0;
            for (int i = 0; i < count; i++) {
                final int bit = i & 7;
                if (data.isNull(i * Long.BYTES, type == CdbType.DOUBLE_ARRAY)) {
                    nulls++;
                } else {
                    bits |= 1 << bit;
                }
                if (bit == 7 || i == count - 1) {
                    elements.write(bits);
                    bits = 0;
                }
            }
            if (nulls == 0) {
                elements.clear();
            }
            return nulls;
        }

        // whether a value's length varies, so that the column has offsets
        private boolean isVariable() {
            return type.isText() || type.isArray() || type == CdbType.BINARY;
        }

        private void release() {
            data.release();
            elements.release();
            offsets.release();
            validity.release();
        }

        // the bits of rows [from, to), 1 for a value, kept only when there is a NULL; answers the count of NULLs
        private int validity(final Rows rows, final int column, final int from, final int to) {
            validity.clear();
            int nulls = 0;
            int bits = 0;
            for (int row = from; row < to; row++) {
                final int bit = row - from & 7;
                if (rows.isNull(row, column)) {
                    nulls++;
                } else {
                    bits |= 1 << bit;
                }
                if (bit == 7 || row == to - 1) {
                    validity.write(bits);
                    bits = 0;
                }
            }
            if (nulls == 0) {
                validity.clear();
            }
            return nulls;
        }

        // what one row takes in the column's own buffers, a text's or binary's bytes and an array's elements aside
        private int valueBits() {
            return switch (type) {
                case LONG, DOUBLE, TIMESTAMP, TIMESTAMP_NS -> Long.SIZE;
                case UUID -> 2 * Long.SIZE;
                case BOOLEAN -> 1;
                case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> Integer.SIZE;
            };
        }

        // the values of rows [from, to) of any type but a text, a binary or an array; what is under a NULL means
        // nothing to a reader
        private void values(final Rows rows, final int column, final int from, final int to) {
            switch (type) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                    for (int row = from; row < to; row++) {
                        data.putLong(rows.getLong(row, column));
                    }
                }
                case DOUBLE -> {
                    for (int row = from; row < to; row++) {
                        data.putLong(Double.doubleToRawLongBits(rows.getDouble(row, column)));
                    }
                }
                case UUID -> {
                    for (int row = from; row < to; row++) {
                        data.putLong(Long.reverseBytes(rows.getUuidHigh(row, column)));
                        data.putLong(Long.reverseBytes(rows.getUuidLow(row, column)));
                    }
                }
                case BOOLEAN -> bits(rows, column, from, to);
                case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY ->
                        throw new IllegalStateException("cannot write a value of any length as one of a fixed length"
                                + " [type=" + type + ']');
            }
        }
    }
}
