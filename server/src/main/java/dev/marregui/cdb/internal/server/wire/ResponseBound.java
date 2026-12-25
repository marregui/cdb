package dev.marregui.cdb.internal.server.wire;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * How long one HTTP request may hold its thread on its client: past the bound the thread is interrupted, which closes
 * the socket channel it is blocked on, so the write fails and the connection goes. Made on the request's thread, which
 * alone starts and ends it, as often as the request writes. It never runs while that thread reads the store or commits
 * to it: there an interrupt would close the store's file channels. It does run while a streamed query stands still for
 * its client to take a batch. The timer's callback and {@link #end()} exclude each other, so once {@code end} returns
 * no interrupt of this bound is pending or can still come, and the query reads on undisturbed.
 */
public final class ResponseBound {

    private final long boundMillis;
    private final ScheduledExecutorService timer;
    private final Thread writer = Thread.currentThread();
    // the fields below are guarded by this
    private boolean fired;
    private ScheduledFuture<?> pending;
    private int turn;

    /** Built on the thread that writes the response: that thread is the one an overrun interrupts. */
    public ResponseBound(final ScheduledExecutorService timer, final long boundMillis) {
        this.timer = timer;
        this.boundMillis = boundMillis;
    }

    /** Ends the bound and clears the interrupt it sent, if it sent one; does nothing when none runs. */
    public synchronized void end() {
        turn++;
        if (pending != null) {
            pending.cancel(false);
            pending = null;
        }
        if (fired) {
            fired = false;
            Thread.interrupted();
        }
    }

    /** The timer's callback for the bound started as {@code startedTurn}: does nothing once that one has ended. */
    synchronized void expire(final int startedTurn) {
        if (startedTurn == turn) {
            fired = true;
            writer.interrupt();
        }
    }

    /**
     * Starts the bound, after any earlier one has ended; answers its turn. Once the server stops there is no bound: the
     * server's close has closed the connection the response goes to.
     */
    public synchronized int start() {
        final int started = turn;
        try {
            pending = timer.schedule(() -> expire(started), boundMillis, TimeUnit.MILLISECONDS);
        } catch (final RejectedExecutionException _) {
            pending = null;
        }
        return started;
    }
}
