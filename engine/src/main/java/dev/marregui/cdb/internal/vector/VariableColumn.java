package dev.marregui.cdb.internal.vector;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;

/**
 * The variable-length values of one {@link Vector}: bytes appended to one growable array, each value a start and a
 * length into it (NULL a length of -1). What the bytes mean is the subclass's: text in {@link TextColumn}, array
 * elements in {@link ArrayColumn}, nothing in {@link BinaryColumn}. A rewritten value leaves its old bytes behind, let
 * go when the array is full and the live values are copied out. A copy within the column shares its source's bytes, and
 * values next to each other that share stay so through that copy and through one to another column.
 */
abstract sealed class VariableColumn permits ArrayColumn, BinaryColumn, TextColumn {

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
    // the bytes the values that repeat the one before them would take on their own, since the last clear
    long repeated;
    private final int capacity;
    // true when the operator that owns the column counts its bytes; else it is a page's, on its way through a thread
    private final boolean kept;
    // the bytes of the longest value written since the last clear
    private int longest;
    // whether a value was copied within the column since the last clear: without one no two values share bytes
    private boolean sharing;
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
        longest = 0;
        repeated = 0L;
        sharing = false;
        Arrays.fill(lengths, NULL_LENGTH);
    }

    /** Copies value {@code from} of {@code source}, a column of this one's class or this one, to index {@code to}. */
    void copy(final VariableColumn source, final int from, final int to) {
        if (source == this) {
            ensure(Math.max(from, to));
            sharing = true;
            starts[to] = starts[from];
            lengths[to] = lengths[from];
        } else if (source.isNull(from)) {
            setNull(to);
        } else {
            setBytes(to, source.bytes, source.starts[from], source.lengths[from]);
        }
    }

    /**
     * Copies {@code n} values of {@code source} from {@code from} to {@code to}; ranges in one column may overlap.
     * {@code last} is the value of {@code source}, another column, that {@code to - 1} is a copy of, whose bytes the
     * first value shares here if it does there; negative when there is none.
     */
    final void copy(final VariableColumn source, final int last, final int from, final int to, final int n) {
        if (n <= 0) {
            // System.arraycopy checks the positions even for no values, and the per-value arrays grow only on write
            return;
        }
        if (source == this) {
            copyWithin(from, to, n);
            return;
        }
        if (!source.sharing) {
            for (int k = 0; k < n; k++) {
                copy(source, from + k, to + k);
            }
            return;
        }
        if (last < 0 || !source.shares(last, from)) {
            copy(source, from, to);
        } else {
            repeat(source, to);
        }
        for (int k = 1; k < n; k++) {
            if (source.shares(from + k - 1, from + k)) {
                repeat(source, to + k);
            } else {
                copy(source, from + k, to + k);
            }
        }
    }

    /** Copies {@code n > 0} values of this column from {@code from} to {@code to}, their bytes shared. */
    void copyWithin(final int from, final int to, final int n) {
        ensure(Math.max(from, to) + n - 1);
        sharing = true;
        System.arraycopy(starts, from, starts, to, n);
        System.arraycopy(lengths, from, lengths, to, n);
    }

    /**
     * What {@link #copy} of the bytes of value {@code i} of {@code source}, another column, adds to
     * {@link #writtenBytes} after one of value {@code before}, negative when there was none.
     */
    static int copyBytes(final VariableColumn source, final int before, final int i) {
        return before >= 0 && source.repeated == 0L && source.shares(before, i) ? 0 : Math.max(0, source.lengths[i]);
    }

    /**
     * What {@link #copy} of {@code n} values of {@code source}, another column that holds each value as its bytes, adds
     * to {@link #writtenBytes}, when value {@code last} of {@code source} was copied just before them; {@code last} is
     * negative when none was.
     */
    static long copyBytes(final VariableColumn source, final int last, final int from, final int n) {
        long total = 0L;
        int before = last;
        for (int i = from, end = Math.min(from + n, source.lengths.length); i < end; i++) {
            total += copyBytes(source, before, i);
            before = i;
        }
        return total;
    }

    /** The bytes of value {@code i}, held as bytes, as a new array; null when NULL. */
    final byte[] bytesAt(final int i) {
        return isNull(i) ? null : Arrays.copyOfRange(bytes, starts[i], starts[i] + lengths[i]);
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

    /** No value written since the last {@link #clear} takes more bytes; a dictionary's value does not count. */
    final int longestValue() {
        return longest;
    }

    /** The ints a value takes beside its bytes: its start, its length and what the subclass adds. */
    int intsPerValue() {
        return 2;
    }

    /** Tells that value {@code i} grew in place, after what {@link #reserve} saw. */
    final void grown(final int i) {
        longest = Math.max(longest, lengths[i]);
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

    /** Room for {@code more} bytes at once, so that setting them grows no array. */
    final void makeRoom(final int more) {
        if (more > bytes.length - used) {
            final int before = longest;
            used = reserve(more);
            longest = before;
        }
    }

    // sets value i, a copy of one of source's that shares the bytes of the one before it, to value i - 1
    private void repeat(final VariableColumn source, final int i) {
        copy(this, i - 1, i);
        repeated += source.repeated == 0L ? 0 : lengths[i];
    }

    /** Room for {@code needed} more bytes at the returned offset; a full array gives way to one of the live values. */
    final int reserve(final long needed) {
        if (needed < 0) {
            throw new IllegalArgumentException("value length is negative [length=" + needed + "]");
        }
        if (needed > bytes.length - used) {
            long live = 0;
            for (int s = 0; s < lengths.length; s++) {
                if (lengths[s] > 0 && !(s > 0 && shares(s - 1, s))) {
                    live += lengths[s];
                }
            }
            final long target = live + needed;
            if (target > MAX_ARRAY_SIZE) {
                throw new IllegalStateException("variable-length column is full [needed=" + needed + ", live=" + live
                        + ", max=" + MAX_ARRAY_SIZE + "]");
            }
            // the first array holds what is asked, at least MIN_BYTES: a page of a few rows keeps a small one
            long doubled = Math.max((long) bytes.length << 1, MIN_BYTES);
            if (!kept && bytes.length <= Page.TEXT_BYTES) {
                // a page takes no row past TEXT_BYTES: the array that reaches it has room for one more value like this
                // one, as twice the bytes would stay spare in every page read ahead
                doubled = Math.min(doubled, Page.TEXT_BYTES + needed);
            }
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
        longest = Math.max(longest, (int) needed);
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

    // true when value i is held in the very bytes of value before, which is below i
    private boolean shares(final int before, final int i) {
        return i < lengths.length && lengths[i] > 0 && lengths[i] == lengths[before] && starts[i] == starts[before];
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

    /**
     * The bytes written, those of an overwritten value until a compaction. Values that a copy within the column made
     * share count once; a text set that repeats the one before it counts each time, as a function of the page's rows
     * may write a longer one for each.
     */
    final long writtenBytes() {
        return used + repeated;
    }

    /** Moves the live values' bytes to the start of a new array of {@code size} bytes. */
    private void compact(final int size) {
        final byte[] next = new byte[size];
        int at = 0;
        // where the value before was, and its length
        int start = 0;
        int before = NULL_LENGTH;
        for (int s = 0; s < lengths.length; s++) {
            final int length = lengths[s];
            if (length > 0) {
                // a value that shared the bytes of the one before it still does
                if (length != before || starts[s] != start) {
                    System.arraycopy(bytes, starts[s], next, at, length);
                    at += length;
                }
                start = starts[s];
                starts[s] = at - length;
            }
            before = length;
        }
        bytes = next;
        used = at;
    }
}
