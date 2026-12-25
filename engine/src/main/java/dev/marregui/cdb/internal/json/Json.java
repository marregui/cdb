package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * A scanner of JSON texts (RFC 8259) held as UTF-8 bytes: it checks a text, and finds the value a {@link JsonPath}
 * names in one forward pass that stops at that value. It never recurses, so any depth of nesting scans, and it
 * allocates only to grow its nesting stack and its decode buffer to the largest it met. The bytes are taken as
 * well-formed UTF-8 (cdb encodes its text from Java strings), so only the grammar is checked: a string may hold any
 * byte from 0x20 up but an unescaped quote or backslash. One instance per thread.
 */
public final class Json {
    /** What {@link #find} returns when the path names no value, or the text breaks before the value. */
    public static final long ABSENT = -1L;
    /** What {@link #unescape} returns for a string without escapes, whose bytes are its value. */
    public static final int RAW = -1;
    /** What {@link #invalidAt} returns for a valid text. */
    public static final int VALID = -1;

    private static final int FIRST_DEPTH = 32; // sizing hint
    private static final int FIRST_BUFFER = 64; // sizing hint
    private static final int SPAN_BITS = 32;
    private static final long SPAN_MASK = 0xFFFF_FFFFL;
    private static final byte OBJECT = 1;
    private static final byte ARRAY = 2;
    private static final byte[] TRUE = {'t', 'r', 'u', 'e'};
    private static final byte[] FALSE = {'f', 'a', 'l', 's', 'e'};
    private static final byte[] NULL = {'n', 'u', 'l', 'l'};
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final int HEX_DIGITS = 4;
    private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8; // the largest array size every JVM allocates
    private static final int ESCAPE_U_LENGTH = 6; // a backslash, a u and four hex digits
    // what String.getBytes(UTF_8) writes for a lone surrogate, so a decoded value encodes as its Java string would
    private static final byte UNPAIRED = '?';

    // the open containers, OBJECT or ARRAY, innermost at depth - 1; grown, never shrunk
    private byte[] stack = new byte[FIRST_DEPTH];
    private byte[] buffer = new byte[FIRST_BUFFER];
    // set by string(): whether the string it scanned last holds an escape
    private boolean escaped;
    private JsonNameScope checkedNames;
    private JsonInput input;
    private JsonNumber.Cursor number;

    /** The value's first byte in a span {@link #find} returns. */
    public static int start(final long span) {
        return (int) (span >>> SPAN_BITS);
    }

    /** The offset past the value's last byte in a span {@link #find} returns. */
    public static int end(final long span) {
        return (int) (span & SPAN_MASK);
    }

    /** True when the value at {@code a[start]} is a JSON string. */
    public static boolean isString(final byte[] a, final int start) {
        return a[start] == '"';
    }

    /** True when the value at {@code a[start]} is the literal {@code null}. */
    public static boolean isNull(final byte[] a, final int start) {
        return a[start] == 'n';
    }

