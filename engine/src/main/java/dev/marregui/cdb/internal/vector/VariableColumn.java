package dev.marregui.cdb.internal.vector;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;

/**
 * The variable-length values of one {@link Vector}: bytes appended to one growable array, each value a start and a
 * length into it (NULL a length of -1). What the bytes mean is the subclass's: text in {@link TextColumn}, array
 * elements in {@link ArrayColumn}. A rewritten value leaves its old bytes behind, and a copy within the column shares
 * its source's bytes; both are let go when the array is full and the live values are copied out.
 */
abstract sealed class VariableColumn permits ArrayColumn, TextColumn {

    static final int NULL_LENGTH = -1;
    // a page is allocated for its full capacity and often holds a few rows: the per-value arrays start small and grow
    // to the capacity as values are written; an index past them reads NULL
    private static final int FIRST_VALUES = 16;
    // a smaller array is made without asking the query's memory: 1 MiB, what a query holds free of its budget
    private static final long LONG_BYTES = QueryMemory.FREE_BYTES;
    private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8; // the largest array size every JVM allocates
    private static final int MIN_BYTES = 64; // sizing hint for the first allocation
    private static final byte[] NO_BYTES = {};

    byte[] bytes = NO_BYTES;
    int[] lengths;
    int[] starts;
    private final int capacity;
    // true when the operator that owns the column counts its bytes; else it is a page's, on its way through a thread
    private final boolean kept;
    private int used;

    /** {@code full}: the per-value arrays sized for every value at once, for a column that is filled. */
    VariableColumn(final int capacity, final boolean full, final boolean kept) {
        this.capacity = capacity;
        this.kept = kept;
        final int first = full ? capacity : Math.min(capacity, FIRST_VALUES);
        lengths = new int[first];
        starts = new int[first];
        Arrays.fill(lengths, NULL_LENGTH);
    }

    final int capacity() {
        return capacity;
    }

    /** Empties the column for a refill: the bytes let go, every value NULL, the arrays kept. */
    void clear() {
        used = 0;
        Arrays.fill(lengths, NULL_LENGTH);
    }

    /** Copies the bytes of value {@code from} of {@code source}, which may be this column, to index {@code to}. */
    final void copyBytes(final VariableColumn source, final int from, final int to) {
        if (source == this) {
            ensure(Math.max(from, to));
            starts[to] = starts[from];
            lengths[to] = lengths[from];
        } else if (source.isNull(from)) {
            setNull(to);
        } else {
            setBytes(to, source.bytes, source.starts[from], source.lengths[from]);
        }
    }

    /** {@link #copyBytes} of {@code n} values from {@code from} to {@code to}; ranges in one column may overlap. */
    final void copyBytes(final VariableColumn source, final int from, final int to, final int n) {
        if (n <= 0) {
            // System.arraycopy checks the positions even for no values, and the per-value arrays grow only on write
            return;
        }
        if (source == this) {
            ensure(Math.max(from, to) + n - 1);
            System.arraycopy(starts, from, starts, to, n);
            System.arraycopy(lengths, from, lengths, to, n);
            return;
        }
        for (int k = 0; k < n; k++) {
            copyBytes(source, from + k, to + k);
        }
    }

    /** Room in the per-value arrays for index {@code i}, which is below the capacity; new slots are NULL. */
    void ensure(final int i) {
        final int had = lengths.length;
        if (i < had) {
            return;
        }
        if (i >= capacity) {
            throw new ArrayIndexOutOfBoundsException("value index past the capacity [index=" + i + ", capacity="
                    + capacity + ']');
        }
        final int size = (int) Math.min(capacity, Math.max(i + 1L, 2L * had));
        lengths = Arrays.copyOf(lengths, size);
        Arrays.fill(lengths, had, size, NULL_LENGTH);
        starts = Arrays.copyOf(starts, size);
    }

    /** The heap the column's arrays take, their headers aside. */
    final long heapBytes() {
        return bytes.length + (long) Integer.BYTES * intsPerValue() * lengths.length;
    }

