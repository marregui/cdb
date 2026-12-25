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
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.Uuids;

/**
 * cdb's types on the PostgreSQL wire: each {@link CdbType}'s OID and its text and binary value encodings, as QuestDB's
 * port 8812 describes them (TIMESTAMP as {@code timestamp}, OID 1114, so a JDBC client reads a {@code LocalDateTime}
 * in UTC), and a bound parameter of a client's type turned into the SQL literal cdb parses in its place.
 */
public final class PgTypes {

    public static final String NULL_LITERAL = "(null)";
    public static final int BOOL = 16;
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
    static final int UUID_OID = 2950;
    /** Microseconds from the Unix epoch to PostgreSQL's, 2000-01-01T00:00Z: binary timestamps count from there. */
    static final long PG_EPOCH_MICROS = 946_684_800_000_000L;
    private static final long MICROS_PER_SECOND = 1_000_000L;
    private static final long PG_EPOCH_DAYS = 10_957L;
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
        };
    }

    /** The fixed width of {@code type}'s binary value, -1 for a variable one, as RowDescription carries it. */
    public static short size(final CdbType type) {
        return switch (type) {
            case BOOLEAN -> 1;
            case LONG, DOUBLE, TIMESTAMP, TIMESTAMP_NS -> 8;
            case UUID -> Uuids.BYTES;
            case SYMBOL, VARCHAR, JSON -> -1;
        };
    }

    /**
     * Writes the value at {@code row, column} into {@code out} as a DataRow carries it: its byte length, then its
     * {@code format} (0 text, 1 binary) form, the bytes {@link #text} or {@link #binary} make; the length -1 for NULL.
     */
    public static PgOutput value(
            final PgOutput out,
            final CdbResult result,
            final int row,
            final int column,
            final int format
    ) {
        if (result.isNull(row, column)) {
            return out.int32(-1);
        }
        if (format == 0) {
            return switch (result.type(column)) {
                case BOOLEAN -> out.text(result.getBoolean(row, column) ? "t" : "f");
                case LONG -> out.text(out.scratch().append(result.getLong(row, column)));
                // StringBuilder.append(double) writes what Double.toString does
                case DOUBLE -> out.text(out.scratch().append(result.getDouble(row, column)));
                case TIMESTAMP -> out.text(timestampText(out.scratch(), result.getLong(row, column)));
                case TIMESTAMP_NS ->
                        out.text(JsonWriter.dateTimeNanos(out.scratch(), result.getLong(row, column), ' '));
                case SYMBOL, VARCHAR, JSON -> out.text(result.getText(row, column));
                case UUID -> out.text(Uuids.append(out.scratch(), result.getUuidHigh(row, column),
                        result.getUuidLow(row, column)));
            };
        }
        return switch (result.type(column)) {
            case BOOLEAN -> out.int32(1).int8(result.getBoolean(row, column) ? 1 : 0);
            case LONG -> out.int32(Long.BYTES).int64(result.getLong(row, column));
            case DOUBLE -> out.int32(Double.BYTES).float8(result.getDouble(row, column));
            case TIMESTAMP -> out.int32(Long.BYTES).int64(result.getLong(row, column) - PG_EPOCH_MICROS);
            case TIMESTAMP_NS -> out.int32(Long.BYTES)
                    .int64(Math.floorDiv(result.getLong(row, column), Timestamps.NANOS_PER_MICRO) - PG_EPOCH_MICROS);
            case SYMBOL, VARCHAR, JSON -> out.text(result.getText(row, column));
            case UUID -> out.int32(Uuids.BYTES).int64(result.getUuidHigh(row, column))
                    .int64(result.getUuidLow(row, column));
        };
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
        };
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
     * An unspecified text parameter that matches the timestamp pattern is read as a timestamp, to the nanosecond.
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
            default -> null;
        };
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

    private static String quoted(final String text) {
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
