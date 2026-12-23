package dev.marregui.cdb.internal.json;

import java.util.Arrays;

/**
 * Walks the direct children of one JSON array or object in place: {@link #open} the container, then {@link #next} until
 * it is false, reading each child's span. The text must be valid JSON. One instance per thread; a walk inside a walk
 * takes an instance of its own.
 */
public final class JsonChildren {

    private final Json json = new Json();
    private int at;
    private byte[] bytes;
    private int end;
    private int keyEnd;
    private int keyStart;
    private boolean object;
    private int start;
    private int to;

    /** Positions the walk before the first child of the value at {@code from}; false when it is a scalar. */
    public boolean open(final byte[] text, final int from, final int limit) {
        bytes = text;
        to = limit;
        final int p = Json.whitespace(text, from, limit);
        object = text[p] == '{';
        if (!object && text[p] != '[') {
            return false;
        }
        at = Json.whitespace(text, p + 1, limit);
        return true;
    }

    /** Moves to the next child; false after the last. */
    public boolean next() {
        if (bytes[at] == '}' || bytes[at] == ']') {
            return false;
        }
        if (object) {
            keyStart = at + 1;
            final int keyClose = json.value(bytes, at, to);
            keyEnd = keyClose - 1;
            at = Json.whitespace(bytes, Json.whitespace(bytes, keyClose, to) + 1, to);
        }
        start = at;
        end = json.value(bytes, at, to);
        at = Json.whitespace(bytes, end, to);
        if (bytes[at] == ',') {
            at = Json.whitespace(bytes, at + 1, to);
        }
        return true;
    }

    /** True when the open container is an object, whose children have keys. */
    public boolean isObject() {
        return object;
    }

    /** True when the child's name, decoded, is the UTF-8 {@code name}. */
    public boolean isNamed(final byte[] name) {
        final int length = json.unescape(bytes, keyStart, keyEnd);
        return length == Json.RAW ? Arrays.equals(bytes, keyStart, keyEnd, name, 0, name.length)
                : Arrays.equals(json.buffer(), 0, length, name, 0, name.length);
    }

    /** The first byte of the child's value. */
    public int start() {
        return start;
    }

    /** The offset past the last byte of the child's value. */
    public int end() {
        return end;
    }

    /** The first byte of the child's name inside its quotes, escapes as written. */
    public int keyStart() {
        return keyStart;
    }

    /** The offset of the child's name's closing quote. */
    public int keyEnd() {
        return keyEnd;
    }
}
