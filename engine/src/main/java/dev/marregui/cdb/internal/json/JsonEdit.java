package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import dev.marregui.cdb.CdbException;

/**
 * Sets or removes the value one path names in a JSON text, and keeps the spelling of everything else but the
 * whitespace between the edited container's own children. Where an object repeats the name, one member is left after a
 * set and none after a removal. The result is in {@link #bytes()} until the next edit. Not thread-safe.
 */
public final class JsonEdit {

    // the JVM refuses an array of the last few lengths of an int
    private static final int MAX_BYTES = Integer.MAX_VALUE - 8;

    private final JsonChildren children = new JsonChildren();
    private final Json json = new Json();
    // containers[s]: the path of the container step s names a child of
    private final JsonPath[] containers;
    private final JsonPath path;
    private final String text;
    private byte[] out = new byte[256];
    private int length;

    /** {@code path} as {@code json_extract} reads one. */
    public JsonEdit(final String path) {
        this.path = JsonPath.parse(path);
        containers = new JsonPath[this.path.steps()];
        for (int s = 0; s < containers.length; s++) {
            containers[s] = this.path.prefix(s);
        }
        text = path;
    }

    /**
     * Puts the JSON value {@code value} at the path in the valid JSON text {@code a[from, to)}: in place of the value
     * there, as a new last member of its object, or as the element after its array's last. Objects the path names and
     * the text lacks are made around it; an array, or a container where the text holds another kind of value, is not.
     */
    public void set(final byte[] a, final int from, final int to, final byte[] value) {
        length = 0;
        if (path.steps() == 0) {
            append(value, 0, value.length);
            return;
        }
        // the step to set: the last, or the first one whose container is there
        int step = path.steps() - 1;
        long span = json.find(a, from, to, containers[step]);
        while (span == Json.ABSENT) {
            if (path.isIndex(step) || path.isIndex(step - 1)) {
                throw new CdbException("cannot set a value where its array " + (path.isIndex(step) ? "" : "element ")
                        + "is missing [path=" + text + ']', -1);
            }
            step--;
            span = json.find(a, from, to, containers[step]);
        }
        if (!open(a, span, step)) {
            throw new CdbException("cannot set a value in a container of another kind [path=" + text + ']', -1);
        }
        append(a, from, Json.start(span) + 1);
        boolean set = false;
        int kept = 0;
        for (int i = 0; children.next(); i++) {
            final boolean match = matches(i, step);
            if (match && set) {
                continue;
            }
            separate(kept++);
            if (match) {
                if (children.isObject()) {
                    append(a, children.keyStart() - 1, children.start());
                }
                append(value, 0, value.length);
                set = true;
            } else {
                appendChild(a);
            }
        }
        if (!set) {
            if (!children.isObject() && path.index(step) != kept) {
                throw new CdbException("cannot set an element past the end of its array [path=" + text + ", length="
                        + kept + ']', -1);
            }
            separate(kept);
            if (children.isObject()) {
                appendName(step);
            }
            final int made = path.steps() - 1 - step;
            for (int s = step + 1; s < path.steps(); s++) {
                append((byte) '{');
                appendName(s);
            }
            append(value, 0, value.length);
            for (int s = 0; s < made; s++) {
                append((byte) '}');
            }
        }
        append(a, Json.end(span) - 1, to);
    }

    /** Takes the value at the path out of the valid JSON text {@code a[from, to)}, unchanged when there is none. */
    public void remove(final byte[] a, final int from, final int to) {
        if (path.steps() == 0) {
            throw new CdbException("cannot remove a whole document [path=" + text + ']', -1);
        }
        length = 0;
        final int last = path.steps() - 1;
        final long span = json.find(a, from, to, containers[last]);
        if (span == Json.ABSENT || !open(a, span, last)) {
            append(a, from, to);
            return;
        }
        append(a, from, Json.start(span) + 1);
        int kept = 0;
        for (int i = 0; children.next(); i++) {
            if (!matches(i, last)) {
                separate(kept++);
                appendChild(a);
            }
        }
        append(a, Json.end(span) - 1, to);
    }

    /** The last edit's text, in the first {@link #length()} bytes. */
    public byte[] bytes() {
        return out;
    }

    public int length() {
        return length;
    }

    // opens the walk over the container at span; false when the path's step cannot name a child of it
    private boolean open(final byte[] a, final long span, final int step) {
        return children.open(a, Json.start(span), Json.end(span))
                && children.isObject() != path.isIndex(step);
    }

    private boolean matches(final int position, final int step) {
        if (!children.isObject()) {
            return path.index(step) == position;
        }
        return children.isNamed(path.key(step));
    }

    private void appendChild(final byte[] a) {
        append(a, children.isObject() ? children.keyStart() - 1 : children.start(), children.end());
    }

    private void separate(final int kept) {
        if (kept > 0) {
            append((byte) ',');
        }
    }

    private void appendName(final int step) {
        final StringBuilder name = new StringBuilder();
        Json.appendQuoted(name, new String(path.key(step), StandardCharsets.UTF_8));
        final byte[] quoted = name.append(':').toString().getBytes(StandardCharsets.UTF_8);
        append(quoted, 0, quoted.length);
    }

    private void append(final byte b) {
        ensure(1);
        out[length++] = b;
    }

    private void append(final byte[] a, final int from, final int to) {
        ensure(to - from);
        System.arraycopy(a, from, out, length, to - from);
        length += to - from;
    }

    private void ensure(final int more) {
        final long needed = (long) length + more;
        if (needed > out.length) {
            out = Arrays.copyOf(out, grow(out.length, needed));
        }
    }

    // the length a value of capacity bytes grows to so that it holds needed; refused past the largest array
    static int grow(final int capacity, final long needed) {
        if (needed > MAX_BYTES) {
            throw new CdbException("refuse a JSON value over the largest array [bytes=" + needed + ", limit="
                    + MAX_BYTES + ']', -1);
        }
        return (int) Math.min(MAX_BYTES, Math.max(2L * capacity, needed));
    }
}
