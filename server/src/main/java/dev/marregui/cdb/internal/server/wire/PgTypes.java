package dev.marregui.cdb.internal.server.wire;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.function.IntPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.Uuids;

/**
 * cdb's types on the PostgreSQL wire: each {@link CdbType}'s OID and its text and binary value encodings, as QuestDB's
 * port 8812 describes them (TIMESTAMP as {@code timestamp}, OID 1114, so a JDBC client reads a {@code LocalDateTime}
 * in UTC), and a bound parameter of a client's type turned into the SQL literal cdb parses in its place. An array has
 * one dimension and the lower bound 1 both ways; another shape is refused. Its elements are written as the scalars are.
 * A BINARY is a {@code bytea}, whose text form is {@code \x} and hex digits both ways; a parameter in
 * PostgreSQL's older escape form is refused.
 */
public final class PgTypes {

    public static final String NULL_LITERAL = "(null)";
    // three integers: the number of dimensions, whether an element is NULL, the elements' OID
    private static final int ARRAY_HEADER_BYTES = 3 * Integer.BYTES;
    public static final int BOOL = 16;
    public static final int BYTEA = 17;
    static final int NAME = 19;
    public static final int INT8 = 20;
    static final int INT2 = 21;
    static final int INT4 = 23;
    public static final int TEXT = 25;
    static final int JSON = 114;
    static final int OID = 26;
    static final int FLOAT4 = 700;
    public static final int FLOAT8 = 701;
    public static final int UNSPECIFIED = 0;
    static final int BPCHAR = 1042;
    public static final int VARCHAR = 1043;
    static final int DATE = 1082;
    public static final int TIMESTAMP = 1114;
    static final int TIMESTAMPTZ = 1184;
    static final int NUMERIC = 1700;
    static final int INT8_ARRAY = 1016;
    static final int FLOAT8_ARRAY = 1022;
    static final int UUID_OID = 2950;
    /** Microseconds from the Unix epoch to PostgreSQL's, 2000-01-01T00:00Z: binary timestamps count from there. */
    static final long PG_EPOCH_MICROS = 946_684_800_000_000L;
    private static final long MICROS_PER_SECOND = 1_000_000L;
    private static final long PG_EPOCH_DAYS = 10_957L;
    // the bounds PostgreSQL writes before an array's elements where the lower one is not 1, [0:2]=, a pair a dimension
    private static final Pattern ARRAY_BOUNDS = Pattern.compile("\\[([+-]?\\d{1,10}):([+-]?\\d{1,10})](\\[.*?)?=");
    private static final DateTimeFormatter ISO_MICROS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'");
    private static final DateTimeFormatter TEXT_MICROS = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS");
    // PostgreSQL's timestamp text as clients send it: a date, an optional time with up to nine fraction digits, an
    // optional zone (Z, +HH, +HHMM, +HH:MM, +HH:MM:SS)
    private static final Pattern TIMESTAMP_TEXT = Pattern.compile(
            "(\\d{4})-(\\d{2})-(\\d{2})(?:[ T](\\d{2}):(\\d{2})(?::(\\d{2})(?:\\.(\\d{1,9}))?)?)?"
                    + "\\s*(Z|[+-]\\d{2}(?::?\\d{2}(?::?\\d{2})?)?)?");

    private PgTypes() {
    }

    /** The OID a column of {@code type} describes as. */
    public static int oid(final CdbType type) {
        return switch (type) {
            case BOOLEAN -> BOOL;
            case LONG -> INT8;
            case DOUBLE -> FLOAT8;
            case TIMESTAMP, TIMESTAMP_NS -> TIMESTAMP;
            case SYMBOL, VARCHAR -> VARCHAR;
            case JSON -> JSON;
            case UUID -> UUID_OID;
            case DOUBLE_ARRAY -> FLOAT8_ARRAY;
            case LONG_ARRAY -> INT8_ARRAY;
            case BINARY -> BYTEA;
        };
    }

    /** The fixed width of {@code type}'s binary value, -1 for a variable one, as RowDescription carries it. */
    public static short size(final CdbType type) {
        return switch (type) {
            case BOOLEAN -> 1;
            case LONG, DOUBLE, TIMESTAMP, TIMESTAMP_NS -> 8;
            case UUID -> Uuids.BYTES;
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> -1;
        };
    }

