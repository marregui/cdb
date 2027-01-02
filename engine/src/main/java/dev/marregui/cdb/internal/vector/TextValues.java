package dev.marregui.cdb.internal.vector;

import dev.marregui.cdb.CdbType;

/**
 * Text read as a value of another type, as {@code CAST} reads it, for queries and for the columns a writer computes.
 * To LONG: an optional {@code -} or {@code +}, digits, {@code _} between groups of digits and an optional trailing
 * {@code L} or {@code l}, with blanks around them or none, and anything else is NULL. To DOUBLE: characters up to the
 * space at both ends are ignored, and a number past the DOUBLE range, which would read as an infinity or as 0, is NaN.
 * To a timestamp: the ISO subset of {@link Civil#parse}. To BOOLEAN: the words of {@link #readBoolean}.
 */
public final class TextValues {

    // every number of so many digits fits a long
    private static final int SHORT_DIGITS = 18;
    private static final String TRUE = "true";

    private TextValues() {
    }

    /**
     * {@code text} as the bits of a BOOLEAN, as PostgreSQL reads one: in any case and with blanks around it or none,
     * {@code true}, {@code yes}, {@code on}, {@code 1}, {@code false}, {@code no}, {@code off}, {@code 0} and each
     * beginning of a word that no other word has; {@link Vector#NULL_BOOLEAN} for a text that is none.
     */
    public static byte readBoolean(final CharSequence text) {
        final int to = end(text);
        final int from = start(text, to);
        if (from == to) {
            return Vector.NULL_BOOLEAN;
        }
        return switch (text.charAt(from)) {
            case '1' -> to - from == 1 ? 1 : Vector.NULL_BOOLEAN;
            case '0' -> to - from == 1 ? 0 : Vector.NULL_BOOLEAN;
            case 't', 'T' -> begins(text, from, to, TRUE) ? 1 : Vector.NULL_BOOLEAN;
            case 'y', 'Y' -> begins(text, from, to, "yes") ? 1 : Vector.NULL_BOOLEAN;
            case 'f', 'F' -> begins(text, from, to, "false") ? 0 : Vector.NULL_BOOLEAN;
            case 'n', 'N' -> begins(text, from, to, "no") ? 0 : Vector.NULL_BOOLEAN;
            // o alone begins two words
            case 'o', 'O' -> to - from == 1 ? Vector.NULL_BOOLEAN : begins(text, from, to, "on") ? 1
                    : begins(text, from, to, "off") ? 0 : Vector.NULL_BOOLEAN;
            default -> Vector.NULL_BOOLEAN;
        };
    }

    /**
     * True for {@code true} in any case and false for every other text: how a BOOLEAN that is never NULL was read, and
     * still is in a column of that kind.
     */
    public static boolean toBoolean(final CharSequence text) {
        return text.length() == TRUE.length() && begins(text, 0, TRUE.length(), TRUE);
    }

    /**
     * NaN for a text that is no number; the text is one the caller holds, as the JDK parses only a String. Java's own
     * forms are none: a letter after the digits, as in {@code 1f} and {@code 2d}, and hexadecimal digits.
     */
    public static double toDouble(final String text) {
        return isJavaNumber(text) ? Double.NaN : toJavaDouble(text);
    }

    /** As {@link #toDouble}, with the forms only Java has read as Java reads them: as a text was read once. */
    public static double toJavaDouble(final String text) {
        final double value;
        try {
            // trims characters up to the space at both ends, as QuestDB's FastDoubleParser skips them
            value = Double.parseDouble(text);
        } catch (final NumberFormatException _) {
            return Double.NaN;
        }
        return (Double.isInfinite(value) || value == 0.0) && pastTheRange(text, value) ? Double.NaN : value;
    }

    /** {@code text} as a LONG, NULL where a blank or a {@code +} stands before or after it: as it was read once. */
    public static long toBareLong(final CharSequence text) {
        final int n = text.length();
        return n == 0 || isBlank(text.charAt(0)) || text.charAt(0) == '+' || isBlank(text.charAt(n - 1))
                ? Vector.NULL_LONG : parseLong(text);
    }

