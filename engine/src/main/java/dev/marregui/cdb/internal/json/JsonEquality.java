package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Equality of two JSON texts by value, as PostgreSQL's {@code jsonb} compares them: numbers by numeric value
 * ({@code 1}, {@code 1.0} and {@code 1e0} are equal), strings by their decoded characters, objects as sets of members
 * in any order, arrays element by element. A repeated member name counts once, with its last value, as {@code jsonb}
 * keeps it. Two values are equal when their {@link #canonical} forms are: members sorted by name, strings re-escaped
 * one way, numbers as {@code [-]0.<digits>e<exponent>} with no leading or trailing zero digit, or {@code 0}. The form
 * is linear in the text's length, numbers of any length and exponent included. Containers are walked with explicit
 * stacks, so nesting depth is bounded by memory, not by the thread's stack. Not thread-safe: one per evaluating
 * function.
 */
public final class JsonEquality {

    // an exponent of at most 18 digits is below 10^18, so it and any shift within a text's length fit a long
    private static final int MAX_LONG_EXPONENT_DIGITS = 18;

    private final Json json = new Json();
    private final ArrayDeque<Object> open = new ArrayDeque<>();
    private final ArrayDeque<String> names = new ArrayDeque<>();
    private final ArrayDeque<Frame> frames = new ArrayDeque<>();
    private final StringBuilder decoded = new StringBuilder();
    private final StringBuilder sink = new StringBuilder();
    private int end;

    /** The canonical form of the JSON text {@code a[from, to)}, equal for equal values; null when it is malformed. */
    public String canonical(final byte[] a, final int from, final int to) {
        if (json.invalidAt(a, from, to) != Json.VALID) {
            return null;
        }
        final Object value = parse(a, from, to);
        sink.setLength(0);
        write(value);
        return sink.toString();
    }

    // the value of the valid JSON text a[from, to): a Members, an Elements or a scalar's canonical text
    private Object parse(final byte[] a, final int from, final int to) {
        open.clear();
        names.clear();
        int p = from;
        while (true) {
            p = Json.whitespace(a, p, to);
            final byte c = a[p];
            Object value;
            if (c == '{' || c == '[') {
                final int inner = Json.whitespace(a, p + 1, to);
                if (a[inner] == (c == '{' ? '}' : ']')) {
                    value = c == '{' ? "{}" : "[]";
                    p = inner + 1;
                } else if (c == '{') {
                    open.push(new Members(new TreeMap<>()));
                    p = name(a, inner, to);
                    continue;
                } else {
                    open.push(new Elements(new ArrayList<>()));
                    p = inner;
                    continue;
                }
            } else {
                value = scalar(a, p, to);
                p = end;
            }
            // a value ended at p: add it to the open container, then close what ends here
            while (true) {
                if (open.isEmpty()) {
                    return value;
                }
                final Object top = open.peek();
                if (top instanceof Members(final Map<String, Object> members)) {
                    members.put(names.pop(), value);
                } else if (top instanceof Elements(final List<Object> elements)) {
                    elements.add(value);
                }
                p = Json.whitespace(a, p, to);
                if (a[p] == ',') {
                    p = top instanceof Members ? name(a, Json.whitespace(a, p + 1, to), to) : p + 1;
                    break;
                }
                value = open.pop();
                p++;
            }
        }
    }

    // writes value's canonical form to sink, iteratively
    private void write(final Object root) {
        frames.clear();
        open(root);
        while (!frames.isEmpty()) {
            final Frame frame = frames.peek();
            if (!frame.items.hasNext()) {
                frames.pop();
                sink.append(frame.object ? '}' : ']');
                continue;
            }
            if (frame.started) {
                sink.append(',');
            }
            frame.started = true;
            final Object item = frame.items.next();
            if (item instanceof final Map.Entry<?, ?> member) {
                Json.appendQuoted(sink, (String) member.getKey());
                sink.append(':');
                open(member.getValue());
            } else {
                open(item);
            }
        }
    }

    private void open(final Object value) {
        switch (value) {
            case Members(final Map<String, Object> members) -> {
                sink.append('{');
                frames.push(new Frame(members.entrySet().iterator(), true));
            }
            case Elements(final List<Object> elements) -> {
                sink.append('[');
                frames.push(new Frame(elements.iterator(), false));
            }
            default -> sink.append((String) value);
        }
    }

    // reads the member name at a[p] onto names: the offset past its colon
    private int name(final byte[] a, final int p, final int to) {
        names.push(string(a, p));
        return Json.whitespace(a, end, to) + 1;
    }

    // a scalar's canonical text: a string quoted one way, a number normalised, a literal as written
    private String scalar(final byte[] a, final int p, final int to) {
        return switch (a[p]) {
            case '"' -> {
                final String text = string(a, p);
                final StringBuilder quoted = new StringBuilder(text.length() + 2);
                Json.appendQuoted(quoted, text);
                yield quoted.toString();
            }
            case 't' -> {
                end = p + 4;
                yield "true";
            }
            case 'f' -> {
                end = p + 5;
                yield "false";
            }
            case 'n' -> {
                end = p + 4;
                yield "null";
            }
            default -> number(a, p, to);
        };
    }

    /**
     * The number at a[p] as {@code [-]0.<digits>e<exponent>}: its significant digits, without leading or trailing
     * zeros, and the power of ten that puts the decimal point before the first; {@code 0} for any zero.
     */
    private String number(final byte[] a, final int p, final int to) {
        int q = p;
        final boolean negative = a[q] == '-';
        if (negative) {
            q++;
        }
        final StringBuilder digits = new StringBuilder();
        int integerDigits = 0;
        boolean fraction = false;
        while (q < to && (isDigit(a[q]) || a[q] == '.')) {
            if (a[q] == '.') {
                fraction = true;
            } else {
                if (!fraction) {
                    integerDigits++;
                }
                digits.append((char) a[q]);
            }
            q++;
        }
        boolean negativeExponent = false;
        int exponentFrom = q;
        int exponentTo = q;
        if (q < to && (a[q] == 'e' || a[q] == 'E')) {
            q++;
            if (a[q] == '+' || a[q] == '-') {
                negativeExponent = a[q] == '-';
                q++;
            }
            while (q < to && a[q] == '0') {
                q++;
            }
            exponentFrom = q;
            while (q < to && isDigit(a[q])) {
                q++;
            }
            exponentTo = q;
        }
        end = q;
        int lead = 0;
        while (lead < digits.length() && digits.charAt(lead) == '0') {
            lead++;
        }
        int trail = digits.length();
        while (trail > lead && digits.charAt(trail - 1) == '0') {
            trail--;
        }
        if (lead == trail) {
            return "0";
        }
        final long shift = (long) integerDigits - lead;
        final StringBuilder out = new StringBuilder(trail - lead + exponentTo - exponentFrom + 24);
        if (negative) {
            out.append('-');
        }
        out.append("0.").append(digits, lead, trail).append('e');
        if (exponentTo - exponentFrom <= MAX_LONG_EXPONENT_DIGITS) {
            long exponent = 0;
            for (int i = exponentFrom; i < exponentTo; i++) {
                exponent = exponent * 10 + (a[i] - '0');
            }
            return out.append((negativeExponent ? -exponent : exponent) + shift).toString();
        }
        // |exponent| >= 10^18 dwarfs the shift, so the sign stays the exponent's and only its magnitude moves
        if (negativeExponent) {
            out.append('-');
        }
        return addSmall(out, a, exponentFrom, exponentTo, negativeExponent ? -shift : shift).toString();
    }

    /**
     * Appends to {@code out} the decimal digits of {@code a[from, to)}, a number with no leading zero greater than
     * {@code |delta|}, plus {@code delta}: linear in the digits, as a carry or a borrow stops at the first digit that
     * absorbs it.
     */
    private static StringBuilder addSmall(
            final StringBuilder out,
            final byte[] a,
            final int from,
            final int to,
            final long delta
    ) {
        final char[] digits = new char[to - from];
        for (int i = 0; i < digits.length; i++) {
            digits[i] = (char) a[from + i];
        }
        long carry = delta;
        for (int i = digits.length - 1; i >= 0 && carry != 0; i--) {
            final long sum = digits[i] - '0' + carry;
            digits[i] = (char) ('0' + Math.floorMod(sum, 10L));
            carry = Math.floorDiv(sum, 10L);
        }
        if (carry > 0) {
            out.append(carry);
        }
        int lead = 0;
        // the number is greater than |delta|, so one of its digits is not 0
        while (carry <= 0 && digits[lead] == '0') {
            lead++;
        }
        return out.append(digits, lead, digits.length - lead);
    }

    private static boolean isDigit(final byte b) {
        return b >= '0' && b <= '9';
    }

    // the decoded string at a[p], a quote; end is set past its closing quote
    private String string(final byte[] a, final int p) {
        decoded.setLength(0);
        int run = p + 1;
        int q = run;
        while (a[q] != '"') {
            if (a[q] != '\\') {
                q++;
                continue;
            }
            decoded.append(new String(a, run, q - run, StandardCharsets.UTF_8));
            final byte e = a[q + 1];
            if (e == 'u') {
                decoded.append((char) Integer.parseInt(new String(a, q + 2, 4, StandardCharsets.US_ASCII), 16));
                q += 6;
            } else {
                decoded.append(switch (e) {
                    case 'b' -> '\b';
                    case 'f' -> '\f';
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    case 't' -> '\t';
                    default -> (char) e; // '"', '\\', '/'
                });
                q += 2;
            }
            run = q;
        }
        decoded.append(new String(a, run, q - run, StandardCharsets.UTF_8));
        end = q + 1;
        return decoded.toString();
    }

    private record Members(Map<String, Object> members) {
    }

    private record Elements(List<Object> elements) {
    }

    private static final class Frame {
        private final Iterator<?> items;
        private final boolean object;
        private boolean started;

        private Frame(final Iterator<?> items, final boolean object) {
            this.items = items;
            this.object = object;
        }
    }
}
