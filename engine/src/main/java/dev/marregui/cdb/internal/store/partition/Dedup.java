package dev.marregui.cdb.internal.store.partition;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.store.wal.RowBlock;

/** Orders a partition's rows for a commit, and drops the rows a later one replaces. */
public final class Dedup {

    private Dedup() {
    }

    /**
     * The indexes of the rows of {@code block} to keep, in designated-timestamp order, stable (rows of one timestamp
     * in the order they were written); with {@code keyColumns}, of the rows that share the timestamp and every key
     * column's value only the last written is kept. {@code keyColumns} empty: a sort and nothing dropped.
     */
    public static int[] order(final RowBlock block, final int timestampColumn, final int[] keyColumns) {
        final int[] all = new int[block.size];
        for (int i = 0; i < all.length; i++) {
            all[i] = i;
        }
        return order(block, timestampColumn, keyColumns, all);
    }

    /**
     * {@link #order(RowBlock, int, int[])} of the rows {@code written} of {@code block} alone, given in the order they
     * were written; {@code written} may be the answer itself.
     */
    public static int[] order(final RowBlock block, final int timestampColumn, final int[] keyColumns,
            final int[] written) {
        if (timestampColumn < 0) {
            return written;
        }
        final int n = written.length;
        final long[] ts = new long[n];
        boolean ordered = true;
        for (int i = 0; i < n; i++) {
            ts[i] = block.getLong(timestampColumn, written[i]);
            ordered &= i == 0 || ts[i] >= ts[i - 1];
        }
        if (ordered) {
            return dropReplaced(block, timestampColumn, keyColumns, written);
        }
        final int[] sorted = stableOrder(ts, n);
        for (int i = 0; i < n; i++) {
            sorted[i] = written[sorted[i]];
        }
        return dropReplaced(block, timestampColumn, keyColumns, sorted);
    }

    /** {@code sorted}, the rows of {@code block} in timestamp order, without the rows a later one replaces. */
    private static int[] dropReplaced(final RowBlock block, final int timestampColumn, final int[] keyColumns,
            final int[] sorted) {
        if (keyColumns.length == 0) {
            return sorted;
        }
        final int n = sorted.length;
        final boolean[] dropped = new boolean[n];
        int dropCount = 0;
        int runStart = 0;
        while (runStart < n) {
            final long ts = block.getLong(timestampColumn, sorted[runStart]);
            int runEnd = runStart + 1;
            while (runEnd < n && block.getLong(timestampColumn, sorted[runEnd]) == ts) {
                runEnd++;
            }
            if (runEnd - runStart > 1) {
                dropCount += markReplaced(block, keyColumns, sorted, runStart, runEnd, dropped);
            }
            runStart = runEnd;
        }
        if (dropCount == 0) {
            return sorted;
        }
        final int[] kept = new int[n - dropCount];
        int k = 0;
        for (int i = 0; i < n; i++) {
            if (!dropped[i]) {
                kept[k++] = sorted[i];
            }
        }
        return kept;
    }

    /**
     * The row indexes {@code 0..n-1} sorted by {@code keys}, stable: a merge sort, and none at all when the keys are
     * already in order, as appends mostly are.
     */
    public static int[] stableOrder(final long[] keys, final int n) {
        final int[] idx = new int[n];
        boolean ordered = true;
        for (int i = 0; i < n; i++) {
            idx[i] = i;
            if (i > 0 && keys[i] < keys[i - 1]) {
                ordered = false;
            }
        }
        if (ordered) {
            return idx;
        }
        final int[] scratch = new int[n];
        int[] src = idx;
        int[] dst = scratch;
        // long: past 2^30 rows a run's end is over the largest int
        for (long width = 1L; width < n; width <<= 1) {
            for (long lo = 0L; lo < n; lo += width << 1) {
                final int mid = (int) Math.min(lo + width, n);
                final int hi = (int) Math.min(lo + (width << 1), n);
                int a = (int) lo;
                int b = mid;
                int out = a;
                while (a < mid && b < hi) {
                    // ties take the left run first: the earlier written row stays first
                    dst[out++] = keys[src[b]] < keys[src[a]] ? src[b++] : src[a++];
                }
                while (a < mid) {
                    dst[out++] = src[a++];
                }
                while (b < hi) {
                    dst[out++] = src[b++];
                }
            }
            final int[] swap = src;
            src = dst;
            dst = swap;
        }
        return src;
    }

    /**
     * Marks in {@code dropped} (indexed by position in {@code sorted}) the rows of the run {@code [from, to)} of one
     * timestamp that a later row of the run with equal keys replaces; returns how many it marked. Rows of the run are
     * hashed on their keys and sorted by hash, so a run of k rows costs k log k, not k squared.
     */
    private static int markReplaced(
            final RowBlock block,
            final int[] keyColumns,
            final int[] sorted,
            final int from,
            final int to,
            final boolean[] dropped
    ) {
        final int k = to - from;
        final long[] hashes = new long[k];
        for (int i = 0; i < k; i++) {
            hashes[i] = hash(block, keyColumns, sorted[from + i]);
        }
        // by hash, and within one hash in written order, as the run is
        final int[] byHash = stableOrder(hashes, k);
        int marked = 0;
        int groupStart = 0;
        while (groupStart < k) {
            int groupEnd = groupStart + 1;
            while (groupEnd < k && hashes[byHash[groupEnd]] == hashes[byHash[groupStart]]) {
                groupEnd++;
            }
            for (int i = groupStart; i < groupEnd; i++) {
                final int row = sorted[from + byHash[i]];
                for (int j = i + 1; j < groupEnd; j++) {
                    if (sameKeys(block, keyColumns, row, sorted[from + byHash[j]])) {
                        dropped[from + byHash[i]] = true;
                        marked++;
                        break;
                    }
                }
            }
            groupStart = groupEnd;
        }
        return marked;
    }

    /** The refusal of array column {@code c} as a dedup key, which no definition names as one. */
    static IllegalArgumentException arrayKey(final int c) {
        return new IllegalArgumentException("refuse array as dedup key [column=" + c + ']');
    }

    private static long hash(final RowBlock block, final int[] keyColumns, final int row) {
        long h = 1L;
        for (final int c : keyColumns) {
            final long v = switch (block.types[c]) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> block.getLong(c, row);
                case UUID -> Uuids.hash(block.uuidHigh(c, row), block.uuidLow(c, row));
                case DOUBLE -> Double.doubleToLongBits(block.getDouble(c, row));
                case BOOLEAN -> block.getBoolean(c, row) ? 1L : 0L;
                case SYMBOL, VARCHAR, JSON -> block.textHash(c, row);
                case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw arrayKey(c);
            };
            h = h * 0x9E3779B97F4A7C15L + v;
        }
        return h ^ (h >>> 31);
    }

    private static boolean sameKeys(final RowBlock block, final int[] keyColumns, final int a, final int b) {
        for (final int c : keyColumns) {
            final CdbType type = block.types[c];
            final boolean same = switch (type) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> block.getLong(c, a) == block.getLong(c, b);
                case UUID -> block.uuidHigh(c, a) == block.uuidHigh(c, b)
                        && block.uuidLow(c, a) == block.uuidLow(c, b);
                case DOUBLE -> Double.doubleToLongBits(block.getDouble(c, a))
                        == Double.doubleToLongBits(block.getDouble(c, b));
                case BOOLEAN -> block.getBoolean(c, a) == block.getBoolean(c, b);
                case SYMBOL, VARCHAR, JSON -> block.textEquals(c, a, b);
                case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw arrayKey(c);
            };
            if (!same) {
                return false;
            }
        }
        return true;
    }
}
