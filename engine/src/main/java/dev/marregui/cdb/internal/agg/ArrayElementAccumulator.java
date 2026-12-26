package dev.marregui.cdb.internal.agg;

import java.util.Arrays;
import java.util.function.Supplier;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * {@code array_elem_sum}, {@code array_elem_avg}, {@code array_elem_min} and {@code array_elem_max}: the scalar
 * aggregate of the elements at each position of a group's arrays. The result is as long as the longest array; a
 * position where every array has NULL or has ended is NULL. NULL arrays are skipped, and a group of no other is NULL.
 *
 * <p>Each group has a scalar accumulator of its own, whose groups are the positions.
 */
final class ArrayElementAccumulator implements Accumulator {

    private static final int NO_ARRAY = -1;
    // a group's own accumulator and the headers of its three arrays, padded, on a 64-bit JVM with compressed references
    private static final int NESTED_BYTES = 80;
    // the most an accumulator keeps for a position: sum of LONGs, two longs and a flag
    private static final int POSITION_BYTES = 2 * Long.BYTES + 1;

    private final Vector elements;
    // elements[i] goes to position positions[i]
    private final int[] positions = new int[Page.CAPACITY];
    private final Supplier<Accumulator> scalar;
    // the longest array of each group, NO_ARRAY for a group without one
    private int[] lengths = noArrays(16);
    // what the accumulators in perGroup take
    private long nestedBytes;
    // the part of nestedBytes the caller knows of, from the last heapBytes
    private long countedBytes;
    private Accumulator[] perGroup = new Accumulator[16];

    /** Over arrays of {@code type}; {@code scalar} creates the aggregate of its elements. */
    ArrayElementAccumulator(final CdbType type, final Supplier<Accumulator> scalar) {
        this.elements = Vector.of(Signatures.elementOf(type), Page.CAPACITY);
        this.scalar = scalar;
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        final int length = value.arrayLength(row);
        if (length < 0) {
            return;
        }
        final Accumulator nested = nested(group, length);
        for (int from = 0; from < length; from += Page.CAPACITY) {
            final int n = Math.min(Page.CAPACITY, length - from);
            for (int i = 0; i < n; i++) {
                positions[i] = from + i;
            }
            if (elements.type == CdbType.DOUBLE) {
                for (int i = 0; i < n; i++) {
                    elements.setDouble(i, value.arrayDouble(row, from + i));
                }
            } else {
                for (int i = 0; i < n; i++) {
                    elements.setLong(i, value.arrayLong(row, from + i));
                }
            }
            nested.addAll(positions, elements, n);
        }
    }

    @Override
    public void addAll(final int[] groups, final Vector value, final int size) {
        for (int i = 0; i < size; i++) {
            add(groups[i], value, i);
        }
    }

    @Override
    public void ensure(final int groups) {
        if (groups > lengths.length) {
            final int old = lengths.length;
            final int capacity = Values.grownCapacity(old, groups);
            lengths = Arrays.copyOf(lengths, capacity);
            Arrays.fill(lengths, old, capacity, NO_ARRAY);
            perGroup = Arrays.copyOf(perGroup, capacity);
        }
    }

    @Override
    public long heapBytes() {
        countedBytes = nestedBytes;
        return nestedBytes + (long) (Integer.BYTES + Values.REFERENCE_BYTES) * lengths.length;
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        final ArrayElementAccumulator other = (ArrayElementAccumulator) from;
        final int length = other.lengths[fromGroup];
        if (length < 0) {
            return;
        }
        final Accumulator nested = nested(group, length);
        for (int k = 0; k < length; k++) {
            nested.merge(k, other.perGroup[fromGroup], k);
        }
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        final int length = lengths[group];
        if (length < 0) {
            out.setNull(row);
            return;
        }
        final Vector element = Vector.of(Signatures.elementOf(out.type), 1);
        out.startArray(row);
        for (int k = 0; k < length; k++) {
            perGroup[group].write(k, element, 0);
            if (element.type == CdbType.DOUBLE) {
                out.appendDouble(row, element.getDouble(0));
            } else {
                out.appendLong(row, element.getLong(0));
            }
        }
    }

    private static int[] noArrays(final int size) {
        final int[] a = new int[size];
        Arrays.fill(a, NO_ARRAY);
        return a;
    }

    /** The accumulator of {@code group}'s positions, with room for {@code length} of them. */
    private Accumulator nested(final int group, final int length) {
        Accumulator nested = perGroup[group];
        if (nested == null) {
            nested = scalar.get();
            perGroup[group] = nested;
            nestedBytes += NESTED_BYTES + nested.heapBytes();
        }
        if (length > lengths[group]) {
            // asked before the positions are made, beside what was made since the caller last counted: the arrays of
            // one page may outgrow the heap
            QueryMemory.current().require(nestedBytes - countedBytes + (long) POSITION_BYTES * length);
            final long before = nested.heapBytes();
            nested.ensure(length);
            nestedBytes += nested.heapBytes() - before;
            lengths[group] = length;
        }
        return nested;
    }
}
