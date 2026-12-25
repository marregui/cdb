package dev.marregui.cdb.internal.exec;

import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Rows held in memory as packed pages, every page full but the last, so row {@code i} is row
 * {@code i & Rows.ROW_MASK} of page {@code i >>> Rows.PAGE_SHIFT}. Its pages stay its own while it is used: an operator
 * reads them, and hands them out only when it is done with the buffer ({@code RowsSet.rows()}).
 */
final class RowsBuffer {

    // rows added one at a time are measured each time this many are in, a power of two: a sum over the columns per row
    // would cost as much as the copy; not measured
    private static final int MEASURE_ROWS = 64;

    private final List<Field> fields;
    private final QueryMemory.Holding holding = QueryMemory.hold();
    // the bytes of each page when last measured
    private long[] pageBytes = new long[4];
    private Page[] pages = new Page[4];
    private int pageCount;
    private int rowCount;

    RowsBuffer(final List<Field> fields) {
        this.fields = fields;
    }

    void addAll(final Page source) {
        int from = 0;
        while (from < source.size) {
            final Page page = room();
            final int count = Math.min(source.size - from, Page.CAPACITY - page.size);
            final Vector[] dst = page.columns;
            final Vector[] src = source.columns;
            for (int c = 0; c < dst.length; c++) {
                Rows.copyRange(src[c], from, dst[c], page.size, count);
            }
            page.size += count;
            rowCount += count;
            from += count;
            measure(pageCount - 1);
        }
    }

    /** Adds row {@code row} of {@code source}; returns its index. */
    int add(final Page source, final int row) {
        final Page page = room();
        final Vector[] dst = page.columns;
        final Vector[] src = source.columns;
        final int to = page.size;
        for (int c = 0; c < dst.length; c++) {
            dst[c].copy(src[c], row, to);
        }
        page.size = to + 1;
        if ((page.size & (MEASURE_ROWS - 1)) == 0) {
            measure(pageCount - 1);
        }
        return rowCount++;
    }

    /** Overwrites row {@code index}, already added, with row {@code row} of {@code source}. */
    void set(final int index, final Page source, final int row) {
        final int at = index >>> Rows.PAGE_SHIFT;
        final Vector[] dst = pages[at].columns;
        final Vector[] src = source.columns;
        final int to = index & Rows.ROW_MASK;
        // a page that holds numbers and keys of one dictionary cannot grow; a key of another is copied as its text
        boolean grows = false;
        for (int c = 0; c < dst.length; c++) {
            dst[c].copy(src[c], row, to);
            grows |= dst[c].textBytes() > 0L;
        }
        if (grows) {
            measure(at);
        }
    }

    int rowCount() {
        return rowCount;
    }

    int pageCount() {
        return pageCount;
    }

    /** Page {@code index} of the buffer, not of a row. */
    Page page(final int index) {
        return pages[index];
    }

    /** The page holding row {@code row}. */
    Page pageOf(final int row) {
        return pages[row >>> Rows.PAGE_SHIFT];
    }

    /** Stops counting the rows: they are let go. */
    void release() {
        holding.release();
        pages = null;
    }

    private void measure(final int index) {
        final long now = pages[index].heapBytes();
        final long before = pageBytes[index];
        pageBytes[index] = now;
        holding.add(now - before);
    }

    private Page room() {
        if (pageCount > 0 && pages[pageCount - 1].size < Page.CAPACITY) {
            return pages[pageCount - 1];
        }
        if (rowCount > Integer.MAX_VALUE - Page.CAPACITY) {
            throw new CdbException("cannot hold more rows in memory [rows=" + rowCount + "]", -1);
        }
        if (pageCount == pages.length) {
            pages = Arrays.copyOf(pages, pages.length * 2);
            pageBytes = Arrays.copyOf(pageBytes, pages.length);
        }
        final Page page = Page.allocate(fields);
        if (pageCount > 0) {
            measure(pageCount - 1);
        }
        pages[pageCount++] = page;
        measure(pageCount - 1);
        return page;
    }
}
