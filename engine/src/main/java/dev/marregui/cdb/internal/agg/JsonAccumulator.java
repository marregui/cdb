package dev.marregui.cdb.internal.agg;

import java.util.Arrays;

import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * {@code json_array_agg}: a group's values as one JSON array, in input order, a SQL NULL as JSON {@code null}; and
 * {@code json_object_agg}: a group's members, each the text {@code json_member} gives, as one JSON object. NULL over
 * no rows. It holds every group's text until the group is written, and asks the query's memory for a text's room
 * before it makes it, as the texts of one page may outgrow the heap before the caller counts them.
 */
final class JsonAccumulator implements Accumulator {

    // a StringBuilder and the header of its array, padded, on a 64-bit JVM with compressed references
    private static final int CONTAINER_BYTES = 40;
    private static final int INITIAL_CHARS = 16;
    private static final char LATIN1_MAX = '\u00FF';

    private final boolean object;
    // per group: the container without its closing bracket, null before its first value
    private StringBuilder[] containers = new StringBuilder[16];
    // per group: whether its container holds a character past Latin-1, and so two bytes for each of its characters
    private boolean[] wide = new boolean[16];
    // what the containers take
    private long containerBytes;
    // the part of containerBytes the caller knows of, from the last heapBytes
    private long countedBytes;
    // the array value being added
    private final StringBuilder element = new StringBuilder();

    /** Gathers members into an object when {@code object}, else values into an array. */
    JsonAccumulator(final boolean object) {
        this.object = object;
    }

    @Override
    public void ensure(final int groups) {
        if (groups > containers.length) {
            final int capacity = Values.grownCapacity(containers.length, groups);
            require((long) (Values.REFERENCE_BYTES + 1) * capacity);
            containers = Arrays.copyOf(containers, capacity);
            wide = Arrays.copyOf(wide, capacity);
        }
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        if (object) {
            final String member = String.valueOf(value.textAt(row));
            append(group, member, 0, member.length(), isWide(member));
        } else {
            element.setLength(0);
            Functions.appendJson(element, value, row);
            append(group, element, 0, element.length(), isWide(element));
        }
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            add(groups[i], value, i);
        }
    }

    @Override
    public long heapBytes() {
        countedBytes = containerBytes;
        return containerBytes + (long) Character.BYTES * element.capacity()
                + (long) (Values.REFERENCE_BYTES + 1) * containers.length;
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        final JsonAccumulator other = (JsonAccumulator) from;
        final StringBuilder later = other.containers[fromGroup];
        if (later != null) {
            append(group, later, 1, later.length(), other.wide[fromGroup]);
        }
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        final StringBuilder container = containers[group];
        if (container == null) {
            out.setNull(row);
        } else {
            out.setText(row, container + (object ? "}" : "]"));
        }
    }

    // text[from, to), with a character past Latin-1 when textWide, after the group's values, a bracket or a comma
    // before it
    private void append(
            final int group,
            final CharSequence text,
            final int from,
            final int to,
            final boolean textWide
    ) {
        StringBuilder container = containers[group];
        final int length = container == null ? 0 : container.length();
        final int capacity = container == null ? 0 : container.capacity();
        final long needed = (long) length + 1 + to - from;
        final boolean widens = textWide && !wide[group];
        if (container == null || needed > capacity || widens) {
            final int grown = needed > capacity
                    ? Math.max(INITIAL_CHARS, Values.grownCapacity(capacity, needed)) : capacity;
            final long before = container == null ? 0L : bytes(capacity, wide[group]);
            // the old array is there until the new one is written, and a builder widens only after it has grown
            require(bytes(grown, wide[group]) + (widens ? bytes(grown, true) : 0L));
            wide[group] |= textWide;
            if (container == null) {
                container = new StringBuilder(grown);
                containers[group] = container;
            } else {
                container.ensureCapacity(grown);
            }
            containerBytes += bytes(container.capacity(), wide[group]) - before;
        }
        container.append(length > 0 ? ',' : object ? '{' : '[').append(text, from, to);
    }

    private static long bytes(final int capacity, final boolean isWide) {
        final long chars = isWide ? (long) Character.BYTES * capacity : capacity;
        // an array ends on a multiple of 8
        return CONTAINER_BYTES + (chars + 7L & -8L);
    }

    private static boolean isWide(final CharSequence text) {
        for (int i = 0, n = text.length(); i < n; i++) {
            if (text.charAt(i) > LATIN1_MAX) {
                return true;
            }
        }
        return false;
    }

    // refuses the query when it could not hold bytes more, beside what was made since the caller last counted
    private void require(final long bytes) {
        QueryMemory.current().require(containerBytes - countedBytes + bytes);
    }
}
