package dev.marregui.cdb.internal.parquet;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

import org.apache.parquet.column.ColumnReader;
import org.apache.parquet.column.statistics.Statistics;
import org.apache.parquet.io.api.Binary;
import org.apache.parquet.schema.GroupType;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.LogicalTypeAnnotation.DecimalLogicalTypeAnnotation;
import org.apache.parquet.schema.LogicalTypeAnnotation.IntLogicalTypeAnnotation;
import org.apache.parquet.schema.LogicalTypeAnnotation.TimestampLogicalTypeAnnotation;
import org.apache.parquet.schema.PrimitiveType;
import org.apache.parquet.schema.Type;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * A column of a Parquet file, flat or a list of numbers, and how its values become cdb's.
 *
 * @param name the column's name in the file
 * @param type the cdb type its values are read as
 * @param form how a stored value is read
 * @param scale the digits after the point of a decimal, else 0
 */
record FileColumn(String name, CdbType type, Form form, int scale) {

    private static final long MICROS_PER_DAY = 86_400_000_000L;

    /** This column read as {@code other}, a text type its archive recorded. */
    FileColumn as(final CdbType other) {
        return new FileColumn(name, other, other == CdbType.JSON ? Form.JSON : Form.TEXT, 0);
    }

    /** The column {@code field} is, null when cdb reads no column of its shape. */
    static FileColumn of(final Type field) {
        if (field.isRepetition(Type.Repetition.REPEATED)) {
            return null;
        }
        if (!field.isPrimitive()) {
            return field.getLogicalTypeAnnotation() instanceof LogicalTypeAnnotation.ListLogicalTypeAnnotation
                    ? ofList(field.asGroupType()) : null;
        }
        final PrimitiveType primitive = field.asPrimitiveType();
        final LogicalTypeAnnotation logical = field.getLogicalTypeAnnotation();
        final String name = field.getName();
        if (logical instanceof final DecimalLogicalTypeAnnotation decimal) {
            return switch (primitive.getPrimitiveTypeName()) {
                case INT32 -> new FileColumn(name, CdbType.DOUBLE, Form.DECIMAL_INT, decimal.getScale());
                case INT64 -> new FileColumn(name, CdbType.DOUBLE, Form.DECIMAL_LONG, decimal.getScale());
                case BINARY, FIXED_LEN_BYTE_ARRAY ->
                        new FileColumn(name, CdbType.DOUBLE, Form.DECIMAL_BYTES, decimal.getScale());
                case BOOLEAN, FLOAT, DOUBLE, INT96 -> null;
            };
        }
        return switch (primitive.getPrimitiveTypeName()) {
            case BOOLEAN -> logical == null ? new FileColumn(name, CdbType.BOOLEAN, Form.BOOLEAN, 0) : null;
            case FLOAT -> logical == null ? new FileColumn(name, CdbType.DOUBLE, Form.FLOAT, 0) : null;
            case DOUBLE -> logical == null ? new FileColumn(name, CdbType.DOUBLE, Form.DOUBLE, 0) : null;
            case INT32 -> ofInt(name, logical);
            case INT64 -> ofLong(name, logical);
            case BINARY -> ofBinary(name, logical);
            case FIXED_LEN_BYTE_ARRAY -> logical instanceof LogicalTypeAnnotation.UUIDLogicalTypeAnnotation
                    ? new FileColumn(name, CdbType.UUID, Form.UUID, 0) : null;
            case INT96 -> null;
        };
    }

    /**
     * Writes the smallest and largest value of {@code statistics} to rows 0 and 1 of {@code out}; false when they do
     * not bound the column's values as cdb reads them.
     */
    boolean range(final Statistics<?> statistics, final Vector out) {
        final Object min = statistics.genericGetMin();
        final Object max = statistics.genericGetMax();
        return bound(min, out, 0) && bound(max, out, 1);
    }

