package dev.marregui.cdb.internal.exec;

import java.util.function.UnaryOperator;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;

/**
 * The input of an operator that gathers rows before it hands them on. It ends at the first row with a value its type
 * does not hold, so that the operator hands on what it made of the rows before; {@link #end} then raises the error, for
 * who asks for the next row. An error of another kind is thrown at once. The operator closes the cursor.
 */
final class RangedInput {

    private final Cursor cursor;
    // the error of the row the input stopped at; null while it has not
    private CdbException failure;

    RangedInput(final Cursor cursor) {
        this.cursor = cursor;
    }

    /** The cursor's next page; null after the last row, and from the row it stopped at on. */
    Page next() {
        if (failure != null) {
            return null;
        }
        try {
            return cursor.next();
        } catch (final CdbException e) {
            failure = RangeStop.ofRange(e);
            return null;
        }
    }

    /** {@link #next}'s page, lent as {@link Cursor#borrow} lends it. */
    Page borrow() {
        if (failure != null) {
            return null;
        }
        try {
            return cursor.borrow();
        } catch (final CdbException e) {
            failure = RangeStop.ofRange(e);
            return null;
        }
    }

    /**
     * What {@code compute} makes of {@code page}, or of its rows before the first it fails for with a value out of
     * range, where the input then stops; null when that is the page's first row.
     */
    Page upTo(final Page page, final UnaryOperator<Page> compute) {
        try {
            return compute.apply(page);
        } catch (final CdbException e) {
            final RangeStop stop = RangeStop.of(e, page, compute::apply);
            failure = stop.failure();
            return stop.rows() == 0 ? null : compute.apply(stop.before(page));
        }
    }

    boolean isStopped() {
        return failure != null;
    }

    /** {@code gathered}, the operator's last rows; null for none, which raises the error of the row it stopped at. */
    Page end(final Page gathered) {
        if (gathered == null && failure != null) {
            throw failure;
        }
        return gathered;
    }
}
