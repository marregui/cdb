package dev.marregui.cdb.internal.server.wire;

import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.Json;

/**
 * QuestDB's HTTP JSON, written by hand into a buffer: no value becomes a {@code String} of its own, and a result goes
 * to its {@link Writer} a chunk at a time, inside an array too, so neither an answer nor the JSON of a row or an array
 * is held whole; a text is, and so are the elements of the one array and the bytes of the one binary being
 * written, though not their base64. Doubles print as
 * {@link Double#toString(double)} prints them, which QuestDB's answers match, and a non-finite one as {@code null};
 * an array as a JSON array of its elements, each printed as a scalar is, a NULL one as {@code null}; timestamps as
 * {@code yyyy-MM-ddTHH:mm:ss.ffffffZ}, always six fraction digits; text as JSON strings, non-ASCII kept as it is;
 * a binary as a string of its base64, in the alphabet of RFC 4648 section 4 and padded.
 */
public final class JsonWriter {

    /** A sizing hint: the characters buffered before a result's next chunk goes out, and its longest write. */
    public static final int CHUNK_CHARS = 8_192;
    // the bytes whose base64 fills one write: a multiple of three, so that only the last ones are padded
    private static final int BASE64_STEP = CHUNK_CHARS / 4 * 3;
    private static final long MICROS_PER_DAY = 86_400_000_000L;
    private static final long MICROS_PER_HOUR = 3_600_000_000L;
    private static final long MICROS_PER_MINUTE = 60_000_000L;
    private static final long MICROS_PER_SECOND = 1_000_000L;
    // 0000-01-01T00:00:00Z and 10000-01-01T00:00:00Z, in micros since the epoch
    private static final long MICROS_OF_YEAR_0 = -62_167_219_200_000_000L;
    private static final long MICROS_OF_YEAR_10000 = 253_402_300_800_000_000L;

    private JsonWriter() {
    }

    /**
     * The answer to {@code query}: {@code {"ddl":"OK"}} for DDL, {@code {"dml":"OK","updated":n}} for a statement that
     * changed rows, else the query's columns and rows.
     */
    @TestOnly
    static String result(final String query, final Rows rows) {
        return result(query, rows, 0L);
    }

    /**
     * {@link #result(String, Rows)} for rows served after {@code skipped} rows a {@code limit=lo,hi} passed over:
     * {@code count} is the skipped rows plus the served ones, as QuestDB counts them.
     */
    @TestOnly
    public static String result(final String query, final Rows rows, final long skipped) {
        final StringWriter json = new StringWriter();
        try {
            result(query, rows, skipped, json);
        } catch (final IOException e) {
            throw new UncheckedIOException("could not write result to a string", e);
        }
        return json.toString();
    }

    /**
     * {@link #result(String, Rows, long)} written to {@code out} in writes of at most {@link #CHUNK_CHARS}
     * characters, buffering about one chunk and the text or number that crosses it; {@code out} is neither flushed nor
     * closed. A failure of {@code out} leaves part of the answer written.
     */
    public static void result(final String query, final Rows rows, final long skipped, final Writer out)
            throws IOException {
        result(query, rows, skipped, false, out);
    }

    /**
     * {@link #result(String, Rows, long, Writer)}, a {@code JSON} column's value written as the JSON it holds when
     * {@code raw}, else as a string of its text.
     */
    public static void result(final String query, final Rows rows, final long skipped, final boolean raw,
            final Writer out)
            throws IOException {
        if (rows.isDdl()) {
            out.write("{\"ddl\":\"OK\"}");
            return;
        }
        if (rows.updateCount() >= 0) {
            out.write("{\"dml\":\"OK\",\"updated\":" + rows.updateCount() + '}');
            return;
        }
        // a chunk's worth plus the value that crosses it, before the buffer grows
        final StringBuilder json = new StringBuilder(2 * CHUNK_CHARS);
        final char[] chunk = new char[CHUNK_CHARS];
        header(json, query, rows).append(",\"dataset\":[");
        final CdbType[] types = types(rows);
        final int count = rows.rowCount();
        for (int row = 0; row < count; row++) {
            if (row > 0) {
                json.append(',');
            }
            row(json, rows, types, row, raw, out, chunk);
        }
        json.append("],\"count\":").append(skipped + count).append('}');
        drain(json, out, chunk);
    }

