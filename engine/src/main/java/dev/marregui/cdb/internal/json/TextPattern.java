package dev.marregui.cdb.internal.json;

/**
 * The matcher behind {@code LIKE} and {@code ILIKE}, in SQL and in JSON array lambdas: {@code %} matches any run of
 * characters, {@code _} one character, {@code \} makes the next character literal, and every other character is itself.
 * The pattern matches the whole text; {@code ILIKE} compares lower-cased characters. {@link #of} re-points the matcher,
 * and {@link #matches} only reads it, so threads may share one that is no longer re-pointed.
 */
public final class TextPattern {

    private static final byte ANY = 2;
    private static final byte LITERAL = 0;
    private static final byte ONE = 1;

    private char[] chars = new char[16];
    private byte[] kinds = new byte[16];
    private int length;

    /**
     * Re-points this matcher at {@code pattern}; a null or empty pattern matches nothing. False when the pattern ends
     * with an escape character, which then matches nothing too.
     */
    public boolean of(final String pattern, final boolean ignoreCase) {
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
    public boolean matches(final CharSequence text, final boolean ignoreCase) {
        if (length < 0) {
            return false;
        }
        final int n = text.length();
        int t = 0;
        int p = 0;
        int star = -1;
        int resume = 0;
        while (t < n) {
            if (p < length && (kinds[p] == ONE
                    || (kinds[p] == LITERAL && chars[p] == fold(text.charAt(t), ignoreCase)))) {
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
