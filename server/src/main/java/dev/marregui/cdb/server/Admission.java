package dev.marregui.cdb.server;

import java.lang.System.Logger.Level;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import dev.marregui.cdb.internal.server.wire.Limits;
import dev.marregui.cdb.internal.server.wire.Metrics;
import dev.marregui.cdb.internal.server.wire.ResponseBound;

/**
 * The server's executor: a virtual thread per request, at most {@link Limits#MAX_REQUESTS} at once. A request over
 * the bound is refused before its thread exists; the JDK's server then closes its connection. A request that sends
 * an Arrow stream is counted apart, at most {@link Limits#MAX_ARROW_STREAMS} at once, so streams that last keep no
 * other request out.
 */
final class Admission implements Executor {

    /** The request the current thread answers. */
    static final ScopedValue<Request> REQUEST = ScopedValue.newInstance();
    /** Not measured: queries of the corpus answer in milliseconds; five seconds outlasts any of them. */
    private static final long DRAIN_MILLIS = 5_000L;
    /** How often a stream that waits for a place looks whether the server stops: a stop is not to wait for it. */
    private static final long STREAM_POLL_MILLIS = 10L;

    // an admitted request has at most one query deadline at a time: a stream ends its own before each page it
    // sends and schedules the next after it
    final QueryDeadlines deadlines;
    private final Metrics metrics;
    private final Semaphore permits = new Semaphore(Limits.MAX_REQUESTS);
    private final long responseWriteMillis;
    private final Semaphore streams = new Semaphore(Limits.MAX_ARROW_STREAMS);
    private final ExecutorService threads =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("cdb-http-", 0).factory());
    // written by the thread that closes the server, read by a request's when its answer is cut or it waits for a
    // stream's place
    volatile boolean stopping;

    Admission(final int port, final long responseWriteMillis, final Metrics metrics) {
        this.metrics = metrics;
        this.responseWriteMillis = responseWriteMillis;
        deadlines = new QueryDeadlines("cdb-http-deadline-" + port);
    }

    @Override
    public void execute(final Runnable exchange) {
        if (!permits.tryAcquire()) {
            metrics.countOverload();
            CdbServer.LOG.log(Level.DEBUG, "refuse request over the limit [limit=" + Limits.MAX_REQUESTS + ']');
            throw new RejectedExecutionException("refuse request [limit=" + Limits.MAX_REQUESTS + ']');
        }
        try {
            threads.execute(() -> {
                final Request request = new Request(
                        new ResponseBound(deadlines.scheduler(), responseWriteMillis), permits);
                // the JDK's server reads the request's head and answers some requests itself (no such path, a
                // malformed head) before or without calling handle, which ends this bound
                request.response.start();
                try {
                    ScopedValue.where(REQUEST, request).run(exchange);
                } finally {
                    request.response.end();
                    request.release();
                }
            });
        } catch (final RuntimeException | Error e) {
            permits.release();
            throw e;
        }
    }

    void close() {
        threads.shutdown();
        deadlines.cancelAll();
        final long drainNanos = TimeUnit.MILLISECONDS.toNanos(DRAIN_MILLIS);
        final long startNanos = System.nanoTime();
        try {
            final boolean drained = threads.awaitTermination(drainNanos, TimeUnit.NANOSECONDS);
            final boolean stopped = deadlines.scheduler().awaitTermination(
                    Math.max(0L, drainNanos - (System.nanoTime() - startNanos)), TimeUnit.NANOSECONDS);
            if (!drained || !stopped) {
                CdbServer.LOG.log(Level.WARNING, "requests still running at close [waitedMillis=" + DRAIN_MILLIS + ']');
            }
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        } finally {
            // a request past the drain is left to end by itself, its query cancelled: an interrupt during a log
            // force would close the log's channel and fail the table's commits
            deadlines.scheduler().shutdownNow();
        }
    }

    /** Ends a stream {@link #startStream} counted. */
    void endStream() {
        metrics.countArrowEnded();
        streams.release();
    }

    /**
     * Counts the current request as a stream until {@link #endStream} and returns null; else no stream, and why: as
     * many run as may and none ends within {@link Limits#ARROW_STREAM_WAIT_MILLIS}, or the server stops. Either way the
     * request is no longer among those in flight, so one that waits keeps no other out; the open connections bound
     * them.
     */
    Unavailable startStream() {
        REQUEST.get().release();
        final long startNanos = System.nanoTime();
        final long waitNanos = TimeUnit.MILLISECONDS.toNanos(Limits.ARROW_STREAM_WAIT_MILLIS);
        try {
            while (!streams.tryAcquire(STREAM_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                if (stopping) {
                    return Unavailable.STOPPING;
                }
                if (System.nanoTime() - startNanos >= waitNanos) {
                    return Unavailable.STREAMS;
                }
            }
        } catch (final InterruptedException _) {
            // places may be free: whoever interrupts a request's thread wants it to end, as the stop does
            Thread.currentThread().interrupt();
            return Unavailable.STOPPING;
        }
        metrics.countArrowStarted();
        return null;
    }

    // one admitted request: the bound of its response, and its place among the requests in flight, given back once, by
    // the thread that answers it
    static final class Request {

        final ResponseBound response;
        private final Semaphore permits;
        private boolean released;

        private Request(final ResponseBound response, final Semaphore permits) {
            this.response = response;
            this.permits = permits;
        }

        private void release() {
            if (!released) {
                released = true;
                permits.release();
            }
        }
    }
}