    /**
     * Writes the value in {@code column} of the row {@code row} is on into {@code out} as a DataRow carries it: its
     * byte length, then its {@code format} (0 text, 1 binary) form, the bytes {@link #text} or {@link #binary} make;
     * the length -1 for NULL.
     */
    public static PgOutput value(
            final PgOutput out,
            final CdbResult.Reader row,
            final int column,
            final int format
    ) {
        final boolean text = format == 0;
        // NULL is told from the value read, but for the two types that have no value of their own for it
        return switch (row.type(column)) {
            case BOOLEAN -> {
                if (row.isNull(column)) {
                    yield out.int32(-1);
                }
                final boolean value = row.getBooleanQuick(column);
                yield out.int32(1).int8(text ? (value ? 't' : 'f') : (value ? 1 : 0));
            }
            case LONG -> {
                final long value = row.getLongQuick(column);
                yield value == Long.MIN_VALUE ? out.int32(-1)
                        : text ? out.text(out.scratch().append(value)) : out.int32(Long.BYTES).int64(value);
            }
            case DOUBLE -> {
                final double value = row.getDoubleQuick(column);
                // StringBuilder.append(double) writes what Double.toString does
                yield Double.isNaN(value) ? out.int32(-1)
                        : text ? out.text(out.scratch().append(value)) : out.int32(Double.BYTES).float8(value);
            }
            case TIMESTAMP -> {
                final long micros = row.getLongQuick(column);
                yield micros == Long.MIN_VALUE ? out.int32(-1)
                        : text ? out.text(timestampText(out.scratch(), micros))
                                : out.int32(Long.BYTES).int64(micros - PG_EPOCH_MICROS);
            }
            case TIMESTAMP_NS -> {
                final long nanos = row.getLongQuick(column);
                yield nanos == Long.MIN_VALUE ? out.int32(-1)
                        : text ? out.text(JsonWriter.dateTimeNanos(out.scratch(), nanos, ' '))
                                : out.int32(Long.BYTES)
                                        .int64(Math.floorDiv(nanos, Timestamps.NANOS_PER_MICRO) - PG_EPOCH_MICROS);
            }
            case SYMBOL, VARCHAR, JSON -> {
                final String value = row.getTextQuick(column);
                yield value == null ? out.int32(-1) : out.text(value);
            }
            case UUID -> {
                if (row.isNull(column)) {
                    yield out.int32(-1);
                }
                final long high = row.getUuidHighQuick(column);
                final long low = row.getUuidLowQuick(column);
                yield text ? out.text(Uuids.append(out.scratch(), high, low))
                        : out.int32(Uuids.BYTES).int64(high).int64(low);
            }
            case DOUBLE_ARRAY -> {
                final double[] values = row.getDoubleArrayQuick(column);
                yield values == null ? out.int32(-1) : text ? arrayText(out, values) : arrayBinary(out, values);
            }
            case LONG_ARRAY -> {
                final long[] values = row.getLongArrayQuick(column);
                yield values == null ? out.int32(-1) : text ? arrayText(out, values) : arrayBinary(out, values);
            }
            case BINARY -> {
                final byte[] bytes = row.getBinaryQuick(column);
                yield bytes == null ? out.int32(-1) : text ? out.hex(bytes) : out.int32(bytes.length).bytes(bytes);
            }
        };
    }

