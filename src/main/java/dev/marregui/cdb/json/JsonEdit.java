package dev.marregui.cdb.json;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import dev.marregui.cdb.CdbException;

/**
 * Sets or removes the value one path names in a JSON text, and keeps the spelling of everything else but the
 * whitespace between the edited container's own children. Where an object repeats the name, one member is left after a
 * set and none after a removal. The result is in {@link #bytes()} until the next edit. Not thread-safe.
 */
public final class JsonEdit {

    private final JsonChildren children = new JsonChildren();
    private final Json json = new Json();
    private final JsonPath parent;
    private final JsonPath path;
    private final String text;
    private byte[] out = new byte[256];
    private int length;

    /** {@code path} as {@code json_extract} reads one. */
    public JsonEdit(final String path) {
        this.path = JsonPath.parse(path);
        parent = this.path.parent();
        text = path;
    }

    /**
     * Puts the JSON value {@code value} at the path in the valid JSON text {@code a[from, to)}: in place of the value
     * there, as a new last member of its object, or as the element after its array's last. The container must exist.
     */
    public void set(final byte[] a, final int from, final int to, final byte[] value) {
        length = 0;
        if (path.steps() == 0) {
            append(value, 0, value.length);
            return;
        }
        final long span = json.find(a, from, to, parent);
        if (span == Json.ABSENT) {
            throw new CdbException("cannot set a value where its container is missing [path=" + text + ']', -1);
        }
        final int last = path.steps() - 1;
        if (!open(a, span)) {
            throw new CdbException("cannot set a value in a container of another kind [path=" + text + ']', -1);
        }
        append(a, from, Json.start(span) + 1);
        boolean set = false;
        int kept = 0;
        for (int i = 0; children.next(); i++) {
            final boolean match = matches(i);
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
            if (!children.isObject() && path.index(last) != kept) {
                throw new CdbException("cannot set an element past the end of its array [path=" + text + ", length="
                        + kept + ']', -1);
            }
            separate(kept);
            if (children.isObject()) {
                final StringBuilder name = new StringBuilder();
                Json.appendQuoted(name, new String(path.key(last), StandardCharsets.UTF_8));
                final byte[] quoted = name.append(':').toString().getBytes(StandardCharsets.UTF_8);
                append(quoted, 0, quoted.length);
            }
            append(value, 0, value.length);
        }
        append(a, Json.end(span) - 1, to);
    }

    /** Takes the value at the path out of the valid JSON text {@code a[from, to)}, unchanged when there is none. */
    public void remove(final byte[] a, final int from, final int to) {
        if (path.steps() == 0) {
            throw new CdbException("cannot remove a whole document [path=" + text + ']', -1);
        }
        length = 0;
        final long span = json.find(a, from, to, parent);
        if (span == Json.ABSENT || !open(a, span)) {
            append(a, from, to);
            return;
        }
        append(a, from, Json.start(span) + 1);
        int kept = 0;
        for (int i = 0; children.next(); i++) {
            if (!matches(i)) {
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

    // opens the walk over the container at span; false when the path's last step cannot name a child of it
    private boolean open(final byte[] a, final long span) {
        return children.open(a, Json.start(span), Json.end(span))
                && children.isObject() != path.isIndex(path.steps() - 1);
    }

    private boolean matches(final int position) {
        final int last = path.steps() - 1;
        if (!children.isObject()) {
            return path.index(last) == position;
        }
        return children.isNamed(path.key(last));
    }

    private void appendChild(final byte[] a) {
        append(a, children.isObject() ? children.keyStart() - 1 : children.start(), children.end());
    }

    private void separate(final int kept) {
        if (kept > 0) {
            ensure(1);
            out[length++] = ',';
        }
    }

    private void append(final byte[] a, final int from, final int to) {
        ensure(to - from);
        System.arraycopy(a, from, out, length, to - from);
        length += to - from;
    }

    private void ensure(final int more) {
        final int needed = Math.addExact(length, more);
        if (needed > out.length) {
            out = Arrays.copyOf(out, (int) Math.min(Integer.MAX_VALUE - 8L, Math.max(2L * out.length, needed)));
        }
    }
}
