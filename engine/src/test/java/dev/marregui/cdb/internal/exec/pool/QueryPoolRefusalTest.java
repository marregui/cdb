package dev.marregui.cdb.internal.exec.pool;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the query pool refuses, and what it does at its limits: more jobs than its queue holds, and an interrupt of the
/// thread that closes it or of one of its workers.
class QueryPoolRefusalTest {

    private static final long WAIT_SECONDS = 10L;

    /// A negative size or frame count and a frame the job does not have are refused, naming the value.
    @Test
    void valuesOutOfRangeAreRefused() {
        assertThatThrownBy(() -> QueryPool.of(-1)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("refuse negative query threads [threads=-1]");
        assertThatThrownBy(() -> QueryPool.configure(-1)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("refuse negative query threads [threads=-1]");
        try (final QueryPool pool = QueryPool.of(0)) {
            final QueryContext ctx = new QueryContext(null, pool);
            assertThatThrownBy(() -> pool.submit(-1, frame -> frame, ctx))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("refuse negative frame count [frames=-1]");
            try (final Job<Integer> job = pool.submit(2, frame -> frame, ctx)) {
                assertThat(job.frames()).isEqualTo(2);
                for (final int frame : new int[] {-1, 2}) {
                    assertThatThrownBy(() -> job.await(frame)).isInstanceOf(IndexOutOfBoundsException.class)
                            .hasMessage("frame out of range [frame=" + frame + ", frames=2]");
                }
            }
        }
    }

    /// The process's pool keeps its size once it runs and stays usable after a close, which is the process's to end.
    @Test
    void theSharedPoolIsNeitherResizedNorClosed() {
        final QueryPool shared = QueryPool.shared();
        assertThatThrownBy(() -> QueryPool.configure(shared.threads() + 1)).isInstanceOf(IllegalStateException.class)
                .hasMessage("refuse resize of a started query pool [threads=" + shared.threads() + ", asked="
                        + (shared.threads() + 1) + ']');
        QueryPool.configure(shared.threads());
        shared.close();
        assertThat(QueryPool.shared()).isSameAs(shared);
        try (final Job<Integer> job = shared.submit(1, frame -> frame + 41, new QueryContext(null, shared))) {
            assertThat(job.await(0)).isEqualTo(41);
        }
    }

    /// Jobs past the queue's limit run on their consumers: every one answers while the one worker is held.
    @Test
    void jobsPastTheQueuesLimitAnswer() throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try (final QueryPool pool = QueryPool.of(1)) {
            final QueryContext ctx = new QueryContext(null, pool);
            final List<Job<Integer>> jobs = new ArrayList<>();
            jobs.add(pool.submit(1, frame -> {
                held.countDown();
                return await(release) ? frame : -1;
            }, ctx));
            assertThat(held.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < QueryPool.MAX_JOBS + 2; i++) {
                final int answer = i;
                jobs.add(pool.submit(1, _ -> answer, ctx));
            }
            for (int i = QueryPool.MAX_JOBS + 1; i >= 0; i--) {
                assertThat(jobs.get(i + 1).await(0)).isEqualTo(i);
            }
            release.countDown();
            assertThat(jobs.getFirst().await(0)).isZero();
            jobs.forEach(Job::close);
        } finally {
            release.countDown();
        }
    }

    /// An interrupt ends the wait of a pool's close, which keeps the thread's interrupt status; a second close does
    /// nothing.
    @Test
    void anInterruptedCloseKeepsTheInterrupt() throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean interrupted = new AtomicBoolean();
        final QueryPool pool = QueryPool.of(1);
        try (final Job<Boolean> job = pool.submit(1, _ -> {
            held.countDown();
            return await(release);
        }, new QueryContext(null, pool))) {
            assertThat(held.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            final Thread closer = Thread.ofPlatform().name("pool-closer").start(() -> {
                Thread.currentThread().interrupt();
                pool.close();
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            assertThat(closer.join(Duration.ofSeconds(WAIT_SECONDS))).isTrue();
            assertThat(interrupted).isTrue();
            release.countDown();
            assertThat(job.await(0)).isTrue();
        } finally {
            release.countDown();
            pool.close();
        }
    }

    /// A worker interrupted from outside ends; the frames left run on their consumer.
    @Test
    void anInterruptedWorkerEndsAndTheConsumerGoesOn() throws InterruptedException {
        try (final QueryPool pool = QueryPool.of(1)) {
            final QueryContext ctx = new QueryContext(null, pool);
            final AtomicReference<Thread> worker = new AtomicReference<>();
            final CountDownLatch seen = new CountDownLatch(1);
            try (final Job<Integer> job = pool.submit(1, frame -> {
                worker.set(Thread.currentThread());
                seen.countDown();
                return frame;
            }, ctx)) {
                assertThat(seen.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                assertThat(job.await(0)).isZero();
            }
            worker.get().interrupt();
            assertThat(worker.get().join(Duration.ofSeconds(WAIT_SECONDS))).isTrue();
            try (final Job<Integer> job = pool.submit(3, frame -> frame * 2, ctx)) {
                assertThat(List.of(job.await(0), job.await(1), job.await(2))).containsExactly(0, 2, 4);
            }
        }
    }

    // true once the latch opens, false after the wait's bound
    private static boolean await(final CountDownLatch latch) {
        try {
            return latch.await(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
