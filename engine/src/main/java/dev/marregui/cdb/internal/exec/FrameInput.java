package dev.marregui.cdb.internal.exec;

import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.vector.Cursor;

/** Rows cut in frames, each read on any thread: the frames' rows in frame order are the serial operator's rows. */
interface FrameInput {

    /** The context the frames run in. */
    QueryContext context();

    /** The number of frames, at least 1. */
    int frames();

    /** Frame {@code frame}'s rows, on any thread, one thread per cursor; the caller closes it. */
    Cursor open(int frame);
}