    /** {@code text} as {@code type}, a LONG or a timestamp; {@link Vector#NULL_LONG} for a text that is none. */
    public static long toLong(final CharSequence text, final CdbType type) {
        return switch (type) {
            case LONG -> parseLong(text);
            case TIMESTAMP -> Civil.parse(text);
            case TIMESTAMP_NS -> Civil.parseNanos(text);
            default -> throw new IllegalArgumentException("refuse text read as a type not held as a long [type="
                    + type + ']');
        };
    }

    /**
     * True for the UTF-8 text {@code a[from, from + length)} of 1 to {@value #SHORT_DIGITS} digits after an optional
     * {@code -}: the common LONG, which {@link #shortNumber} reads without making a String.
     */
    public static boolean isShortNumber(final byte[] a, final int from, final int length) {
        final int first = length > 0 && a[from] == '-' ? 1 : 0;
        final int digits = length - first;
        if (digits < 1 || digits > SHORT_DIGITS) {
            return false;
        }
        for (int i = from + first; i < from + length; i++) {
            if (a[i] < '0' || a[i] > '9') {
                return false;
            }
        }
        return true;
    }

    /** The LONG of a text that {@link #isShortNumber}, as {@link #toLong} reads it. */
    public static long shortNumber(final byte[] a, final int from, final int length) {
        final boolean negative = a[from] == '-';
        long value = 0L;
        for (int i = negative ? from + 1 : from; i < from + length; i++) {
            value = value * 10L + (a[i] - '0');
        }
        return negative ? -value : value;
    }

    /**
     * True for a text that only Java reads as a number, if anything does: a number of SQL ends in no {@code f} or
     * {@code d}, and holds no {@code x}.
     */
    public static boolean isJavaNumber(final String text) {
        final int to = end(text);
        final int last = to == 0 ? 0 : text.charAt(to - 1) | 32;
        return last == 'f' || last == 'd' || text.indexOf('x') >= 0 || text.indexOf('X') >= 0;
    }

    // whether text[from, to) is word, in lower case and ASCII, or a beginning of it, in any case
    private static boolean begins(final CharSequence text, final int from, final int to, final String word) {
        if (to - from > word.length()) {
            return false;
        }
        for (int i = from; i < to; i++) {
            // no character but the letter's two cases gives its lower case with bit 5 set
            if ((text.charAt(i) | 32) != word.charAt(i - from)) {
                return false;
            }
        }
        return true;
    }

    // where text ends without the blanks after it
    private static int end(final CharSequence text) {
        int to = text.length();
        while (to > 0 && isBlank(text.charAt(to - 1))) {
            to--;
        }
        return to;
    }

    // a space, or a tab, line feed, vertical tab, form feed or carriage return
    private static boolean isBlank(final char c) {
        return c == ' ' || c >= '\t' && c <= '\r';
    }

    private static long parseLong(final CharSequence text) {
        final int n = end(text);
        final int from = start(text, n);
        final boolean negative = from < n && text.charAt(from) == '-';
        int i = negative || from < n && text.charAt(from) == '+' ? from + 1 : from;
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

    // where text[0, to) starts without the blanks before it
    private static int start(final CharSequence text, final int to) {
        int from = 0;
        while (from < to && isBlank(text.charAt(from))) {
            from++;
        }
        return from;
    }

    // a numeric literal read as an infinity, or as 0 although its significand has a non-zero digit, overflowed the
    // DOUBLE range, which QuestDB rejects; the word Infinity is no literal and keeps its value
    private static boolean pastTheRange(final String text, final double value) {
        int i = 0;
        while (text.charAt(i) <= ' ') {
            i++;
        }
        if (text.charAt(i) == '-' || text.charAt(i) == '+') {
            i++;
        }
        final char first = text.charAt(i);
        if (first == 'I') {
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
            if ((c >= '1' && c <= '9') || (hex && lower >= 'a')) {
                return true;
            }
        }
        return false;
    }
}
