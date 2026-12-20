package dev.marregui.cdb.json;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import dev.marregui.cdb.CdbException;

/** An immutable exact decimal. A scanner reuses its own cursor to compare incoming numeric tokens. */
public final class JsonNumber implements Comparable<JsonNumber> {

    private final Cursor value;

    private JsonNumber(final Cursor value) {
        this.value = value;
    }

    /** Reads one decimal literal already checked by the SQL or JSON lexer. */
    public static JsonNumber parse(final String text) {
        final byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        return new JsonNumber(new Cursor().read(bytes, 0, bytes.length));
    }

    public boolean isInteger() {
        return value.isInteger();
    }

    @Override
    public int compareTo(final JsonNumber other) {
        return value.compare(other.value);
    }

    @Override
    public boolean equals(final Object other) {
        return other instanceof JsonNumber number && compareTo(number) == 0;
    }

    @Override
    public int hashCode() {
        return value.valueHash();
    }

    Cursor cursor() {
        return value;
    }

    static final class Cursor {

        // An exponent of at most eighteen digits can add an int-sized decimal position without overflow.
        private static final int COMPACT_EXPONENT_DIGITS = 18;
        private static final int INITIAL_DIGITS = 24;
        // Aligning two exponents writes out the zeros between them, so arithmetic bounds how far apart they can be.
        // A chosen bound, not a measured one: past the 309 digits a double can need, small enough to compute at once.
        private static final int MAX_ARITHMETIC_DIGITS = 1_000;
        private byte[] digits = new byte[INITIAL_DIGITS];
        private byte[] wide = new byte[INITIAL_DIGITS];
        private int size;
        private int sign;
        // Decimal point position relative to the first nonzero digit. When wide, this holds its sign.
        private long magnitude;
        private int wideFrom;
        private int wideTo;

        Cursor read(final byte[] text, final int from, final int to) {
            sign = 0;
            size = 0;
            magnitude = 0L;
            wideFrom = 0;
            wideTo = 0;
            final boolean negative = text[from] == '-';
            int p = negative ? from + 1 : from;
            int whole = 0;
            int leading = 0;
            boolean fraction = false;
            while (p < to && text[p] != 'e' && text[p] != 'E') {
                final byte b = text[p++];
                if (b == '.') {
                    fraction = true;
                    continue;
                }
                if (!fraction) {
                    whole++;
                }
                if (size == 0 && b == '0') {
                    leading++;
                } else {
                    if (size == digits.length) {
                        digits = Arrays.copyOf(digits, grow(digits.length, size + 1));
                    }
                    digits[size++] = b;
                }
            }
            if (size == 0) {
                return this;
            }
            while (digits[size - 1] == '0') {
                size--;
            }
            sign = negative ? -1 : 1;
            final int adjustment = whole - leading;
            if (p == to) {
                magnitude = adjustment;
            } else {
                readExponent(text, p + 1, to, adjustment);
            }
            return this;
        }

        boolean isInteger() {
            return wideTo == 0 ? magnitude >= size : magnitude > 0;
        }

        boolean isZero() {
            return sign == 0;
        }

        int compareTo(final JsonNumber other) {
            return compare(other.value);
        }

        private static int grow(final int length, final int needed) {
            return (int) Math.min(Integer.MAX_VALUE, Math.max((long) length * 2, needed));
        }

        private void readExponent(final byte[] text, final int from, final int to, final int adjustment) {
            final boolean negative = text[from] == '-';
            int first = negative || text[from] == '+' ? from + 1 : from;
            while (first < to && text[first] == '0') {
                first++;
            }
            final int width = to - first;
            if (width <= COMPACT_EXPONENT_DIGITS) {
                long absolute = 0L;
                for (int i = first; i < to; i++) {
                    absolute = absolute * 10 + text[i] - '0';
                }
                magnitude = (negative ? -absolute : absolute) + adjustment;
                return;
            }

            // A wide exponent's sign cannot change when adding the position of the decimal point.
            final int end = Math.addExact(width, 1);
            if (wide.length < end) {
                wide = Arrays.copyOf(wide, grow(wide.length, end));
            }
            long carry = negative ? -(long) adjustment : adjustment;
            for (int i = width - 1; i >= 0; i--) {
                final long sum = text[first + i] - '0' + carry;
                wide[i + 1] = (byte) ('0' + Math.floorMod(sum, 10));
                carry = Math.floorDiv(sum, 10);
            }
            wide[0] = (byte) ('0' + carry);
            int start = 0;
            while (wide[start] == '0') {
                start++;
            }
            if (!compact(start, end, negative)) {
                magnitude = negative ? -1L : 1L;
                wideFrom = start;
                wideTo = end;
            }
        }

        private boolean compact(final int from, final int to, final boolean negative) {
            // Accumulate negatively so Long.MIN_VALUE remains representable.
            final long limit = negative ? Long.MIN_VALUE : -Long.MAX_VALUE;
            long number = 0L;
            for (int i = from; i < to; i++) {
                final int digit = wide[i] - '0';
                if (number < limit / 10) {
                    return false;
                }
                number *= 10;
                if (number < limit + digit) {
                    return false;
                }
                number -= digit;
            }
            magnitude = negative ? number : -number;
            return true;
        }

        /** The exact value, refused when writing it out takes more than {@link #MAX_ARITHMETIC_DIGITS} digits. */
        BigDecimal toDecimal() {
            if (sign == 0) {
                return BigDecimal.ZERO;
            }
            if (wideTo != 0 || size > MAX_ARITHMETIC_DIGITS || magnitude > MAX_ARITHMETIC_DIGITS
                    || magnitude < -MAX_ARITHMETIC_DIGITS) {
                throw new CdbException("cannot compute with a JSON number of so many digits [limit="
                        + MAX_ARITHMETIC_DIGITS + ']', -1);
            }
            final BigInteger unscaled = new BigInteger(new String(digits, 0, size, StandardCharsets.US_ASCII));
            return new BigDecimal(sign < 0 ? unscaled.negate() : unscaled, (int) (size - magnitude));
        }

        int compare(final Cursor other) {
            if (sign != other.sign || sign == 0) {
                return Integer.compare(sign, other.sign);
            }
            final int order = compareMagnitude(other);
            // Both significands end in a nonzero digit, so their lexical order is their decimal order.
            return sign * Integer.signum(order == 0
                    ? Arrays.compareUnsigned(digits, 0, size, other.digits, 0, other.size) : order);
        }

        private int compareMagnitude(final Cursor other) {
            if (wideTo == 0) {
                return other.wideTo == 0 ? Long.compare(magnitude, other.magnitude) : -(int) other.magnitude;
            }
            if (other.wideTo == 0 || magnitude != other.magnitude) {
                return (int) magnitude;
            }
            final int lengthOrder = Integer.compare(wideTo - wideFrom, other.wideTo - other.wideFrom);
            final int order = lengthOrder == 0
                    ? Arrays.compareUnsigned(wide, wideFrom, wideTo, other.wide, other.wideFrom, other.wideTo)
                    : lengthOrder;
            return (int) magnitude * Integer.signum(order);
        }

        private int valueHash() {
            int hash = 31 * sign + Long.hashCode(magnitude);
            for (int i = 0; i < size; i++) {
                hash = 31 * hash + digits[i];
            }
            for (int i = wideFrom; i < wideTo; i++) {
                hash = 31 * hash + wide[i];
            }
            return hash;
        }
    }
}
