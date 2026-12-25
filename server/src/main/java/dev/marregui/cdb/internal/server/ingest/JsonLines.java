package dev.marregui.cdb.internal.server.ingest;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonChildren;
import dev.marregui.cdb.internal.server.wire.PgTypes;

/**
 * A {@code POST /ingest/<table>} body: one JSON object per line, each a row of one table. A member is a column of its
 * name: a string a {@code VARCHAR}, a whole number a {@code LONG}, any other number a {@code DOUBLE}, {@code true} and
 * {@code false} a {@code BOOLEAN}, an object or array its text, which a {@code JSON} column checks; a {@code null}
 * leaves the column unset. An array column takes an array of numbers and nulls, each number as a scalar column of its
 * element's type takes it. The timestamp member (by default {@code ts}) is the row's designated timestamp: a text such
 * as {@code 2026-06-01T09:00:00Z}, or a whole number in the request's precision, always in nanoseconds for a
 * {@code TIMESTAMP_NS}; without it the row is stamped when the body arrived. With a document column, each line is
 * stored whole in it, the timestamp still read from its member. Empty lines are skipped. Any line that is not one
 * object, or that repeats a member, refuses the whole body.
 */
public final class JsonLines {

    private final String table;
    private final byte[] timestamp;
    private final String timestampName;
    private final Precision precision;
    private final String document;
    private final CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder();
    private final Json json = new Json();
    private final JsonChildren members = new JsonChildren();
    private final Set<String> seen = new HashSet<>();

    /**
     * Rows of {@code table}, their timestamp in member {@code timestampName}, a number read in {@code precision}; each
     * line stored whole in column {@code document} when it is not null.
     */
    public JsonLines(final String table, final String timestampName, final Precision precision, final String document) {
        this.table = table;
        this.timestampName = timestampName;
        this.timestamp = timestampName.getBytes(StandardCharsets.UTF_8);
        this.precision = precision;
        this.document = document;
    }

    /**
     * Writes the rows of {@code bytes[0, length)} to {@code out}, a row without a timestamp at {@code nowMicros}, and
     * answers how many. A malformed line, or a row {@code out} refuses, is an {@link IlpException} naming its line.
     */
    public int parse(final byte[] bytes, final int length, final CdbAppender out, final long nowMicros) {
        int rows = 0;
        int line = 0;
        int from = 0;
        while (from < length) {
            int to = from;
            while (to < length && bytes[to] != '\n') {
                to++;
            }
            line++;
            final int end = to > from && bytes[to - 1] == '\r' ? to - 1 : to;
            final int start = Json.whitespace(bytes, from, end);
            if (start < end) {
                row(bytes, from, start, end, line, out, nowMicros);
                rows++;
            }
            from = to + 1;
        }
        return rows;
    }

    // offsets count bytes from the line's first byte, lineStart; IlpParser's count characters
    private void row(final byte[] bytes, final int lineStart, final int start, final int end, final int line,
            final CdbAppender out, final long nowMicros) {
        final ByteBuffer input = ByteBuffer.wrap(bytes, start, end - start);
        try {
            utf8.decode(input);
        } catch (final CharacterCodingException e) {
            throw new IlpException("invalid UTF-8", line, input.position() - lineStart, e);
        }
        final int invalid = json.invalidAt(bytes, start, end);
        if (invalid != Json.VALID) {
            throw new IlpException("invalid JSON", line, invalid - lineStart, null);
        }
        if (bytes[start] != '{') {
            throw new IlpException("expected a JSON object", line, start - lineStart, null);
        }
        PgTypes.TimestampValue timestampValue = new PgTypes.TimestampValue(nowMicros,
                Timestamps.nanosOrNull(nowMicros, 0));
        seen.clear();
        try {
            out.table(table);
            members.open(bytes, start, end);
            while (members.next()) {
                final String name = text(bytes, members.keyStart(), members.keyEnd());
                if (!seen.add(name)) {
                    throw new IlpException("repeated member [member=" + name + ']', line,
                            members.keyStart() - 1 - lineStart, null);
                }
                final int at = members.start();
                if (members.isNamed(timestamp)) {
                    timestampValue = timestamp(bytes, at, members.end(), line, at - lineStart, timestampValue);
                } else if (document == null) {
                    column(out, name, bytes, at, members.end(), line, at - lineStart);
                }
            }
            if (document != null) {
                if (seen.contains(document)) {
                    throw new IlpException("refuse a member named as the document column [member=" + document + ']',
                            line, start - lineStart, null);
                }
                int last = end;
                while (last > start && bytes[last - 1] != '}') {
                    last--;
                }
                out.stringColumn(document, new String(bytes, start, last - start, StandardCharsets.UTF_8));
            }
            IngestTimestampSink.endRow(out, timestampValue.micros(), timestampValue.nanos());
        } catch (final IlpException e) {
            throw e;
        } catch (final RuntimeException e) {
            // a row the store refuses, or the replay that finds the refused row of a group commit
            throw new IlpException(line, e);
        }
    }