    /** Finds the first unpaired UTF-16 code unit before encoding would turn it into a replacement. */
    public static int invalidUtf16(final String text) {
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 == text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return i;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return i;
            }
        }
        return VALID;
    }

    /** The UTF-16 end of a JSON object or array starting at {@code from}, or -1 on invalid input. */
    public int containerEnd(final String text, final int from) {
        final int end = containerSpan(text, from);
        return end < 0 ? -1 : checkInline(text, from, end);
    }

    /**
     * The UTF-16 end of the brackets of an object or array starting at {@code from}, matched across quoted strings,
     * whatever lies between them; -1 when they or a string do not close.
     */
    public static int containerSpan(final String text, final int from) {
        if (from < 0 || from >= text.length() || (text.charAt(from) != '{' && text.charAt(from) != '[')) {
            return -1;
        }
        int depth = 1;
        for (int p = from + 1; p < text.length(); p++) {
            final char c = text.charAt(p);
            if (c == '"') {
                final int end = quotedEnd(text, p);
                if (end < 0) {
                    return -1;
                }
                p = end - 1;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if ((c == '}' || c == ']') && --depth == 0) {
                return p + 1;
            }
        }
        return -1;
    }

    /** The UTF-16 end of a JSON scalar at {@code from}, or -1 on invalid input. */
    public int scalarEnd(final String sql, final int from) {
        if (from < 0 || from >= sql.length()) {
            return -1;
        }
        final int end = switch (sql.charAt(from)) {
            case '"' -> quotedEnd(sql, from);
            case 'n', 't' -> from + 4;
            case 'f' -> from + 5;
            default -> numberEnd(sql, from);
        };
        return end <= from || end > sql.length() ? -1 : checkInline(sql, from, end);
    }

    private int checkInline(final String sql, final int from, final int end) {
        final String text = sql.substring(from, end);
        if (invalidUtf16(text) != VALID) {
            return -1;
        }
        final byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        return invalidAt(utf8, 0, utf8.length) == VALID ? end : -1;
    }

    private static int quotedEnd(final String text, final int from) {
        for (int i = from + 1; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '"') {
                return i + 1;
            }
        }
        return -1;
    }

    private static int numberEnd(final String text, final int from) {
        int p = text.charAt(from) == '-' ? from + 1 : from;
        while (p < text.length() && (digit(text.charAt(p)) || text.charAt(p) == '.')) {
            p++;
        }
        if (p < text.length() && (text.charAt(p) == 'e' || text.charAt(p) == 'E')) {
            p++;
            if (p < text.length() && (text.charAt(p) == '+' || text.charAt(p) == '-')) {
                p++;
            }
            while (p < text.length() && digit(text.charAt(p))) {
                p++;
            }
        }
        return p;
    }

    private static boolean digit(final char c) {
        return c >= '0' && c <= '9';
    }

    /** The offset of the first byte of {@code a[from, to)} that breaks one JSON text, or {@link #VALID}. */
    public int invalidAt(final byte[] a, final int from, final int to) {
        final int end = value(a, whitespace(a, from, to), to);
        if (end < 0) {
            return failedAt(end);
        }
        final int p = whitespace(a, end, to);
        return p == to ? VALID : p;
    }

    /** Writes a JSON string, escaping the characters that cannot occur verbatim inside it. */
    public static void appendQuoted(final StringBuilder json, final CharSequence value) {
        json.append('"');
        final int length = value.length();
        for (int i = 0; i < length; i++) {
            final char c = value.charAt(i);
            switch (c) {
                case '"' -> json.append("\\\"");
                case '\\' -> json.append("\\\\");
                case '\b' -> json.append("\\b");
                case '\f' -> json.append("\\f");
                case '\n' -> json.append("\\n");
                case '\r' -> json.append("\\r");
                case '\t' -> json.append("\\t");
                default -> {
                    if (c < 0x20) {
                        json.append("\\u00").append(HEX[c >> 4]).append(HEX[c & 0xf]);
                    } else {
                        json.append(c);
                    }
                }
            }
        }
        json.append('"');
    }

    /** The root type of a complete JSON text, or null on invalid input. */
    public String typeOf(final byte[] bytes, final int from, final int to) {
        if (invalidAt(bytes, from, to) != VALID) {
            return null;
        }
        return switch (bytes[whitespace(bytes, from, to)]) {
            case '{' -> "object";
            case '[' -> "array";
            case '"' -> "string";
            case 't', 'f' -> "boolean";
            case 'n' -> "null";
            default -> "number";
        };
    }

    /** The number of root array elements, or -1 for a non-array or an invalid document. */
    public int arrayLength(final byte[] bytes, final int from, final int to) {
        final int start = whitespace(bytes, from, to);
        if (start == to || bytes[start] != '[') {
            return -1;
        }
        int p = whitespace(bytes, start + 1, to);
        if (p < to && bytes[p] == ']') {
            return whitespace(bytes, p + 1, to) == to ? 0 : -1;
        }
        int count = 0;
        while (p < to) {
            p = whitespace(bytes, value(bytes, p, to), to);
            if (p < 0 || p == to) {
                return -1;
            }
            count++;
            if (bytes[p] == ']') {
                return whitespace(bytes, p + 1, to) == to ? count : -1;
            }
            if (bytes[p] != ',') {
                return -1;
            }
            p = whitespace(bytes, p + 1, to);
        }
        return -1;
    }

    /** The first repeated name or malformed text; with {@code found}, the repeated names go there instead. */
    String schemaViolation(final byte[] a, final int from, final int to, final JsonSchemaErrors found) {
        if (checkedNames == null) {
            checkedNames = new JsonNameScope();
        }
        checkedNames.reset(found);
        final int end = value(a, whitespace(a, from, to), to, checkedNames);
        final String duplicate = checkedNames.violation();
        if (duplicate != null) {
            return duplicate;
        }
        final int p = end < 0 ? failedAt(end) : whitespace(a, end, to);
        return end >= 0 && p == to ? null : "$: invalid JSON at byte " + (p - from);
    }

    JsonInput input() {
        if (input == null) {
            input = new JsonInput(this);
        }
        return input;
    }

    JsonNumber.Cursor numericValue(final byte[] bytes, final int from, final int to) {
        if (number == null) {
            number = new JsonNumber.Cursor();
        }
        return number.read(bytes, from, to);
    }

    /**
     * The span of the value {@code path} names in the JSON text {@code a[from, to)}, the whitespace around it left
     * out, or {@link #ABSENT}. An object member is the first of its name. The bytes past the value are not read, so
     * a text broken after it still yields it.
     */
    public long find(final byte[] a, final int from, final int to, final JsonPath path) {
        int p = whitespace(a, from, to);
        for (int s = 0, n = path.steps(); s < n && p >= 0; s++) {
            p = path.isIndex(s) ? element(a, p, to, path.index(s)) : member(a, p, to, path.key(s));
        }
        if (p < 0) {
            return ABSENT;
        }
        final int end = value(a, p, to);
        return end < 0 ? ABSENT : (long) p << SPAN_BITS | end;
    }

    /**
     * Decodes the escapes of the string contents {@code a[from, to)} (the quotes left out) into {@link #buffer()} and
     * returns the decoded length, or {@link #RAW} when there is no escape. The contents must be a valid string's.
     */
    public int unescape(final byte[] a, final int from, final int to) {
        int p = from;
        while (p < to && a[p] != '\\') {
            p++;
        }
        if (p == to) {
            return RAW;
        }
        ensureBuffer(to - from);
        int n = p - from;
        System.arraycopy(a, from, buffer, 0, n);
        while (p < to) {
            final byte b = a[p];
            if (b != '\\') {
                buffer[n++] = b;
                p++;
                continue;
            }
            final byte c = a[p + 1];
            if (c != 'u') {
                buffer[n++] = unescaped(c);
                p += 2;
                continue;
            }
            int cp = hex(a, p + 2);
            p += ESCAPE_U_LENGTH;
            if (Character.isHighSurrogate((char) cp)) {
                if (p + ESCAPE_U_LENGTH <= to && a[p] == '\\' && a[p + 1] == 'u'
                        && Character.isLowSurrogate((char) hex(a, p + 2))) {
                    cp = Character.toCodePoint((char) cp, (char) hex(a, p + 2));
                    p += ESCAPE_U_LENGTH;
                } else {
                    cp = -1;
                }
            } else if (Character.isLowSurrogate((char) cp)) {
                cp = -1;
            }
            n = encode(cp, n);
        }
        return n;
    }

    /** The bytes {@link #unescape} decoded last; valid until its next call. */
    public byte[] buffer() {
        return buffer;
    }

    private static int escape(final byte[] a, final int p, final int to) {
        if (p + 1 >= to) {
            return fail(p + 1);
        }
        return switch (a[p + 1]) {
            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> p + 2;
            case 'u' -> {
                for (int i = p + 2; i < p + 2 + HEX_DIGITS; i++) {
                    if (i >= to || Character.digit(a[i], 16) < 0) {
                        yield fail(i);
                    }
                }
                yield p + ESCAPE_U_LENGTH;
            }
            default -> fail(p + 1);
        };
    }

    private static int unicodeEscape(final byte[] a, final int from, final int to) {
        final int end = escape(a, from, to);
        if (end < 0 || a[from + 1] != 'u') {
            return end;
        }
        final char unit = (char) hex(a, from + 2);
        if (!Character.isSurrogate(unit)) {
            return end;
        }
        if (Character.isHighSurrogate(unit) && to - end >= ESCAPE_U_LENGTH && a[end] == '\\'
                && a[end + 1] == 'u') {
            final int pairEnd = escape(a, end, to);
            if (pairEnd >= 0 && Character.isLowSurrogate((char) hex(a, end + 2))) {
                return pairEnd;
            }
        }
        return fail(from);
    }

    private static int unicodeBytes(final byte[] a, final int from, final int to, final int first) {
        final int width;
        if (first < 0xc2 || first > 0xf4) {
            return fail(from);
        } else if (first < 0xe0) {
            width = 2;
        } else if (first < 0xf0) {
            width = 3;
        } else {
            width = 4;
        }
        if (to - from < width) {
            return fail(from);
        }
        final int second = a[from + 1] & 0xff;
        // Exclude overlong sequences, UTF-8 encoded surrogates and points above U+10FFFF.
        if (first == 0xe0 && second < 0xa0 || first == 0xf0 && second < 0x90
                || first == 0xed && second >= 0xa0 || first == 0xf4 && second >= 0x90) {
            return fail(from);
        }
        final int end = from + width;
        for (int i = from + 1; i < end; i++) {
            if ((a[i] & 0xc0) != 0x80) {
                return fail(i);
            }
        }
        return end;
    }

    private static int number(final byte[] a, final int from, final int to) {
        int p = from;
        if (a[p] == '-') {
            p++;
        }
        if (p >= to) {
            return fail(p);
        }
        if (a[p] == '0') {
            p++;
        } else if (isDigit(a[p])) {
            p = digits(a, p, to);
        } else {
            return fail(p);
        }
        if (p < to && a[p] == '.') {
            p++;
            if (p >= to || !isDigit(a[p])) {
                return fail(p);
            }
            p = digits(a, p, to);
        }
        if (p < to && (a[p] == 'e' || a[p] == 'E')) {
            p++;
            if (p < to && (a[p] == '+' || a[p] == '-')) {
                p++;
            }
            if (p >= to || !isDigit(a[p])) {
                return fail(p);
            }
            p = digits(a, p, to);
        }
        return p;
    }

    private static int digits(final byte[] a, final int from, final int to) {
        int p = from;
        while (p < to && isDigit(a[p])) {
            p++;
        }
        return p;
    }

    private static boolean isDigit(final byte b) {
        return b >= '0' && b <= '9';
    }

    private static int literal(final byte[] a, final int p, final int to, final byte[] word) {
        for (int i = 0; i < word.length; i++) {
            if (p + i >= to || a[p + i] != word[i]) {
                return fail(p + i);
            }
        }
        return p + word.length;
    }

    // after a member's or an element's value ending at p: the first byte of the next one, or a failure at the close
    private static int next(final byte[] a, final int p, final int to) {
        if (p < 0) {
            return p;
        }
        final int q = whitespace(a, p, to);
        if (q < to && a[q] == ',') {
            return whitespace(a, q + 1, to);
        }
        return fail(q);
    }

    /** The first offset of {@code a[from, to)} past JSON whitespace, {@code to} when all is; a negative from as is. */
    public static int whitespace(final byte[] a, final int from, final int to) {
        if (from < 0) {
            return from;
        }
        int p = from;
        while (p < to && isWhitespace(a[p])) {
            p++;
        }
        return p;
    }

    static int trimEnd(final byte[] a, final int from, final int to) {
        int end = to;
        while (end > from && isWhitespace(a[end - 1])) {
            end--;
        }
        return end;
    }

    private static boolean isWhitespace(final byte b) {
        return b == ' ' || b == '\n' || b == '\r' || b == '\t';
    }

    private static byte unescaped(final byte c) {
        return switch (c) {
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            default -> c; // '"', '\\', '/'
        };
    }

    private static int hex(final byte[] a, final int at) {
        int v = 0;
        for (int i = at; i < at + HEX_DIGITS; i++) {
            v = v << 4 | Character.digit(a[i], 16);
        }
        return v;
    }

    // a failure at offset p, as a negative position
    private static int fail(final int p) {
        return -1 - p;
    }

    private static int failedAt(final int failure) {
        return -1 - failure;
    }

    // the offset past the value at a[from], or a failure; iterative: the open containers are on the stack
    int value(final byte[] a, final int from, final int to) {
        return value(a, from, to, null);
    }

    private int value(final byte[] a, final int from, final int to, final JsonNameScope names) {
        int depth = 0;
        int p = from;
        while (true) {
            p = whitespace(a, p, to);
            if (p >= to) {
                return fail(p);
            }
            final byte b = a[p];
            if (b == '{' || b == '[') {
                final byte close = b == '{' ? (byte) '}' : (byte) ']';
                p = whitespace(a, p + 1, to);
                if (p < to && a[p] == close) {
                    p++;
                } else {
                    if (names != null) {
                        names.open(depth, b == '{');
                    }
                    push(depth++, b == '{' ? OBJECT : ARRAY);
                    if (b == '{') {
                        p = key(a, p, to, names);
                        if (p < 0) {
                            return p;
                        }
                    }
                    continue;
                }
            } else {
                p = scalar(a, p, to, names != null);
                if (p < 0) {
                    return p;
                }
            }
            // a value ended: close the containers it ends, or go on to the next element or member
            boolean next = false;
            while (depth > 0 && !next) {
                p = whitespace(a, p, to);
                if (p >= to) {
                    return fail(p);
                }
                final byte c = a[p];
                final byte top = stack[depth - 1];
                if (c == ',') {
                    p++;
                    if (top == OBJECT) {
                        p = key(a, whitespace(a, p, to), to, names);
                        if (p < 0) {
                            return p;
                        }
                    } else if (names != null) {
                        names.nextElement(depth - 1);
                    }
                    next = true;
                } else if (c == (top == OBJECT ? '}' : ']')) {
                    depth--;
                    if (names != null && !names.close(depth)) {
                        return fail(p);
                    }
                    p++;
                } else {
                    return fail(p);
                }
            }
            if (!next) {
                return p;
            }
        }
    }

    // the offset past a string, number or literal at a[p], or a failure
    private int scalar(final byte[] a, final int p, final int to, final boolean strict) {
        return switch (a[p]) {
            case '"' -> string(a, p, to, strict);
            case 't' -> literal(a, p, to, TRUE);
            case 'f' -> literal(a, p, to, FALSE);
            case 'n' -> literal(a, p, to, NULL);
            default -> number(a, p, to);
        };
    }

    // a member's name and its colon at a[p]: the offset of the value's first byte, or a failure
    private int key(final byte[] a, final int p, final int to, final JsonNameScope names) {
        if (p >= to || a[p] != '"') {
            return fail(p);
        }
        final int keyEnd = string(a, p, to, names != null);
        final int end = whitespace(a, keyEnd, to);
        if (end < 0) {
            return end;
        }
        if (end >= to || a[end] != ':') {
            return fail(end);
        }
        if (names != null) {
            names.key(this, a, p + 1, keyEnd - 1);
        }
        return end + 1;
    }

    private int string(final byte[] a, final int from, final int to) {
        return string(a, from, to, false);
    }

    private int string(final byte[] a, final int from, final int to, final boolean strict) {
        escaped = false;
        int p = from + 1;
        while (p < to) {
            final int b = a[p] & 0xFF;
            if (b == '"') {
                return p + 1;
            }
            if (b == '\\') {
                escaped = true;
                p = strict ? unicodeEscape(a, p, to) : escape(a, p, to);
                if (p < 0) {
                    return p;
                }
            } else if (b < 0x20) {
                return fail(p);
            } else if (strict && b >= 0x80) {
                p = unicodeBytes(a, p, to, b);
                if (p < 0) {
                    return p;
                }
            } else {
                p++;
            }
        }
        return fail(p);
    }

    // the member named key of the object at a[p]: the offset of its value, or a failure when absent or broken
    int member(final byte[] a, final int from, final int to, final byte[] key) {
        if (from >= to || a[from] != '{') {
            return fail(from);
        }
        int p = whitespace(a, from + 1, to);
        while (p >= 0 && p < to && a[p] == '"') {
            final int nameEnd = string(a, p, to);
            if (nameEnd < 0) {
                return nameEnd;
            }
            final boolean hit = sameKey(a, p + 1, nameEnd - 1, key);
            p = whitespace(a, nameEnd, to);
            if (p >= to || a[p] != ':') {
                return fail(p);
            }
            p = whitespace(a, p + 1, to);
            if (hit) {
                return p;
            }
            p = next(a, value(a, p, to), to);
        }
        return p < 0 ? p : fail(p);
    }

    // element index of the array at a[p]: the offset of its value, or a failure when absent or broken
    int element(final byte[] a, final int from, final int to, final int index) {
        if (from >= to || a[from] != '[' || index < 0) {
            return fail(from);
        }
        int p = whitespace(a, from + 1, to);
        if (p < to && a[p] == ']') {
            return fail(p);
        }
        for (int i = 0; i < index && p >= 0; i++) {
            p = next(a, value(a, p, to), to);
        }
        return p;
    }

    // escaped holds whether the name string() scanned last has an escape
    private boolean sameKey(final byte[] a, final int from, final int to, final byte[] key) {
        if (!escaped) {
            return Arrays.equals(a, from, to, key, 0, key.length);
        }
        final int n = unescape(a, from, to);
        return Arrays.equals(buffer, 0, n, key, 0, key.length);
    }

    private void push(final int depth, final byte container) {
        if (depth == stack.length) {
            stack = Arrays.copyOf(stack, Math.multiplyExact(stack.length, 2));
        }
        stack[depth] = container;
    }

    private void ensureBuffer(final int length) {
        // a decoded string is never longer than its escaped form
        if (buffer.length < length) {
            buffer = new byte[(int) Math.max(length, Math.min(MAX_ARRAY_SIZE, buffer.length * 2L))];
        }
    }

    private int encode(final int cp, final int at) {
        int n = at;
        if (cp < 0) {
            buffer[n++] = UNPAIRED;
        } else if (cp < 0x80) {
            buffer[n++] = (byte) cp;
        } else if (cp < 0x800) {
            buffer[n++] = (byte) (0xC0 | cp >>> 6);
            buffer[n++] = (byte) (0x80 | cp & 0x3F);
        } else if (cp < 0x10000) {
            buffer[n++] = (byte) (0xE0 | cp >>> 12);
            buffer[n++] = (byte) (0x80 | cp >>> 6 & 0x3F);
            buffer[n++] = (byte) (0x80 | cp & 0x3F);
        } else {
            buffer[n++] = (byte) (0xF0 | cp >>> 18);
            buffer[n++] = (byte) (0x80 | cp >>> 12 & 0x3F);
            buffer[n++] = (byte) (0x80 | cp >>> 6 & 0x3F);
            buffer[n++] = (byte) (0x80 | cp & 0x3F);
        }
        return n;
    }
}