    private static PgOutput arrayText(final PgOutput out, final double[] values) {
        final int at = out.beginValue();
        out.int8('{');
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                out.int8(',');
            }
            out.ascii(Double.isNaN(values[i]) ? "NULL" : out.scratch().append(values[i]));
        }
        return out.int8('}').endValue(at);
    }

    private static PgOutput arrayText(final PgOutput out, final long[] values) {
        final int at = out.beginValue();
        out.int8('{');
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                out.int8(',');
            }
            out.ascii(values[i] == Long.MIN_VALUE ? "NULL" : out.scratch().append(values[i]));
        }
        return out.int8('}').endValue(at);
    }

    private static PgOutput arrayBinary(final PgOutput out, final double[] values) {
        int nulls = 0;
        for (final double value : values) {
            nulls += Double.isNaN(value) ? 1 : 0;
        }
        arrayHeader(out, FLOAT8, values.length, nulls);
        for (final double value : values) {
            if (Double.isNaN(value)) {
                out.int32(-1);
            } else {
                out.int32(Double.BYTES).float8(value);
            }
        }
        return out;
    }

    private static PgOutput arrayBinary(final PgOutput out, final long[] values) {
        int nulls = 0;
        for (final long value : values) {
            nulls += value == Long.MIN_VALUE ? 1 : 0;
        }
        arrayHeader(out, INT8, values.length, nulls);
        for (final long value : values) {
            if (value == Long.MIN_VALUE) {
                out.int32(-1);
            } else {
                out.int32(Long.BYTES).int64(value);
            }
        }
        return out;
    }

    // the byte length of the value, then its dimensions (none for an empty array), whether an element is NULL, the
    // elements' OID, and the one dimension's length and lower bound; each element after it is a length and eight bytes
    private static void arrayHeader(final PgOutput out, final int elementOid, final int length, final int nulls) {
        if (length == 0) {
            out.int32(ARRAY_HEADER_BYTES).int32(0).int32(0).int32(elementOid);
            return;
        }
        final long bytes = ARRAY_HEADER_BYTES + 2L * Integer.BYTES + (long) length * Integer.BYTES
                + (long) (length - nulls) * Long.BYTES;
        out.int32(Math.toIntExact(bytes)).int32(1).int32(nulls == 0 ? 0 : 1).int32(elementOid).int32(length).int32(1);
    }

    /** The value at {@code row, column} in PostgreSQL's text form, UTF-8; null for NULL. */
    @TestOnly
    static byte[] text(final CdbResult result, final int row, final int column) {
        if (result.isNull(row, column)) {
            return null;
        }
        final String text = switch (result.type(column)) {
            case BOOLEAN -> result.getBoolean(row, column) ? "t" : "f";
            case LONG -> Long.toString(result.getLong(row, column));
            // PostgreSQL spells the non-finite values Infinity and -Infinity, as Java does; NaN is cdb's NULL
            case DOUBLE -> Double.toString(result.getDouble(row, column));
            case TIMESTAMP -> timestampText(result.getLong(row, column));
            case TIMESTAMP_NS -> JsonWriter.dateTimeNanos(new StringBuilder(), result.getLong(row, column), ' ')
                    .toString();
            case SYMBOL, VARCHAR, JSON -> result.getText(row, column);
            case UUID -> Uuids.text(result.getUuidHigh(row, column), result.getUuidLow(row, column));
            case DOUBLE_ARRAY -> Arrays.stream(result.getDoubleArray(row, column))
                    .mapToObj(value -> Double.isNaN(value) ? "NULL" : Double.toString(value))
                    .collect(Collectors.joining(",", "{", "}"));
            case LONG_ARRAY -> Arrays.stream(result.getLongArray(row, column))
                    .mapToObj(value -> value == Long.MIN_VALUE ? "NULL" : Long.toString(value))
                    .collect(Collectors.joining(",", "{", "}"));
            case BINARY -> "\\x" + HexFormat.of().formatHex(result.getBinary(row, column));
        };
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** The value at {@code row, column} in PostgreSQL's binary form; null for NULL. */
    @TestOnly
    static byte[] binary(final CdbResult result, final int row, final int column) {
        if (result.isNull(row, column)) {
            return null;
        }
        return switch (result.type(column)) {
            case BOOLEAN -> new byte[] {(byte) (result.getBoolean(row, column) ? 1 : 0)};
            case LONG -> ByteBuffer.allocate(Long.BYTES).putLong(result.getLong(row, column)).array();
            case DOUBLE -> ByteBuffer.allocate(Double.BYTES).putDouble(result.getDouble(row, column)).array();
            case TIMESTAMP -> ByteBuffer.allocate(Long.BYTES)
                    .putLong(result.getLong(row, column) - PG_EPOCH_MICROS).array();
            case TIMESTAMP_NS -> ByteBuffer.allocate(Long.BYTES)
                    .putLong(Math.floorDiv(result.getLong(row, column), Timestamps.NANOS_PER_MICRO) - PG_EPOCH_MICROS)
                    .array();
            case SYMBOL, VARCHAR, JSON -> result.getText(row, column).getBytes(StandardCharsets.UTF_8);
            case UUID -> ByteBuffer.allocate(Uuids.BYTES).putLong(result.getUuidHigh(row, column))
                    .putLong(result.getUuidLow(row, column)).array();
            case DOUBLE_ARRAY -> {
                final double[] values = result.getDoubleArray(row, column);
                yield binaryArray(FLOAT8, Arrays.stream(values).mapToLong(Double::doubleToRawLongBits).toArray(),
                        i -> Double.isNaN(values[i]));
            }
            case LONG_ARRAY -> {
                final long[] values = result.getLongArray(row, column);
                yield binaryArray(INT8, values, i -> values[i] == Long.MIN_VALUE);
            }
            case BINARY -> result.getBinary(row, column);
        };
    }

    @TestOnly
    private static byte[] binaryArray(final int elementOid, final long[] bits, final IntPredicate isNull) {
        final ByteBuffer bytes = ByteBuffer.allocate(5 * Integer.BYTES + bits.length * (Integer.BYTES + Long.BYTES));
        bytes.putInt(bits.length == 0 ? 0 : 1)
                .putInt(IntStream.range(0, bits.length).anyMatch(isNull) ? 1 : 0).putInt(elementOid);
        if (bits.length > 0) {
            bytes.putInt(bits.length).putInt(1);
        }
        for (int i = 0; i < bits.length; i++) {
            if (isNull.test(i)) {
                bytes.putInt(-1);
            } else {
                bytes.putInt(Long.BYTES).putLong(bits[i]);
            }
        }
        return Arrays.copyOf(bytes.array(), bytes.position());
    }

    /** {@code micros} since the epoch as PostgreSQL writes a timestamp: {@code yyyy-MM-dd HH:mm:ss.ffffff}. */
    @TestOnly
    static String timestampText(final long micros) {
        return dateTime(micros).format(TEXT_MICROS);
    }

    /**
     * Appends {@code micros} to {@code sink} as {@link #timestampText(long)} writes it: the years 0 to 9999 through
     * {@link JsonWriter#dateTime}, the others through the formatter, as their sign and width are its own.
     */
    static StringBuilder timestampText(final StringBuilder sink, final long micros) {
        // JSON writes such a year as append(long) does, -1 and 10000; the formatter's uuuu pads and signs, -0001 and
        // +10000
        if (!JsonWriter.fourDigitYear(micros)) {
            TEXT_MICROS.formatTo(dateTime(micros), sink);
            return sink;
        }
        return JsonWriter.dateTime(sink, micros, ' ');
    }

    /**
     * The SQL literal cdb parses in place of a parameter of type {@code oid} sent as {@code value} in {@code format}
     * (0 text, 1 binary). SQL NULL and floating-point NaN become {@code (null)}, the spelling the arrow grammar
     * distinguishes from JSON {@code null}. Typed timestamps keep their type and microsecond value. Negative numbers
     * are grouped so a preceding minus cannot start a comment. Text is quoted and embedded quotes are doubled.
     * An unspecified text parameter that matches the timestamp pattern is read as a timestamp, to the nanosecond. An
     * array becomes a text cast to its type, which holds the infinities a number literal cannot, and a binary its hex
     * digits cast to {@code BINARY}.
     */
    public static String literal(final int oid, final int format, final byte[] value) {
        if (value == null) {
            return NULL_LITERAL;
        }
        if (format == 1) {
            return binaryLiteral(oid, value);
        }
        final String text = decodeText(value, 0, value.length);
        try {
            return switch (oid) {
                case INT2, INT4, INT8, OID -> number(Long.toString(Long.parseLong(text.strip())));
                case FLOAT4, FLOAT8, NUMERIC -> decimal(text.strip());
                case BOOL -> bool(text.strip());
                case TIMESTAMP, TIMESTAMPTZ, DATE -> typedTimestamp(parseTimestamp(text));
                case FLOAT8_ARRAY, INT8_ARRAY -> {
                    final CdbType type = boundNullType(oid);
                    final String array = arrayText(text, type);
                    if (array == null) {
                        throw invalidArray(type, 0);
                    }
                    yield typed(array, type);
                }
                case BYTEA -> typed(hexText(text), CdbType.BINARY);
                case UNSPECIFIED -> untypedTimestamp(text);
                default -> quoted(text);
            };
        } catch (final NumberFormatException _) {
            throw new CdbException("invalid parameter value [oid=" + oid + ", value=" + text + ']', -1);
        }
    }

    /** Types whose declared OIDs can carry a NULL without losing an implicit conversion or reading it as false. */
    public static CdbType boundNullType(final int oid) {
        return switch (oid) {
            case INT2, INT4, INT8, OID -> CdbType.LONG;
            case FLOAT4, FLOAT8, NUMERIC -> CdbType.DOUBLE;
            case TIMESTAMP, TIMESTAMPTZ, DATE -> CdbType.TIMESTAMP;
            case FLOAT8_ARRAY -> CdbType.DOUBLE_ARRAY;
            case INT8_ARRAY -> CdbType.LONG_ARRAY;
            case BYTEA -> CdbType.BINARY;
            default -> null;
        };
    }

    /**
     * PostgreSQL's array text, {@code {1.5,NULL}}, as the text a cast to {@code type} reads, {@code [1.5,null]}; null
     * where {@code text} starts as no array does. An element may stand in double quotes. An array of more than one
     * dimension, one whose lower bound is not 1 and one with an element {@code type} cannot hold are refused. For
     * BINARY {@code text} as it is, refused where it is not the hex form.
     */
    public static String arrayText(final String text, final CdbType type) {
        if (type == CdbType.BINARY) {
            return hexText(text);
        }
        final Matcher bounds = ARRAY_BOUNDS.matcher(text);
        int i = spaces(text, 0);
        // the upper bound in front of the elements, which is their number; none written is no number an array has
        long declared = Long.MIN_VALUE;
        if (bounds.region(i, text.length()).lookingAt()) {
            if (bounds.group(3) != null) {
                throw dimensions(type);
            }
            lowerBound(type, Long.parseLong(bounds.group(1)));
            declared = Long.parseLong(bounds.group(2));
            i = bounds.end();
        }
        if (i == text.length() || text.charAt(i) != '{') {
            return null;
        }
        final StringBuilder out = new StringBuilder(text.length()).append('[');
        i = spaces(text, i + 1);
        final boolean empty = i < text.length() && text.charAt(i) == '}';
        int index = 0;
        for (; !empty; index++) {
            i = spaces(text, i);
            if (i < text.length() && text.charAt(i) == '{') {
                throw dimensions(type);
            }
            final boolean quoted = i < text.length() && text.charAt(i) == '"';
            final int start = quoted ? i + 1 : i;
            i = start;
            while (i < text.length() && (quoted ? text.charAt(i) != '"' : ",}".indexOf(text.charAt(i)) < 0)) {
                i++;
            }
            final String element = text.substring(start, i).strip();
            i = quoted ? spaces(text, i + 1) : i;
            if (i >= text.length() || ",}".indexOf(text.charAt(i)) < 0) {
                throw invalidArray(type, Math.min(i, text.length()));
            }
            element(out, !quoted && element.equalsIgnoreCase("null") ? null : element, type, index);
            if (text.charAt(i) == '}') {
                index++;
                break;
            }
            out.append(',');
            i++;
        }
        if (spaces(text, i + 1) < text.length() || declared != Long.MIN_VALUE && declared != index) {
            throw invalidArray(type, i + 1);
        }
        return out.append(']').toString();
    }

    /**
     * The spelling cdb plans before the client binds a value. Describe preserves the empty string spelling for
     * derived names but binds it as a typed NULL.
     */
    public static String placeholder(final int oid) {
        return switch (oid) {
            case INT2, INT4, INT8, OID -> "0";
            case FLOAT4, FLOAT8, NUMERIC -> "0.0";
            case BOOL -> "false";
            case TIMESTAMP, TIMESTAMPTZ, DATE -> typedTimestamp(0);
            case TEXT, VARCHAR, BPCHAR, NAME, UUID_OID, JSON -> "''";
            case FLOAT8_ARRAY, INT8_ARRAY -> typed("[]", boundNullType(oid));
            case BYTEA -> typed("\\x", CdbType.BINARY);
            default -> "null";
        };
    }

    /** {@code micros} since the epoch as the UTC ISO literal QuestDB parses. */
    static String timestamp(final long micros) {
        return '\'' + dateTime(micros).format(ISO_MICROS) + '\'';
    }

    /**
     * An untyped text parameter as a literal: timestamp text as its UTC ISO form with as many fraction digits as the
     * client sent past six, up to nine, so a TIMESTAMP_NS reads and range-checks them as it does a SQL literal and a
     * TIMESTAMP reads the first six; other text quoted.
     */
    private static String untypedTimestamp(final String text) {
        final Matcher m = TIMESTAMP_TEXT.matcher(text.strip());
        if (!m.matches()) {
            return quoted(text);
        }
        final String micros = timestamp(parseTimestampValue(text).micros());
        final String fraction = m.group(7);
        if (fraction == null || fraction.length() <= 6) {
            return micros;
        }
        // micros ends in "Z'": the digits past the sixth go before it
        return micros.substring(0, micros.length() - 2) + (fraction + "00").substring(6, 9) + "Z'";
    }

    private static String typedTimestamp(final long micros) {
        return "(" + micros + ")::TIMESTAMP";
    }

    /** Microseconds since the epoch of PostgreSQL timestamp text; no zone is UTC. */
    static long parseTimestamp(final String text) {
        return parseTimestampValue(text).micros();
    }

    public static long parseTimestampNanos(final String text) {
        final long nanos = parseTimestampValue(text).nanos();
        if (nanos == Long.MIN_VALUE) {
            throw new CdbException("timestamp out of nanosecond range [value=" + text + ']', -1);
        }
        return nanos;
    }

    public static TimestampValue parseTimestampValue(final String text) {
        final Matcher m = TIMESTAMP_TEXT.matcher(text.strip());
        if (!m.matches()) {
            throw new CdbException("invalid timestamp parameter [value=" + text + ']', -1);
        }
        try {
            return timestampValue(m);
        } catch (final DateTimeException e) {
            throw new CdbException("invalid timestamp parameter [value=" + text + ", error=" + e.getMessage() + ']',
                    -1);
        }
    }

    private static TimestampValue timestampValue(final Matcher m) {
        final LocalDate date = LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                Integer.parseInt(m.group(3)));
        final LocalTime time = m.group(4) == null ? LocalTime.MIDNIGHT : LocalTime.of(Integer.parseInt(m.group(4)),
                Integer.parseInt(m.group(5)), m.group(6) == null ? 0 : Integer.parseInt(m.group(6)),
                m.group(7) == null ? 0 : Integer.parseInt((m.group(7) + "00000000").substring(0, 9)));
        final ZoneOffset zone = m.group(8) == null ? ZoneOffset.UTC : offset(m.group(8));
        final long seconds = LocalDateTime.of(date, time).toEpochSecond(zone);
        final long micros = seconds * MICROS_PER_SECOND + Math.floorDiv(time.getNano(), Timestamps.NANOS_PER_MICRO);
        final long nanos = Timestamps.nanosOrNull(micros, Math.floorMod(time.getNano(), Timestamps.NANOS_PER_MICRO));
        return new TimestampValue(micros, nanos);
    }

    /** A parsed instant in both units. NANOS may be outside the representable range. */
    public record TimestampValue(long micros, long nanos) {
    }

    private static int spaces(final String text, final int from) {
        int i = from;
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    // one element's text, null for a NULL one, checked here: a cast to an array makes the whole array NULL for one
    // element it cannot read
    private static void element(final StringBuilder out, final String text, final CdbType type, final int index) {
        if (text == null) {
            out.append("null");
            return;
        }
        try {
            if (type == CdbType.LONG_ARRAY) {
                element(out, Long.parseLong(text));
                return;
            }
            final double value = switch (text.toLowerCase(Locale.ROOT)) {
                case "nan" -> Double.NaN;
                case "infinity" -> Double.POSITIVE_INFINITY;
                case "-infinity" -> Double.NEGATIVE_INFINITY;
                default -> {
                    final double parsed = new BigDecimal(text).doubleValue();
                    if (Double.isInfinite(parsed)) {
                        throw new NumberFormatException("number out of range");
                    }
                    // a BigDecimal has no negative zero
                    yield parsed == 0.0 && text.startsWith("-") ? -0.0 : parsed;
                }
            };
            element(out, value);
        } catch (final NumberFormatException _) {
            throw new CdbException("invalid array element [type=" + type.sqlName() + ", index=" + index + ", value="
                    + text + ']', -1);
        }
    }

    private static void element(final StringBuilder out, final double value) {
        if (Double.isNaN(value)) {
            out.append("null");
        } else {
            out.append(value);
        }
    }

    private static void element(final StringBuilder out, final long value) {
        if (value == Long.MIN_VALUE) {
            out.append("null");
        } else {
            out.append(value);
        }
    }

    // a bytea's text as it came, checked here: a cast to BINARY makes a text it cannot read NULL
    private static String hexText(final String text) {
        if (isHexText(text)) {
            return text;
        }
        if (!text.startsWith("\\x")) {
            throw new CdbException("refuse bytea text without the \\x of its hex form [chars=" + text.length() + ']',
                    -1);
        }
        for (int i = 2; i < text.length(); i++) {
            if (!HexFormat.isHexDigit(text.charAt(i))) {
                throw new CdbException("invalid hex digit in bytea text [offset=" + i + ']', -1);
            }
        }
        throw new CdbException("refuse bytea text of an odd number of hex digits [digits=" + (text.length() - 2) + ']',
                -1);
    }

    /** Whether {@code text} is a bytea's hex form, which {@link #arrayText} reads. */
    static boolean isHexText(final String text) {
        return text.startsWith("\\x") && text.length() % 2 == 0
                && text.chars().skip(2).allMatch(HexFormat::isHexDigit);
    }

    // `text`, which has no quote, as a literal cast to `type`
    private static String typed(final String text, final CdbType type) {
        return "('" + text + "'::" + type.sqlName() + ')';
    }

    private static void lowerBound(final CdbType type, final long bound) {
        if (bound != 1) {
            throw new CdbException("refuse array whose lower bound is not 1 [type=" + type.sqlName() + ", lowerBound="
                    + bound + ']', -1);
        }
    }

    private static CdbException dimensions(final CdbType type) {
        return new CdbException("refuse array of more than one dimension [type=" + type.sqlName() + ']', -1);
    }

    private static CdbException invalidArray(final CdbType type, final int offset) {
        return new CdbException("invalid array parameter [type=" + type.sqlName() + ", offset=" + offset + ']', -1);
    }

    // the form arrayBinary writes; a length that does not match the elements is malformed
    private static String binaryArray(final int oid, final ByteBuffer value) {
        final CdbType type = boundNullType(oid);
        final int elementOid = oid == FLOAT8_ARRAY ? FLOAT8 : INT8;
        if (value.remaining() < ARRAY_HEADER_BYTES) {
            throw invalidArray(type, value.limit());
        }
        final int dimensions = value.getInt();
        // whether an element is NULL, which each element's own length says too
        value.getInt();
        final int sentOid = value.getInt();
        if (sentOid != elementOid) {
            throw new CdbException("refuse array of other elements than its type's [type=" + type.sqlName()
                    + ", elementOid=" + sentOid + ", expected=" + elementOid + ']', -1);
        }
        if (dimensions > 1) {
            throw dimensions(type);
        }
        if (dimensions < 0 || dimensions == 1 && value.remaining() < 2 * Integer.BYTES) {
            throw invalidArray(type, value.position());
        }
        final int length = dimensions == 0 ? 0 : value.getInt();
        if (dimensions == 1) {
            lowerBound(type, value.getInt());
        }
        final StringBuilder out = new StringBuilder().append('[');
        for (int i = 0; i < length; i++) {
            if (i > 0) {
                out.append(',');
            }
            final int bytes = value.remaining() < Integer.BYTES ? 0 : value.getInt();
            if (bytes == -1) {
                out.append("null");
            } else if (bytes != Long.BYTES || value.remaining() < Long.BYTES) {
                throw invalidArray(type, value.position());
            } else if (type == CdbType.DOUBLE_ARRAY) {
                element(out, value.getDouble());
            } else {
                element(out, value.getLong());
            }
        }
        if (length < 0 || value.hasRemaining()) {
            throw invalidArray(type, value.position());
        }
        return typed(out.append(']').toString(), type);
    }

    private static String binaryLiteral(final int oid, final byte[] value) {
        final ByteBuffer buffer = ByteBuffer.wrap(value);
        return switch (oid) {
            case INT2 -> number(Short.toString(fixed(buffer, Short.BYTES, oid).getShort()));
            case INT4, OID -> number(Integer.toString(fixed(buffer, Integer.BYTES, oid).getInt()));
            case INT8 -> number(Long.toString(fixed(buffer, Long.BYTES, oid).getLong()));
            case FLOAT4 -> decimal(Float.toString(fixed(buffer, Float.BYTES, oid).getFloat()));
            case FLOAT8 -> decimal(Double.toString(fixed(buffer, Double.BYTES, oid).getDouble()));
            case BOOL -> fixed(buffer, 1, oid).get() != 0 ? "true" : "false";
            case TIMESTAMP, TIMESTAMPTZ -> typedTimestamp(fixed(buffer, Long.BYTES, oid).getLong() + PG_EPOCH_MICROS);
            case DATE -> typedTimestamp((fixed(buffer, Integer.BYTES, oid).getInt() + PG_EPOCH_DAYS) * 86_400L
                    * MICROS_PER_SECOND);
            case UUID_OID -> {
                final ByteBuffer uuid = fixed(buffer, 2 * Long.BYTES, oid);
                yield quoted(new UUID(uuid.getLong(), uuid.getLong()).toString());
            }
            case FLOAT8_ARRAY, INT8_ARRAY -> binaryArray(oid, buffer);
            case BYTEA -> typed("\\x" + HexFormat.of().formatHex(value), CdbType.BINARY);
            case TEXT, VARCHAR, BPCHAR, NAME, UNSPECIFIED, JSON -> quoted(decodeText(value, 0, value.length));
            default -> throw new CdbException("unsupported binary parameter [oid=" + oid + ']', -1);
        };
    }

    public static String decodeText(final byte[] bytes, final int from, final int length) {
        return decodeText(bytes, from, length, "PostgreSQL text");
    }

    /** The UTF-8 text of {@code bytes[from, from + length)}; malformed UTF-8 is refused, naming {@code source}. */
    static String decodeText(final byte[] bytes, final int from, final int length, final String source) {
        final ByteBuffer input = ByteBuffer.wrap(bytes, from, length);
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(input).toString();
        } catch (final CharacterCodingException failure) {
            throw new CdbException(
                    "refuse invalid UTF-8 in " + source + " [offset=" + (input.position() - from) + ']', failure);
        }
    }

    private static ByteBuffer fixed(final ByteBuffer buffer, final int width, final int oid) {
        if (buffer.remaining() != width) {
            throw new CdbException("invalid binary parameter [oid=" + oid + ", bytes=" + buffer.remaining()
                    + ", expected=" + width + ']', -1);
        }
        return buffer;
    }

    private static String decimal(final String text) {
        switch (text.toLowerCase(Locale.ROOT)) {
            case "nan" -> {
                return NULL_LITERAL;
            }
            case "infinity", "-infinity" -> throw new CdbException("unsupported parameter value [value=" + text + ']',
                    -1);
            default -> {
                return number(new BigDecimal(text).toString());
            }
        }
    }

    private static String number(final String plain) {
        return plain.startsWith("-") ? '(' + plain + ')' : plain;
    }

    private static String bool(final String text) {
        return switch (text.toLowerCase(Locale.ROOT)) {
            case "t", "true", "1", "y", "yes", "on" -> "true";
            case "f", "false", "0", "n", "no", "off" -> "false";
            default -> throw new CdbException("invalid boolean parameter [value=" + text + ']', -1);
        };
    }

    static String quoted(final String text) {
        return '\'' + text.replace("'", "''") + '\'';
    }

    private static ZoneOffset offset(final String zone) {
        if (zone.equals("Z")) {
            return ZoneOffset.UTC;
        }
        final String digits = zone.substring(1).replace(":", "");
        final int hours = Integer.parseInt(digits.substring(0, 2));
        final int minutes = digits.length() >= 4 ? Integer.parseInt(digits.substring(2, 4)) : 0;
        final int seconds = digits.length() >= 6 ? Integer.parseInt(digits.substring(4, 6)) : 0;
        final int sign = zone.charAt(0) == '-' ? -1 : 1;
        return ZoneOffset.ofHoursMinutesSeconds(sign * hours, sign * minutes, sign * seconds);
    }

    private static LocalDateTime dateTime(final long micros) {
        return LocalDateTime.ofEpochSecond(Math.floorDiv(micros, MICROS_PER_SECOND),
                (int) Math.floorMod(micros, MICROS_PER_SECOND) * 1_000, ZoneOffset.UTC);
    }
}
