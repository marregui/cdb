package dev.marregui.cdb.internal.server.wire;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;

/// Reads an Arrow stream of the types cdb sends, on its own reading of the format: it shares nothing with the writer,
/// and fails on a length, an offset or a padding the format does not allow.
public final class ArrowReader {

    private static final int CONTINUATION = 0xFFFF_FFFF;
    private static final int ALIGNMENT = 8;

    private final ByteBuffer bytes;
    private final List<Column> columns = new ArrayList<>();
    private final List<Integer> batchRows = new ArrayList<>();
    private final List<Integer> validityBytes = new ArrayList<>();
    private final List<List<Object>> rows = new ArrayList<>();

    private ArrowReader(final byte[] stream) {
        bytes = ByteBuffer.wrap(stream).order(ByteOrder.LITTLE_ENDIAN);
    }

    /// The stream's schema and rows; fails unless `stream` is one whole stream and nothing after it.
    public static Stream read(final byte[] stream) {
        final ArrowReader reader = new ArrowReader(stream);
        reader.messages();
        return new Stream(reader.columns, reader.batchRows, reader.validityBytes, reader.rows);
    }

    private void messages() {
        int at = 0;
        boolean schemaRead = false;
        while (true) {
            assertThat(bytes.getInt(at)).as("continuation at %d", at).isEqualTo(CONTINUATION);
            final int metadataBytes = bytes.getInt(at + 4);
            at += 8;
            if (metadataBytes == 0) {
                assertThat(at).as("the end marker is the last").isEqualTo(bytes.limit());
                assertThat(schemaRead).as("a schema before the end marker").isTrue();
                return;
            }
            assertThat(metadataBytes).as("metadata length").isPositive();
            aligned(metadataBytes);
            final Table message = new Table(at + bytes.getInt(at));
            // Message: 0 version, 1 header type, 2 header, 3 body length
            assertThat(message.int16(0)).as("version 5").isEqualTo(4);
            final long bodyBytes = message.int64(3);
            aligned(bodyBytes);
            at += metadataBytes;
            assertThat(at + bodyBytes).as("the body is all there").isLessThanOrEqualTo(bytes.limit());
            if (schemaRead) {
                assertThat(message.int8(1)).as("a record batch").isEqualTo(3);
                batch(message.table(2), at, Math.toIntExact(bodyBytes));
            } else {
                assertThat(message.int8(1)).as("a schema first").isEqualTo(1);
                assertThat(bodyBytes).isZero();
                schema(message.table(2));
                schemaRead = true;
            }
            at += Math.toIntExact(bodyBytes);
        }
    }

    private void schema(final Table schema) {
        assertThat(schema.int16(0)).as("little-endian").isZero();
        final int fields = schema.vector(1);
        for (int i = 0; i < bytes.getInt(fields); i++) {
            final int slot = fields + 4 + 4 * i;
            // Field: 0 name, 1 nullable, 2 type's tag, 3 type, 4 dictionary, 5 children, 6 custom metadata
            final Table field = new Table(slot + bytes.getInt(slot));
            assertThat(field.int8(1)).as("nullable").isEqualTo(1);
            assertThat(field.position(4)).as("no dictionary").isZero();
            final Map<String, String> metadata = new LinkedHashMap<>();
            if (field.position(6) != 0) {
                final int pairs = field.vector(6);
                for (int p = 0; p < bytes.getInt(pairs); p++) {
                    final int pairSlot = pairs + 4 + 4 * p;
                    final Table pair = new Table(pairSlot + bytes.getInt(pairSlot));
                    metadata.put(pair.string(0), pair.string(1));
                }
            }
            final int children = field.vector(5);
            final CdbType type;
            if (field.int8(2) == 12) {
                assertThat(bytes.getInt(children)).as("a list has one child").isEqualTo(1);
                assertThat(metadata).isEmpty();
                final Table child = new Table(children + 4 + bytes.getInt(children + 4));
                assertThat(child.string(0)).isEqualTo("item");
                assertThat(child.int8(1)).as("a nullable element").isEqualTo(1);
                assertThat(bytes.getInt(child.vector(5))).as("no children of an element").isZero();
                type = switch (type(child, Map.of())) {
                    case DOUBLE -> CdbType.DOUBLE_ARRAY;
                    case LONG -> CdbType.LONG_ARRAY;
                    default -> throw new AssertionError("a list of other elements");
                };
            } else {
                assertThat(bytes.getInt(children)).as("no children").isZero();
                type = type(field, metadata);
            }
            columns.add(new Column(field.string(0), type));
        }
    }

