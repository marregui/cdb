package dev.marregui.cdb.internal.vector;

import dev.marregui.cdb.CdbType;

/**
 * Text read as a value of another type, as {@code CAST} reads it, for queries and for the columns a writer computes. To
 * LONG: an optional {@code -}, digits, {@code _} between groups of digits and an optional trailing {@code L} or
 * {@code l}, and anything else, a space included, is NULL. To DOUBLE: characters up to the space at both ends are
 * ignored, and a number past the DOUBLE range, which would read as an infinity or as 0, is NaN. To a timestamp: the ISO
 * subset of {@link Civil#parse}. To BOOLEAN: true for {@code true} in any case.
 */
public final class TextValues {

    // every number of so many digits fits a long
    private static final int SHORT_DIGITS = 18;
    private static final String TRUE = "true";

    private TextValues() {
    }

    public static boolean toBoolean(final CharSequence text) {
        if (text.length() != TRUE.length()) {
            return false;
        }
        for (int i = 0; i < TRUE.length(); i++) {
            // the letters of the word are ASCII, and no other character has their lower-case form with bit 5 set
            if ((text.charAt(i) | 32) != TRUE.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /** NaN for a text that is no number; the text is one the caller holds, as the JDK parses only a String. */
    public static double toDouble(final String text) {
        final double value;
        try {
            // trims characters up to the space at both ends, as QuestDB's FastDoubleParser skips them
            value = Double.parseDouble(text);
        } catch (final NumberFormatException _) {
            return Double.NaN;
        }
        return (Double.isInfinite(value) || value == 0.0) && pastTheRange(text, value) ? Double.NaN : value;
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

    private static long parseLong(final CharSequence text) {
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
