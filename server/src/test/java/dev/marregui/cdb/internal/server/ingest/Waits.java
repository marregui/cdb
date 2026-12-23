package dev.marregui.cdb.internal.server.ingest;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/// The bounded wait for a condition the server's and the commit queue's tests share.
public final class Waits {

    private static final long MAX_PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(10L);

    private Waits() {
    }

    /// Polls `condition` with a doubling pause until it holds; fails once 10 seconds passed.
    public static void awaitTrue(final BooleanSupplier condition) {
        final long start = System.nanoTime();
        long pauseNanos = TimeUnit.MILLISECONDS.toNanos(1L);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() - start).as("nanoseconds waited for the condition").isLessThan(WAIT_NANOS);
            LockSupport.parkNanos(pauseNanos);
            pauseNanos = Math.min(MAX_PAUSE_NANOS, pauseNanos * 2L);
        }
    }
}
