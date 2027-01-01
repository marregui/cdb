package dev.marregui.cdb.internal.exec.pool;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A pool closed by the thread of one of its own frames, and a job whose frames are asked for out of order.
class QueryPoolEdgesTest {

    private static final long WAIT_SECONDS = 10L;

    /// A frame that closes its own pool does not wait for itself: its job ends, and a later job runs on its consumer.
    @Test
    void aFrameMayCloseItsPool() throws InterruptedException {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<Thread> closer = new AtomicReference<>();
        try (final QueryPool pool = QueryPool.of(1)) {
            final QueryContext ctx = new QueryContext(null, pool);
            try (final Job<Integer> job = pool.submit(1, frame -> {
                end(pool);
                closer.set(Thread.currentThread());
                done.countDown();
                return frame + 41;
            }, ctx)) {
                assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                assertThat(job.await(0)).isEqualTo(41);
            }
            assertThat(closer.get()).isNotSameAs(Thread.currentThread());
            try (final Job<Thread> later = pool.submit(1, _ -> Thread.currentThread(), ctx)) {
                assertThat(later.await(0)).isSameAs(Thread.currentThread());
            }
        }
    }

    /// Frames asked for from the last to the first, and a second time, answer each its own result and run once.
    @Test
    void framesAnswerInAnyOrder() {
        final int frames = 5;
        final int[] runs = new int[frames];
        try (final QueryPool pool = QueryPool.of(0);
                final Job<Integer> job = pool.submit(frames, frame -> {
                    runs[frame]++;
                    return frame * 10;
                }, new QueryContext(null, pool))) {
            for (int frame = frames - 1; frame >= 0; frame--) {
                assertThat(job.await(frame)).isEqualTo(frame * 10);
            }
            assertThatThrownBy(() -> job.await(frames)).isInstanceOf(IndexOutOfBoundsException.class);
        }
        assertThat(runs).containsOnly(1);
    }

    private static void end(final QueryPool pool) {
        pool.close();
    }
}
