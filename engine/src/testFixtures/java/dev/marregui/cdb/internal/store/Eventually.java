package dev.marregui.cdb.internal.store;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/// A bounded wait for something another thread brings about, the store's applier in most tests.
public final class Eventually {

    /// The bound of a wait for the applier's thread to act on a loaded machine: far above the seconds its schedule
    /// takes, so only a hang reaches it.
    public static final long EVENTUALLY_NANOS = TimeUnit.SECONDS.toNanos(30L);

    private Eventually() {
    }

    /// Polls `condition` with a doubling back-off until it holds, and fails, naming `what`, once [#EVENTUALLY_NANOS]
    /// pass.
    public static void assertEventually(final BooleanSupplier condition, final String what) {
        final long startNanos = System.nanoTime();
        long backoffNanos = TimeUnit.MICROSECONDS.toNanos(100L);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - startNanos - EVENTUALLY_NANOS > 0L) {
                throw new AssertionError("condition not reached [what=" + what + ", waitMillis="
                        + TimeUnit.NANOSECONDS.toMillis(EVENTUALLY_NANOS) + ']');
            }
            LockSupport.parkNanos(backoffNanos);
            backoffNanos = Math.min(2L * backoffNanos, TimeUnit.MILLISECONDS.toNanos(50L));
        }
    }

    /// Waits until `latch` opens, and fails, naming `what`, once [#EVENTUALLY_NANOS] pass or the thread is interrupted,
    /// which it stays.
    public static void await(final CountDownLatch latch, final String what) {
        final boolean opened;
        try {
            opened = latch.await(EVENTUALLY_NANOS, TimeUnit.NANOSECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted in wait [what=" + what + ']', e);
        }
        if (!opened) {
            throw new AssertionError("latch not opened [what=" + what + ", waitMillis="
                    + TimeUnit.NANOSECONDS.toMillis(EVENTUALLY_NANOS) + ']');
        }
    }
}
