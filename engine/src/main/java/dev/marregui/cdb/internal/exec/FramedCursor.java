package dev.marregui.cdb.internal.exec;

import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.vector.Cursor;

/**
 * A cursor whose rows an operator above it may read frame by frame on the pool instead of through {@link #next}: a
 * join over a segment, for one, once it has read its right side.
 */
interface FramedCursor extends Cursor {

    /** The context the query runs in. */
    QueryContext context();

    /**
     * The cursor's rows as frames, or null when they come through {@link #next} only, which is known once the first
     * rows are needed: a join reads its right side here. Called at most once, by the consumer, before any
     * {@link #next}; a caller given frames calls {@link #next} no more, and closes this cursor after the last frame.
     */
    FrameInput frames();
}
