package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import dev.marregui.cdb.CdbException;

/**
 * Builds a new object from the values of a JSON object: each mapping, in order, copies the value its {@code from} path
 * names to the member its {@code to} path names, making the objects on the way. A {@code from} the document lacks
 * writes nothing, JSON {@code null} is copied as such, and a later mapping to the same member replaces the value in
 * its place. A {@code to} below a member that already holds a value other than an object fails; below an object a
 * mapping copied, it adds to that object, keeping its members as written, a repeated name included. The members are
 * held as a tree and the result written once: each mapping reads its source from the document's start, so a projection
 * costs time in proportion to its mappings times the document, plus its result. At most {@value #MAX_MAPPINGS}
 * mappings, destinations at most {@value #MAX_DEPTH} steps deep, and a result of at most {@value #MAX_RESULT_BYTES}
 * bytes; each bound refused naming it. The result is in {@link #bytes()} until the next projection. Not
 * thread-safe.
 */
public final class JsonProjection {

    /**
     * Not measured: a mapping set names a document's fields, tens in practice; the bound caps a row's cost at this
     * many reads of its document.
     */
    public static final int MAX_MAPPINGS = 1_024;
    /** The result is written by recursion, one level a step; the bound the SQL parser puts on nesting. */
    public static final int MAX_DEPTH = 256;
    /** The largest body the HTTP server takes, so a result can be written back as it was read. */
    public static final int MAX_RESULT_BYTES = 16 << 20;
    private static final byte[] FROM = {'f', 'r', 'o', 'm'};
    private static final byte[] NULL = {'n', 'u', 'l', 'l'};
    private static final byte[] TO = {'t', 'o'};

    private final JsonChildren elements = new JsonChildren();
    private final JsonChildren expanded = new JsonChildren();
    private final Json json = new Json();
    private final List<Mapping> mappings = new ArrayList<>();
    private final JsonChildren members = new JsonChildren();
    // the text the mappings were last read from; null when they were not read from a text
    private byte[] mapped;
    private byte[] out = new byte[256];
    private int length;

    /** Adds a mapping after the others; an error naming the path when either breaks its grammar. */
    public void add(final String from, final String to) {
        final JsonPath target = JsonPath.parse(to);
        if (target.steps() == 0) {
            throw new CdbException("cannot project to the whole document [path=" + to + ']', -1);
        }
        if (target.steps() > MAX_DEPTH) {
            throw new CdbException("refuse projection path over the depth limit [path=" + to + ", steps="
                    + target.steps() + ", limit=" + MAX_DEPTH + ']', -1);
        }
        if (mappings.size() == MAX_MAPPINGS) {
            throw new CdbException("refuse projection mappings over the limit [limit=" + MAX_MAPPINGS + ']', -1);
        }
        final String[] names = new String[target.steps()];
        final byte[][] quoted = new byte[target.steps()][];
        for (int s = 0; s < names.length; s++) {
            if (target.isIndex(s)) {
                throw new CdbException("cannot project to an array element [path=" + to + ']', -1);
            }
            names[s] = new String(target.key(s), StandardCharsets.UTF_8);
            final StringBuilder name = new StringBuilder();
            Json.appendQuoted(name, names[s]);
            quoted[s] = name.append(':').toString().getBytes(StandardCharsets.UTF_8);
        }
        mappings.add(new Mapping(JsonPath.parse(from), names, quoted, to));
        mapped = null;
    }

    /**
     * Replaces the mappings with those of the JSON text {@code a[from, to)}: an array of objects, each with exactly a
     * {@code from} and a {@code to} member whose values are strings; false, the mappings unchanged, when the text is
     * JSON {@code null}. The same text as the last call's is not read again, so rows joined to one mapping row read it
     * once.
     */
    public boolean map(final byte[] a, final int from, final int to) {
        if (mapped != null && Arrays.equals(mapped, 0, mapped.length, a, from, to)) {
            return true;
        }
        if (json.invalidAt(a, from, to) == Json.VALID && isNull(a, from, to)) {
            return false;
        }
        mapped = null;
        mappings.clear();
        if (json.invalidAt(a, from, to) != Json.VALID || !elements.open(a, from, to) || elements.isObject()) {
            throw new CdbException("refuse projection mappings that are not a JSON array [mappings="
                    + new String(a, from, to - from, StandardCharsets.UTF_8).strip() + ']', -1);
        }
        for (int i = 0; elements.next(); i++) {
            String source = null;
            String target = null;
            boolean valid = members.open(a, elements.start(), elements.end()) && members.isObject();
            while (valid && members.next()) {
                final boolean string = Json.isString(a, members.start());
                if (members.isNamed(FROM) && source == null && string) {
                    source = text(a, members.start(), members.end());
                } else if (members.isNamed(TO) && target == null && string) {
                    target = text(a, members.start(), members.end());
                } else {
                    valid = false;
                }
            }
            if (!valid || source == null || target == null) {
                throw new CdbException("refuse invalid projection mapping [element=" + i + ", mapping="
                        + new String(a, elements.start(), elements.end() - elements.start(), StandardCharsets.UTF_8)
                        + ']', -1);
            }
            add(source, target);
        }
        mapped = Arrays.copyOfRange(a, from, to);
        return true;
    }

