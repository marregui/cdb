package dev.marregui.cdb.internal.server.wire;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [ResponseBound] on the test's own thread: which callback of its timer interrupts, and what its end clears.
class ResponseBoundTest {

    /// Never reached in a test: the callbacks are called by hand.
    private static final long FAR_MILLIS = 3_600_000;
    /// Bounds the wait for an interrupt that never comes.
    private static final long STUCK_MILLIS = 10_000;

    private ScheduledExecutorService timer;

    @BeforeEach
    void setUp() {
        timer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("response-bound-test").factory());
    }

    @AfterEach
    void tearDown() {
        Thread.interrupted();
        timer.shutdownNow();
    }

    /// A callback that was already running as its bound ended interrupts nothing, during the statement that follows or
    /// during the next bound.
    @Test
    void aLateCallbackInterruptsNothing() {
        final ResponseBound bound = new ResponseBound(timer, FAR_MILLIS);
        final int first = bound.start();
        bound.end();
        bound.expire(first);
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        final int second = bound.start();
        bound.expire(first);
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        bound.expire(second);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    /// The end clears the interrupt its bound sent, and leaves one that came from elsewhere, as the server's close.
    @Test
    void theEndClearsOnlyItsOwnInterrupt() {
        final ResponseBound bound = new ResponseBound(timer, FAR_MILLIS);
        bound.expire(bound.start());
        bound.end();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
        bound.start();
        Thread.currentThread().interrupt();
        bound.end();
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    /// The timer interrupts the thread that made the bound once it passes; a stopped timer sets no bound.
    @Test
    void theTimerInterruptsTheWriter() {
        final ResponseBound bound = new ResponseBound(timer, 1);
        final long startNanos = System.nanoTime();
        bound.start();
        while (!Thread.currentThread().isInterrupted()
                && System.nanoTime() - startNanos < TimeUnit.MILLISECONDS.toNanos(STUCK_MILLIS)) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        bound.end();
        timer.shutdown();
        bound.start();
        bound.end();
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }
}
