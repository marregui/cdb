package dev.marregui.cdb.internal.store.schema;

/** How a change to an input of a materialised view maps to the view's output time. */
public enum ViewMapping {
    /** To the change's own time, or to its bucket. */
    EXACT,
    /** To the change's time widened by a known reach on either side, then to whole buckets. */
    BOUNDED,
    /** To all of the output: every change recomputes the view. */
    FULL
}
