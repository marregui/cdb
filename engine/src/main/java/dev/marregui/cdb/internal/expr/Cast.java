package dev.marregui.cdb.internal.expr;

import java.util.List;
import java.util.UUID;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Conversions between the types, with QuestDB's results: DOUBLE to LONG truncates and is NULL when NaN or out of
 * range; text to LONG reads an optional {@code -}, digits, {@code _} between groups of digits and an optional
 * trailing {@code L} or {@code l}, and anything else, a space included, is NULL; text to DOUBLE ignores characters up
 * to the space at both ends, and a number past the DOUBLE range, which would read as an infinity or as 0, is NaN;
 * text to TIMESTAMP reads the ISO subset of {@link Civil#parse}; text to BOOLEAN is true for {@code true} in any
 * case; numbers to BOOLEAN are true when nonzero and not NULL; text to UUID reads {@link Uuids#isText} and anything
 * else is NULL, and a UUID converts to nothing but text ({@link Signatures#castable}). Unlike QuestDB, which prints a
 * NULL LONG or a NaN as {@code null} or {@code NaN}, NULL stays NULL. An array converts element by element; its text
 * is {@code [1.0,null,2.0]}, and a text that is none is NULL ({@link ArrayFns#read}).
 */
public final class Cast {

    private Cast() {
    }

    /** {@code arg} compiled and read as {@code type}; the vector may be of another type with the same storage. */
    static VectorFn arg(final Bound arg, final CdbType type, final long nowMicros) {
        return coerce(Functions.compile(arg, nowMicros), arg.type(), type);
    }

    /**
     * {@code arg} compiled and read as {@code type} in a comparison: as {@link #arg}, except that a text read as a
     * TIMESTAMP must be one, as QuestDB fails on {@code Invalid date} where a cast gives NULL, and so a text read as a
     * UUID.
     */
    static VectorFn operand(final Bound arg, final CdbType type, final long nowMicros) {
        if (!type.isTimestamp() && type != CdbType.UUID || !arg.type().isText()) {
            return arg(arg, type, nowMicros);
        }
        final VectorFn source = Functions.compile(arg, nowMicros);
        final Vector out = Vector.of(type, Page.CAPACITY);
        if (type == CdbType.UUID) {
            return page -> {
                final Vector in = source.eval(page);
                for (int i = 0, n = page.size; i < n; i++) {
                    final String text = in.textAt(i);
                    if (text != null && !Uuids.isText(text)) {
                        throw new CdbException("cannot read text as UUID [text=" + text + ']', -1);
                    }
                    setUuid(out, i, text);
                }
                return out;
            };
        }
        return page -> {
            final Vector in = source.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                final String text = in.textAt(i);
                final long value = text == null ? Vector.NULL_LONG
                        : type == CdbType.TIMESTAMP_NS ? Civil.parseNanos(text) : Civil.parse(text);
                if (text != null && value == Vector.NULL_LONG) {
                    throw new CdbException("cannot read text as timestamp [text=" + text + ']', -1);
                }
                out.setLong(i, value);
            }
            return out;
        };
    }

    /** Each of {@code args} compiled and read as {@code type} in a comparison, as {@link #operand}. */
    static VectorFn[] operands(final List<Bound> args, final int from, final CdbType type, final long nowMicros) {
        final VectorFn[] fns = new VectorFn[args.size() - from];
        for (int i = 0; i < fns.length; i++) {
            fns[i] = operand(args.get(from + i), type, nowMicros);
        }
        return fns;
    }

    /**
     * {@code source} read as {@code to}: the source itself when the two types share their storage. TIMESTAMP to
     * TIMESTAMP_NS saturates a finite instant outside the nanosecond range (ADR 0020); an explicit cast rejects it.
     */
    static VectorFn coerce(final VectorFn source, final CdbType from, final CdbType to) {
        if (!sameStorage(from, to) && from == CdbType.TIMESTAMP && to == CdbType.TIMESTAMP_NS) {
            final Vector out = Vector.of(to, Page.CAPACITY);
            return page -> {
                final Vector in = source.eval(page);
                for (int i = 0, n = page.size; i < n; i++) {
                    out.setLong(i, Timestamps.nanosSaturated(in.getLong(i)));
                }
                return out;
            };
        }
        return sameStorage(from, to) ? source : exact(source, from, to);
    }

    /** {@code source} converted into a vector whose type is exactly {@code to}. */
    static VectorFn exact(final VectorFn source, final CdbType from, final CdbType to) {
        if (from == to) {
            return source;
        }
        final Vector out = Vector.of(to, Page.CAPACITY);
        final StringBuilder sink = new StringBuilder();
        if (to == CdbType.JSON) {
            final Json json = new Json();
            return page -> {
                JsonFns.castInto(source.eval(page), out, page.size, json, sink);
                return out;
            };
        }
        return page -> {
            final Vector in = source.eval(page);
            final int n = page.size;
            switch (to) {
                case LONG -> {
                    for (int i = 0; i < n; i++) {
                        out.setLong(i, asLong(in, i, false));
                    }
                }
                case TIMESTAMP -> {
                    for (int i = 0; i < n; i++) {
                        out.setLong(i, from == CdbType.TIMESTAMP_NS ? Timestamps.microsFloor(in.getLong(i))
                                : asLong(in, i, true));
                    }
                }
                case TIMESTAMP_NS -> {
                    for (int i = 0; i < n; i++) {
                        final long nanos;
                        if (from == CdbType.TIMESTAMP) {
                            nanos = Timestamps.nanosExact(in.getLong(i));
                        } else if (from.isText()) {
                            final String text = in.textAt(i);
                            nanos = text == null ? Vector.NULL_LONG : Civil.parseNanos(text);
                        } else {
                            nanos = asLong(in, i, false);
                        }
                        out.setLong(i, nanos);
                    }
                }
                case DOUBLE -> {
                    for (int i = 0; i < n; i++) {
                        out.setDouble(i, asDouble(in, i));
                    }
                }
                case BOOLEAN -> {
                    for (int i = 0; i < n; i++) {
                        out.setBoolean(i, asBoolean(in, i));
                    }
                }
                case SYMBOL, VARCHAR, JSON -> {
                    // JSON returned above
                    out.clear();
                    for (int i = 0; i < n; i++) {
                        out.setText(i, asText(in, i, sink));
                    }
                }
                case UUID -> {
                    for (int i = 0; i < n; i++) {
                        final String text = asText(in, i, sink);
                        setUuid(out, i, text != null && Uuids.isText(text) ? text : null);
                    }
                }
                case DOUBLE_ARRAY, LONG_ARRAY -> {
                    out.clear();
                    if (from.isArray()) {
                        ArrayFns.convert(in, out, n);
                        break;
                    }
                    for (int i = 0; i < n; i++) {
                        final String text = in.textAt(i);
                        if (text == null) {
                            out.setNull(i);
                        } else {
                            ArrayFns.read(text, out, i, from == CdbType.JSON);
                        }
                    }
                }
            }
            return out;
        };
    }

    // text is null for NULL, else a UUID's
    private static void setUuid(final Vector out, final int i, final String text) {
        if (text == null) {
            out.setNull(i);
        } else {
            out.setUuid(i, Uuids.high(text), Uuids.low(text));
        }
    }

    static boolean sameStorage(final CdbType a, final CdbType b) {
        return a == b || (a.isText() && b.isText()) || (isLongs(a) && isLongs(b) && !(a.isTimestamp()
                && b.isTimestamp()));
    }

    static boolean isLongs(final CdbType type) {
        return type == CdbType.LONG || type.isTimestamp();
    }

    /**
     * The type two operands meet in: equal types keep theirs, two texts meet in VARCHAR, two arrays in DOUBLE_ARRAY,
     * text meets any other type in that type (a text compared with a TIMESTAMP is read as a TIMESTAMP), then DOUBLE
     * wins over TIMESTAMP, and TIMESTAMP over LONG and BOOLEAN.
     */
    static CdbType common(final CdbType a, final CdbType b) {
        if (a == b) {
            return a;
        }
        if (a.isText() && b.isText()) {
            return CdbType.VARCHAR;
        }
        if (a.isText()) {
            return b;
        }
        if (b.isText()) {
            return a;
        }
        if (a.isArray() && b.isArray()) {
            return CdbType.DOUBLE_ARRAY;
        }
        if (a == CdbType.DOUBLE || b == CdbType.DOUBLE) {
            return CdbType.DOUBLE;
        }
        if (a == CdbType.TIMESTAMP_NS || b == CdbType.TIMESTAMP_NS) {
            return CdbType.TIMESTAMP_NS;
        }
        if (a == CdbType.TIMESTAMP || b == CdbType.TIMESTAMP) {
            return CdbType.TIMESTAMP;
        }
        return CdbType.LONG;
    }

    static CdbType common(final List<Bound> args) {
        CdbType type = args.getFirst().type();
        for (int i = 1; i < args.size(); i++) {
            type = common(type, args.get(i).type());
        }
        return type;
    }

    static long asLong(final Vector in, final int i, final boolean timestamp) {
        return switch (in.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> in.getLong(i);
            case DOUBLE -> doubleToLong(in.getDouble(i));
            case BOOLEAN -> in.getBoolean(i) ? 1 : 0;
            case SYMBOL, VARCHAR, JSON -> {
                final String text = in.textAt(i);
                if (text == null) {
                    yield Vector.NULL_LONG;
                }
                yield timestamp ? Civil.parse(text) : parseLong(text);
            }
            case UUID -> throw uuidRead(CdbType.LONG);
            case DOUBLE_ARRAY, LONG_ARRAY -> throw Vector.arrayRefused("convert", in.type, -1);
        };
    }

    static double asDouble(final Vector in, final int i) {
        return switch (in.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> longToDouble(in.getLong(i));
            case DOUBLE -> in.getDouble(i);
            case BOOLEAN -> in.getBoolean(i) ? 1 : 0;
            case SYMBOL, VARCHAR, JSON -> parseDouble(in.textAt(i));
            case UUID -> throw uuidRead(CdbType.DOUBLE);
            case DOUBLE_ARRAY, LONG_ARRAY -> throw Vector.arrayRefused("convert", in.type, -1);
        };
    }

    static boolean asBoolean(final Vector in, final int i) {
        return switch (in.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> in.getLong(i) != 0 && in.getLong(i) != Vector.NULL_LONG;
            case DOUBLE -> in.getDouble(i) != 0 && !Double.isNaN(in.getDouble(i));
            case BOOLEAN -> in.getBoolean(i);
            case SYMBOL, VARCHAR, JSON -> "true".equalsIgnoreCase(in.textAt(i));
            case UUID -> throw uuidRead(CdbType.BOOLEAN);
            case DOUBLE_ARRAY, LONG_ARRAY -> throw Vector.arrayRefused("convert", in.type, -1);
        };
    }

    /** Value {@code i} as text, NULL as null; {@code sink} is scratch space for timestamps and arrays. */
    static String asText(final Vector in, final int i, final StringBuilder sink) {
        return switch (in.type) {
            case LONG -> in.getLong(i) == Vector.NULL_LONG ? null : Long.toString(in.getLong(i));
            case TIMESTAMP, TIMESTAMP_NS -> {
                if (in.getLong(i) == Vector.NULL_LONG) {
                    yield null;
                }
                sink.setLength(0);
                appendTimestamp(sink, in, i);
                yield sink.toString();
            }
            case DOUBLE -> Double.isNaN(in.getDouble(i)) ? null : Double.toString(in.getDouble(i));
            case BOOLEAN -> in.getBoolean(i) ? "true" : "false";
            case SYMBOL, VARCHAR, JSON -> in.textAt(i);
            case UUID -> in.isNull(i) ? null : Uuids.text(in.uuidHigh(i), in.uuidLow(i));
            case DOUBLE_ARRAY, LONG_ARRAY -> {
                if (in.isNull(i)) {
                    yield null;
                }
                sink.setLength(0);
                ArrayFns.append(sink, in, i, false);
                yield sink.toString();
            }
        };
    }

    /** Appends value {@code i} as text; NULL appends nothing. */
    static void appendText(final StringBuilder sink, final Vector in, final int i) {
        switch (in.type) {
            case LONG -> {
                if (in.getLong(i) != Vector.NULL_LONG) {
                    sink.append(in.getLong(i));
                }
            }
            case TIMESTAMP, TIMESTAMP_NS -> {
                if (in.getLong(i) != Vector.NULL_LONG) {
                    appendTimestamp(sink, in, i);
                }
            }
            case DOUBLE -> {
                if (!Double.isNaN(in.getDouble(i))) {
                    sink.append(in.getDouble(i));
                }
            }
            case BOOLEAN -> sink.append(in.getBoolean(i));
            case SYMBOL, VARCHAR, JSON -> {
                if (!in.isNull(i)) {
                    sink.append(in.textAt(i));
                }
            }
            case UUID -> {
                if (!in.isNull(i)) {
                    Uuids.append(sink, in.uuidHigh(i), in.uuidLow(i));
                }
            }
            case DOUBLE_ARRAY, LONG_ARRAY -> {
                if (!in.isNull(i)) {
                    ArrayFns.append(sink, in, i, false);
                }
            }
        }
    }

    // the planner refuses every such conversion (Signatures.castable), so a call that gets here is a planner defect
    private static IllegalStateException uuidRead(final CdbType to) {
        return new IllegalStateException("cannot convert a UUID to another type [target=" + to + ']');
    }

    private static void appendTimestamp(final StringBuilder sink, final Vector in, final int i) {
        if (in.type == CdbType.TIMESTAMP_NS) {
            Civil.appendIsoNanos(sink, in.getLong(i));
        } else {
            Civil.appendIso(sink, in.getLong(i));
        }
    }

    /** NULL for NaN and for values outside the LONG range; otherwise truncated toward zero. */
    public static long doubleToLong(final double value) {
        // 2^63 as a double: the first value past Long.MAX_VALUE
        if (Double.isNaN(value) || value >= 0x1p63 || value < -0x1p63) {
            return Vector.NULL_LONG;
        }
        return (long) value;
    }

    /** The nearest DOUBLE, NaN for NULL. */
    static double longToDouble(final long value) {
        return value == Vector.NULL_LONG ? Double.NaN : value;
    }

    /**
     * Writes {@code text} to value {@code i} of {@code out} as {@code CAST} converts it to that vector's type; false,
     * with nothing written, or NULL for an array, where {@code CAST} gives NULL for a text that is none, and for a
     * BOOLEAN other than {@code true} and {@code false}, which {@code CAST} reads as false. JSON text is not checked.
     */
    public static boolean read(final String text, final Vector out, final int i) {
        switch (out.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                final long value = out.type == CdbType.LONG ? parseLong(text)
                        : out.type == CdbType.TIMESTAMP ? Civil.parse(text) : Civil.parseNanos(text);
                if (value == Vector.NULL_LONG) {
                    return false;
                }
                out.setLong(i, value);
            }
            case DOUBLE -> {
                final double value = parseDouble(text);
                if (Double.isNaN(value) && !"NaN".equals(text.strip())) {
                    return false;
                }
                out.setDouble(i, value);
            }
            case BOOLEAN -> {
                final boolean value = "true".equalsIgnoreCase(text);
                if (!value && !"false".equalsIgnoreCase(text)) {
                    return false;
                }
                out.setBoolean(i, value);
            }
            case UUID -> {
                final UUID value = Uuids.parseOrNull(text);
                if (value == null) {
                    return false;
                }
                out.setUuid(i, value.getMostSignificantBits(), value.getLeastSignificantBits());
            }
            case SYMBOL, VARCHAR, JSON -> out.setText(i, text);
            case DOUBLE_ARRAY, LONG_ARRAY -> {
                return ArrayFns.read(text, out, i, false);
            }
        }
        return true;
    }

    /** The LONG {@code text} writes, as a literal does; NULL for a text that is none or past the range. */
    static long parseLong(final String text) {
        final int n = text.length();
        final boolean negative = n > 0 && text.charAt(0) == '-';
        int i = negative ? 1 : 0;
        if (i == n) {
            return Vector.NULL_LONG;
        }
        long value = 0;
        int groupDigits = 0;
        for (; i < n; i++) {
            final char c = text.charAt(i);
            if (c == '_') {
                if (groupDigits == 0) {
                    return Vector.NULL_LONG;
                }
                groupDigits = 0;
                continue;
            }
            if ((c == 'L' || c == 'l') && i == n - 1) {
                break;
            }
            final int digit = c - '0';
            if (digit < 0 || digit > 9 || value > (Long.MAX_VALUE - digit) / 10) {
                return Vector.NULL_LONG;
            }
            value = value * 10 + digit;
            groupDigits++;
        }
        if (groupDigits == 0) {
            return Vector.NULL_LONG;
        }
        return negative ? -value : value;
    }

    /** The DOUBLE {@code text} writes; NaN for null, and for a text that is none or past the range. */
    static double parseDouble(final String text) {
        if (text == null) {
            return Double.NaN;
        }
        final double value;
        try {
            // trims characters up to the space at both ends, as QuestDB's FastDoubleParser skips them
            value = Double.parseDouble(text);
        } catch (final NumberFormatException _) {
            return Double.NaN;
        }
        return (Double.isInfinite(value) || value == 0.0) && pastTheRange(text, value) ? Double.NaN : value;
    }

    // a numeric literal read as an infinity, or as 0 although its significand has a non-zero digit, overflowed the
    // DOUBLE range, which QuestDB rejects; the words Infinity and NaN are not literals and keep their value
    private static boolean pastTheRange(final String text, final double value) {
        int i = 0;
        while (text.charAt(i) <= ' ') {
            i++;
        }
        if (text.charAt(i) == '-' || text.charAt(i) == '+') {
            i++;
        }
        final char first = text.charAt(i);
        if (first == 'I' || first == 'N') {
            return false;
        }
        if (Double.isInfinite(value)) {
            return true;
        }
        final boolean hex = first == '0' && i + 1 < text.length() && (text.charAt(i + 1) | 32) == 'x';
        for (int j = hex ? i + 2 : i; j < text.length(); j++) {
            final char c = text.charAt(j);
            final int lower = c | 32;
            if (lower == (hex ? 'p' : 'e')) {
                return false;
            }
            if ((c >= '1' && c <= '9') || (hex && lower >= 'a' && lower <= 'f')) {
                return true;
            }
        }
        return false;
    }
}
