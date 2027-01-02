package dev.marregui.cdb.internal.expr;

import java.util.List;
import java.util.UUID;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.vector.Civil;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.TextValues;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Conversions between the types: DOUBLE to LONG gives the nearest whole number, a tie the even one, or the one away
 * from zero for a number the statement writes, as PostgreSQL does, and NULL for NaN or out of range; text is read as
 * {@link TextValues} says; numbers to BOOLEAN are true when nonzero; text to UUID reads {@link Uuids#isText} and
 * anything else is NULL, and a UUID converts to nothing but text ({@link Signatures#castable}). Unlike QuestDB, which
 * prints a NULL LONG or a NaN as {@code null} or {@code NaN}, NULL stays NULL. An array converts element by
 * element; its text is {@code [1.0,null,2.0]}, and a text that is none is NULL ({@link ArrayFns#read}). A BINARY
 * value converts to and from text only, {@code \xdead}, and a text that is none is NULL ({@link BinaryFns#read}).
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
                final long value = text == null ? Vector.NULL_LONG : TextValues.toLong(text, type);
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
        if (from == CdbType.TIMESTAMP && to == CdbType.TIMESTAMP_NS) {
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

    /** {@code CAST} of {@code arg} to {@code type}. */
    static VectorFn cast(final Bound arg, final CdbType type, final long nowMicros) {
        if (type == CdbType.LONG_ARRAY && arg instanceof Bound.Call(final String function, final List<Bound> args,
                                                                    final CdbType from)
                && from == CdbType.DOUBLE_ARRAY && Parser.ARRAY_LITERAL.equals(function)
                && args.stream().allMatch(a -> a.type() == CdbType.LONG || Arithmetic.isWrittenDouble(a))) {
            // an array of written numbers: each is rounded as it is alone
            return Functions.compile(new Bound.Call(function, args.stream()
                    .<Bound>map(a -> new Bound.Call("cast", List.of(a), CdbType.LONG)).toList(), type), nowMicros);
        }
        return exact(isLongs(type) && Arithmetic.isWrittenDouble(arg) ? Arithmetic.wholes(arg, nowMicros)
                : Functions.compile(arg, nowMicros), arg.type(), type);
    }

    /**
     * {@code CAST} as it was before it rounded: a DOUBLE, or an element of a DOUBLE[], loses its fraction on the way to
     * a LONG or a timestamp, a text is true only when it is the word, a LONG only with its first character a digit or
     * {@code -} and no blank after it, and a DOUBLE in Java's own forms too; every other conversion is
     * {@link #cast}'s. For a stored view made then.
     */
    static VectorFn truncatingCast(final Bound arg, final CdbType type, final long nowMicros) {
        final CdbType from = arg.type();
        final boolean text = from.isText()
                && (type == CdbType.BOOLEAN || type == CdbType.LONG || type == CdbType.DOUBLE);
        final boolean array = from == CdbType.DOUBLE_ARRAY && type == CdbType.LONG_ARRAY;
        if (!text && !array && (from != CdbType.DOUBLE || !isLongs(type))) {
            return cast(arg, type, nowMicros);
        }
        final VectorFn source = Functions.compile(arg, nowMicros);
        final Vector out = Vector.of(type, Page.CAPACITY);
        return page -> {
            final Vector in = source.eval(page);
            if (array) {
                out.clear();
            }
            for (int i = 0, n = page.size; i < n; i++) {
                if (in.isNull(i)) {
                    out.setNull(i);
                } else if (array) {
                    out.startArray(i);
                    for (int k = 0, length = in.arrayLength(i); k < length; k++) {
                        out.appendLong(i, wholeToLong(in.arrayDouble(i, k)));
                    }
                } else if (text && type == CdbType.LONG) {
                    out.setLong(i, TextValues.toBareLong(in.textAt(i)));
                } else if (text && type == CdbType.DOUBLE) {
                    out.setDouble(i, TextValues.toJavaDouble(in.textAt(i)));
                } else if (text) {
                    out.setBoolean(i, TextValues.toBoolean(in.textAt(i)));
                } else {
                    out.setLong(i, wholeToLong(in.getDouble(i)));
                }
            }
            return out;
        };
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
                            nanos = text == null ? Vector.NULL_LONG : TextValues.toLong(text, to);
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
                        if (in.isNull(i)) {
                            out.setNull(i);
                        } else {
                            out.setBits(i, asBoolean(in, i));
                        }
                    }
                }
                case SYMBOL, VARCHAR, JSON -> {
                    // JSON returned above
                    out.clear();
                    for (int i = 0; i < n; i++) {
                        if (from == CdbType.BINARY) {
                            BinaryFns.write(in, out, i);
                        } else {
                            out.setText(i, asText(in, i, sink));
                        }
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
                case BINARY -> {
                    out.clear();
                    for (int i = 0; i < n; i++) {
                        final String text = in.textAt(i);
                        if (text == null) {
                            out.setNull(i);
                        } else {
                            BinaryFns.read(text, out, i);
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
            case BOOLEAN -> in.isNull(i) ? Vector.NULL_LONG : in.getBoolean(i) ? 1 : 0;
            case SYMBOL, VARCHAR, JSON -> {
                final byte[] utf8 = timestamp ? null : in.utf8(i);
                if (utf8 != null && TextValues.isShortNumber(utf8, in.utf8Start(i), in.utf8Length(i))) {
                    yield TextValues.shortNumber(utf8, in.utf8Start(i), in.utf8Length(i));
                }
                final String text = in.textAt(i);
                if (text == null) {
                    yield Vector.NULL_LONG;
                }
                yield TextValues.toLong(text, timestamp ? CdbType.TIMESTAMP : CdbType.LONG);
            }
            case UUID -> throw uuidRead(CdbType.LONG);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("convert", in.type, -1);
        };
    }

    static double asDouble(final Vector in, final int i) {
        return switch (in.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> longToDouble(in.getLong(i));
            case DOUBLE -> in.getDouble(i);
            case BOOLEAN -> in.isNull(i) ? Double.NaN : in.getBoolean(i) ? 1 : 0;
            case SYMBOL, VARCHAR, JSON -> {
                final String text = in.textAt(i);
                yield text == null ? Double.NaN : TextValues.toDouble(text);
            }
            case UUID -> throw uuidRead(CdbType.DOUBLE);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("convert", in.type, -1);
        };
    }

    /** The value {@code i}, which is not NULL, as the bits of a BOOLEAN: NULL for a text that is none. */
    private static byte asBoolean(final Vector in, final int i) {
        return switch (in.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> (byte) (in.getLong(i) != 0 ? 1 : 0);
            case DOUBLE -> (byte) (in.getDouble(i) != 0 ? 1 : 0);
            case BOOLEAN -> in.getBits(i);
            case SYMBOL, VARCHAR, JSON -> TextValues.readBoolean(in.textAt(i));
            case UUID -> throw uuidRead(CdbType.BOOLEAN);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("convert", in.type, -1);
        };
    }

    /**
     * Value {@code i} of any type but BINARY as text, NULL as null; {@code sink} is scratch space for timestamps and
     * arrays.
     */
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
            case BOOLEAN -> in.isNull(i) ? null : in.getBoolean(i) ? "true" : "false";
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
            case BINARY -> throw Vector.arrayRefused("convert", in.type, -1);
        };
    }

    /** Appends value {@code i} of any type but BINARY as text; NULL appends nothing. */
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
            case BOOLEAN -> {
                if (!in.isNull(i)) {
                    sink.append(in.getBoolean(i));
                }
            }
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
            case BINARY -> throw Vector.arrayRefused("convert", in.type, -1);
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

    /** NULL for NaN and for values outside the LONG range; otherwise the nearest LONG, a tie to the even one. */
    public static long doubleToLong(final double value) {
        return wholeToLong(Math.rint(value));
    }

    // the whole part of value, NULL for NaN and out of range
    private static long wholeToLong(final double value) {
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
     * Whether {@code CAST} of {@code text}, a value of the text type {@code from}, to {@code to}, a UUID, an array
     * type or BINARY, gives what the text writes: false where it gives NULL because the text is none. JSON's
     * {@code null} writes NULL, also in a plain text cast to an array, as a wire may send a JSON value.
     */
    public static boolean reads(final String text, final CdbType from, final CdbType to) {
        final boolean json = from == CdbType.JSON;
        if ((json || to.isArray()) && "null".equals(text.strip())) {
            return true;
        }
        final Vector out = Vector.of(to, 1);
        return to.isArray() ? ArrayFns.read(text, out, 0, json) : read(text, out, 0);
    }

    /**
     * Writes {@code text} to value {@code i} of {@code out} as {@code CAST} converts it to that vector's type; false,
     * with nothing written, or NULL for an array or a BINARY value, where {@code CAST} gives NULL for a text that is
     * none, and for a BOOLEAN other than {@code true} and {@code false}, of which {@code CAST} reads more words. JSON
     * text is not checked.
     */
    public static boolean read(final String text, final Vector out, final int i) {
        switch (out.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                final long value = TextValues.toLong(text, out.type);
                if (value == Vector.NULL_LONG) {
                    return false;
                }
                out.setLong(i, value);
            }
            case DOUBLE -> {
                final double value = TextValues.toDouble(text);
                if (Double.isNaN(value) && !"NaN".equals(text.strip())) {
                    return false;
                }
                out.setDouble(i, value);
            }
            case BOOLEAN -> {
                final boolean value = TextValues.toBoolean(text);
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
            case BINARY -> {
                return BinaryFns.read(text, out, i);
            }
        }
        return true;
    }
}
