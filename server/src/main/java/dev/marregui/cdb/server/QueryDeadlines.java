package dev.marregui.cdb.server;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import dev.marregui.cdb.CdbCancel;

/**
 * A server's running queries and the scheduler that cancels each at its deadline. One platform thread sets the flags,
 * even if queries occupy every carrier of virtual threads. The server that made it ends it: {@link #cancelAll()}, then
 * its own bounded wait for {@link #scheduler()}.
 */
final class QueryDeadlines {

    // guarded by itself, with stopping: a query adds itself and then looks for a stop, and the stop sets its flag and
    // then sweeps, each in one step, so either the sweep finds the query or the query finds the stop
    private final Set<Query> queries = new HashSet<>();
    private final ScheduledThreadPoolExecutor scheduler;
    private boolean stopping;

    QueryDeadlines(final String threadName) {
        scheduler = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name(threadName).factory());
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    /**
     * Ends the scheduler and cancels every query as {@link #cancelFromNow()} does. A query whose deadline the
     * scheduler refuses came as it closed, and is cancelled as the sweep would.
     */
    void cancelAll() {
        scheduler.shutdown();
        cancelFromNow();
    }

    /**
     * Cancels the queries running now, and each later one as it registers, and keeps the scheduler: a server's first
     * step to a stop, so that their clients still hear of it before it closes their connections.
     */
    void cancelFromNow() {
        synchronized (queries) {
            stopping = true;
            queries.forEach(query -> query.cancel(Cause.STOP));
        }
    }

    /** The scheduler, for the server's other deadlines and its wait at close. */
    ScheduledThreadPoolExecutor scheduler() {
        return scheduler;
    }

    /**
     * Cancels {@code query} once {@code deadlineMillis} pass, unless the returned action, the query's end, runs
     * first. After {@link #cancelFromNow()} it cancels at once.
     */
    Runnable watch(final Query query, final long deadlineMillis) {
        synchronized (queries) {
            if (stopping) {
                query.cancel(Cause.STOP);
                return () -> { };
            }
            queries.add(query);
        }
        final ScheduledFuture<?> deadline;
        try {
            deadline = scheduler.schedule(() -> query.cancel(Cause.DEADLINE), deadlineMillis, TimeUnit.MILLISECONDS);
        } catch (final RuntimeException | Error e) {
            query.cancel(Cause.STOP);
            remove(query);
            if (!(e instanceof RejectedExecutionException)) {
                throw e;
            }
            return () -> { };
        }
        return () -> {
            deadline.cancel(false);
            remove(query);
        };
    }

    private void remove(final Query query) {
        synchronized (queries) {
            queries.remove(query);
        }
    }

    /** Who cancelled a query. */
    enum Cause {
        DEADLINE,
        /** Its client, by a cancel request of its own. */
        REQUEST,
        STOP
    }

    /** A query's cancel, and who was first to ask for it. */
    static final class Query {

        final CdbCancel cancel;
        private final AtomicReference<Cause> cause = new AtomicReference<>();

        Query(final CdbCancel cancel) {
            this.cancel = cancel;
        }

        /** Who cancelled the query first; null while nobody did. */
        Cause cause() {
            return cause.get();
        }

        /** Cancels the query, for {@code why} if nobody did before. */
        void cancel(final Cause why) {
            // the cause first: whoever sees the query cancelled sees why
            cause.compareAndSet(null, why);
            cancel.cancel();
        }
    }
}