    /**
     * {@code rows} as JSON lines, each ended by {@code \n}: first {@code {"query","columns","timestamp"}}, then one
     * array per row, a {@code JSON} column as the JSON it holds; DDL and a statement that changed rows as the one line
     * {@link #result(String, Rows, long, boolean, Writer)} writes. Written in chunks as that is; {@code out} is
     * neither flushed nor closed.
     */
    public static void lines(final String query, final Rows rows, final Writer out) throws IOException {
        if (rows.isDdl() || rows.updateCount() >= 0) {
            result(query, rows, 0L, true, out);
            out.write('\n');
            return;
        }
        final StringBuilder json = new StringBuilder(2 * CHUNK_CHARS);
        final char[] chunk = new char[CHUNK_CHARS];
        header(json, query, rows).append("}\n");
        final CdbType[] types = types(rows);
        final int count = rows.rowCount();
        for (int row = 0; row < count; row++) {
            row(json, rows, types, row, true, out, chunk);
            json.append('\n');
        }
        drain(json, out, chunk);
    }

    /** A refused or failed query, as QuestDB answers it with status 400; {@code position} is -1 without one. */
    public static String error(final String query, final String message, final int position) {
        final StringBuilder json = new StringBuilder(64 + query.length() + message.length());
        json.append("{\"query\":");
        Json.appendQuoted(json, query);
        json.append(",\"error\":");
        Json.appendQuoted(json, message);
        return json.append(",\"position\":").append(position).append('}').toString();
    }

    /** QuestDB's answer, status 200, to a request with no query text: the error key, and the position as text. */
    public static String emptyQuery(final String query) {
        final StringBuilder json = new StringBuilder(48 + query.length());
        json.append("{\"error\":\"empty query\",\"query\":");
        Json.appendQuoted(json, query);
        return json.append(",\"position\":\"0\"}").toString();
    }

    /** A refused {@code /write} body, in the keys of QuestDB's line-protocol error: code, message and line. */
    public static String writeError(final String message, final int line) {
        return writeError(message, line, false);
    }

    /** The write committed, but its durability is unconfirmed. Keep the existing line-protocol error keys. */
    public static String writtenError(final String message) {
        return writeError(message, 0, true);
    }

    private static String writeError(final String message, final int line, final boolean written) {
        final StringBuilder json = new StringBuilder(64 + message.length());
        json.append("{\"code\":\"invalid\",\"message\":");
        Json.appendQuoted(json, message);
        json.append(",\"line\":").append(line);
        if (written) {
            json.append(",\"written\":true,\"durable\":false,\"error\":");
            Json.appendQuoted(json, message);
        }
        return json.append('}').toString();
    }

    // {"query":…,"columns":[…],"timestamp":n, left open for what follows
    private static StringBuilder header(final StringBuilder json, final String query, final Rows rows) {
        final int columns = rows.columnCount();
        json.append("{\"query\":");
        Json.appendQuoted(json, query);
        json.append(",\"columns\":[");
        for (int column = 0; column < columns; column++) {
            if (column > 0) {
                json.append(',');
            }
            json.append("{\"name\":");
            Json.appendQuoted(json, rows.columnName(column));
            json.append(",\"type\":\"").append(rows.type(column).sqlName()).append("\"}");
        }
        return json.append("],\"timestamp\":").append(rows.timestampIndex());
    }