    private static CdbType type(final Table field, final Map<String, String> metadata) {
        final Table type = field.table(3);
        final String extension = metadata.get("ARROW:extension:name");
        final int tag = field.int8(2);
        if (tag == 5 && "arrow.json".equals(extension)) {
            return CdbType.JSON;
        }
        if (tag == 15) {
            assertThat(extension).isEqualTo("arrow.uuid");
            assertThat(type.int32(0)).isEqualTo(16);
            return CdbType.UUID;
        }
        assertThat(extension).isNull();
        return switch (tag) {
            case 2 -> {
                assertThat(type.int32(0)).isEqualTo(64);
                assertThat(type.int8(1)).as("signed").isEqualTo(1);
                yield CdbType.LONG;
            }
            case 3 -> {
                assertThat(type.int16(0)).as("double precision").isEqualTo(2);
                yield CdbType.DOUBLE;
            }
            case 4 -> CdbType.BINARY;
            case 5 -> CdbType.VARCHAR;
            case 6 -> CdbType.BOOLEAN;
            case 10 -> {
                assertThat(type.string(1)).isEqualTo("UTC");
                assertThat(type.int16(0)).as("microseconds or nanoseconds").isBetween(2, 3);
                yield type.int16(0) == 2 ? CdbType.TIMESTAMP : CdbType.TIMESTAMP_NS;
            }
            default -> throw new AssertionError("unknown type [tag=" + tag + ']');
        };
    }

    private void batch(final Table batch, final int body, final int bodyBytes) {
        // RecordBatch: 0 length, 1 nodes (length, null count), 2 buffers (offset, length)
        final int count = Math.toIntExact(batch.int64(0));
        final int nodes = batch.vector(1);
        final int buffers = batch.vector(2);
        assertThat(bytes.getInt(nodes)).as("a node a column, and one for an array's elements").isEqualTo(
                columns.size() + (int) columns.stream().filter(column -> column.type().isArray()).count());
        aligned(nodes + 4L);
        aligned(buffers + 4L);
        final int firstRow = rows.size();
        for (int row = 0; row < count; row++) {
            rows.add(new ArrayList<>());
        }
        final Slices slices = new Slices(buffers, body, bodyBytes);
        int node = nodes + 4;
        for (int c = 0; c < columns.size(); c++) {
            assertThat(bytes.getLong(node)).as("rows of column %d", c).isEqualTo(count);
            final long nulls = bytes.getLong(node + 8);
            node += 16;
            final CdbType type = columns.get(c).type();
            final ByteBuffer validity = slices.next();
            validityBytes.add(validity.limit());
            assertThat(validity.limit()).as("validity of column %d", c).isIn(nulls == 0 ? 0 : -1, (count + 7) / 8);
            final ByteBuffer offsets = type.isVariable() ? slices.next() : null;
            final ByteBuffer elements;
            if (type.isArray()) {
                final int length = Math.toIntExact(bytes.getLong(node));
                final long nullElements = bytes.getLong(node + 8);
                node += 16;
                assertThat(length).as("elements of column %d", c).isEqualTo(offsets.getInt(4 * count));
                elements = slices.next();
                assertThat(elements.limit()).as("validity of the elements of column %d", c)
                        .isEqualTo(nullElements == 0 ? 0 : (length + 7) / 8);
                long nullsFound = 0;
                for (int i = 0; i < length && nullElements > 0; i++) {
                    nullsFound += bit(elements, i) ? 0 : 1;
                }
                assertThat(nullsFound).as("NULL elements of column %d", c).isEqualTo(nullElements);
            } else {
                elements = null;
            }
            final ByteBuffer data = slices.next();
            assertThat((long) data.limit()).as("data of column %d", c).isEqualTo(switch (type) {
                case LONG, DOUBLE, TIMESTAMP, TIMESTAMP_NS -> 8L * count;
                case UUID -> 16L * count;
                case BOOLEAN -> (count + 7) / 8;
                case SYMBOL, VARCHAR, JSON, BINARY -> {
                    assertThat(offsets.limit()).isEqualTo(4 * (count + 1));
                    assertThat(offsets.getInt(0)).isZero();
                    yield offsets.getInt(4 * count);
                }
                case DOUBLE_ARRAY, LONG_ARRAY -> {
                    assertThat(offsets.limit()).isEqualTo(4 * (count + 1));
                    assertThat(offsets.getInt(0)).isZero();
                    yield 8L * offsets.getInt(4 * count);
                }
            });
            long nullsRead = 0;
            for (int row = 0; row < count; row++) {
                final boolean valid = validity.limit() == 0 || bit(validity, row);
                nullsRead += valid ? 0 : 1;
                rows.get(firstRow + row).add(valid ? value(type, offsets, elements, data, row) : null);
            }
            assertThat(nullsRead).as("NULLs of column %d", c).isEqualTo(nulls);
        }
        assertThat(slices.index).as("every buffer has its column").isEqualTo(bytes.getInt(buffers));
        batchRows.add(count);
    }

