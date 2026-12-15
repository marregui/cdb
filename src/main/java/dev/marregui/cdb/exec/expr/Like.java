package dev.marregui.cdb.exec.expr;

import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.exec.Page;
import dev.marregui.cdb.exec.Vector;
import dev.marregui.cdb.plan.Bound;

/**
 * {@code like} and {@code ilike}: {@code %} matches any run of characters, {@code _} one character, {@code \} makes the
 * next character literal, and every other character, {@code .} and {@code [} included, is itself. The pattern matches
 * the whole text; {@code ilike} compares lower-cased characters. A NULL text or pattern, and an empty pattern, match
 * nothing, as in QuestDB. A constant pattern that ends with {@code \} is refused; a per-row one matches nothing.
 */
final class Like {

    private static final byte LITERAL = 0;
    private static final byte ONE = 1;
    private static final byte ANY = 2;

    private char[] chars = new char[16];
    private byte[] kinds = new byte[16];
    private int length;

    private Like() {
    }

    static VectorFn compile(final List<Bound> args, final boolean ignoreCase, final CdbType type, final long nowMicros) {
        final VectorFn text = Cast.arg(args.get(0), CdbType.VARCHAR, nowMicros);
        final Like pattern = new Like();
        final VectorFn patterns;
        if (args.get(1) instanceof Bound.Constant(Object value, CdbType _)) {
            patterns = null;
            final String constant = value == null ? null : value.toString();
            if (!pattern.of(constant, ignoreCase)) {
                throw new CdbException("LIKE pattern must not end with escape character [pattern=" + constant + ']',
                        -1);
            }
        } else {
            patterns = Cast.arg(args.get(1), CdbType.VARCHAR, nowMicros);
        }
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector texts = text.eval(page);
            final Vector rowPatterns = patterns == null ? null : patterns.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                if (rowPatterns != null) {
                    pattern.of(rowPatterns.textAt(i), ignoreCase);
                }
                out.setBoolean(i, !texts.isNull(i) && pattern.matches(texts.textAt(i), ignoreCase));
            }
            return out;
        }, CdbType.BOOLEAN, type);
    }

    /** True when {@code pattern}, as a constant pattern, compiles: {@link #compile} refuses one that does not. */
    static boolean compiles(final String pattern) {
        return new Like().of(pattern, false);
    }

    /**
     * Re-points this matcher at {@code pattern}; a null or empty pattern matches nothing. False when the pattern ends
     * with an escape character, which then matches nothing too.
     */
    boolean of(final String pattern, final boolean ignoreCase) {
        length = -1;
        if (pattern == null || pattern.isEmpty()) {
            return true;
        }
        if (chars.length < pattern.length()) {
            chars = new char[pattern.length()];
            kinds = new byte[pattern.length()];
        }
        int n = 0;
        for (int i = 0; i < pattern.length(); i++) {
            final char c = pattern.charAt(i);
            if (c == '\\') {
                if (++i == pattern.length()) {
                    return false;
                }
                kinds[n] = LITERAL;
                chars[n++] = fold(pattern.charAt(i), ignoreCase);
            } else if (c == '%') {
                kinds[n++] = ANY;
            } else if (c == '_') {
                kinds[n++] = ONE;
            } else {
                kinds[n] = LITERAL;
                chars[n++] = fold(c, ignoreCase);
            }
        }
        length = n;
        return true;
    }

    /** True when the whole of {@code text} matches; a {@code %} backtracks to the last one seen. */
    boolean matches(final CharSequence text, final boolean ignoreCase) {
        if (length < 0) {
            return false;
        }
        final int n = text.length();
        int t = 0;
        int p = 0;
        int star = -1;
        int resume = 0;
        while (t < n) {
            if (p < length && (kinds[p] == ONE || (kinds[p] == LITERAL && chars[p] == fold(text.charAt(t), ignoreCase)))) {
                t++;
                p++;
            } else if (p < length && kinds[p] == ANY) {
                star = p++;
                resume = t;
            } else if (star >= 0) {
                p = star + 1;
                t = ++resume;
            } else {
                return false;
            }
        }
        while (p < length && kinds[p] == ANY) {
            p++;
        }
        return p == length;
    }

    private static char fold(final char c, final boolean ignoreCase) {
        return ignoreCase ? Character.toLowerCase(c) : c;
    }
}
