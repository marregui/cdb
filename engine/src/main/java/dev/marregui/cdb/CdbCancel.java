package dev.marregui.cdb;

/**
 * Asks a running SQL statement to stop at a cancellation check. See
 * {@link Cdb#run(String, long, int, CdbCancel)} for checks during changes. One token per statement.
 */
public final class CdbCancel {

    // written by the cancelling thread, read by the statement thread and its query workers
    private volatile boolean cancelled;

    /** Asks the statement to stop; idempotent. */
    public void cancel() {
        cancelled = true;
    }

    /** Whether {@link #cancel()} was called. */
    public boolean cancelled() {
        return cancelled;
    }
}