    // elements holds the validity of an array's elements, empty when none is NULL
    private static Object value(final CdbType type, final ByteBuffer offsets, final ByteBuffer elements,
            final ByteBuffer data, final int row) {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> data.getLong(8 * row);
            case DOUBLE -> data.getDouble(8 * row);
            case BOOLEAN -> bit(data, row);
            case UUID -> {
                final ByteBuffer printed = data.duplicate().order(ByteOrder.BIG_ENDIAN);
                yield new UUID(printed.getLong(16 * row), printed.getLong(16 * row + 8));
            }
            case DOUBLE_ARRAY, LONG_ARRAY -> {
                final int start = offsets.getInt(4 * row);
                final List<Object> values = new ArrayList<>();
                for (int i = start; i < offsets.getInt(4 * row + 4); i++) {
                    values.add(elements.limit() > 0 && !bit(elements, i) ? null
                            : type == CdbType.LONG_ARRAY ? (Object) data.getLong(8 * i)
                                    : (Object) data.getDouble(8 * i));
                }
                yield values;
            }
            case SYMBOL, VARCHAR, JSON -> {
                final int start = offsets.getInt(4 * row);
                try {
                    yield StandardCharsets.UTF_8.newDecoder()
                            .decode(data.slice(start, offsets.getInt(4 * row + 4) - start)).toString();
                } catch (final CharacterCodingException e) {
                    throw new AssertionError("a text that is not UTF-8", e);
                }
            }
            case BINARY -> {
                final int start = offsets.getInt(4 * row);
                final byte[] value = new byte[offsets.getInt(4 * row + 4) - start];
                data.get(start, value);
                yield value;
            }
        };
    }

    private static boolean bit(final ByteBuffer bits, final int index) {
        return (bits.get(index / 8) >> index % 8 & 1) == 1;
    }

    private static void aligned(final long length) {
        assertThat(length % ALIGNMENT).as("%d is a multiple of 8", length).isZero();
    }

    /// A stream as read: its columns, a `SYMBOL` as the `VARCHAR` it is sent as; the rows of each batch; the length of
    /// each validity buffer, batch by batch and column by column; and the cells, null for NULL, a timestamp the number
    /// sent, an array the list of its elements, a `BINARY` its `byte[]`.
    public record Stream(List<Column> columns, List<Integer> batchRows, List<Integer> validityBytes,
            List<List<Object>> rows) {
    }

    /// A column of the schema.
    public record Column(String name, CdbType type) {
    }

    /// The buffers of one record batch in their order; each starts on 8 bytes, where the last one's padding ended.
    private final class Slices {

        private final int buffers;
        private final int body;
        private final int bodyBytes;
        private int index;
        private long expected;

        private Slices(final int buffers, final int body, final int bodyBytes) {
            this.buffers = buffers;
            this.body = body;
            this.bodyBytes = bodyBytes;
        }

        private ByteBuffer next() {
            final long offset = bytes.getLong(buffers + 4 + 16 * index);
            final long length = bytes.getLong(buffers + 12 + 16 * index);
            index++;
            assertThat(offset).as("buffer %d follows the last", index).isEqualTo(expected);
            expected = (offset + length + ALIGNMENT - 1) / ALIGNMENT * ALIGNMENT;
            assertThat(expected).as("buffer %d is within the body", index).isLessThanOrEqualTo(bodyBytes);
            for (long i = offset + length; i < expected; i++) {
                assertThat(bytes.get(body + (int) i)).as("padding of buffer %d", index).isZero();
            }
            return bytes.slice(body + (int) offset, (int) length).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    /// A FlatBuffers table: its fields found through its vtable, each number on a multiple of its size.
    private final class Table {

        private final int start;
        private final int vtable;

        private Table(final int start) {
            this.start = start;
            vtable = start - bytes.getInt(start);
        }

        // where the field is, 0 when absent
        private int position(final int field) {
            final int slot = 4 + 2 * field;
            final int offset = slot < bytes.getShort(vtable) ? bytes.getShort(vtable + slot) : 0;
            return offset == 0 ? 0 : start + offset;
        }

        private int position(final int field, final int size) {
            final int at = position(field);
            assertThat(at % size).as("field %d on a multiple of %d", field, size).isZero();
            return at;
        }

        private int int8(final int field) {
            final int at = position(field);
            return at == 0 ? 0 : bytes.get(at);
        }

        private int int16(final int field) {
            final int at = position(field, 2);
            return at == 0 ? 0 : bytes.getShort(at);
        }

        private int int32(final int field) {
            final int at = position(field, 4);
            return at == 0 ? 0 : bytes.getInt(at);
        }

        private long int64(final int field) {
            final int at = position(field, 8);
            return at == 0 ? 0L : bytes.getLong(at);
        }

        private Table table(final int field) {
            return new Table(vector(field));
        }

        // where the vector, string or table the field points to starts
        private int vector(final int field) {
            final int at = position(field, 4);
            assertThat(at).as("field %d is there", field).isPositive();
            return at + bytes.getInt(at);
        }

        private String string(final int field) {
            final int at = vector(field);
            final int length = bytes.getInt(at);
            assertThat(bytes.get(at + 4 + length)).as("a string ends with a zero").isZero();
            return StandardCharsets.UTF_8.decode(bytes.slice(at + 4, length)).toString();
        }
    }
}
