package dev.marregui.cdb.internal.exec;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/// The threads a test hands work to. Its close interrupts what still runs and fails the test when that does not end,
/// where the close of an [ExecutorService] waits for it without a bound.
final class BoundedPool implements AutoCloseable {

    // not measured: the work of a test that passes has ended by then, so this only bounds work that hangs
    private static final long STOP_SECONDS = 20L;

    private final ExecutorService executor;
    private final String name;

    /// `name` says which test owns the threads, and what they are for.
    BoundedPool(final String name, final int threads) {
        this.name = name;
        executor = Executors.newFixedThreadPool(threads, Thread.ofPlatform().daemon().name(name + '-', 0L).factory());
    }

    @Override
    public void close() {
        executor.shutdownNow();
        try {
            assertThat(executor.awaitTermination(STOP_SECONDS, TimeUnit.SECONDS))
                    .as("threads ended [name=%s, waitSeconds=%d]", name, STOP_SECONDS).isTrue();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    <T> Future<T> submit(final Callable<T> task) {
        return executor.submit(task);
    }

    Future<?> submit(final Runnable task) {
        return executor.submit(task);
    }
}
