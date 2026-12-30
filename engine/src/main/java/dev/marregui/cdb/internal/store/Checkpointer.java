package dev.marregui.cdb.internal.store;

import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * The store's checkpointer: one platform daemon thread, {@code cdb-checkpointer-<root>} (a force blocks in the file
 * system, which would pin a virtual thread), that checkpoints the tables the {@link Applier} found due, one after
 * another, so a slow force of one table keeps no other table's commits unapplied. The applier owns it: starts it, hands
 * it tables, and stops it.
 *
 * <p>It holds the table's apply lock through the checkpoint, as every other path that writes the table's files does,
 * and decides under it whether the checkpoint is still due. A checkpoint of many files has them forced before it,
 * without that lock ({@link Applier#checkpointHanded}). A table handed over stays the checkpointer's until the
 * checkpoint ended or was found not due: the applier sets no deadline for it meanwhile, and is told to look at it
 * again after.</p>
 */
final class Checkpointer {

    // the longest the thread parks: a bound, not a poll, as every table handed over and the stop signal it
    private static final long IDLE_PARK_NANOS = TimeUnit.MINUTES.toNanos(1L);
    // how long the thread waits for the apply lock of one table before it tries the next: not measured, set over the
    // milliseconds a batch holds it, so only a writer of seconds (a partition change) sends a table to the queue's end
    private static final long LOCK_WAIT_MILLIS = 100L;
    // the pause after a pass that failed, so a lasting failure does not keep a core busy; not measured
    private static final long FAILED_PASS_NANOS = TimeUnit.MILLISECONDS.toNanos(10L);

    private final Applier applier;
    private final Thread thread;
    // the tables handed over, each once (handed): as many as the store's tables at most, so never full. Offered by the
    // applier's thread, and by this one for a table whose apply lock is held; polled by this one
    private final Queue<TableState> queue = new ConcurrentLinkedQueue<>();
    // the tables in the queue, and the one the thread took off it until its checkpoint ended
    private final Set<TableState> handed = ConcurrentHashMap.newKeySet();
    // written by the store's close, read by the thread; written before the unpark that wakes it
    private volatile boolean stopped;

    /** {@code name} is the store's root's, for the thread's name. */
    Checkpointer(final Applier applier, final String name) {
        this.applier = applier;
        this.thread = Thread.ofPlatform().daemon().name("cdb-checkpointer-" + name).unstarted(this::run);
    }

    void start() {
        thread.start();
    }

    /** Tells the thread to end after its checkpoint in progress, the tables still queued left to the close. */
    void stop() {
        stopped = true;
        LockSupport.unpark(thread);
    }

    Thread thread() {
        return thread;
    }

    /** Called by the applier's thread: queues {@code state} for its checkpoint, unless it is handed over already. */
    void hand(final TableState state) {
        try {
            if (handed.add(state)) {
                queue.offer(state);
            }
        } catch (final OutOfMemoryError _) {
            // the table stays due and is the applier's again, which looks at it at its next deadline or commit
            handed.remove(state);
        }
        LockSupport.unpark(thread);
    }

    /**
     * True from {@link #hand} until the checkpoint ended. The thread clears it before it calls
     * {@link Applier#checkpointEnded}, so an applier that reads true and leaves the table is told to look again.
     */
    boolean has(final TableState state) {
        return handed.contains(state);
    }

    private void run() {
        while (!stopped) {
            try {
                // an offer between an empty poll and the park left its unpark's permit, so the park returns at once
                final TableState state = queue.poll();
                if (state == null) {
                    LockSupport.parkNanos(this, IDLE_PARK_NANOS);
                } else {
                    serve(state);
                }
            } catch (final Throwable t) {
                // every table's checkpoints rely on this thread: it goes on, after a pause, and the applier looks at
                // every table once, so one this pass took off the queue is not missed
                Applier.report("checkpointer pass failed, it goes on", t);
                applier.wake();
                LockSupport.parkNanos(this, FAILED_PASS_NANOS);
            }
        }
    }

    private void serve(final TableState state) {
        boolean queued = false;
        try {
            // the apply lock is held: the table goes behind the others, still handed over
            queued = !applier.checkpointHanded(state, LOCK_WAIT_MILLIS) && queue.offer(state);
        } finally {
            if (!queued) {
                handed.remove(state);
                applier.beforeCheckpointEnded();
                applier.checkpointEnded(state);
            }
        }
    }
}