    /**
     * Writes the value {@code reader} is at to row {@code i} of {@code out}; a value cdb cannot hold throws. A list is
     * read by {@link ListValues}.
     */
    void read(final ColumnReader reader, final Vector out, final int i, final Json json) {
        switch (form) {
            case BOOLEAN -> out.setBoolean(i, reader.getBoolean());
            case INT -> out.setLong(i, reader.getInteger());
            case UNSIGNED_INT -> out.setLong(i, Integer.toUnsignedLong(reader.getInteger()));
            case DATE -> out.setLong(i, Math.multiplyExact(reader.getInteger(), MICROS_PER_DAY));
            case LONG -> out.setLong(i, reader.getLong());
            case MILLIS -> out.setLong(i, Math.multiplyExact(reader.getLong(), 1_000L));
            case FLOAT -> out.setDouble(i, reader.getFloat());
            case DOUBLE -> out.setDouble(i, reader.getDouble());
            case DECIMAL_INT -> out.setDouble(i, BigDecimal.valueOf(reader.getInteger(), scale).doubleValue());
            case DECIMAL_LONG -> out.setDouble(i, BigDecimal.valueOf(reader.getLong(), scale).doubleValue());
            case DECIMAL_BYTES -> out.setDouble(i,
                    new BigDecimal(new BigInteger(reader.getBinary().getBytesUnsafe()), scale).doubleValue());
            case UUID -> uuid(reader.getBinary(), out, i);
            case TEXT, JSON -> {
                final byte[] utf8 = reader.getBinary().getBytesUnsafe();
                if (!isUtf8(utf8)) {
                    throw new IllegalArgumentException("text is not UTF-8");
                }
                if (form == Form.JSON && json.invalidAt(utf8, 0, utf8.length) != Json.VALID) {
                    throw new IllegalArgumentException("text is not JSON");
                }
                out.setText(i, utf8, 0, utf8.length);
            }
            case BINARY -> out.setBinary(i, reader.getBinary().getBytesUnsafe());
            case LIST -> throw new IllegalStateException("a list is not one value");
        }
    }

    /** What a message calls the type of a {@code field} cdb reads no column of. */
    static String typeName(final Type field) {
        final LogicalTypeAnnotation logical = field.getLogicalTypeAnnotation();
        if (logical != null) {
            return logical.toString();
        }
        if (field.isRepetition(Type.Repetition.REPEATED)) {
            return "REPEATED";
        }
        return field.isPrimitive() ? field.asPrimitiveType().getPrimitiveTypeName().name() : "GROUP";
    }

