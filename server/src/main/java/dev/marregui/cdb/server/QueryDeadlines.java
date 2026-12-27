package dev.marregui.cdb.server;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import dev.marregui.cdb.CdbCancel;

/**
 * A server's running queries and the scheduler that cancels each at its deadline. One platform thread sets the flags,
 * even if queries occupy every carrier of virtual threads. The server that made it ends it: {@link #cancelAll()}, then
 * its own bounded wait for {@link #scheduler()}.
 */
final class QueryDeadlines {

    private final Set<CdbCancel> queries = ConcurrentHashMap.newKeySet();
    private final ScheduledThreadPoolExecutor scheduler;

    QueryDeadlines(final String threadName) {
        scheduler = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name(threadName).factory());
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    /**
     * Refuses new deadlines, then cancels every running query. The order matters: a query registered before the sweep
     * is swept, and one registered later is refused by the scheduler and cancels itself.
     */
    void cancelAll() {
        scheduler.shutdown();
        queries.forEach(CdbCancel::cancel);
    }

    /** The scheduler, for the server's other deadlines and its wait at close. */
    ScheduledThreadPoolExecutor scheduler() {
        return scheduler;
    }

    /**
     * Cancels {@code cancel} once {@code deadlineMillis} pass, unless the returned action, the query's end, runs
     * first. After {@link #cancelAll()} it cancels at once. Registration precedes scheduling, so that no query escapes
     * the sweep.
     */
    Runnable watch(final CdbCancel cancel, final long deadlineMillis) {
        queries.add(cancel);
        final ScheduledFuture<?> deadline;
        try {
            deadline = scheduler.schedule(cancel::cancel, deadlineMillis, TimeUnit.MILLISECONDS);
        } catch (final RuntimeException | Error e) {
            cancel.cancel();
            queries.remove(cancel);
            if (!(e instanceof RejectedExecutionException)) {
                throw e;
            }
            return () -> { };
        }
        return () -> {
            deadline.cancel(false);
            queries.remove(cancel);
        };
    }
}