    // each column's type, asked once for all rows
    private static CdbType[] types(final Rows rows) {
        final CdbType[] types = new CdbType[rows.columnCount()];
        for (int column = 0; column < types.length; column++) {
            types[column] = rows.type(column);
        }
        return types;
    }

    private static void number(final StringBuilder json, final double value) {
        if (Double.isFinite(value)) {
            json.append(value);
        } else {
            json.append("null");
        }
    }

    private static void number(final StringBuilder json, final long value) {
        if (value == Long.MIN_VALUE) {
            json.append("null");
        } else {
            json.append(value);
        }
    }

    private static void numbers(final StringBuilder json, final double[] values, final Writer out, final char[] chunk)
            throws IOException {
        json.append('[');
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                json.append(',');
            }
            number(json, values[i]);
            if (json.length() >= CHUNK_CHARS) {
                drain(json, out, chunk);
            }
        }
        json.append(']');
    }

    private static void numbers(final StringBuilder json, final long[] values, final Writer out, final char[] chunk)
            throws IOException {
        json.append('[');
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                json.append(',');
            }
            number(json, values[i]);
            if (json.length() >= CHUNK_CHARS) {
                drain(json, out, chunk);
            }
        }
        json.append(']');
    }

    // one row, its full chunks handed to out as they fill
    private static void row(
            final StringBuilder json,
            final Rows rows,
            final CdbType[] types,
            final int row,
            final boolean raw,
            final Writer out,
            final char[] chunk
    ) throws IOException {
        json.append('[');
        for (int column = 0; column < types.length; column++) {
            if (column > 0) {
                json.append(',');
            }
            value(json, rows, types[column], row, column, raw, out, chunk);
            if (json.length() >= CHUNK_CHARS) {
                drain(json, out, chunk);
            }
        }
        json.append(']');
    }

    private static void base64(final StringBuilder json, final byte[] value, final Writer out, final char[] chunk)
            throws IOException {
        final Base64.Encoder encoder = Base64.getEncoder();
        json.append('"');
        for (int from = 0; from < value.length; from += BASE64_STEP) {
            final int to = from + Math.min(BASE64_STEP, value.length - from);
            final byte[] digits = encoder.encode(Arrays.copyOfRange(value, from, to));
            json.append(new String(digits, StandardCharsets.ISO_8859_1));
            if (json.length() >= CHUNK_CHARS) {
                drain(json, out, chunk);
            }
        }
        json.append('"');
    }

    // hands the buffered characters to out through chunk, which a caller reuses, and empties the buffer; a surrogate
    // pair split between two writes is joined by out's encoder
    private static void drain(final StringBuilder json, final Writer out, final char[] chunk) throws IOException {
        final int length = json.length();
        for (int from = 0; from < length; from += chunk.length) {
            final int to = Math.min(length, from + chunk.length);
            json.getChars(from, to, chunk, 0);
            out.write(chunk, 0, to - from);
        }
        json.setLength(0);
    }

    private static void value(
            final StringBuilder json,
            final Rows rows,
            final CdbType type,
            final int row,
            final int column,
            final boolean raw,
            final Writer out,
            final char[] chunk
    ) throws IOException {
        // number writes null for the NULL of its type
        if (type != CdbType.LONG && type != CdbType.DOUBLE && rows.isNull(row, column)) {
            json.append("null");
            return;
        }
        switch (type) {
            case LONG -> number(json, rows.getLong(row, column));
            case DOUBLE -> number(json, rows.getDouble(row, column));
            case TIMESTAMP -> dateTime(json.append('"'), rows.getLong(row, column), 'T').append("Z\"");
            case TIMESTAMP_NS -> dateTimeNanos(json.append('"'), rows.getLong(row, column), 'T').append("Z\"");
            case BOOLEAN -> json.append(rows.getBoolean(row, column));
            case SYMBOL, VARCHAR -> Json.appendQuoted(json, rows.getText(row, column));
            case UUID -> Uuids.append(json.append('"'), rows.getUuidHigh(row, column), rows.getUuidLow(row, column))
                    .append('"');
            case DOUBLE_ARRAY -> numbers(json, rows.getDoubleArray(row, column), out, chunk);
            case LONG_ARRAY -> numbers(json, rows.getLongArray(row, column), out, chunk);
            // a JSON column holds valid JSON, checked when written; a line break in it is whitespace, which a space
            // replaces so that a JSON line holds one row
            case JSON -> {
                if (raw) {
                    json.append(rows.getText(row, column).replace('\n', ' ').replace('\r', ' '));
                } else {
                    Json.appendQuoted(json, rows.getText(row, column));
                }
            }
            case BINARY -> base64(json, rows.getBinary(row, column), out, chunk);
        }
    }

    /**
     * Appends {@code micros} since the epoch, in UTC, as {@code yyyy-MM-dd}, {@code separator},
     * {@code HH:mm:ss.ffffff}: the year in four digits from 0 to 9999 ({@link #fourDigitYear(long)}), else as
     * {@link StringBuilder#append(long)} writes it, sign and all.
     */
    static StringBuilder dateTime(final StringBuilder sink, final long micros, final char separator) {
        // the civil date of a day count is H. Hinnant's civil_from_days, exact for every day a long of micros reaches
        final long days = Math.floorDiv(micros, MICROS_PER_DAY);
        final long ofDay = Math.floorMod(micros, MICROS_PER_DAY);
        final long shifted = days + 719_468L;
        final long era = Math.floorDiv(shifted, 146_097L);
        final long dayOfEra = shifted - era * 146_097L;
        final long yearOfEra = (dayOfEra - dayOfEra / 1_460L + dayOfEra / 36_524L - dayOfEra / 146_096L) / 365L;
        final long dayOfYear = dayOfEra - (365L * yearOfEra + yearOfEra / 4L - yearOfEra / 100L);
        final long monthIndex = (5L * dayOfYear + 2L) / 153L;
        final long day = dayOfYear - (153L * monthIndex + 2L) / 5L + 1L;
        final long month = monthIndex < 10L ? monthIndex + 3L : monthIndex - 9L;
        final long year = yearOfEra + era * 400L + (month <= 2L ? 1L : 0L);
        if (fourDigitYear(micros)) {
            pair(pair(sink, year / 100L), year % 100L);
        } else {
            sink.append(year);
        }
        sink.append('-');
        pair(sink, month).append('-');
        pair(sink, day).append(separator);
        pair(sink, ofDay / MICROS_PER_HOUR).append(':');
        pair(sink, ofDay % MICROS_PER_HOUR / MICROS_PER_MINUTE).append(':');
        pair(sink, ofDay % MICROS_PER_MINUTE / MICROS_PER_SECOND).append('.');
        final long fraction = ofDay % MICROS_PER_SECOND;
        return pair(pair(pair(sink, fraction / 10_000L), fraction / 100L % 100L), fraction % 100L);
    }

    static StringBuilder dateTimeNanos(final StringBuilder sink, final long nanos, final char separator) {
        final long rest = Math.floorMod(nanos, Timestamps.NANOS_PER_MICRO);
        dateTime(sink, Math.floorDiv(nanos, Timestamps.NANOS_PER_MICRO), separator).append((char) ('0' + rest / 100L));
        return pair(sink, rest % 100L);
    }

    /** Whether {@code micros} since the epoch falls in the years 0 to 9999, in UTC. */
    static boolean fourDigitYear(final long micros) {
        return micros >= MICROS_OF_YEAR_0 && micros < MICROS_OF_YEAR_10000;
    }

    // value, 0 to 99, in two digits
    private static StringBuilder pair(final StringBuilder sink, final long value) {
        return sink.append((char) ('0' + value / 10L)).append((char) ('0' + value % 10L));
    }
}