    /** The ints a value takes beside its bytes: its start, its length and what the subclass adds. */
    int intsPerValue() {
        return 2;
    }

    final boolean isNull(final int i) {
        return i >= lengths.length || lengths[i] == NULL_LENGTH;
    }

    /** Overwrites values {@code 0} to {@code n - 1} with a value of no bytes. */
    void poison(final int n) {
        if (n > 0) {
            ensure(n - 1);
        }
        for (int i = 0; i < n; i++) {
            starts[i] = 0;
            lengths[i] = 0;
        }
    }

    /** Room for {@code needed} more bytes at the returned offset; a full array gives way to one of the live values. */
    final int reserve(final long needed) {
        if (needed < 0) {
            throw new IllegalArgumentException("value length is negative [length=" + needed + "]");
        }
        if (needed > bytes.length - used) {
            long live = 0;
            for (final int length : lengths) {
                if (length > 0) {
                    live += length;
                }
            }
            final long target = live + needed;
            if (target > MAX_ARRAY_SIZE) {
                throw new IllegalStateException("variable-length column is full [needed=" + needed + ", live=" + live
                        + ", max=" + MAX_ARRAY_SIZE + "]");
            }
            // the first array holds what is asked, at least MIN_BYTES: a page of a few rows keeps a small one
            final long doubled = Math.max((long) bytes.length << 1, MIN_BYTES);
            final long size = target <= bytes.length >> 1 ? bytes.length : Math.max(doubled, target);
            // one long value repeated in every row outgrows the heap within a page, before any operator measures it. A
            // column of one value is a cell the store reads row after row, not a page's. A kept column counts the
            // whole array; a page passed on asks for its values alone, as its spare half is let go with it
            if (size > LONG_BYTES && capacity > 1) {
                if (kept) {
                    QueryMemory.current().require(size);
                } else {
                    QueryMemory.current().requirePassing(target);
                }
            }
            compact((int) Math.min(size, MAX_ARRAY_SIZE));
        }
        final int at = used;
        used += (int) needed;
        return at;
    }

    /** Sets value {@code i} to a copy of the {@code length} bytes of {@code data} at {@code start}. */
    final void setBytes(final int i, final byte[] data, final int start, final int length) {
        setNull(i);
        final int at = reserve(length);
        // data may be this column's own array: a compaction in reserve fills a new array and leaves data as it was
        System.arraycopy(data, start, bytes, at, length);
        starts[i] = at;
        lengths[i] = length;
    }

    /** Sets value {@code i} to a copy of the {@code length} bytes of {@code data} at {@code start}. */
    final void setBytes(final int i, final MemorySegment data, final long start, final int length) {
        setNull(i);
        final int at = reserve(length);
        MemorySegment.copy(data, ValueLayout.JAVA_BYTE, start, bytes, at, length);
        starts[i] = at;
        lengths[i] = length;
    }

    void setNull(final int i) {
        ensure(i);
        lengths[i] = NULL_LENGTH;
    }

    /** Exchanges values {@code i} and {@code j}; their bytes stay where they are. */
    void swap(final int i, final int j) {
        ensure(Math.max(i, j));
        final int start = starts[i];
        starts[i] = starts[j];
        starts[j] = start;
        final int length = lengths[i];
        lengths[i] = lengths[j];
        lengths[j] = length;
    }

    /** The heap of the first {@code n} values: their places in the arrays and every byte written. */
    final long usedBytes(final int n) {
        return used + (long) Integer.BYTES * intsPerValue() * Math.min(n, lengths.length);
    }

    /** Moves the live values' bytes to the start of a new array of {@code size} bytes. */
    private void compact(final int size) {
        final byte[] next = new byte[size];
        int at = 0;
        for (int s = 0; s < lengths.length; s++) {
            final int length = lengths[s];
            if (length > 0) {
                System.arraycopy(bytes, starts[s], next, at, length);
                starts[s] = at;
                at += length;
            }
        }
        bytes = next;
        used = at;
    }
}