    private static boolean isUtf8(final byte[] text) {
        int i = 0;
        while (i < text.length && text[i] >= 0) {
            i++;
        }
        if (i == text.length) {
            return true;
        }
        try {
            StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(text, i, text.length - i));
            return true;
        } catch (final CharacterCodingException _) {
            return false;
        }
    }

    private static FileColumn ofBinary(final String name, final LogicalTypeAnnotation logical) {
        if (logical instanceof LogicalTypeAnnotation.JsonLogicalTypeAnnotation) {
            return new FileColumn(name, CdbType.JSON, Form.JSON, 0);
        }
        if (logical == null) {
            return new FileColumn(name, CdbType.BINARY, Form.BINARY, 0);
        }
        return logical instanceof LogicalTypeAnnotation.StringLogicalTypeAnnotation
                || logical instanceof LogicalTypeAnnotation.EnumLogicalTypeAnnotation
                ? new FileColumn(name, CdbType.VARCHAR, Form.TEXT, 0) : null;
    }

    private static FileColumn ofInt(final String name, final LogicalTypeAnnotation logical) {
        if (logical instanceof LogicalTypeAnnotation.DateLogicalTypeAnnotation) {
            return new FileColumn(name, CdbType.TIMESTAMP, Form.DATE, 0);
        }
        if (logical == null || logical instanceof final IntLogicalTypeAnnotation whole && whole.isSigned()) {
            return new FileColumn(name, CdbType.LONG, Form.INT, 0);
        }
        return logical instanceof IntLogicalTypeAnnotation
                ? new FileColumn(name, CdbType.LONG, Form.UNSIGNED_INT, 0) : null;
    }

    // the list's one repeated field is its element, or in newer files a group of nothing but the element
    private static FileColumn ofList(final GroupType list) {
        if (list.getFieldCount() != 1 || !list.getType(0).isRepetition(Type.Repetition.REPEATED)) {
            return null;
        }
        final Type repeated = list.getType(0);
        final Type element;
        if (repeated.isPrimitive()) {
            element = repeated;
        } else {
            final GroupType entry = repeated.asGroupType();
            if (entry.getFieldCount() != 1 || entry.getType(0).isRepetition(Type.Repetition.REPEATED)) {
                return null;
            }
            element = entry.getType(0);
        }
        if (!element.isPrimitive()) {
            return null;
        }
        final LogicalTypeAnnotation logical = element.getLogicalTypeAnnotation();
        return switch (element.asPrimitiveType().getPrimitiveTypeName()) {
            case DOUBLE -> logical == null
                    ? new FileColumn(list.getName(), CdbType.DOUBLE_ARRAY, Form.LIST, 0) : null;
            case INT64 -> logical == null || logical instanceof final IntLogicalTypeAnnotation whole && whole.isSigned()
                    ? new FileColumn(list.getName(), CdbType.LONG_ARRAY, Form.LIST, 0) : null;
            case BOOLEAN, FLOAT, INT32, INT96, BINARY, FIXED_LEN_BYTE_ARRAY -> null;
        };
    }

    private static FileColumn ofLong(final String name, final LogicalTypeAnnotation logical) {
        if (logical instanceof final TimestampLogicalTypeAnnotation time) {
            return switch (time.getUnit()) {
                case MILLIS -> new FileColumn(name, CdbType.TIMESTAMP, Form.MILLIS, 0);
                case MICROS -> new FileColumn(name, CdbType.TIMESTAMP, Form.LONG, 0);
                case NANOS -> new FileColumn(name, CdbType.TIMESTAMP_NS, Form.LONG, 0);
            };
        }
        return logical == null || logical instanceof final IntLogicalTypeAnnotation whole && whole.isSigned()
                ? new FileColumn(name, CdbType.LONG, Form.LONG, 0) : null;
    }

    // false for a time out of cdb's range: the row that holds it fails when it is read, not here
    private static boolean time(final long value, final long micros, final Vector out, final int i) {
        if (value > Long.MAX_VALUE / micros || value < Long.MIN_VALUE / micros) {
            return false;
        }
        out.setLong(i, value * micros);
        return true;
    }

    // the 16 bytes are in the order of the text, the high half first
    private static void uuid(final Binary value, final Vector out, final int i) {
        final ByteBuffer bytes = value.toByteBuffer();
        out.setUuid(i, bytes.getLong(bytes.position()), bytes.getLong(bytes.position() + Long.BYTES));
    }

    private boolean bound(final Object value, final Vector out, final int i) {
        switch (form) {
            case INT -> out.setLong(i, (Integer) value);
            case DATE -> {
                return time((Integer) value, MICROS_PER_DAY, out, i);
            }
            case LONG -> out.setLong(i, (Long) value);
            case MILLIS -> {
                return time((Long) value, 1_000L, out, i);
            }
            case FLOAT -> out.setDouble(i, (Float) value);
            case DOUBLE -> out.setDouble(i, (Double) value);
            case TEXT, JSON -> {
                // a bound cut inside a character is no text and would compare as another one
                final byte[] utf8 = ((Binary) value).getBytesUnsafe();
                if (!isUtf8(utf8)) {
                    return false;
                }
                out.setText(i, utf8, 0, utf8.length);
            }
            case UUID -> {
                // a file may store a bound cut short
                if (((Binary) value).length() != Uuids.BYTES) {
                    return false;
                }
                uuid((Binary) value, out, i);
            }
            // their files order values in ways cdb's do not, or are not worth a filter
            case BOOLEAN, UNSIGNED_INT, DECIMAL_INT, DECIMAL_LONG, DECIMAL_BYTES, BINARY, LIST -> {
                return false;
            }
        }
        return true;
    }

    /** How a stored value is read. */
    enum Form {
        BOOLEAN, INT, UNSIGNED_INT, DATE, LONG, MILLIS, FLOAT, DOUBLE, DECIMAL_INT, DECIMAL_LONG, DECIMAL_BYTES, TEXT,
        JSON, BINARY, UUID, LIST
    }
}
