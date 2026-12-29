package dev.marregui.cdb;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// A read or an `EXPLAIN` of a materialised view that another thread drops and makes again answers, or is refused with
/// a [CdbException].
class ViewDroppedInReadTest {

    // how often the view is made and dropped: 10 to 25 seconds on a busy machine, in which tens of drops come between
    // two steps of a read
    private static final int DROPS = 100;
    // of each reader: more than it runs during the drops, so it ends by itself should they not
    private static final int READS_MAX = 10_000_000;
    // two and a half times the slowest of seven runs on a busy machine, 24 seconds; at a load of 66 it was not enough
    private static final Duration RUN_MAX = Duration.ofSeconds(60);
    private static final List<String> STATEMENTS = List.of("SELECT * FROM d", "EXPLAIN SELECT * FROM d",
            "SELECT * FROM d", "EXPLAIN SELECT * FROM d", "EXPLAIN SELECT * FROM d", "EXPLAIN SELECT * FROM d");
    // not measured: far more than the one statement a thread may still be in, or than the threads take to start; a
    // thread reported here that ends later would show it is too short
    private static final Duration STOP_MAX = Duration.ofSeconds(10);

    @TempDir
    private Path root;

    /// No statement ends in another failure, whichever step of it the drop falls in.
    @Test
    void aReadOfADroppedViewIsAnsweredOrRefused() throws Exception {
        final List<Consumer<Cdb>> reads = STATEMENTS.stream().<Consumer<Cdb>>map(sql -> cdb -> cdb.run(sql)).toList();

        assertThat(assertAnsweredOrRefused(root, "ViewDroppedInReadTest", "reader", reads))
                .as("dropped within %s", RUN_MAX).isTrue();
    }

    /// Runs each of `reads` again and again, on a thread of its own named for the test `owner` and the `kind` of read,
    /// while another thread makes and drops the view `d`; each time it answers or is refused with a [CdbException], and
    /// both happen. Returns whether every drop was made in time.
    static boolean assertAnsweredOrRefused(
            final Path root,
            final String owner,
            final String kind,
            final List<Consumer<Cdb>> reads
    ) throws InterruptedException {
        final AtomicInteger answered = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicInteger refused = new AtomicInteger();
        final AtomicBoolean stopping = new AtomicBoolean();
        final CyclicBarrier start = new CyclicBarrier(reads.size() + 1);
        final CountDownLatch dropped = new CountDownLatch(1);
        final List<Thread> threads = new ArrayList<>();
        final List<String> stuck = new ArrayList<>();
        final boolean finished;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO t VALUES ('2026-11-10', 1)");
            try {
                for (final Consumer<Cdb> read : reads) {
                    threads.add(Thread.ofPlatform().name(owner + '-' + kind + '-' + threads.size()).daemon()
                            .unstarted(() -> run(start, failure, () -> {
                                for (int i = 0; i < READS_MAX && !stopping.get(); i++) {
                                    try {
                                        read.accept(cdb);
                                        answered.incrementAndGet();
                                    } catch (final CdbException _) {
                                        refused.incrementAndGet();
                                    } catch (final RuntimeException | Error e) {
                                        failed.incrementAndGet();
                                        failure.compareAndSet(null, e);
                                    }
                                }
                            })));
                }
                threads.add(Thread.ofPlatform().name(owner + "-dropper").daemon().unstarted(() -> {
                    try {
                        run(start, failure, () -> {
                            for (int drop = 0; drop < DROPS && !stopping.get(); drop++) {
                                cdb.run("CREATE MATERIALIZED VIEW d REFRESH ON READ PARTITION BY DAY AS "
                                        + "SELECT ts, sum(v) AS s FROM t SAMPLE BY 1h");
                                cdb.run("DROP MATERIALIZED VIEW d");
                            }
                        });
                    } finally {
                        dropped.countDown();
                    }
                }));
                threads.forEach(Thread::start);
                finished = dropped.await(RUN_MAX.toSeconds(), TimeUnit.SECONDS);
            } finally {
                // no interrupt: it would close the files the store's threads share
                stopping.set(true);
                final long deadlineNanos = System.nanoTime() + STOP_MAX.toNanos();
                for (final Thread thread : threads) {
                    if (thread.getState() != Thread.State.NEW
                            && !thread.join(Duration.ofNanos(Math.max(1L, deadlineNanos - System.nanoTime())))) {
                        stuck.add(thread.getName());
                    }
                }
            }
        }
        final String ends = "[drops=" + DROPS + ", finished=" + finished + ", answered=" + answered + ", refused="
                + refused + ", failed=" + failed + ']';
        System.out.println(owner + ' ' + ends);
        assertThat(failure.get()).as("the first failure %s", ends).isNull();
        assertThat(stuck).as("threads still running").isEmpty();
        assertThat(answered.get()).as("reads answered").isPositive();
        assertThat(refused.get()).as("reads refused").isPositive();
        return finished;
    }

    // work, once every thread is there; what ends it otherwise is kept as the failure
    private static void run(
            final CyclicBarrier start,
            final AtomicReference<Throwable> failure,
            final Runnable work
    ) {
        try {
            start.await(STOP_MAX.toSeconds(), TimeUnit.SECONDS);
            work.run();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            failure.compareAndSet(null, e);
        } catch (final BrokenBarrierException | TimeoutException | RuntimeException | Error e) {
            failure.compareAndSet(null, e);
        }
    }
}
