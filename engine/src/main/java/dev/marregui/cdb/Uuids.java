package dev.marregui.cdb;

import java.util.UUID;

/**
 * A UUID as its two 64-bit halves, the high one first. NULL is {@link #NULL_HALF} in both,
 * {@code 80000000-0000-0000-8000-000000000000}; one such half alone is an ordinary value. The order is the order of the
 * text: the high halves compared unsigned, then the low ones.
 */
public final class Uuids {

    /** The bytes a UUID takes, in a page, a file and on the wire. */
    public static final int BYTES = 2 * Long.BYTES;
    /** Each half of the UUID that is NULL. */
    public static final long NULL_HALF = Long.MIN_VALUE;
    /** The characters of a UUID's text, {@code 8-4-4-4-12} hexadecimal digits. */
    public static final int TEXT_LENGTH = 36;

    // the first digit of the low half
    private static final int LOW_START = 19;
    private static final char[] DIGITS = "0123456789abcdef".toCharArray();

    private Uuids() {
    }

    /** Appends the text of a UUID that is not NULL, in lower case. */
    public static StringBuilder append(final StringBuilder sink, final long high, final long low) {
        digits(sink, high, 60, 32);
        digits(sink.append('-'), high, 28, 16);
        digits(sink.append('-'), high, 12, 0);
        digits(sink.append('-'), low, 60, 48);
        digits(sink.append('-'), low, 44, 0);
        return sink;
    }

    public static int compare(final long high, final long low, final long otherHigh, final long otherLow) {
        return high == otherHigh ? Long.compareUnsigned(low, otherLow) : Long.compareUnsigned(high, otherHigh);
    }

    public static int hash(final long high, final long low) {
        return 31 * Long.hashCode(high) + Long.hashCode(low);
    }

    /** The high half of a text {@link #isText} accepts. */
    public static long high(final CharSequence text) {
        return half(text, 0, LOW_START);
    }

    public static boolean isNull(final long high, final long low) {
        return high == NULL_HALF && low == NULL_HALF;
    }

    /** True when {@code text} is a UUID's: {@link #TEXT_LENGTH} characters, the digits in either case. */
    public static boolean isText(final CharSequence text) {
        if (text.length() != TEXT_LENGTH) {
            return false;
        }
        for (int i = 0; i < TEXT_LENGTH; i++) {
            final char c = text.charAt(i);
            if (isDash(i) ? c != '-' : digit(c) < 0) {
                return false;
            }
        }
        return true;
    }

    /** The low half of a text {@link #isText} accepts. */
    public static long low(final CharSequence text) {
        return half(text, LOW_START, TEXT_LENGTH);
    }

    /** The UUID of {@code text}, null when {@link #isText} refuses it; the NULL pattern is returned as it is. */
    public static UUID parseOrNull(final CharSequence text) {
        return isText(text) ? new UUID(high(text), low(text)) : null;
    }

    /** The text of a UUID that is not NULL, in lower case. */
    public static String text(final long high, final long low) {
        return append(new StringBuilder(TEXT_LENGTH), high, low).toString();
    }

    // -1 for a character that is no ASCII hexadecimal digit; Character.digit takes other scripts' digits
    private static int digit(final char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        final int letter = c | 0x20;
        return c < 0x80 && letter >= 'a' && letter <= 'f' ? letter - 'a' + 10 : -1;
    }

    private static void digits(final StringBuilder sink, final long half, final int from, final int to) {
        for (int shift = from; shift >= to; shift -= 4) {
            sink.append(DIGITS[(int) (half >>> shift) & 0xF]);
        }
    }

    private static long half(final CharSequence text, final int from, final int to) {
        long half = 0L;
        for (int i = from; i < to; i++) {
            if (!isDash(i)) {
                half = half << 4 | digit(text.charAt(i));
            }
        }
        return half;
    }

    private static boolean isDash(final int i) {
        return i == 8 || i == 13 || i == 18 || i == 23;
    }
}
