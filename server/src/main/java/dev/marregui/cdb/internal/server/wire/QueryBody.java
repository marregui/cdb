package dev.marregui.cdb.internal.server.wire;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.entry.StatementKind;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonChildren;

/**
 * A {@code POST /query} body: the statement as plain text, or, when its first byte past spaces is <code>{</code>, the
 * object {@code {"sql": "...", "params": [...]}}. Parameter n binds {@code $n} as a literal: a string as quoted text,
 * never read as a timestamp; a number as it is; {@code true}, {@code false}; {@code null} as SQL NULL; an object or
 * array as its text cast to JSON. A member other than {@code sql} and {@code params}, a repeated one, or more
 * parameters than the statement's highest {@code $n} is refused.
 */
public final class QueryBody {

    private static final byte[] SQL = "sql".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PARAMS = "params".getBytes(StandardCharsets.US_ASCII);

    private QueryBody() {
    }

    /** The statement of {@code bytes[0, length)}, its parameters bound; a malformed body is a {@link CdbException}. */
    public static PgSql.Located parse(final byte[] bytes, final int length) {
        final int start = Json.whitespace(bytes, 0, length);
        if (start == length || bytes[start] != '{') {
            return PgSql.Located.of(utf8(bytes, 0, length));
        }
        int end = length;
        while (end > start && isSpace(bytes[end - 1])) {
            end--;
        }
        final Json json = new Json();
        final int invalid = json.invalidAt(bytes, start, end);
        if (invalid != Json.VALID) {
            throw new CdbException("invalid JSON body [offset=" + invalid + ']', -1);
        }
        final JsonChildren members = new JsonChildren();
        members.open(bytes, start, end);
        String sql = null;
        List<String> literals = null;
        while (members.next()) {
            if (members.isNamed(SQL) && sql == null) {
                if (bytes[members.start()] != '"') {
                    throw new CdbException("expected sql to be a string", -1);
                }
                sql = text(json, bytes, members.start() + 1, members.end() - 1);
            } else if (members.isNamed(PARAMS) && literals == null) {
                if (bytes[members.start()] != '[') {
                    throw new CdbException("expected params to be an array", -1);
                }
                literals = literals(json, bytes, members.start(), members.end());
            } else {
                throw new CdbException("refuse body member, unknown or repeated [member="
                        + text(json, bytes, members.keyStart(), members.keyEnd()) + ']', -1);
            }
        }
        if (sql == null) {
            throw new CdbException("missing sql member", -1);
        }
        final String[] bound = literals == null ? new String[0] : literals.toArray(new String[0]);
        final int placeholders = PgSql.parameterCount(sql);
        if (bound.length > placeholders) {
            throw new CdbException("refuse more params than placeholders [params=" + bound.length + ", placeholders="
                    + placeholders + ']', -1);
        }
        if (bound.length < placeholders && StatementKind.createsView(sql)) {
            // it takes no value for one: the statement is refused as from any client, not for the missing value
            return PgSql.Located.of(sql);
        }
        return PgSql.bound(sql, bound);
    }

    private static List<String> literals(final Json json, final byte[] bytes, final int from, final int to) {
        final JsonChildren values = new JsonChildren();
        values.open(bytes, from, to);
        final List<String> literals = new ArrayList<>();
        while (values.next()) {
            final int at = values.start();
            final int end = values.end();
            literals.add(switch (bytes[at]) {
                case '"' -> PgTypes.literal(PgTypes.TEXT, 0,
                        text(json, bytes, at + 1, end - 1).getBytes(StandardCharsets.UTF_8));
                case 't' -> "true";
                case 'f' -> "false";
                case 'n' -> "(null)";
                // cast from quoted text: raw JSON would be read as SQL where the statement puts the placeholder
                case '{', '[' -> "(" + PgTypes.literal(PgTypes.TEXT, 0, Arrays.copyOfRange(bytes, at, end))
                        + "::JSON)";
                default -> number(new String(bytes, at, end - at, StandardCharsets.US_ASCII), literals.size() + 1);
            });
        }
        return literals;
    }

    // a whole number as cdb's LONG, any other as its DOUBLE, written as Double.toString writes it so the engine reads
    // a DOUBLE back, sign of zero included; a number past a long or a double is refused, not rounded
    private static String number(final String text, final int parameter) {
        if (text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0) {
            try {
                return PgTypes.literal(PgTypes.INT8, 0, text.getBytes(StandardCharsets.US_ASCII));
            } catch (final CdbException e) {
                throw outOfRange(text, parameter, e);
            }
        }
        final double value = Double.parseDouble(text);
        if (!Double.isFinite(value)) {
            throw outOfRange(text, parameter, null);
        }
        return "(" + value + ')';
    }

    private static CdbException outOfRange(final String text, final int parameter, final CdbException cause) {
        return new CdbException("number out of range [parameter=$" + parameter + ", number=" + text + ']', cause);
    }

    private static String text(final Json json, final byte[] bytes, final int from, final int to) {
        final int length = json.unescape(bytes, from, to);
        return length == Json.RAW ? utf8(bytes, from, to - from) : utf8(json.buffer(), 0, length);
    }

    private static String utf8(final byte[] bytes, final int from, final int length) {
        return PgTypes.decodeText(bytes, from, length, "the body");
    }

    private static boolean isSpace(final byte b) {
        return b == ' ' || b == '\t' || b == '\n' || b == '\r';
    }
}
