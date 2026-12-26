package dev.marregui.cdb.internal.json;

/**
 * The matcher behind {@code LIKE} and {@code ILIKE}, in SQL and in JSON array lambdas: {@code %} matches any run of
 * characters, {@code _} one character, {@code \} makes the next character literal, and every other character is itself.
 * The pattern matches the whole text; {@code ILIKE} compares lower-cased characters. {@link #of} re-points the matcher,
 * and {@link #matches} only reads it, so threads may share one that is no longer re-pointed.
 *
 * <p>The pieces of a pattern stand between its {@code %}: the first starts the text, the last ends it, and each other
 * one is found at its first place after the one before. A piece without {@code _} is found in time that follows the
 * text's length, however much of it repeats; one with {@code _} may compare each of its characters at every place.</p>
 */
public final class TextPattern {

    private static final byte ANY = 2;
    private static final byte LITERAL = 0;
    private static final byte ONE = 1;
    // in borders, at the start of a piece: the piece holds a ONE
    private static final int WITH_ONE = -1;

    // for each character of a piece between two ANY: how many of the piece's first characters also end the part of it
    // up to that character, so a search that fails after it goes on from there; WITH_ONE and nothing more for a piece
    // that has none
    private int[] borders = new int[16];
    private char[] chars = new char[16];
    // the first and the last ANY, -1 when there is none
    private int firstAny;
    private byte[] kinds = new byte[16];
    private int lastAny;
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
            borders = new int[pattern.length()];
            chars = new char[pattern.length()];
            kinds = new byte[pattern.length()];
        }
        firstAny = -1;
        lastAny = -1;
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
                if (lastAny < 0) {
                    firstAny = n;
                } else {
                    prepare(lastAny + 1, n);
                }
                lastAny = n;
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

    /** True when the whole of {@code text} matches; {@code work} is told of the characters compared. */
    public boolean matches(final CharSequence text, final boolean ignoreCase, final Work work) {
        if (length < 0) {
            return false;
        }
        final int n = text.length();
        if (firstAny < 0) {
            return n == length && isAt(text, 0, 0, length, ignoreCase, work);
        }
        final int end = n - (length - lastAny - 1);
        if (end < firstAny || !isAt(text, 0, 0, firstAny, ignoreCase, work)
                || !isAt(text, end, lastAny + 1, length, ignoreCase, work)) {
            return false;
        }
        int t = firstAny;
        int from = firstAny + 1;
        while (from <= lastAny) {
            int to = from;
            while (kinds[to] != ANY) {
                to++;
            }
            if (to > from) {
                t = borders[from] == WITH_ONE ? endOfAny(text, t, end, from, to, ignoreCase, work)
                        : endOfLiteral(text, t, end, from, to, ignoreCase, work);
                if (t < 0) {
                    return false;
                }
            }
            from = to + 1;
        }
        return true;
    }

    // where the first place of the piece [from, to) in text[t, end) ends, -1 when it has none; tries every place
    private int endOfAny(final CharSequence text, final int t, final int end, final int from, final int to,
            final boolean ignoreCase, final Work work) {
        for (int at = t; at <= end - (to - from); at++) {
            if (isAt(text, at, from, to, ignoreCase, work)) {
                return at + to - from;
            }
        }
        return -1;
    }

    // endOfAny for a piece without ONE; reads each character of the text once
    private int endOfLiteral(final CharSequence text, final int t, final int end, final int from, final int to,
            final boolean ignoreCase, final Work work) {
        int p = from;
        int i = t;
        while (i < end) {
            final int start = i;
            final int stop = end - i > Work.CHECK_CHARS ? i + Work.CHECK_CHARS : end;
            while (i < stop) {
                final char c = fold(text.charAt(i++), ignoreCase);
                while (p > from && chars[p] != c) {
                    p = from + borders[p - 1];
                }
                if (chars[p] == c && ++p == to) {
                    work.add(i - start);
                    return i;
                }
            }
            work.add(i - start);
        }
        return -1;
    }

    private static char fold(final char c, final boolean ignoreCase) {
        return ignoreCase ? Character.toLowerCase(c) : c;
    }

    // true when the part [from, to) of the pattern, without ANY, matches the text at t, which has room for it
    private boolean isAt(final CharSequence text, final int t, final int from, final int to, final boolean ignoreCase,
            final Work work) {
        int p = from;
        while (p < to && (kinds[p] == ONE || chars[p] == fold(text.charAt(t + p - from), ignoreCase))) {
            p++;
        }
        work.add(p - from + 1);
        return p == to;
    }

    // fills borders for the piece [from, to)
    private void prepare(final int from, final int to) {
        for (int p = from; p < to; p++) {
            if (kinds[p] == ONE) {
                borders[from] = WITH_ONE;
                return;
            }
        }
        if (from < to) {
            borders[from] = 0;
        }
        int border = 0;
        for (int p = from + 1; p < to; p++) {
            while (border > 0 && chars[p] != chars[from + border]) {
                border = borders[from + border - 1];
            }
            if (chars[p] == chars[from + border]) {
                border++;
            }
            borders[p] = border;
        }
    }

    /**
     * Counts the characters the texts of one evaluating function cost and runs {@code check} as they add up, so a
     * cancel is seen within one long text and after many short ones. Not thread-safe.
     */
    public static final class Work {

        /** Characters compared between two checks: some tenths of a millisecond; chosen, not measured. */
        static final int CHECK_CHARS = 1 << 16;

        private final Runnable check;
        private int left = CHECK_CHARS;

        /** {@code check} throws to end the work. */
        public Work(final Runnable check) {
            this.check = check;
        }

        private void add(final int compared) {
            left -= compared;
            if (left <= 0) {
                left = CHECK_CHARS;
                check.run();
            }
        }
    }
}
