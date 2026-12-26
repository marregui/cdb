package dev.marregui.cdb.internal.exec;

import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.vector.Page;

/** A stable merge sort of row indexes by a comparison of the rows they name, without boxing. */
final class AggSort {

    // runs this short sort faster by insertion than by merging
    private static final int INSERTION_RUN = 16;

    private AggSort() {
    }

    /** {@code 0..n-1} sorted by {@code order}; equal rows keep their index order. */
    static int[] sorted(final int n, final RowOrder order) {
        return sorted(n, order, null);
    }

    /**
     * As {@link #sorted(int, RowOrder)}, asking {@code ctx} for a cancel, unless it is null, before each run of a
     * page's rows or more is sorted and at every page's worth of rows merged.
     */
    static int[] sorted(final int n, final RowOrder order, final QueryContext ctx) {
        final int[] index = new int[n];
        for (int i = 0; i < n; i++) {
            index[i] = i;
        }
        final int[] scratch = new int[n];
        sort(index, scratch, 0, n, order, ctx);
        return index;
    }

    private static void sort(
            final int[] a,
            final int[] scratch,
            final int from,
            final int to,
            final RowOrder order,
            final QueryContext ctx
    ) {
        if (to - from <= INSERTION_RUN) {
            for (int i = from + 1; i < to; i++) {
                final int v = a[i];
                int j = i - 1;
                while (j >= from && order.compare(a[j], v) > 0) {
                    a[j + 1] = a[j];
                    j--;
                }
                a[j + 1] = v;
            }
            return;
        }
        if (ctx != null && to - from > Rows.ROW_MASK) {
            ctx.check();
        }
        final int mid = (from + to) >>> 1;
        sort(a, scratch, from, mid, order, ctx);
        sort(a, scratch, mid, to, order, ctx);
        if (order.compare(a[mid - 1], a[mid]) <= 0) {
            return;
        }
        System.arraycopy(a, from, scratch, from, to - from);
        int i = from;
        int j = mid;
        int k = from;
        while (k < to) {
            // the check stays out of the loop over the rows, which it slows
            final int stop = Math.min(to, k + Page.CAPACITY);
            for (; k < stop; k++) {
                if (j >= to || (i < mid && order.compare(scratch[i], scratch[j]) <= 0)) {
                    a[k] = scratch[i++];
                } else {
                    a[k] = scratch[j++];
                }
            }
            if (k < to && ctx != null) {
                ctx.check();
            }
        }
    }

    /** Compares rows {@code a} and {@code b}: negative, zero or positive. */
    @FunctionalInterface
    interface RowOrder {
        int compare(int a, int b);
    }
}
