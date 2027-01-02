package dev.marregui.cdb.internal.store.partition;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * One partition of a {@code TableReader}'s snapshot: its rows are in designated-timestamp order and do not change for
 * the life of the reader. A column added after the partition was written reads as NULL. Reads copy {@code n} values
 * from row {@code from} into {@code dst} from index 0; {@code from + n} is at most {@link #rowCount()}.
 */
public interface PartitionReader {

    /** The answer of {@link #countBoth} where the rows are to be refined. */
    int NOT_COUNTED = -1;

    /**
     * The end of the run of {@code partitions} from {@code i} that are parts of one partition: late rows cut a
     * partition into several, neighbours in time order, no two with a row of one timestamp.
     */
    static int partsEnd(final List<? extends PartitionReader> partitions, final int i) {
        int end = i + 1;
        while (end < partitions.size() && partitions.get(end).lowerBound() == partitions.get(i).lowerBound()) {
            end++;
        }
        return end;
    }

    /** The partitions that {@code partitions}, the parts of each one after another, are of. */
    static int countPartitions(final List<? extends PartitionReader> partitions) {
        int count = 0;
        for (int i = 0; i < partitions.size(); i = partsEnd(partitions, i)) {
            count++;
        }
        return count;
    }

    /** The inclusive start of the partition's time range, microseconds (its floor by the table's partitioning). */
    long lowerBound();

    /** The smallest designated timestamp in the partition, in its column's unit. */
    long minTimestamp();

    /** The largest designated timestamp in the partition, in its column's unit. */
    long maxTimestamp();

    long rowCount();

    /**
     * False only when no row of {@code column} is NULL; true when one may be. The default answers true, which never
     * misleads a caller that skips work for a NULL-free column.
     */
    default boolean mayHoldNull(final int column) {
        return true;
    }

    /** LONG, TIMESTAMP and TIMESTAMP_NS columns. */
    void longs(int column, long from, int n, long[] dst);

    /** DOUBLE columns. */
    void doubles(int column, long from, int n, double[] dst);

    /** BOOLEAN columns. */
    void booleans(int column, long from, int n, byte[] dst);

    /**
     * UUID columns: the value of row {@code from + i} has its high half at {@code dst[2 * i]}, its low half after it.
     */
    default void uuids(final int column, final long from, final int n, final long[] dst) {
        throw new UnsupportedOperationException("UUID columns are unsupported");
    }

    /** SYMBOL (resolved through the table's dictionary), VARCHAR and JSON columns; NULL as a null reference. */
    void texts(int column, long from, int n, String[] dst);

    /**
     * Copies {@code n} values of {@code column} from row {@code from} into {@code dst} from index {@code at};
     * {@code dst} is of the column's type. The vector form of {@link #longs}, {@link #uuids}, {@link #doubles},
     * {@link #booleans} and {@link #texts}.
     */
    default void read(final int column, final long from, final int n, final Vector dst, final int at) {
        switch (dst.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                final long[] values = new long[n];
                longs(column, from, n, values);
                for (int i = 0; i < n; i++) {
                    dst.setLong(at + i, values[i]);
                }
            }
            case UUID -> {
                final long[] values = new long[2 * n];
                uuids(column, from, n, values);
                for (int i = 0; i < n; i++) {
                    dst.setUuid(at + i, values[2 * i], values[2 * i + 1]);
                }
            }
            case DOUBLE -> {
                final double[] values = new double[n];
                doubles(column, from, n, values);
                for (int i = 0; i < n; i++) {
                    dst.setDouble(at + i, values[i]);
                }
            }
            case BOOLEAN -> {
                final byte[] values = new byte[n];
                booleans(column, from, n, values);
                for (int i = 0; i < n; i++) {
                    dst.setBits(at + i, values[i]);
                }
            }
            case SYMBOL, VARCHAR, JSON -> {
                final String[] values = new String[n];
                texts(column, from, n, values);
                for (int i = 0; i < n; i++) {
                    dst.setText(at + i, values[i]);
                }
            }
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY ->
                    throw new UnsupportedOperationException("array and BINARY columns are unsupported");
        }
    }

    /**
     * {@link Vector#sum(int, int)} of the {@code n} values of DOUBLE column {@code column} from row {@code from} on,
     * the same bits, without a copy of them. No finite number when one of them is NULL, when the sum is none, or when
     * only a read can tell, as by default: the caller then reads the values.
     */
    default double sum(final int column, final long from, final int n) {
        return Double.NaN;
    }

    /**
     * How many of the {@code n} rows from row {@code from} on both {@code a} and {@code b} keep, NULL kept by neither;
     * {@link #NOT_COUNTED}, as by default, when that is no faster than to refine by one and then the other.
     */
    default int countBoth(final NumberTerm a, final NumberTerm b, final long from, final int n) {
        return NOT_COUNTED;
    }

    /**
     * The bytes the values of the {@code n} rows of {@code column}, a VARCHAR, JSON or array one, from row {@code from}
     * take together, 0 for a NULL: what a reader asks before it copies them, to take the rows a page has room for.
     */
    default long textBytes(final int column, final long from, final int n) {
        final String[] values = new String[n];
        texts(column, from, n, values);
        long bytes = 0L;
        for (final String value : values) {
            bytes += value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
        }
        return bytes;
    }

    /**
     * Copies the values of {@code column} at the rows {@code rows[from + k]}, {@code k} in {@code [0, n)}, into
     * {@code dst} from index {@code at}; the rows are any rows of the partition, in any order (a late read fetches the
     * rows a sort kept).
     */
    default void fetch(final int column, final long[] rows, final int from, final int n, final Vector dst,
            final int at) {
        for (int k = 0; k < n; k++) {
            read(column, rows[from + k], 1, dst, at + k);
        }
    }

    /**
     * The first row whose designated timestamp, column {@code timestampColumn}, is at least {@code micros}; {@link
     * #rowCount()} when none is. The rows are in timestamp order, so this is a binary search.
     */
    default long rowAtOrAfter(final int timestampColumn, final long micros) {
        final long[] one = new long[1];
        long lo = 0;
        long hi = rowCount();
        while (lo < hi) {
            final long mid = (lo + hi) >>> 1;
            longs(timestampColumn, mid, 1, one);
            if (one[0] < micros) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /**
     * {@link #refineLong(int, long, int, int[], int, Compare, long, boolean)} keeping every NULL, which the bound of a
     * running operator needs.
     */
    default int refineLong(
            final int column,
            final long from,
            final int n,
            final int[] sel,
            final int count,
            final Compare op,
            final long constant
    ) {
        return refineLong(column, from, n, sel, count, op, constant, true);
    }

    /**
     * The filter of a scan over a LONG or TIMESTAMP column: of the offsets {@code sel[0, count)} from {@code from},
     * ascending, within the chunk {@code [from, from + n)}, keeps in place, in their order, those whose row satisfies
     * {@code value op constant}, and the NULLs when {@code nulls}, and returns their count. It keeps no other row, so
     * nothing above the scan has to test the condition again. A {@code count} of {@code n} offers every row of the
     * chunk: {@code sel} is then only written, so the caller need not fill it.
     */
    default int refineLong(
            final int column,
            final long from,
            final int n,
            final int[] sel,
            final int count,
            final Compare op,
            final long constant,
            final boolean nulls
    ) {
        keepAll(sel, n, count);
        final long[] values = new long[count];
        longsAt(column, from, sel, count, values);
        int kept = 0;
        for (int i = 0; i < count; i++) {
            final long v = values[i];
            if (v == Long.MIN_VALUE ? nulls : op.holds(Long.compare(v, constant))) {
                sel[kept++] = sel[i];
            }
        }
        return kept;
    }

    /** {@link #refineDouble(int, long, int, int[], int, Compare, double, boolean)} keeping every NULL. */
    default int refineDouble(
            final int column,
            final long from,
            final int n,
            final int[] sel,
            final int count,
            final Compare op,
            final double constant
    ) {
        return refineDouble(column, from, n, sel, count, op, constant, true);
    }

    /**
     * {@link #refineLong(int, long, int, int[], int, Compare, long, boolean)} for a DOUBLE column, {@link
     * Double#compare} deciding; a NaN is a NULL.
     */
    default int refineDouble(
            final int column,
            final long from,
            final int n,
            final int[] sel,
            final int count,
            final Compare op,
            final double constant,
            final boolean nulls
    ) {
        keepAll(sel, n, count);
        final double[] values = new double[count];
        doublesAt(column, from, sel, count, values);
        int kept = 0;
        for (int i = 0; i < count; i++) {
            final double v = values[i];
            if (Double.isNaN(v) ? nulls : op.holds(Double.compare(v, constant))) {
                sel[kept++] = sel[i];
            }
        }
        return kept;
    }

    /** {@link #refineLong} for a UUID column and equality with a constant that is not NULL; NULL rows are dropped. */
    default int refineUuid(
            final int column,
            final long from,
            final int n,
            final int[] sel,
            final int count,
            final long high,
            final long low
    ) {
        keepAll(sel, n, count);
        final long[] one = new long[2];
        int kept = 0;
        for (int i = 0; i < count; i++) {
            uuids(column, from + sel[i], 1, one);
            if (one[0] == high && one[1] == low) {
                sel[kept++] = sel[i];
            }
        }
        return kept;
    }

    /**
     * {@link #refineLong} for a SYMBOL or VARCHAR column, {@link Compare#EQ} or {@link Compare#NE} and a non-NULL
     * {@code constant}, but exact, as the filter compares: {@code =} keeps the rows equal to it, {@code !=} the other
     * values, and neither keeps a NULL. It refuses the stored form of every row of the chunk {@code [from, from + n)},
     * survivor or not, so whether a corrupt file fails a query does not depend on the order the terms run in.
     */
    default int refineText(
            final int column,
            final long from,
            final int n,
            final int[] sel,
            final int count,
            final Compare op,
            final String constant
    ) {
        keepAll(sel, n, count);
        // the whole chunk, so a corrupt row is refused whichever rows survived
        final String[] values = new String[n];
        texts(column, from, n, values);
        int kept = 0;
        for (int i = 0; i < count; i++) {
            final String v = values[sel[i]];
            if (v != null && op.holds(v.equals(constant) ? 0 : 1)) {
                sel[kept++] = sel[i];
            }
        }
        return kept;
    }

    /**
     * Refuses a damaged text, array or BINARY offset, or SYMBOL key, in the rows {@code from + sel[i]}, {@code i} from
     * 0 to {@code count}, ascending, as reading them would; this one knows no damaged key.
     */
    default void checkRows(final int column, final long from, final int[] sel, final int count) {
        int i = 0;
        while (i < count) {
            final int first = i++;
            while (i < count && sel[i] == sel[i - 1] + 1) {
                i++;
            }
            checkText(column, from + sel[first], i - first);
        }
    }

    /**
     * The keys of the {@code n} rows of SYMBOL column {@code column} from row {@code from}, into {@code dst} from index
     * 0, below 0 for NULL and as stored: {@link #checkRows} tells whether one is damaged. Returns the dictionary that
     * gave them; null, with {@code dst} left as it is, when the column is missing from the partition, so that every
     * row is NULL.
     */
    default SymbolDictionary symbolKeys(final int column, final long from, final int n, final int[] dst) {
        throw new UnsupportedOperationException("SYMBOL keys are unsupported");
    }

    /**
     * {@link #refineText} of no survivors: refuses the stored form of the chunk {@code [from, from + n)} as it does,
     * reading no more than that check needs.
     */
    default void checkText(final int column, final long from, final int n) {
        texts(column, from, n, new String[n]);
    }

    /** {@link #longs} of the rows {@code from + sel[i]}, {@code i} in {@code [0, count)}, into {@code dst[i]}. */
    default void longsAt(final int column, final long from, final int[] sel, final int count, final long[] dst) {
        final long[] one = new long[1];
        for (int i = 0; i < count; i++) {
            longs(column, from + sel[i], 1, one);
            dst[i] = one[0];
        }
    }

    /** {@link #longsAt} for {@link #doubles}. */
    default void doublesAt(final int column, final long from, final int[] sel, final int count, final double[] dst) {
        final double[] one = new double[1];
        for (int i = 0; i < count; i++) {
            doubles(column, from + sel[i], 1, one);
            dst[i] = one[0];
        }
    }

    /** {@link #longsAt} for {@link #booleans}. */
    @TestOnly
    default void booleansAt(final int column, final long from, final int[] sel, final int count,
            final byte[] dst) {
        final byte[] one = new byte[1];
        for (int i = 0; i < count; i++) {
            booleans(column, from + sel[i], 1, one);
            dst[i] = one[0];
        }
    }

    /** {@link #longsAt} for {@link #texts}. */
    @TestOnly
    default void textsAt(final int column, final long from, final int[] sel, final int count, final String[] dst) {
        final String[] one = new String[1];
        for (int i = 0; i < count; i++) {
            texts(column, from + sel[i], 1, one);
            dst[i] = one[0];
        }
    }

    /**
     * A refine that keeps every survivor: offered the whole chunk ({@code count == n}), it writes the offsets
     * {@code [0, n)} into {@code sel}, which the caller need not have written; returns {@code count}.
     */
    static int keepAll(final int[] sel, final int n, final int count) {
        if (count == n) {
            for (int i = 0; i < n; i++) {
                sel[i] = i;
            }
        }
        return count;
    }

    /**
     * {@code column op constant}, the constant {@code longValue} for a LONG or timestamp column and {@code doubleValue}
     * for a DOUBLE one, as {@code doubles} tells.
     */
    record NumberTerm(int column, boolean doubles, Compare op, long longValue, double doubleValue) {
    }
}
