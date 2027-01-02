package dev.marregui.cdb.internal.exec;

import java.util.function.Consumer;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.vector.Page;

/**
 * Where a page stops: an operator computes a page whole, and one of its rows has a value its type does not hold. The
 * {@code rows} before that one are an answer, and may be all that is asked for, as under a {@code LIMIT};
 * {@code failure} is the error for who asks for the next row.
 */
record RangeStop(int rows, CdbException failure) {

    /**
     * Where {@code page} stops, which {@code compute} failed for with {@code failure}; an error of another kind than a
     * value out of range is thrown. {@code compute} is called again, on ever closer parts of the page.
     */
    static RangeStop of(final CdbException failure, final Page page, final Consumer<Page> compute) {
        CdbException first = ofRange(failure);
        int computed = 0;
        int failed = page.size;
        while (failed - computed > 1) {
            final int middle = (computed + failed) >>> 1;
            try {
                compute.accept(new Page(page.columns, middle));
                computed = middle;
            } catch (final CdbException e) {
                first = ofRange(e);
                failed = middle;
            }
        }
        return new RangeStop(computed, first);
    }

    /** {@code failure}, of a value out of range; any other is thrown. */
    static CdbException ofRange(final CdbException failure) {
        if (!failure.isOutOfRange()) {
            throw failure;
        }
        return failure;
    }

    /** The rows of {@code page} before the one that failed, in its own columns. */
    Page before(final Page page) {
        return new Page(page.columns, rows);
    }
}
