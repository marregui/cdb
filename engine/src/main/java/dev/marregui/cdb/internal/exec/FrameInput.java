package dev.marregui.cdb.internal.exec;

import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Vector;

/** Rows cut in frames, each read on any thread: the frames' rows in frame order are the serial operator's rows. */
interface FrameInput {

    /** The context the frames run in. */
    QueryContext context();

    /** The number of frames, at least 1. */
    int frames();

    /** Frame {@code frame}'s rows, on any thread, one thread per cursor; the caller closes it. */
    Cursor open(int frame);

    /**
     * {@link #open} for a reader that adds each page it borrows to one group, and of the columns {@code sums} marks
     * asks only {@link Vector#sum} of a whole page's, or, where that is not finite, the values: a page may hold the sum
     * alone.
     */
    default Cursor openSums(final int frame, final boolean[] sums) {
        return open(frame);
    }
}
