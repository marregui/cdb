package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Byte positions in one JSON value. A caller validates the whole value before walking its members or elements.
 */
final class JsonInput {

    private final Json scanner;
    private byte[] bytes;

    JsonInput(final Json scanner) {
        this.scanner = scanner;
    }

    JsonInput of(final byte[] bytes) {
        this.bytes = bytes;
        return this;
    }

    void clear() {
        bytes = null;
    }

    int start(final int from, final int to) {
        return Json.whitespace(bytes, from, to);
    }

    int end(final int from, final int to) {
        return scanner.value(bytes, from, to);
    }

    byte byteAt(final int position) {
        return bytes[position];
    }

    int decode(final int from, final int to) {
        return scanner.unescape(bytes, from + 1, to - 1);
    }

    byte[] decodedBytes(final int length) {
        return length == Json.RAW ? bytes : scanner.buffer();
    }

    byte[] copyString(final int from, final int to) {
        final int length = decode(from, to);
        return length == Json.RAW ? Arrays.copyOfRange(bytes, from + 1, to - 1)
                : Arrays.copyOf(scanner.buffer(), length);
    }

    int compareString(final int from, final int to, final byte[] expected) {
        final int length = decode(from, to);
        final int start = length == Json.RAW ? from + 1 : 0;
        final int end = length == Json.RAW ? to - 1 : length;
        return Arrays.compareUnsigned(decodedBytes(length), start, end, expected, 0, expected.length);
    }

    int codePoints(final int from, final int to) {
        final int length = decode(from, to);
        final byte[] decoded = decodedBytes(length);
        final int start = length == Json.RAW ? from + 1 : 0;
        final int end = length == Json.RAW ? to - 1 : length;
        int count = 0;
        for (int i = start; i < end; i++) {
            // Strict preflight validates UTF-8. Each scalar contributes one non-continuation byte.
            if ((decoded[i] & 0xc0) != 0x80) {
                count++;
            }
        }
        return count;
    }

    JsonNumber.Cursor number(final int from, final int to) {
        return scanner.numericValue(bytes, from, to);
    }

    boolean hasMember(final int from, final int to, final byte[] name) {
        return scanner.member(bytes, from, to, name) >= 0;
    }

    String text(final int from, final int to) {
        return new String(bytes, from, to - from, StandardCharsets.UTF_8);
    }

    String string(final int from, final int to) {
        final int length = decode(from, to);
        return length == Json.RAW
                ? text(from + 1, to - 1)
                : new String(scanner.buffer(), 0, length, StandardCharsets.UTF_8);
    }
}
