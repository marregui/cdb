package dev.marregui.cdb.internal.expr;

import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The text functions: {@code concat} skips a NULL, where {@code ||} gives NULL, as in PostgreSQL; {@code substring} is
 * 1-based over {@code [start, start + length)} clipped to the text, a negative length an error; {@code replace} with an
 * empty target returns the text; {@code split_part} counts from 1, or from the end below 0; {@code length} of NULL is
 * NULL, and of a BINARY value the count of its bytes; {@code upper} and {@code lower} map each character on its own, so
 * {@code ß} stays {@code ß}.
 */
final class TextFns {

    private TextFns() {
    }

    /** The values of {@code args} as text, joined: NULL for a NULL one when {@code strict}, else without it. */
    static VectorFn concat(
            final List<Bound> args,
            final boolean strict,
            final CdbType type,
            final long nowMicros
    ) {
        final VectorFn[] parts = new VectorFn[args.size()];
        for (int j = 0; j < parts.length; j++) {
            parts[j] = Functions.compile(args.get(j), nowMicros);
        }
        final Vector[] evaluated = new Vector[parts.length];
        final StringBuilder sink = new StringBuilder();
        final Vector out = Vector.of(CdbType.VARCHAR, Page.CAPACITY);
        return Cast.exact(page -> {
            for (int j = 0; j < parts.length; j++) {
                evaluated[j] = parts[j].eval(page);
            }
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                if (strict && anyNull(evaluated, i)) {
                    out.setNull(i);
                    continue;
                }
                sink.setLength(0);
                for (final Vector part : evaluated) {
                    Cast.appendText(sink, part, i);
                }
                out.setText(i, sink.toString());
            }
            return out;
        }, CdbType.VARCHAR, type);
    }

    /** True when one of {@code values} is NULL at {@code i}. */
    static boolean anyNull(final Vector[] values, final int i) {
        for (final Vector value : values) {
            if (value.isNull(i)) {
                return true;
            }
        }
        return false;
    }

    static VectorFn substring(final List<Bound> args, final CdbType type, final long nowMicros) {
        final VectorFn text = Cast.arg(args.get(0), CdbType.VARCHAR, nowMicros);
        final VectorFn start = Cast.arg(args.get(1), CdbType.LONG, nowMicros);
        final VectorFn count = Cast.arg(args.get(2), CdbType.LONG, nowMicros);
        final Vector out = Vector.of(CdbType.VARCHAR, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector texts = text.eval(page);
            final Vector starts = start.eval(page);
            final Vector counts = count.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                final String s = texts.textAt(i);
                if (s == null || starts.getLong(i) == Vector.NULL_LONG || counts.getLong(i) == Vector.NULL_LONG) {
                    out.setText(i, null);
                    continue;
                }
                final long take = counts.getLong(i);
                if (take < 0) {
                    throw new CdbException("negative substring length is not allowed [length=" + take + "]", -1);
                }
                final int length = s.length();
                final long first = starts.getLong(i) - 1;
                final long from = Math.clamp(first, 0, length);
                // a length past the end takes the rest, however large
                final long to = first > Long.MAX_VALUE - take ? length : Math.clamp(first + take, 0, length);
                out.setText(i, to <= from ? "" : s.substring((int) from, (int) to));
            }
            return out;
        }, CdbType.VARCHAR, type);
    }

    static VectorFn replace(final List<Bound> args, final CdbType type, final long nowMicros) {
        final VectorFn text = Cast.arg(args.get(0), CdbType.VARCHAR, nowMicros);
        final VectorFn target = Cast.arg(args.get(1), CdbType.VARCHAR, nowMicros);
        final VectorFn replacement = Cast.arg(args.get(2), CdbType.VARCHAR, nowMicros);
        final Vector out = Vector.of(CdbType.VARCHAR, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector texts = text.eval(page);
            final Vector targets = target.eval(page);
            final Vector replacements = replacement.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                final String s = texts.textAt(i);
                final String t = targets.textAt(i);
                final String r = replacements.textAt(i);
                if (s == null || t == null || r == null) {
                    out.setText(i, null);
                } else {
                    out.setText(i, t.isEmpty() ? s : s.replace(t, r));
                }
            }
            return out;
        }, CdbType.VARCHAR, type);
    }

    /** {@code split_part(text, separator, n)} as PostgreSQL's: empty past either end, {@code n} = 0 an error. */
    static VectorFn splitPart(final List<Bound> args, final CdbType type, final long nowMicros) {
        final VectorFn text = Cast.arg(args.get(0), CdbType.VARCHAR, nowMicros);
        final VectorFn separator = Cast.arg(args.get(1), CdbType.VARCHAR, nowMicros);
        final VectorFn number = Cast.arg(args.get(2), CdbType.LONG, nowMicros);
        final Vector out = Vector.of(CdbType.VARCHAR, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector texts = text.eval(page);
            final Vector separators = separator.eval(page);
            final Vector numbers = number.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                final String s = texts.textAt(i);
                final String by = separators.textAt(i);
                final long part = numbers.getLong(i);
                if (s == null || by == null || part == Vector.NULL_LONG) {
                    out.setText(i, null);
                } else if (part == 0) {
                    throw new CdbException("cannot take part 0 of a split text; parts count from 1, or from the end"
                            + " from -1 [function=split_part]", -1);
                } else {
                    out.setText(i, part(s, by, part));
                }
            }
            return out;
        }, CdbType.VARCHAR, type);
    }

    static VectorFn length(final Bound arg, final CdbType type, final long nowMicros) {
        final Vector out = Vector.of(CdbType.LONG, Page.CAPACITY);
        if (arg.type() == CdbType.BINARY) {
            final VectorFn binary = Functions.compile(arg, nowMicros);
            return Cast.exact(page -> {
                final Vector values = binary.eval(page);
                for (int i = 0, n = page.size; i < n; i++) {
                    final int length = values.binaryLength(i);
                    out.setLong(i, length < 0 ? Vector.NULL_LONG : length);
                }
                return out;
            }, CdbType.LONG, type);
        }
        final VectorFn text = Cast.arg(arg, CdbType.VARCHAR, nowMicros);
        return Cast.exact(page -> {
            final Vector texts = text.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                out.setLong(i, texts.isNull(i) ? Vector.NULL_LONG : texts.textAt(i).length());
            }
            return out;
        }, CdbType.LONG, type);
    }

    /** {@code upper} or {@code lower}; a text that does not change is returned as it is, without a copy. */
    static VectorFn changeCase(final Bound arg, final boolean upper, final CdbType type, final long nowMicros) {
        final VectorFn text = Cast.arg(arg, CdbType.VARCHAR, nowMicros);
        final Vector out = Vector.of(CdbType.VARCHAR, Page.CAPACITY);
        final char[][] buffer = {new char[64]};
        return Cast.exact(page -> {
            final Vector texts = text.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                final String s = texts.textAt(i);
                int first = 0;
                while (s != null && first < s.length() && map(s.charAt(first), upper) == s.charAt(first)) {
                    first++;
                }
                if (s == null || first == s.length()) {
                    out.setText(i, s);
                    continue;
                }
                if (buffer[0].length < s.length()) {
                    buffer[0] = new char[s.length()];
                }
                final char[] chars = buffer[0];
                s.getChars(0, first, chars, 0);
                for (int k = first; k < s.length(); k++) {
                    chars[k] = map(s.charAt(k), upper);
                }
                out.setText(i, new String(chars, 0, s.length()));
            }
            return out;
        }, CdbType.VARCHAR, type);
    }

    /** {@code to_str(ts, format)}; the format is a constant, compiled once by {@link DateFormat}. */
    static VectorFn toStr(final List<Bound> args, final CdbType type, final long nowMicros) {
        final VectorFn timestamps = Cast.arg(args.get(0), CdbType.TIMESTAMP, nowMicros);
        final DateFormat format = DateFormat.compile(Functions.constantText(args.get(1), "to_str"));
        final StringBuilder sink = new StringBuilder();
        final Vector out = Vector.of(CdbType.VARCHAR, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector micros = timestamps.eval(page);
            out.clear();
            for (int i = 0, n = page.size; i < n; i++) {
                if (micros.getLong(i) == Vector.NULL_LONG) {
                    out.setText(i, null);
                } else {
                    sink.setLength(0);
                    format.format(sink, micros.getLong(i));
                    out.setText(i, sink.toString());
                }
            }
            return out;
        }, CdbType.VARCHAR, type);
    }

    // separators are found from the left for a negative part too, so that both ways count the same parts
    private static String part(final String text, final String separator, final long part) {
        if (separator.isEmpty()) {
            return part == 1 || part == -1 ? text : "";
        }
        long wanted = part;
        if (part < 0) {
            wanted++;
            for (int at = 0; at >= 0; wanted++) {
                at = text.indexOf(separator, at);
                at += at < 0 ? 0 : separator.length();
            }
            if (wanted < 1) {
                return "";
            }
        }
        int from = 0;
        for (long p = 1; p < wanted; p++) {
            final int at = text.indexOf(separator, from);
            if (at < 0) {
                return "";
            }
            from = at + separator.length();
        }
        final int to = text.indexOf(separator, from);
        return to < 0 ? text.substring(from) : text.substring(from, to);
    }

    private static char map(final char c, final boolean upper) {
        return upper ? Character.toUpperCase(c) : Character.toLowerCase(c);
    }
}
