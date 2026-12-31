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
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * A query's rows in Arrow's IPC streaming format: a schema, then record batches with their optional symbol
 * dictionaries and the end marker {@link #end} writes. The marker does not tell a whole stream from a cut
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
 * and the bytes of the one binary being written are held as well, and not counted. The writer also holds one symbol's
 * decoded text and its temporary UTF-8 bytes while processing it. Retained dictionary keys count towards query
 * memory. Used by one thread.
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
    private static final long DICTIONARY_REPLACEMENT = 1L;
    private static final int HEADER_DICTIONARY_BATCH = 2;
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
    private final boolean symbolDictionary;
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
        this(out, false);
    }

    /**
     * With {@code symbolDictionary}, uses dictionaries for SYMBOL columns unless the first batch is empty or a full
     * batch with at least half non-null values would save too little. Without it, every SYMBOL is UTF-8.
     * The caller owns {@code out}.
     */
    public ArrowWriter(final OutputStream out, final boolean symbolDictionary) {
        this.out = out;
        this.symbolDictionary = symbolDictionary;
    }

    /**
     * Writes one batch of the rows from {@code from} on, as many as it takes, and answers the row after them: the rest
     * go in the next call. The rows have the same columns in every call; the first call writes the schema before them.
     */
    public int batch(final Rows rows, final int from) throws IOException {
        final boolean first = columns == null;
        final int count = rows.rowCount();
        if (first) {
            initColumns(rows, from < count);
        }
        if (from < count) {
            return batch(rows, from, count, first);
        }
        if (first) {
            schema(rows);
        }
        return count;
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
    private int batch(final Rows rows, final int from, final int count, final boolean first) throws IOException {
        final int to = variable(rows, from, count);
        final int size = to - from;
        for (int c = 0; c < columns.length; c++) {
            final Column column = columns[c];
            column.prepare(rows, c, from, to, first);
        }
        if (first) {
            schema(rows);
        }
        for (int c = 0; c < columns.length; c++) {
            final Column column = columns[c];
            if (column.dictionary != null) {
                writeDictionary(column, dictionaryId(c));
            }
        }
        long body = 0L;
        int buffer = 0;
        int node = 0;
        for (int c = 0; c < columns.length; c++) {
            final Column column = columns[c];
            nodes[node++] = size;
            nodes[node++] = column.nulls;
            body = place(buffer++, body, column.validity.length);
            if (column.dictionary != null) {
                body = place(buffer++, body, column.dictionary.indices.length);
                continue;
            }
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
        header(HEADER_RECORD_BATCH, recordBatch(size, buffer, node / 2), body);
        for (final Column column : columns) {
            column.validity.writeTo(out);
            if (column.dictionary != null) {
                column.dictionary.indices.writeTo(out);
                continue;
            }
            if (column.isVariable()) {
                column.offsets.writeTo(out);
            }
            column.elements.writeTo(out);
            column.data.writeTo(out);
        }
        return to;
    }

    private static long dictionaryId(final int column) {
        return column + 1L;
    }

    private int dictionaryEncoding(final long id) {
        // Int: signed int32 indices
        message.startTable(2);
        message.addInt(0, Integer.SIZE);
        message.addBoolean(1, true);
        final int indexType = message.endTable();
        // DictionaryEncoding: 0 id, 1 index type, 2 ordered, 3 dictionary kind
        message.startTable(2);
        message.addLong(0, id);
        message.addOffset(1, indexType);
        return message.endTable();
    }

    // the metadata that names an extension type, one the format's own list of them defines
    private int extension(final String name) {
        final int[] pairs = {pair("ARROW:extension:name", name), pair("ARROW:extension:metadata", "")};
        return message.offsets(pairs, pairs.length);
    }

    private int field(final String name, final CdbType type, final long dictionaryId) {
        final int nameAt = message.string(name.getBytes(StandardCharsets.UTF_8));
        final int children = switch (type) {
            case DOUBLE_ARRAY -> message.offsets(new int[] {field(ELEMENT_NAME, CdbType.DOUBLE, 0L)}, 1);
            case LONG_ARRAY -> message.offsets(new int[] {field(ELEMENT_NAME, CdbType.LONG, 0L)}, 1);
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
        final int dictionary = dictionaryId == 0L ? 0 : dictionaryEncoding(dictionaryId);
        // Field: 0 name, 1 nullable, 2 the type's tag, 3 type, 4 dictionary, 5 children, 6 custom_metadata
        message.startTable(7);
        message.addOffset(0, nameAt);
        message.addOffset(3, typeAt);
        if (dictionary != 0) {
            message.addOffset(4, dictionary);
        }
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

    private void initColumns(final Rows rows, final boolean hasRows) {
        final int count = rows.columnCount();
        columns = new Column[count];
        // an array column has two nodes and four buffers, a text column one and three, any other one and two
        nodes = new long[2 * 2 * count];
        buffers = new long[2 * 4 * count];
        for (int c = 0; c < count; c++) {
            final CdbType type = rows.type(c);
            columns[c] = new Column(type, hasRows && symbolDictionary && type == CdbType.SYMBOL);
            // a bit of validity each
            rowBits += columns[c].valueBits() + 1;
        }
    }

    private int recordBatch(final int size, final int bufferCount, final int nodeCount) {
        final int bufferVector = message.longPairs(buffers, bufferCount);
        final int nodeVector = message.longPairs(nodes, nodeCount);
        // RecordBatch: 0 length, 1 nodes, 2 buffers
        message.startTable(3);
        message.addLong(0, size);
        message.addOffset(1, nodeVector);
        message.addOffset(2, bufferVector);
        return message.endTable();
    }

    private void schema(final Rows rows) throws IOException {
        final int[] fields = new int[columns.length];
        boolean dictionaries = false;
        for (int c = 0; c < columns.length; c++) {
            final Column column = columns[c];
            final long id = column.dictionary == null ? 0L : dictionaryId(c);
            fields[c] = field(rows.columnName(c), column.type, id);
            dictionaries |= id != 0L;
        }
        final int fieldVector = message.offsets(fields, fields.length);
        final int features = dictionaries ? message.longVector(DICTIONARY_REPLACEMENT) : 0;
        // Schema: 0 endianness, little when absent, 1 fields, 2 custom metadata, 3 features
        message.startTable(dictionaries ? 4 : 2);
        message.addOffset(1, fieldVector);
        if (dictionaries) {
            message.addOffset(3, features);
        }
        header(HEADER_SCHEMA, message.endTable(), 0L);
    }

    // writes the texts, binaries and arrays of the rows from `from` on, a row at a time, until the batch's buffers are
    // full; answers the row after the last, at least one after `from`
    private int variable(final Rows rows, final int from, final int count) throws IOException {
        long kept = 0L;
        int limit = count;
        for (final Column column : columns) {
            kept += column.capacity();
            if (column.dictionary != null) {
                limit = from + Math.min(count - from, Page.CAPACITY);
            }
        }
        for (final Column column : columns) {
            if (kept > KEPT_BYTES) {
                column.release();
            }
            column.clear();
            if (column.dictionary != null) {
                column.dictionary.start(limit - from);
            }
        }
        int row = from;
        long bits = 0L;
        do {
            for (int c = 0; c < columns.length; c++) {
                final Column column = columns[c];
                if (column.dictionary != null) {
                    bits += (long) Byte.SIZE * column.dictionary.append(rows, c, row, column.data);
                } else if (column.type.isArray()) {
                    bits += column.array(rows, c, row);
                } else if (column.isVariable()) {
                    bits += (long) Byte.SIZE * column.bytes(rows, c, row);
                }
            }
            bits += rowBits;
            row++;
        } while (row < limit && bits < (long) Byte.SIZE * SPLIT_BYTES);
        return row;
    }

    private void writeDictionary(final Column column, final long id) throws IOException {
        final Dictionary dictionary = column.dictionary;
        final int distinct = dictionary.size();
        nodes[0] = distinct;
        nodes[1] = 0L;
        place(0, 0L, 0);
        final long dataAt = place(1, 0L, dictionary.offsets.length);
        final long body = place(2, dataAt, column.data.length);
        message.clear();
        final int batch = recordBatch(distinct, 3, 1);
        // DictionaryBatch: 0 id, 1 data, 2 isDelta (false, to replace the preceding dictionary)
        message.startTable(2);
        message.addLong(0, id);
        message.addOffset(1, batch);
        header(HEADER_DICTIONARY_BATCH, message.endTable(), body);
        dictionary.offsets.writeTo(out);
        column.data.writeTo(out);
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

        private int intAt(final int index) {
            return (int) INT_LE.get(bytes, index * Integer.BYTES);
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
        private Dictionary dictionary;
        private int nulls;

        private Column(final CdbType type, final boolean dictionary) {
            this.type = type;
            this.dictionary = dictionary ? new Dictionary() : null;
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
            return (long) data.bytes.length + elements.bytes.length + offsets.bytes.length + validity.bytes.length
                    + (dictionary == null ? 0L : dictionary.capacity());
        }

        private void clear() {
            data.clear();
            elements.clear();
            offsets.clear();
            if (isVariable() && dictionary == null) {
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

        private void prepare(final Rows rows, final int column, final int from, final int to, final boolean first)
                throws IOException {
            if (!isVariable()) {
                values(rows, column, from, to);
            }
            nulls = validity(rows, column, from, to);
            if (dictionary != null) {
                dictionary.clearKeys();
                // A short batch can stop at a partition or byte limit. Require values in at least half a page
                // before letting a sparse first batch rule out dictionaries for the rest of the stream.
                if (first && to - from == Page.CAPACITY && to - from - nulls >= Page.CAPACITY / 2
                        && !dictionary.savesSpace(data.length)) {
                    dictionary.release();
                    dictionary = null;
                    clear();
                    for (int row = from; row < to; row++) {
                        bytes(rows, column, row);
                    }
                }
            }
        }

        private void release() {
            data.release();
            elements.release();
            offsets.release();
            validity.release();
            if (dictionary != null) {
                dictionary.release();
            }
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

    /** A batch's dictionary, encoding each distinct symbol to UTF-8 once. */
    private static final class Dictionary {

        // Leave room for the extra message's FlatBuffers metadata and padding before preferring a dictionary.
        private static final int MESSAGE_ALLOWANCE_BYTES = 256;
        // Use binary search once hash probes would take more comparisons than twice the depth of a page-sized tree.
        private static final int MAX_PROBES = 2 * (Integer.SIZE - Integer.numberOfLeadingZeros(Page.CAPACITY));

        private final QueryMemory.Holding held = QueryMemory.hold();
        private final Buffer indices = new Buffer();
        private final Buffer offsets = new Buffer();
        private String[] keys = new String[0];
        private boolean ordered;
        private long plainBytes;
        private int[] slots = new int[0];

        private int append(final Rows rows, final int column, final int row, final Buffer text) throws IOException {
            final String value = rows.getText(row, column);
            if (value == null) {
                indices.putInt(0);
                return 0;
            }
            final int bytes;
            if (value.length() >= SPLIT_BYTES) {
                // UTF-8 needs at least one byte per UTF-16 code unit. This value ends the batch.
                final int before = text.length;
                rows.writeText(row, column, text);
                indices.putInt(size());
                offsets.putInt(text.length);
                bytes = text.length - before;
            } else {
                bytes = writeIndex(value, text);
            }
            plainBytes += bytes;
            return bytes;
        }

        private static long arrayBytes(final int slots, final int keys) {
            return (long) slots * Integer.BYTES + (long) keys * Long.BYTES;
        }

        private long capacity() {
            return held.bytes() + indices.bytes.length + offsets.bytes.length;
        }

        private void clearKeys() {
            Arrays.fill(keys, 0, size(), null);
            held.set(arrayBytes(slots.length, keys.length));
        }

        // A hit returns its dictionary index complemented. A miss returns the position at which to insert it.
        private int keyIndex(final String key) {
            if (ordered) {
                return orderedIndex(key, size());
            }
            final int hash = key.hashCode();
            final int mask = slots.length - 1;
            int slot = (hash ^ (hash >>> 16)) & mask;
            for (int probes = 0; slots[slot] != 0; probes++) {
                final int index = slots[slot] - 1;
                if (key.equals(keys[index])) {
                    return ~index;
                }
                if (probes == MAX_PROBES) {
                    // Reuse the slots as a sorted index. The dictionary values and their row indices stay put.
                    ordered = true;
                    final int size = size();
                    for (int i = 0; i < size; i++) {
                        putSlot(orderedIndex(keys[i], i), i);
                    }
                    return orderedIndex(key, size);
                }
                slot = (slot + 1) & mask;
            }
            return slot;
        }

        private int orderedIndex(final String key, final int size) {
            int lo = 0;
            int hi = size;
            while (lo < hi) {
                final int mid = (lo + hi) >>> 1;
                final int index = slots[mid] - 1;
                final int order = key.compareTo(keys[index]);
                if (order == 0) {
                    return ~index;
                }
                if (order < 0) {
                    hi = mid;
                } else {
                    lo = mid + 1;
                }
            }
            return lo;
        }

        private void putSlot(final int slot, final int index) {
            if (ordered) {
                System.arraycopy(slots, slot, slots, slot + 1, index - slot);
            }
            slots[slot] = index + 1;
        }

        private static String wireKey(final String value, final byte[] utf8) {
            for (int i = 0; i < value.length(); i++) {
                if (Character.isSurrogate(value.charAt(i))) {
                    // A computed symbol can contain a split surrogate. Compare what readers will decode.
                    return new String(utf8, StandardCharsets.UTF_8);
                }
            }
            return value;
        }

        private int reuseIndex(final int index) {
            indices.putInt(index);
            return offsets.intAt(index + 1) - offsets.intAt(index);
        }

        private void release() {
            held.release();
            indices.release();
            keys = new String[0];
            offsets.release();
            slots = new int[0];
        }

        private boolean savesSpace(final int textBytes) {
            // Both the plain offsets and the dictionary indices take four bytes per row.
            return (long) textBytes + offsets.length + MESSAGE_ALLOWANCE_BYTES < plainBytes + Integer.BYTES;
        }

        private int size() {
            return offsets.length / Integer.BYTES - 1;
        }

        private void start(final int rows) {
            indices.clear();
            offsets.clear();
            offsets.putInt(0);
            ordered = false;
            plainBytes = 0L;
            final int capacity = Integer.highestOneBit(rows) << 2;
            held.set(arrayBytes(Math.max(slots.length, capacity), Math.max(keys.length, rows)));
            if (slots.length < capacity) {
                slots = new int[capacity];
            } else {
                Arrays.fill(slots, 0);
            }
            if (keys.length < rows) {
                keys = new String[rows];
            }
        }

        // Appends the row's index and returns what its unencoded text takes against the batch split limit.
        private int writeIndex(final String value, final Buffer text) {
            int slot = keyIndex(value);
            if (slot < 0) {
                return reuseIndex(~slot);
            }
            // Text read from a vector may have been decoded for us: charge UTF-16 storage and object overhead.
            final long retainedBytes = 64L + (long) value.length() * Character.BYTES;
            final long previousBytes = held.bytes();
            held.add(retainedBytes);
            final byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            final String key = wireKey(value, utf8);
            if (!key.equals(value)) {
                slot = keyIndex(key);
                if (slot < 0) {
                    held.set(previousBytes);
                    return reuseIndex(~slot);
                }
            }
            final int index = size();
            text.write(utf8, 0, utf8.length);
            putSlot(slot, index);
            keys[index] = key;
            offsets.putInt(text.length);
            indices.putInt(index);
            return utf8.length;
        }
    }
}
