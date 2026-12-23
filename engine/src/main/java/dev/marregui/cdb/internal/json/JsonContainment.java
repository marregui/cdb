package dev.marregui.cdb.internal.json;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbException;

/**
 * Whether one JSON value contains another, by PostgreSQL's rules for {@code jsonb @>}: an object contains an object
 * whose every member it has, with a value that contains the other's; an array contains an array whose every element
 * some element of it contains, in any order and however often; scalars contain their equals. At the top an array also
 * contains a scalar that is one of its elements. Of a repeated member name the last counts, as in
 * {@link JsonEquality}. Not thread-safe.
 */
public final class JsonContainment {

    // the test recurses once per level of the part; the bound the SQL parser puts on nesting, not measured here
    private static final int MAX_DEPTH = 256;

    private final JsonEquality equality = new JsonEquality();
    private final Json json = new Json();
    private final JsonValue left = new JsonValue();
    private final JsonValue right = new JsonValue();
    // per level: the walk over the part, then the walk over the whole
    private final List<JsonChildren> walks = new ArrayList<>();

    /** Whether the valid JSON text {@code a[from, to)} contains the valid JSON text {@code b[partFrom, partTo)}. */
    public boolean contains(
            final byte[] a,
            final int from,
            final int to,
            final byte[] b,
            final int partFrom,
            final int partTo
    ) {
        final int p = Json.whitespace(a, from, to);
        final int q = Json.whitespace(b, partFrom, partTo);
        if (a[p] == '[' && b[q] != '[' && b[q] != '{') {
            return anyElement(a, p, to, b, q, partTo, 0);
        }
        return within(a, p, to, b, q, partTo, 0);
    }

    private boolean within(
            final byte[] a,
            final int p,
            final int to,
            final byte[] b,
            final int q,
            final int partTo,
            final int depth
    ) {
        if (b[q] != '{' && b[q] != '[') {
            if (a[p] == '{' || a[p] == '[') {
                return false;
            }
            left.read(json, a, p, to);
            right.read(json, b, q, partTo);
            return left.compare(right, equality) == 0;
        }
        if (a[p] != b[q]) {
            return false;
        }
        if (depth == MAX_DEPTH) {
            throw new CdbException("cannot test containment of JSON nested so deep [limit=" + MAX_DEPTH + ']', -1);
        }
        final JsonChildren part = walk(2 * depth);
        part.open(b, q, partTo);
        while (part.next()) {
            if (part.isObject()) {
                final byte[] name = name(b, part);
                if (lastMember(b, q, partTo, name, depth) != part.start()) {
                    continue;
                }
                final int member = lastMember(a, p, to, name, depth);
                if (member < 0 || !within(a, member, to, b, part.start(), part.end(), depth + 1)) {
                    return false;
                }
            } else if (!anyElement(a, p, to, b, part.start(), part.end(), depth)) {
                return false;
            }
        }
        return true;
    }

    private boolean anyElement(
            final byte[] a,
            final int p,
            final int to,
            final byte[] b,
            final int q,
            final int partTo,
            final int depth
    ) {
        final JsonChildren whole = walk(2 * depth + 1);
        whole.open(a, p, to);
        while (whole.next()) {
            if (within(a, whole.start(), whole.end(), b, q, partTo, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    /** The value of the last member called {@code name} of the object {@code a[p]}, -1 when there is none. */
    private int lastMember(final byte[] a, final int p, final int to, final byte[] name, final int depth) {
        final JsonChildren members = walk(2 * depth + 1);
        members.open(a, p, to);
        int found = -1;
        while (members.next()) {
            if (members.isNamed(name)) {
                found = members.start();
            }
        }
        return found;
    }

    private JsonChildren walk(final int index) {
        while (walks.size() <= index) {
            walks.add(new JsonChildren());
        }
        return walks.get(index);
    }

    private byte[] name(final byte[] b, final JsonChildren member) {
        final int n = json.unescape(b, member.keyStart(), member.keyEnd());
        return n == Json.RAW ? Arrays.copyOfRange(b, member.keyStart(), member.keyEnd())
                : Arrays.copyOf(json.buffer(), n);
    }
}
