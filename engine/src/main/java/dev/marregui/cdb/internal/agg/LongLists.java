package dev.marregui.cdb.internal.agg;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The LONG values of each group of a percentile, in no order: a list a group, and the lists of {@link #SHARED_VALUES}
 * values or more that a merge took from another accumulator as they are, joined only when the group's values are read.
 */
final class LongLists {

    /**
     * A merge keeps a list of this many values by reference and copies a shorter one: each kept list costs a reference
     * and its unused room, and a frame gives a group of few rows a list of a few values. A sizing hint, not measured.
     */
    static final int SHARED_VALUES = 512;

    // the bytes of every list held
    private long listBytes;
    // per group, the lists taken from others and their sizes; null for none
    private List<Part>[] parts = parts(16);
    // per group, the values of all its lists
    private int[] sizes = new int[16];
    // per group, the values of its own list
    private int[] used = new int[16];
    private long[][] values = new long[16][];

    void add(final int group, final long v) {
        room(group, 1)[used[group]++] = v;
        sizes[group]++;
    }

    /** Counts the values the caller wrote to {@link #room} up to {@code end}. */
    void added(final int group, final int end) {
        sizes[group] += end - used[group];
        used[group] = end;
    }

    void ensure(final int groups) {
        if (groups > sizes.length) {
            final int capacity = Values.grownCapacity(sizes.length, groups);
            sizes = Arrays.copyOf(sizes, capacity);
            used = Arrays.copyOf(used, capacity);
            values = Arrays.copyOf(values, capacity);
            parts = Arrays.copyOf(parts, capacity);
        }
    }

    /** Lets go of the group's values, not its {@link #size}; {@link #recount} then counts the bytes of all groups. */
    void free(final int group) {
        values[group] = null;
        parts[group] = null;
    }

    long heapBytes() {
        return listBytes + (2L * Integer.BYTES + 2L * Values.REFERENCE_BYTES) * sizes.length;
    }

    /** The group's {@link #size} values, first in the array, which the caller may reorder and must not keep. */
    long[] joined(final int group) {
        final List<Part> shared = parts[group];
        if (shared == null) {
            return values[group];
        }
        if (isOneList(group)) {
            return shared.getFirst().values;
        }
        final long[] all = new long[sizes[group]];
        int at = used[group];
        if (at > 0) {
            System.arraycopy(values[group], 0, all, 0, at);
        }
        for (final Part part : shared) {
            System.arraycopy(part.values, 0, all, at, part.size);
            at += part.size;
        }
        return all;
    }

    /** The most bytes {@link #joined} takes while {@code threads} threads each read one of the groups at a time. */
    long joinedBytes(final int groups, final int threads) {
        long most = 0L;
        long all = 0L;
        for (int g = 0; g < groups; g++) {
            if (parts[g] != null && !isOneList(g)) {
                final long bytes = Values.listBytes(sizes[g]);
                most = Math.max(most, bytes);
                all += bytes;
            }
        }
        return Math.min(most * threads, all);
    }

    /** The smallest value of a group that has one. */
    long least(final int group) {
        long least = used[group] == 0 ? Long.MAX_VALUE : Select.minLong(values[group], used[group]);
        if (parts[group] != null) {
            for (final Part part : parts[group]) {
                least = Math.min(least, Select.minLong(part.values, part.size));
            }
        }
        return least;
    }

    /**
     * Adds the values of group {@code fromGroup} of {@code from}, which must get no more values: its long lists are
     * held by both.
     */
    void merge(final int group, final LongLists from, final int fromGroup) {
        final long total = (long) sizes[group] + from.sizes[fromGroup];
        // one array holds a group's values when they are read: more than one can hold is refused
        Values.grownCapacity(0, total);
        final int n = from.used[fromGroup];
        if (n >= SHARED_VALUES) {
            share(group, new Part(from.values[fromGroup], n));
        } else if (n > 0) {
            System.arraycopy(from.values[fromGroup], 0, room(group, n), used[group], n);
            used[group] += n;
        }
        if (from.parts[fromGroup] != null) {
            for (final Part part : from.parts[fromGroup]) {
                share(group, part);
            }
        }
        sizes[group] = (int) total;
    }

    void recount() {
        listBytes = 0L;
        for (int g = 0; g < values.length; g++) {
            listBytes += values[g] == null ? 0L : Values.listBytes(values[g].length);
            if (parts[g] != null) {
                for (final Part part : parts[g]) {
                    listBytes += Values.listBytes(part.values.length);
                }
            }
        }
    }

    /** The group's own list with room for {@code extra} values past the {@link #used} ones; see {@link #added}. */
    long[] room(final int group, final int extra) {
        final long[] list = Values.room(values[group], (long) used[group] + extra);
        if (list != values[group]) {
            listBytes += Values.listBytes(list.length) - (values[group] == null ? 0L
                    : Values.listBytes(values[group].length));
            values[group] = list;
        }
        return list;
    }

    int size(final int group) {
        return sizes[group];
    }

    int used(final int group) {
        return used[group];
    }

    private static List<Part>[] parts(final int groups) {
        @SuppressWarnings("unchecked") // an array of a generic type cannot be made; only lists of parts go in
        final List<Part>[] made = (List<Part>[]) new List<?>[groups];
        return made;
    }

    // whether the values of a group with parts all lie in one of them, which then needs no joining
    private boolean isOneList(final int group) {
        return used[group] == 0 && parts[group].size() == 1;
    }

    private void share(final int group, final Part part) {
        if (parts[group] == null) {
            parts[group] = new ArrayList<>();
        }
        parts[group].add(part);
        listBytes += Values.listBytes(part.values.length);
    }

    /** The first {@code size} values of a list another accumulator filled. */
    private record Part(long[] values, int size) {
    }
}