    private void column(final CdbAppender out, final String name, final byte[] bytes, final int from, final int to,
            final int line, final int offset) {
        switch (bytes[from]) {
            case '"' -> out.stringColumn(name, text(bytes, from + 1, to - 1));
            case 't' -> out.booleanColumn(name, true);
            case 'f' -> out.booleanColumn(name, false);
            case 'n' -> {
                // null: the column stays unset, NULL in the row
            }
            case '{' -> out.stringColumn(name, new String(bytes, from, to - from, StandardCharsets.UTF_8));
            case '[' -> IngestTimestampSink.jsonArrayColumn(out, name,
                    new String(bytes, from, to - from, StandardCharsets.UTF_8));
            default -> number(out, name, new String(bytes, from, to - from, StandardCharsets.US_ASCII), line, offset);
        }
    }

    private static void number(final CdbAppender out, final String name, final String text, final int line,
            final int offset) {
        if (text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0) {
            try {
                out.longColumn(name, Long.parseLong(text));
                return;
            } catch (final NumberFormatException e) {
                throw new IlpException("number out of range [member=" + name + ", number=" + text + ']', line, offset,
                        e);
            }
        }
        final double value = Double.parseDouble(text);
        if (!Double.isFinite(value)) {
            throw new IlpException("number out of range [member=" + name + ", number=" + text + ']', line, offset,
                    null);
        }
        out.doubleColumn(name, value);
    }

    // the row's designated timestamp: a text PgTypes reads, or a whole number in the request's precision; a JSON null
    // stamps the row when the body arrived
    private PgTypes.TimestampValue timestamp(
            final byte[] bytes,
            final int from,
            final int to,
            final int line,
            final int offset,
            final PgTypes.TimestampValue arrival
    ) {
        try {
            return switch (bytes[from]) {
                case '"' -> PgTypes.parseTimestampValue(text(bytes, from + 1, to - 1));
                case 'n' -> arrival;
                case '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> {
                    final long value = Long.parseLong(new String(bytes, from, to - from, StandardCharsets.US_ASCII));
                    // NULL micros past their range: a nanosecond table reads the raw value, independent of the
                    // legacy JSON precision
                    yield new PgTypes.TimestampValue(precision.toMicrosOrNull(value), value);
                }
                default -> throw invalidTimestamp(bytes, from, to, line, offset, null);
            };
        } catch (final CdbException | NumberFormatException | ArithmeticException e) {
            throw invalidTimestamp(bytes, from, to, line, offset, e);
        }
    }

    private IlpException invalidTimestamp(final byte[] bytes, final int from, final int to, final int line,
            final int offset, final RuntimeException cause) {
        return new IlpException("invalid timestamp [member=" + timestampName + ", value="
                + new String(bytes, from, to - from, StandardCharsets.UTF_8) + ']', line, offset, cause);
    }

    // the decoded text of a string's contents, its quotes left out
    private String text(final byte[] bytes, final int from, final int to) {
        final int length = json.unescape(bytes, from, to);
        return length == Json.RAW ? new String(bytes, from, to - from, StandardCharsets.UTF_8)
                : new String(json.buffer(), 0, length, StandardCharsets.UTF_8);
    }
}
