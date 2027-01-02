package dev.marregui.cdb.internal.exec.pool;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/// The query pool hands every frame's partial back in frame order, whatever its size, runs each frame exactly once,
/// on a worker or on the awaiting thread, and stops a job's frames at its first failure, its cancel or its close.
/// Its workers are platform daemon threads named `cdb-query-<n>`, started at the first submit and ended by the
/// close. The race hunt's seed is in the output; replay with `-Dcdb.pool.seed=<seed>`.
@Timeout(120)
class QueryPoolTest {

    /// Ten seconds only bounds a hung test; every wait here ends in milliseconds when the pool works.
    private static final long TIMEOUT_SECONDS = 10L;
    /// How long a test waits to see that something does not happen: long against a worker's next claim (micros).
    private static final long ABSENCE_MILLIS = 200L;
    private static final long SEED = Long.getLong("cdb.pool.seed", System.nanoTime());
    private static final String WORKER = "cdb-query-";

    /// Frame `f`'s partial is the one the consumer reads at `await(f)` at 0, 1, 3 and 11 workers, the earlier frames
    /// running longer so they end after the later ones; with no worker every frame runs on the awaiting thread.
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3, 11})
    void partialsComeInFrameOrderAtEveryPoolSize(final int threads) {
        final int frames = 500;
        final Set<String> runners = ConcurrentHashMap.newKeySet();
        try (final QueryPool pool = QueryPool.of(threads);
             final Job<Long> job = pool.submit(frames, f -> {
                 runners.add(Thread.currentThread().getName());
                 spin(4 * (frames - f));
                 return f * 31L + 7L;
             }, context(pool, null))) {
            for (int f = 0; f < frames; f++) {
                assertThat(job.await(f)).isEqualTo(f * 31L + 7L);
            }
        }
        if (threads == 0) {
            assertThat(runners).containsExactly(Thread.currentThread().getName());
        }
    }

    /// With the one worker held by another job, every frame of a new job runs on its awaiting thread instead of
    /// waiting for the pool.
    @Test
    void theAwaiterRunsTheFramesWhileThePoolIsBusy() throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final List<String> runners = new CopyOnWriteArrayList<>();
        try (final QueryPool pool = QueryPool.of(1);
             final Job<String> blocker = pool.submit(1, _ -> {
                 held.countDown();
                 awaitLatch(release);
                 return Thread.currentThread().getName();
             }, context(pool, null))) {
            try {
                assertThat(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
                try (final Job<Integer> job = pool.submit(3, f -> {
                    runners.add(Thread.currentThread().getName());
                    return f;
                }, context(pool, null))) {
                    for (int f = 0; f < 3; f++) {
                        assertThat(job.await(f)).isEqualTo(f);
                    }
                }
            } finally {
                release.countDown();
            }
            assertThat(blocker.await(0)).startsWith(WORKER);
        }
        assertThat(runners).hasSize(3).containsOnly(Thread.currentThread().getName());
    }

    /// With no worker, frame 3's failure, a `RuntimeException` or an `Error`, is thrown by its await and by every
    /// later await, the same instance, and no frame after it starts.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theFirstFailureOnTheAwaiterIsThrownByEveryAwait(final boolean error) {
        final Throwable failure = failure(error);
        final AtomicInteger started = new AtomicInteger();
        try (final QueryPool pool = QueryPool.of(0);
             final Job<Integer> job = pool.submit(10, f -> {
                 started.incrementAndGet();
                 if (f == 3) {
                     throw unchecked(failure);
                 }
                 return f;
             }, context(pool, null))) {
            for (int f = 0; f < 3; f++) {
                assertThat(job.await(f)).isEqualTo(f);
            }
            assertThatThrownBy(() -> job.await(3)).isSameAs(failure);
            assertThatThrownBy(() -> job.await(4)).isSameAs(failure);
            assertThatThrownBy(() -> job.await(9)).isSameAs(failure);
            assertThatThrownBy(() -> job.await(0)).isSameAs(failure);
        }
        assertThat(started).hasValue(4);
    }

    /// A worker's failure of frame 0, a `RuntimeException` or an `Error`, stops the job: the worker starts none of
    /// its other frames, and every await throws that failure.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWorkersFailureStopsTheJobsFrames(final boolean error) throws InterruptedException {
        final Throwable failure = failure(error);
        final CountDownLatch first = new CountDownLatch(1);
        final CountDownLatch fail = new CountDownLatch(1);
        final CountDownLatch another = new CountDownLatch(1);
        try (final QueryPool pool = QueryPool.of(1);
             final Job<Integer> job = pool.submit(1_000, f -> {
                 if (f == 0) {
                     first.countDown();
                     awaitLatch(fail);
                     throw unchecked(failure);
                 }
                 another.countDown();
                 return f;
             }, context(pool, null))) {
            try {
                assertThat(first.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            } finally {
                fail.countDown();
            }
            assertThatThrownBy(() -> job.await(0)).isSameAs(failure);
            assertThat(another.await(ABSENCE_MILLIS, TimeUnit.MILLISECONDS)).isFalse();
            assertThatThrownBy(() -> job.await(500)).isSameAs(failure);
            assertThatThrownBy(() -> job.await(999)).isSameAs(failure);
        }
        assertThat(another.getCount()).isEqualTo(1L);
    }

    /// A job cancelled while it waits behind a held worker runs none of its frames: the worker passes over them to the
    /// next job, and the job's await throws the cancel.
    @Test
    void aCancelReachesTheQueuedFrames() throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch nextRan = new CountDownLatch(1);
        final AtomicInteger ran = new AtomicInteger();
        final AtomicReference<String> nextRunner = new AtomicReference<>();
        final CdbCancel cancel = new CdbCancel();
        try (final QueryPool pool = QueryPool.of(1);
             final Job<Integer> blocker = pool.submit(1, f -> {
                 held.countDown();
                 awaitLatch(release);
                 return f;
             }, context(pool, null))) {
            try {
                assertThat(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            } catch (final InterruptedException e) {
                release.countDown();
                throw e;
            }
            try (final Job<Integer> cancelled = pool.submit(100, f -> {
                ran.incrementAndGet();
                return f;
            }, context(pool, cancel));
                 final Job<Integer> next = pool.submit(1, f -> {
                     nextRunner.set(Thread.currentThread().getName());
                     nextRan.countDown();
                     return f;
                 }, context(pool, null))) {
                cancel.cancel();
                release.countDown();
                assertThat(nextRan.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
                assertThat(nextRunner.get()).startsWith(WORKER);
                assertThat(ran).hasValue(0);
                assertThatThrownBy(() -> cancelled.await(0)).isInstanceOf(CdbException.class);
                assertThatThrownBy(() -> cancelled.await(99)).isInstanceOf(CdbException.class);
                assertThat(next.await(0)).isZero();
                assertThat(blocker.await(0)).isZero();
            }
        }
        assertThat(ran).hasValue(0);
    }

    /// A job's close returns only once the frames its workers run have ended.
    @Test
    void closeWaitsForTheFramesInFlight() throws InterruptedException {
        final CountDownLatch started = new CountDownLatch(3);
        final CountDownLatch gate = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final AtomicInteger ended = new AtomicInteger();
        final AtomicInteger endedAtClose = new AtomicInteger(-1);
        try (final QueryPool pool = QueryPool.of(3)) {
            final Job<Integer> job = pool.submit(3, f -> {
                started.countDown();
                awaitLatch(gate);
                ended.incrementAndGet();
                return f;
            }, context(pool, null));
            // the closer starts once every frame runs: a close stops claims, so a frame not yet claimed never starts
            final Thread closer;
            try {
                assertThat(started.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
                closer = Thread.ofPlatform().name("query-pool-test-closer").start(() -> {
                    job.close();
                    endedAtClose.set(ended.get());
                    closed.countDown();
                });
                assertThat(closed.await(ABSENCE_MILLIS, TimeUnit.MILLISECONDS)).isFalse();
            } finally {
                gate.countDown();
            }
            assertThat(closed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            assertThat(closer.join(Duration.ofSeconds(TIMEOUT_SECONDS))).isTrue();
        }
        assertThat(endedAtClose).hasValue(3);
    }

    /// A job closed while its one worker runs frame 0 skips the frames not yet started.
    @Test
    void closeSkipsTheFramesNotStarted() throws InterruptedException {
        final CountDownLatch first = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final AtomicInteger started = new AtomicInteger();
        final AtomicBoolean closeReturned = new AtomicBoolean();
        try (final QueryPool pool = QueryPool.of(1)) {
            final Job<Integer> job = pool.submit(10, f -> {
                started.incrementAndGet();
                if (f == 0) {
                    first.countDown();
                    awaitLatch(gate);
                }
                return f;
            }, context(pool, null));
            final Thread closer;
            try {
                assertThat(first.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
                closer = Thread.ofPlatform().name("query-pool-test-closer").start(() -> {
                    job.close();
                    closeReturned.set(true);
                });
                // parked on the job, the close has stopped the frames and waits for frame 0
                assertEventually(() -> closer.getState() == Thread.State.TIMED_WAITING
                        && LockSupport.getBlocker(closer) == job, "the close waiting for frame 0");
            } finally {
                gate.countDown();
            }
            assertThat(closer.join(Duration.ofSeconds(TIMEOUT_SECONDS))).isTrue();
            assertThat(closeReturned).isTrue();
            assertThat(started).hasValue(1);
        }
    }

    /// An await after the job's close is refused, and a second close returns.
    @Test
    void anAwaitAfterCloseIsRefused() {
        try (final QueryPool pool = QueryPool.of(0)) {
            final Job<Integer> job = pool.submit(2, f -> f, context(pool, null));
            assertThat(job.await(0)).isZero();
            job.close();
            job.close();
            assertThatThrownBy(() -> job.await(1)).isInstanceOf(IllegalStateException.class);
        }
    }

    /// Frame 7 fails on a worker before frame 2 ends: frames 0 and 1 still answer, and frame 2's own failure, the
    /// lower one, is what the awaits from 2 on throw, as the serial run would; then with frame 7's failure alone,
    /// frames 0 to 6 answer. At 6 and 11 workers, so frame 7 is in the window while frame 2 runs.
    @ParameterizedTest
    @ValueSource(ints = {6, 11})
    void theLowestFailedFrameIsTheFailureAndTheFramesBeforeItAnswer(final int threads) throws InterruptedException {
        final RuntimeException late = new IllegalStateException("frame 7 failed");
        final RuntimeException early = new IllegalStateException("frame 2 failed");
        final CountDownLatch lateFailed = new CountDownLatch(1);
        try (final QueryPool pool = QueryPool.of(threads);
             final Job<Integer> job = pool.submit(10, f -> {
                 if (f == 7) {
                     lateFailed.countDown();
                     throw late;
                 }
                 if (f == 2) {
                     awaitLatch(lateFailed);
                     throw early;
                 }
                 return f;
             }, context(pool, null))) {
            assertThat(job.await(0)).isZero();
            assertThat(job.await(1)).isEqualTo(1);
            assertThatThrownBy(() -> job.await(2)).isSameAs(early);
            assertThatThrownBy(() -> job.await(3)).isSameAs(early);
        }
        // with the failure at 7 alone, frames 0 to 6 answer
        try (final QueryPool pool = QueryPool.of(threads);
             final Job<Integer> job = pool.submit(10, f -> {
                 if (f == 7) {
                     lateFailed.countDown();
                     throw late;
                 }
                 return f;
             }, context(pool, null))) {
            for (int f = 0; f < 7; f++) {
                assertThat(job.await(f)).isEqualTo(f);
            }
            assertThatThrownBy(() -> job.await(7)).isSameAs(late);
        }
    }

    /// A frame that submits a job of its own and awaits it, on a pool of one worker, ends: the nested frames run on
    /// the awaiting worker rather than wait for the pool.
    @Test
    void aFrameThatAwaitsANestedJobOnAPoolOfOneEnds() {
        try (final QueryPool pool = QueryPool.of(1);
             final Job<Integer> outer = pool.submit(4, f -> {
                 try (final Job<Integer> inner = pool.submit(3, g -> f * 10 + g, context(pool, null))) {
                     return inner.await(0) + inner.await(1) + inner.await(2);
                 }
             }, context(pool, null))) {
            for (int f = 0; f < 4; f++) {
                assertThat(outer.await(f)).isEqualTo(30 * f + 3);
            }
        }
    }

    /// A job submitted to a closed pool runs every frame on its awaiting thread.
    @Test
    void aSubmitAfterCloseRunsOnTheAwaiter() {
        final Set<String> runners = ConcurrentHashMap.newKeySet();
        final QueryPool pool = QueryPool.of(2);
        pool.close();
        try (final Job<Integer> job = pool.submit(5, f -> {
            runners.add(Thread.currentThread().getName());
            return f;
        }, context(pool, null))) {
            for (int f = 0; f < 5; f++) {
                assertThat(job.await(f)).isEqualTo(f);
            }
        }
        assertThat(runners).containsExactly(Thread.currentThread().getName());
    }

    /// Workers run at most the pool's threads plus one frames past the last one awaited, so the partials held ahead
    /// of the merge stay bounded.
    @Test
    void workersRunAtMostTheWindowPastTheAwaitedFrame() {
        final int threads = 3;
        final AtomicInteger highest = new AtomicInteger(-1);
        try (final QueryPool pool = QueryPool.of(threads);
             final Job<Integer> job = pool.submit(100, f -> {
                 highest.accumulateAndGet(f, Math::max);
                 return f;
             }, context(pool, null))) {
            assertThat(job.await(0)).isZero();
            assertEventually(() -> highest.get() >= threads + 1, "the window's frames ran");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(ABSENCE_MILLIS));
            // awaited is 1 after await(0): frames below 1 + threads + 1 may run, no further
            assertThat(highest.get()).isEqualTo(threads + 1);
        }
    }

    /// While the results are small, three workers run twelve frames and one more past the last one awaited, and no
    /// further; from a result that is not, one each and one more, to the job's end.
    @Test
    void workersRunFurtherAheadWhileTheResultsAreSmall() {
        final int threads = 3;
        final int large = 20;
        final AtomicInteger highest = new AtomicInteger(-1);
        try (final QueryPool pool = QueryPool.of(threads);
             final Job<Integer> job = pool.submit(100, f -> {
                 highest.accumulateAndGet(f, Math::max);
                 return f;
             }, context(pool, null), f -> f != large)) {
            assertThat(job.await(0)).isZero();
            // awaited is 1: frames below 1 + 4 * threads + 1 may run
            final int wide = 1 + 4 * threads;
            assertEventually(() -> highest.get() >= wide, "the wide window's frames ran");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(ABSENCE_MILLIS));
            assertThat(highest.get()).isEqualTo(wide);
            for (int f = 1; f <= 40; f++) {
                assertThat(job.await(f)).isEqualTo(f);
            }
            assertEventually(() -> highest.get() >= 41 + threads, "the narrow window's frames ran");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(ABSENCE_MILLIS));
            assertThat(highest.get()).isEqualTo(41 + threads);
        }
    }

    /// While the only worker holds the frame awaited and the results are small, the consumer runs every other frame of
    /// the window: here the last of them lets the held one go.
    @Test
    void aConsumerRunsTheFreeFramesWhileAWorkerHoldsItsOwn() throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final Map<Integer, Thread> runners = new ConcurrentHashMap<>();
        try (final QueryPool pool = QueryPool.of(1);
             final Job<Integer> job = pool.submit(40, f -> {
                 runners.put(f, Thread.currentThread());
                 if (f == 0) {
                     held.countDown();
                     awaitLatch(gate);
                 } else if (f == 5) {
                     gate.countDown();
                 }
                 return f;
             }, context(pool, null), _ -> true)) {
            try {
                assertThat(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
                assertThat(job.await(0)).isZero();
                assertThat(runners.get(0)).isNotSameAs(Thread.currentThread());
                // awaited is 1 and the window 4 * 1 + 1: frames below 6
                for (int f = 1; f <= 5; f++) {
                    assertThat(runners.get(f)).as("runner of frame %d", f).isSameAs(Thread.currentThread());
                }
                for (int f = 1; f < 40; f++) {
                    assertThat(job.await(f)).isEqualTo(f);
                }
            } finally {
                gate.countDown();
            }
        }
    }

    /// A consumer whose frame a worker holds waits for it, and runs no other, in a job of results that are not small
    /// and in one of ordinary results.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aConsumerWaitsWhereTheResultsAreNotSmall(final boolean asked) throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final Set<Integer> ran = ConcurrentHashMap.newKeySet();
        final AtomicInteger answer = new AtomicInteger(-1);
        final IntFunction<Integer> work = f -> {
            ran.add(f);
            if (f == 1) {
                held.countDown();
                awaitLatch(gate);
            }
            return f;
        };
        try (final QueryPool pool = QueryPool.of(1);
             final Job<Integer> job = asked ? pool.submit(40, work, context(pool, null), _ -> false)
                     : pool.submit(40, work, context(pool, null))) {
            try {
                // the worker then has frame 0 behind it, whose result narrowed the window where the job asks
                assertThat(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
                assertThat(job.await(0)).isZero();
                final Thread consumer = Thread.ofPlatform().name("query-pool-test-consumer")
                        .start(() -> answer.set(job.await(1)));
                assertEventually(() -> LockSupport.getBlocker(consumer) == job, "the consumer parked for its frame");
                assertThat(ran).containsExactlyInAnyOrder(0, 1);
                gate.countDown();
                assertThat(consumer.join(Duration.ofSeconds(TIMEOUT_SECONDS))).isTrue();
                assertThat(answer).hasValue(1);
            } finally {
                gate.countDown();
            }
        }
    }

    /// The consumer takes no further frame once its own is done, or once it is interrupted: here the frame it runs
    /// beside its own sees to either.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aConsumerStopsRunningOtherFrames(final boolean interrupted) throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(1);
        final Thread consumer = Thread.currentThread();
        final AtomicReference<Thread> worker = new AtomicReference<>();
        final Set<Integer> byConsumer = ConcurrentHashMap.newKeySet();
        try (final QueryPool pool = QueryPool.of(1);
             final Job<Integer> job = pool.submit(6, f -> {
                 if (Thread.currentThread() == consumer) {
                     byConsumer.add(f);
                     if (interrupted) {
                         consumer.interrupt();
                     } else {
                         gate.countDown();
                         // the worker is past frame 0 once it has begun its next one
                         assertEventually(() -> worker.get() != null, "the worker went on");
                     }
                 } else if (f == 0) {
                     held.countDown();
                     awaitLatch(gate);
                 } else {
                     // held here, so that frames are left for a consumer that would go on
                     worker.set(Thread.currentThread());
                     awaitLatch(end);
                 }
                 return f;
             }, context(pool, null), _ -> true)) {
            try {
                assertThat(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
                if (interrupted) {
                    assertThatThrownBy(() -> job.await(0)).isInstanceOf(CdbException.class);
                    assertThat(Thread.interrupted()).isTrue();
                } else {
                    assertThat(job.await(0)).isZero();
                }
                assertThat(byConsumer).containsExactly(1);
            } finally {
                gate.countDown();
                end.countDown();
            }
        }
    }

    /// The consumer does not wait for memory in a frame it runs beside its own, as only its merge gives back what the
    /// frames done hold: the frame is left, and runs again in its turn, when there is room.
    @Test
    void aConsumerLeavesAFrameThatFindsNoRoomToItsTurn() throws InterruptedException {
        final long freeBytes = 1L << 20;
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final AtomicInteger firstRuns = new AtomicInteger();
        final int merged = QueryMemory.scoped(budget, () -> {
            QueryMemory.current().add(freeBytes);
            try (final QueryPool pool = QueryPool.of(1);
                 final Job<QueryMemory.Holding> job = pool.submit(2, f -> {
                     final QueryMemory.Holding holding = QueryMemory.hold();
                     if (f == 0) {
                         holding.set(600L);
                         held.countDown();
                         awaitLatch(gate);
                     } else {
                         // the second run comes after the merge of frame 0
                         firstRuns.incrementAndGet();
                         gate.countDown();
                         holding.set(600L);
                     }
                     return holding;
                 }, context(pool, null), _ -> true)) {
                awaitLatch(held);
                job.await(0).release();
                job.await(1).release();
                return 2;
            } finally {
                gate.countDown();
            }
        });
        assertThat(merged).isEqualTo(2);
        assertThat(firstRuns).hasValue(2);
    }

    /// A cancel that comes while the consumer runs another frame ends its await after that frame: it starts no more.
    @Test
    void aCancelStopsAConsumerThatRunsOtherFrames() throws InterruptedException {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final CdbCancel cancel = new CdbCancel();
        final Set<Integer> ran = ConcurrentHashMap.newKeySet();
        try (final QueryPool pool = QueryPool.of(1);
             final Job<Integer> job = pool.submit(40, f -> {
                 ran.add(f);
                 if (f == 0) {
                     held.countDown();
                     awaitLatch(gate);
                 } else if (f == 2) {
                     cancel.cancel();
                 }
                 return f;
             }, context(pool, cancel), _ -> true)) {
            try {
                assertThat(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> job.await(0)).isInstanceOf(CdbException.class);
                assertThat(ran).containsExactlyInAnyOrder(0, 1, 2);
            } finally {
                gate.countDown();
            }
        }
    }

    /// An interrupted await keeps the interrupt status and reports cancellation if the statement was cancelled.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInterruptedAwaitFailsTheJobAndKeepsTheInterrupt(final boolean cancelled) throws Exception {
        final CountDownLatch first = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final CdbCancel cancel = new CdbCancel();
        final AtomicReference<CdbException> thrown = new AtomicReference<>();
        final AtomicBoolean interruptKept = new AtomicBoolean();
        try (final QueryPool pool = QueryPool.of(1);
             final Job<Integer> job = pool.submit(1, f -> {
                 first.countDown();
                 awaitLatch(gate);
                 return f;
             }, context(pool, cancel))) {
            try {
                assertThat(first.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
                final Field field = QueryPool.class.getDeclaredField("lock");
                field.setAccessible(true);
                final ReentrantLock advance = (ReentrantLock) field.get(pool);
                final Thread consumer = Thread.ofPlatform().name("query-pool-test-consumer").unstarted(() -> {
                    try {
                        job.await(0);
                    } catch (final CdbException e) {
                        thrown.set(e);
                        interruptKept.set(Thread.currentThread().isInterrupted());
                    }
                });
                // Hold the consumer in advanced(), after its first token check and before its frame wait.
                advance.lock();
                try {
                    consumer.start();
                    assertEventually(() -> advance.hasQueuedThread(consumer), "the consumer passed its first check");
                    if (cancelled) {
                        cancel.cancel();
                    }
                    consumer.interrupt();
                } finally {
                    advance.unlock();
                }
                assertThat(consumer.join(Duration.ofSeconds(TIMEOUT_SECONDS))).isTrue();
            } finally {
                gate.countDown();
            }
            final CdbException failure = thrown.get();
            assertThat(failure).isNotNull();
            assertThat(failure.isCancellation()).isEqualTo(cancelled);
            assertThat(interruptKept).isTrue();
            assertThatThrownBy(() -> job.await(0)).isSameAs(thrown.get());
        }
    }

    /// A pool starts its workers at its first submit, not before, as platform daemon threads named `cdb-query-<n>`,
    /// and none of them is alive once it has closed; a pool of no worker starts none.
    @Test
    void workersStartAtTheFirstSubmitAreNamedAndEndAtClose() {
        final Set<Thread> before = Set.copyOf(Thread.getAllStackTraces().keySet());
        final List<Thread> workers;
        try (final QueryPool none = QueryPool.of(0);
             final Job<Integer> job = none.submit(4, f -> f, context(none, null))) {
            for (int f = 0; f < 4; f++) {
                assertThat(job.await(f)).isEqualTo(f);
            }
            assertThat(newWorkers(before)).isEmpty();
        }
        try (final QueryPool pool = QueryPool.of(3)) {
            assertThat(newWorkers(before)).isEmpty();
            try (final Job<Integer> job = pool.submit(8, f -> f, context(pool, null))) {
                for (int f = 0; f < 8; f++) {
                    assertThat(job.await(f)).isEqualTo(f);
                }
            }
            workers = newWorkers(before);
            assertThat(workers).hasSize(3).allSatisfy(t -> {
                assertThat(t.getName()).matches("cdb-query-\\d+");
                assertThat(t.isDaemon()).isTrue();
                assertThat(t.isVirtual()).isFalse();
            });
        }
        assertThat(workers).noneMatch(Thread::isAlive);
        assertThat(newWorkers(before)).isEmpty();
    }

    /// 1,000 seeded rounds of 4 consumers each submitting a job of 1 to 48 frames of random length to one pool of 3
    /// workers at once: every frame runs exactly once and every await reads its own frame's partial, also where the
    /// consumers run other frames than their own.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentJobsLoseAndRepeatNoFrame(final boolean small) throws InterruptedException {
        System.out.println("concurrentJobsLoseAndRepeatNoFrame small=" + small + " seed=" + SEED);
        final int consumers = 4;
        final int rounds = 1_000;
        final CyclicBarrier start = new CyclicBarrier(consumers);
        final CountDownLatch done = new CountDownLatch(consumers);
        final AtomicInteger wrong = new AtomicInteger();
        final AtomicInteger lost = new AtomicInteger();
        final AtomicInteger repeated = new AtomicInteger();
        final Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
        final List<Thread> threads = new ArrayList<>();
        try (final QueryPool pool = QueryPool.of(3)) {
            for (int c = 0; c < consumers; c++) {
                final int id = c;
                final Random random = new Random(SEED + id);
                threads.add(Thread.ofPlatform().name("query-pool-test-consumer-" + id).start(() -> {
                    try {
                        for (int r = 0; r < rounds; r++) {
                            start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                            final int frames = 1 + random.nextInt(48);
                            final int[] spins = new int[frames];
                            for (int f = 0; f < frames; f++) {
                                spins[f] = random.nextInt(2_000);
                            }
                            final AtomicIntegerArray runs = new AtomicIntegerArray(frames);
                            final int base = (id * rounds + r) * 64;
                            final IntFunction<Integer> work = f -> {
                                runs.incrementAndGet(f);
                                spin(spins[f]);
                                return base + f;
                            };
                            try (final Job<Integer> job = small
                                    ? pool.submit(frames, work, context(pool, null), _ -> true)
                                    : pool.submit(frames, work, context(pool, null))) {
                                for (int f = 0; f < frames; f++) {
                                    if (job.await(f) != base + f) {
                                        wrong.incrementAndGet();
                                    }
                                }
                            }
                            for (int f = 0; f < frames; f++) {
                                final int n = runs.get(f);
                                if (n == 0) {
                                    lost.incrementAndGet();
                                } else if (n > 1) {
                                    repeated.incrementAndGet();
                                }
                            }
                        }
                    } catch (final Throwable t) {
                        failures.add(t);
                    } finally {
                        done.countDown();
                    }
                }));
            }
            assertThat(done.await(100, TimeUnit.SECONDS)).isTrue();
        }
        for (final Thread t : threads) {
            assertThat(t.join(Duration.ofSeconds(TIMEOUT_SECONDS))).isTrue();
        }
        assertThat(failures).as("seed=" + SEED).isEmpty();
        assertThat(wrong).as("seed=" + SEED).hasValue(0);
        assertThat(lost).as("seed=" + SEED).hasValue(0);
        assertThat(repeated).as("seed=" + SEED).hasValue(0);
    }

    private static QueryContext context(final QueryPool pool, final CdbCancel cancel) {
        return new QueryContext(cancel, pool);
    }

    // a frame's stand-in work, which the JIT keeps
    private static void spin(final int iterations) {
        for (int i = 0; i < iterations; i++) {
            Thread.onSpinWait();
        }
    }

    private static void awaitLatch(final CountDownLatch latch) {
        try {
            if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("time out waiting for the test's gate");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for the test's gate", e);
        }
    }

    private static void assertEventually(final BooleanSupplier condition, final String what) {
        final long start = System.nanoTime();
        final long boundNanos = TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        long backoffNanos = TimeUnit.MICROSECONDS.toNanos(100L);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - start - boundNanos > 0L) {
                fail("condition not reached [what=" + what + ", waitSeconds=" + TIMEOUT_SECONDS + ']');
            }
            LockSupport.parkNanos(backoffNanos);
            backoffNanos = Math.min(backoffNanos * 2L, TimeUnit.MILLISECONDS.toNanos(10L));
        }
    }

    private static Throwable failure(final boolean error) {
        return error ? new AssertionError("frame failed") : new IllegalStateException("frame failed");
    }

    private static RuntimeException unchecked(final Throwable failure) {
        if (failure instanceof final Error e) {
            throw e;
        }
        return (RuntimeException) failure;
    }

    // the live cdb-query threads started since the snapshot
    private static List<Thread> newWorkers(final Set<Thread> before) {
        final List<Thread> out = new ArrayList<>();
        for (final Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith(WORKER) && !before.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }
}
