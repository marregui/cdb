package dev.marregui.cdb.internal.json;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * One value met in a comparison with JSON, read from a JSON text or set from SQL. A number never equals a string:
 * numbers compare by exact decimal value, strings by their decoded characters, arrays and objects by value
 * ({@link JsonEquality}), and JSON {@code null} equals only itself. An absent value is a SQL NULL or a path that names
 * nothing. Reused from value to value: {@link #read} and {@link #setLong} allocate only to grow its buffers, while
 * {@link #setDouble}, {@link #order} of two strings and {@link #text} make a String each. Not thread-safe while it
 * is set.
 */
public final class JsonValue {

    /** What {@link #compare} returns for two values that differ and have no order. */
    public static final int DIFFERENT = 2;

    private static final int LONG_DIGITS = 20; // Long.MIN_VALUE: a sign and nineteen digits

    private final JsonNumber.Cursor scratch = new JsonNumber.Cursor();
    private byte[] bytes;
    private byte[] decoded = new byte[0];
    private int from;
    private Kind kind = Kind.ABSENT;
    private JsonNumber.Cursor number;
    private int to;
    private boolean truth;

    public void setAbsent() {
        kind = Kind.ABSENT;
    }

    public void setBoolean(final boolean value) {
        kind = Kind.BOOLEAN;
        truth = value;
    }

    /** A double's value is the decimal SQL prints for it; an infinity, which JSON cannot hold, is absent. */
    public void setDouble(final double value) {
        if (Double.isFinite(value)) {
            setNumber(Double.toString(value));
        } else {
            kind = Kind.ABSENT;
        }
    }

    public void setLong(final long value) {
        if (decoded.length < LONG_DIGITS) {
            decoded = new byte[LONG_DIGITS];
        }
        int p = LONG_DIGITS;
        // digits are taken from the negative side, which Long.MIN_VALUE is on
        long rest = value < 0 ? value : -value;
        do {
            decoded[--p] = (byte) ('0' - rest % 10);
            rest /= 10;
        } while (rest != 0);
        if (value < 0) {
            decoded[--p] = '-';
        }
        kind = Kind.NUMBER;
        number = scratch.read(decoded, p, LONG_DIGITS);
    }

    /** The string whose UTF-8 bytes are {@code a[start, end)}. */
    public void setText(final byte[] a, final int start, final int end) {
        kind = Kind.TEXT;
        bytes = a;
        from = start;
        to = end;
    }

    /** Reads the value that starts at or after {@code start} in the valid JSON text {@code a}, up to {@code limit}. */
    public void read(final Json json, final byte[] a, final int start, final int limit) {
        final int p = Json.whitespace(a, start, limit);
        switch (a[p]) {
            case 'n' -> kind = Kind.NULL;
            case 't', 'f' -> setBoolean(a[p] == 't');
            case '{', '[' -> {
                setText(a, p, json.value(a, p, limit));
                kind = Kind.CONTAINER;
            }
            case '"' -> {
                final int end = json.value(a, p, limit) - 1;
                final int length = json.unescape(a, p + 1, end);
                if (length == Json.RAW) {
                    setText(a, p + 1, end);
                } else {
                    if (decoded.length < length) {
                        decoded = new byte[length];
                    }
                    System.arraycopy(json.buffer(), 0, decoded, 0, length);
                    setText(decoded, 0, length);
                }
            }
            default -> {
                kind = Kind.NUMBER;
                number = scratch.read(a, p, json.value(a, p, limit));
            }
        }
    }

    public boolean isAbsent() {
        return kind == Kind.ABSENT;
    }

    public boolean isNumber() {
        return kind == Kind.NUMBER;
    }

    /**
     * 0 when the two present values are equal, the sign of their difference for two numbers, {@link #DIFFERENT}
     * otherwise.
     */
    public int compare(final JsonValue other, final JsonEquality equality) {
        if (kind != other.kind) {
            return DIFFERENT;
        }
        if (kind == Kind.NUMBER) {
            return number.compare(other.number);
        }
        final boolean equal = switch (kind) {
            case TEXT -> Arrays.equals(bytes, from, to, other.bytes, other.from, other.to);
            case BOOLEAN -> truth == other.truth;
            case CONTAINER -> equality.canonical(bytes, from, to)
                    .equals(equality.canonical(other.bytes, other.from, other.to));
            case NULL, ABSENT, NUMBER -> true;
        };
        return equal ? 0 : DIFFERENT;
    }

    /**
     * The order {@code <} sees between two present values: two numbers by value, two strings by their characters, any
     * other pair {@link #DIFFERENT}, without an order.
     */
    public int order(final JsonValue other) {
        if (kind == Kind.NUMBER && other.kind == Kind.NUMBER) {
            return number.compare(other.number);
        }
        return kind == Kind.TEXT && other.kind == Kind.TEXT
                ? Integer.signum(text().compareTo(other.text())) : DIFFERENT;
    }

    /** JavaScript's truth of a present value: false for {@code null}, {@code false}, zero and the empty string. */
    boolean isTruthy() {
        return switch (kind) {
            case NULL, ABSENT -> false;
            case BOOLEAN -> truth;
            case NUMBER -> !number.isZero();
            case TEXT -> to > from;
            case CONTAINER -> true;
        };
    }

    /** True when this is an array, which {@link #bytes()} from {@link #start()} to {@link #end()} then holds. */
    boolean isArray() {
        return kind == Kind.CONTAINER && bytes[from] == '[';
    }

    /** True when this is a string that holds one JSON array, at the same offsets as {@link #isArray}'s. */
    boolean spellsArray(final Json json) {
        final int p = kind == Kind.TEXT ? Json.whitespace(bytes, from, to) : to;
        return p < to && bytes[p] == '[' && json.invalidAt(bytes, p, to) == Json.VALID;
    }

    byte[] bytes() {
        return bytes;
    }

    int start() {
        return from;
    }

    int end() {
        return to;
    }

    /** The string's characters, or null for any other value. */
    String text() {
        return kind == Kind.TEXT ? new String(bytes, from, to - from, StandardCharsets.UTF_8) : null;
    }

    /** The number as a decimal, or null for any other value. */
    BigDecimal decimal() {
        return kind == Kind.NUMBER ? number.toDecimal() : null;
    }

    void setDecimal(final BigDecimal value) {
        setNumber(value.toString());
    }

    void setNull() {
        kind = Kind.NULL;
    }

    void setNumber(final JsonNumber value) {
        kind = Kind.NUMBER;
        number = value.cursor();
    }

    private void setNumber(final String decimal) {
        final byte[] digits = decimal.getBytes(StandardCharsets.US_ASCII);
        kind = Kind.NUMBER;
        number = scratch.read(digits, 0, digits.length);
    }

    private enum Kind {
        ABSENT, NULL, BOOLEAN, NUMBER, TEXT, CONTAINER
    }
}