    /**
     * Projects the valid JSON text {@code a[from, to)} through the mappings into {@link #bytes()}; false, with nothing
     * written, when it is not an object.
     */
    public boolean project(final byte[] a, final int from, final int to) {
        if (a[Json.whitespace(a, from, to)] != '{') {
            return false;
        }
        final Members root = new Members();
        for (int m = 0, n = mappings.size(); m < n; m++) {
            final Mapping mapping = mappings.get(m);
            final long span = json.find(a, from, to, mapping.from);
            if (span == Json.ABSENT) {
                continue;
            }
            Members object = root;
            final int last = mapping.names.length - 1;
            for (int s = 0; s < last; s++) {
                object = inside(object, mapping, s);
            }
            final Member value = new Member(mapping.quoted[last], m);
            value.text = a;
            value.start = Json.start(span);
            value.end = Json.end(span);
            object.put(mapping.names[last], value);
        }
        length = 0;
        write(root);
        return true;
    }

    /** The last projection's text, in the first {@link #length()} bytes. */
    public byte[] bytes() {
        return out;
    }

    public int length() {
        return length;
    }

    // the members of the object at step s of mapping's destination in object: made when absent, read from a copied
    // object when one is there, and an error naming the mapping that wrote any other value there
    private Members inside(final Members object, final Mapping mapping, final int s) {
        final Member member = object.get(mapping.names[s]);
        if (member == null) {
            final Member made = new Member(mapping.quoted[s], -1);
            made.members = new Members();
            object.put(mapping.names[s], made);
            return made.members;
        }
        if (member.members != null) {
            return member.members;
        }
        if (member.text[member.start] != '{') {
            throw new CdbException("cannot project below a value [path=" + mapping.text + ", under="
                    + mappings.get(member.owner).text + ']', -1);
        }
        // an object a mapping copied: its members, in place, so the mapping adds to them
        final Members copied = new Members();
        expanded.open(member.text, member.start, member.end);
        while (expanded.next()) {
            final int keyStart = expanded.keyStart();
            final int keyEnd = expanded.keyEnd();
            // the name as the document writes it, quotes and escapes included, then the colon
            final byte[] name = Arrays.copyOfRange(member.text, keyStart - 1, keyEnd + 2);
            name[name.length - 1] = ':';
            final Member child = new Member(name, member.owner);
            child.text = member.text;
            child.start = expanded.start();
            child.end = expanded.end();
            final String key = text(member.text, keyStart - 1, keyEnd + 1);
            // a repeated name is kept as written; a path finds the first, as in the document
            copied.add(key, child);
        }
        member.members = copied;
        member.text = null;
        return copied;
    }

    private void write(final Members object) {
        append((byte) '{');
        boolean first = true;
        for (final Member member : object.order) {
            if (!first) {
                append((byte) ',');
            }
            first = false;
            append(member.name, 0, member.name.length);
            if (member.members != null) {
                write(member.members);
            } else {
                append(member.text, member.start, member.end);
            }
        }
        append((byte) '}');
    }

    private boolean isNull(final byte[] a, final int from, final int to) {
        final int start = Json.whitespace(a, from, to);
        return to - start >= NULL.length && Arrays.equals(a, start, start + NULL.length, NULL, 0, NULL.length)
                && Json.whitespace(a, start + NULL.length, to) == to;
    }

    // the decoded text of the JSON string a[start, end), quotes included
    private String text(final byte[] a, final int start, final int end) {
        final int n = json.unescape(a, start + 1, end - 1);
        return n == Json.RAW ? new String(a, start + 1, end - start - 2, StandardCharsets.UTF_8)
                : new String(json.buffer(), 0, n, StandardCharsets.UTF_8);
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
        if (needed > MAX_RESULT_BYTES) {
            throw new CdbException("refuse projection result over the limit [bytes=" + needed + ", limit="
                    + MAX_RESULT_BYTES + ']', -1);
        }
        if (needed > out.length) {
            out = Arrays.copyOf(out, (int) Math.min(MAX_RESULT_BYTES, Math.max(2L * out.length, needed)));
        }
    }

    // one mapping: its source path, its destination's member names, each quoted with its colon, and its text
    private record Mapping(JsonPath from, String[] names, byte[][] quoted, String text) {
    }

    // a member of the result: its quoted name with its colon, and either the members of an object made here or the
    // span of a value copied from a document; owner, the mapping that copied the value, -1 for an object made here
    private static final class Member {

        private final byte[] name;
        private final int owner;
        private Members members;
        private byte[] text;
        private int start;
        private int end;

        private Member(final byte[] name, final int owner) {
            this.name = name;
            this.owner = owner;
        }
    }

    // an object's members in written order; a name finds its first member, so a repeated name stays out of reach
    private static final class Members {

        // each name's first member's position in order
        private final Map<String, Integer> first = new HashMap<>();
        private final List<Member> order = new ArrayList<>();

        // the first member named name, null when none is
        private Member get(final String name) {
            final Integer i = first.get(name);
            return i == null ? null : order.get(i);
        }

        // member after the others; a repeated name is kept, the first stays the one a path finds
        private void add(final String name, final Member member) {
            first.putIfAbsent(name, order.size());
            order.add(member);
        }

        // member in the place of the first named name, or after the others when none is
        private void put(final String name, final Member member) {
            final Integer i = first.get(name);
            if (i == null) {
                add(name, member);
            } else {
                order.set(i, member);
            }
        }
    }
}
