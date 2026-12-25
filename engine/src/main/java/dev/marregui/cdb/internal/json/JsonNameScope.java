package dev.marregui.cdb.internal.json;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Reusable decoded member names for the objects open during a strict JSON scan. */
final class JsonNameScope {

    private static final String DUPLICATE_KEY = "duplicate key";
    private static final int INITIAL = 16;
    private int count;
    private int end;
    private Name[] entries = new Name[INITIAL];
    private JsonSchemaErrors errors;
    private int[] first = new int[INITIAL];
    private int[] index = new int[INITIAL];
    private byte[] names = new byte[INITIAL];
    private int[] start = new int[INITIAL];
    private String violation;

    /** With {@code found}, every repeated name goes there and the scan goes on; without, the first one ends it. */
    void reset(final JsonSchemaErrors found) {
        count = 0;
        end = 0;
        errors = found;
        violation = null;
    }

    void open(final int depth, final boolean object) {
        if (depth == first.length) {
            final int size = grow(first.length, depth + 1);
            first = Arrays.copyOf(first, size);
            start = Arrays.copyOf(start, size);
            index = Arrays.copyOf(index, size);
        }
        first[depth] = count;
        start[depth] = end;
        index[depth] = object ? -1 : 0;
    }

    void nextElement(final int depth) {
        index[depth]++;
    }

    void key(final Json json, final byte[] bytes, final int from, final int to) {
        final int decoded = json.unescape(bytes, from, to);
        final byte[] source = decoded == Json.RAW ? bytes : json.buffer();
        final int offset = decoded == Json.RAW ? from : 0;
        final int length = decoded == Json.RAW ? to - from : decoded;
        final int limit = Math.addExact(end, length);
        if (limit > names.length) {
            names = Arrays.copyOf(names, grow(names.length, limit));
        }
        if (count == entries.length) {
            entries = Arrays.copyOf(entries, grow(entries.length, count + 1));
        }
        if (entries[count] == null) {
            entries[count] = new Name();
        }
        final Name name = entries[count++];
        name.from = end;
        name.to = limit;
        System.arraycopy(source, offset, names, end, length);
        end = limit;
    }

    boolean close(final int depth) {
        final int from = first[depth];
        if (index[depth] < 0 && count - from > 1) {
            Arrays.sort(entries, from, count);
            for (int i = from + 1; i < count; i++) {
                if (entries[i - 1].compareTo(entries[i]) == 0) {
                    if (errors == null) {
                        violation = duplicatePath(depth, entries[i]) + ": " + DUPLICATE_KEY;
                        return false;
                    }
                    // a name written three times is one broken rule
                    if (!errors.isFull() && (i == from + 1 || entries[i - 2].compareTo(entries[i]) != 0)) {
                        errors.add(duplicatePath(depth, entries[i]), DUPLICATE_KEY);
                    }
                }
            }
        }
        count = from;
        end = start[depth];
        return true;
    }

    String violation() {
        return violation;
    }

    // the length an array of length elements grows to so that it holds needed
    static int grow(final int length, final int needed) {
        // the JVM refuses an array of the last few lengths of an int
        return (int) Math.max(needed, Math.min(Integer.MAX_VALUE - 8L, (long) length * 2));
    }

    private String duplicatePath(final int depth, final Name duplicate) {
        final StringBuilder path = new StringBuilder("$");
        for (int d = 0; d < depth; d++) {
            path.append('/');
            if (index[d] < 0) {
                path.append(entries[first[d + 1] - 1].pointerStep());
            } else {
                path.append(index[d]);
            }
        }
        return path.append('/').append(duplicate.pointerStep()).toString();
    }

    private final class Name implements Comparable<Name> {

        private int from;
        private int to;

        @Override
        public int compareTo(final Name other) {
            return Arrays.compareUnsigned(names, from, to, names, other.from, other.to);
        }

        private String pointerStep() {
            return JsonSchema.pointerStep(new String(names, from, to - from, StandardCharsets.UTF_8));
        }
    }
}
