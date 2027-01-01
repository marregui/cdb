package dev.marregui.cdb.internal.server.ingest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.server.RecordingAppender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/// The queue of `/write` batches in front of recording appenders: one commit per table at a time, the batches queued
/// meanwhile written together in the next one, tables committed in parallel, a refused row failing only its own
/// request, and a close that commits what is queued and refuses what comes after.
class CommitQueueTest {

    /// Ten seconds only bounds a hung test; every wait here ends in milliseconds when the queue works.
    private static final long TIMEOUT_SECONDS = 10L;

    /// The batches queued while a table's commit runs go into its next commit together: one appender, one flush.
    @Test
    void batchesQueuedDuringACommitShareTheNext() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final Appenders appenders = new Appenders(release);
        final CommitQueue queue = new CommitQueue(appenders);
        final Writers writers = new Writers();

        writers.start(() -> queue.write(body("t", 0)));
        Waits.awaitTrue(() -> appenders.opened.size() == 1);
        for (int i = 1; i < 20; i++) {
            final int n = i;
            writers.start(() -> queue.write(body("t", n)));
        }
        Waits.awaitTrue(() -> queue.queued("t") == 19);
        release.countDown();
        writers.join();

        assertThat(writers.failures).isEmpty();
        assertThat(writers.refusals).isEmpty();
        assertThat(appenders.opened).hasSize(2);
        assertThat(appenders.opened.get(1).flushed.stream().filter(c -> c.startsWith("at(")).count()).isEqualTo(19);
        assertThat(appenders.opened).allSatisfy(a -> assertThat(a.closes()).isEqualTo(1));
    }

    /// Arrays reach the appender in the order they were written, each with its own elements, whatever the batch kept
    /// in between.
    @Test
    void arraysAreReplayed() {
        final Appenders appenders = new Appenders(() -> { });
        final CommitQueue.Body body = new CommitQueue.Body();
        body.table("t").doubleArrayColumn("d", new double[] {1.5, Double.NaN}).longArrayColumn("l", new long[] {7L})
                .at(1L);
        body.table("t").longArrayColumn("l", new long[0]).longColumn("v", 3L)
                .doubleArrayColumn("d", new double[] {2.5}).at(2L);

        assertThat(new CommitQueue(appenders).write(body)).isNull();

        assertThat(appenders.opened).singleElement().satisfies(a -> assertThat(a.flushed).containsExactly(
                "table(t)", "doubleArray(d=[1.5, NaN])", "longArray(l=[7])", "at(1)",
                "table(t)", "longArray(l=[])", "long(v=3)", "doubleArray(d=[2.5])", "at(2)"));
    }

    /// Two tables commit at once: each commit's flush waits for the other's at a barrier, which only meets when the
    /// two run in parallel; serialised, the first flush would time out.
    @Test
    void twoTablesCommitInParallel() throws Exception {
        final CyclicBarrier both = new CyclicBarrier(2);
        final Appenders appenders = new Appenders(() -> await(both));
        final CommitQueue parallel = new CommitQueue(appenders);
        final Writers writers = new Writers();
        final long start = System.nanoTime();

        writers.start(() -> parallel.write(body("a", 1)));
        writers.start(() -> parallel.write(body("b", 1)));
        writers.join();
        final long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(writers.failures).isEmpty();
        assertThat(writers.refusals).isEmpty();
        assertThat(both.isBroken()).isFalse();
        assertThat(tookMillis).isLessThan(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertThat(appenders.opened).hasSize(2);
        assertThat(parallel.queued("a")).isZero();
    }

    /// A row the store refuses fails only its own request, with its row in the body; the other batches of the same
    /// commit are written; the refused batch writes none of its rows.
    @Test
    void aRefusedRowFailsOnlyItsRequest() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final Appenders appenders = new Appenders(release);
        // the second commit's appender refuses its third row: the refused body's second row
        appenders.refuseAt = 3;
        final CommitQueue queue = new CommitQueue(appenders);
        final Writers writers = new Writers();

        writers.start(() -> queue.write(body("t", 0)));
        Waits.awaitTrue(() -> appenders.opened.size() == 1);
        final CommitQueue.Body twoRows = body("t", 10);
        twoRows.table("t").symbol("s", "w11").longColumn("v", 11L).at(11L);
        writers.start(() -> queue.write(body("t", 1)));
        Waits.awaitTrue(() -> queue.queued("t") == 1);
        writers.start(() -> queue.write(twoRows));
        Waits.awaitTrue(() -> queue.queued("t") == 2);
        release.countDown();
        writers.join();

        assertThat(writers.failures).isEmpty();
        assertThat(writers.refusals).singleElement().satisfies(r -> {
            assertThat(r.row()).isEqualTo(1);
            assertThat(r.cause()).isInstanceOf(CdbException.class);
        });
        assertThat(appenders.opened.get(1).flushed).containsSubsequence(
                "table(t)", "symbol(s=w1)", "long(v=1)", "at(1)");
        assertThat(appenders.opened.get(1).flushed).doesNotContain("at(10)", "at(11)");
    }

    /// Close lets the batches already queued commit, and refuses a batch queued after it.
    @Test
    void closeCommitsTheQueuedBatchesAndRefusesNewOnes() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final Appenders appenders = new Appenders(release);
        final CommitQueue queue = new CommitQueue(appenders);
        final Writers writers = new Writers();

        writers.start(() -> queue.write(body("t", 0)));
        Waits.awaitTrue(() -> appenders.opened.size() == 1);
        for (int i = 1; i <= 5; i++) {
            final int n = i;
            writers.start(() -> queue.write(body("t", n)));
        }
        Waits.awaitTrue(() -> queue.queued("t") == 5);
        queue.close();
        assertThatThrownBy(() -> queue.write(body("t", 6))).isInstanceOf(CdbException.class);
        release.countDown();
        writers.join();

        assertThat(writers.failures).isEmpty();
        assertThat(writers.refusals).isEmpty();
        assertThat(appenders.opened).hasSize(2);
        assertThat(appenders.opened.get(1).flushed.stream().filter(c -> c.startsWith("at(")).toList())
                .containsExactlyInAnyOrder("at(1)", "at(2)", "at(3)", "at(4)", "at(5)");
    }

    /// A commit that fails for a reason of the store's own fails every request it has, with that reason as the cause;
    /// the next commit of the table is a new one and writes.
    @Test
    void aFailedCommitFailsItsRequestsAndNotTheNext() {
        final AtomicInteger flushes = new AtomicInteger();
        final IllegalStateException disk = new IllegalStateException("no space");
        final Appenders appenders = new Appenders(() -> {
            if (flushes.incrementAndGet() == 1) {
                throw disk;
            }
        });
        final CommitQueue queue = new CommitQueue(appenders);

        assertThatThrownBy(() -> queue.write(body("t", 1))).isInstanceOf(IllegalStateException.class)
                .hasMessage("cannot write rows [tables=1]").hasCause(disk);

        assertThat(queue.write(body("t", 2))).isNull();
        assertThat(appenders.opened).hasSize(2).allSatisfy(a -> assertThat(a.closes()).isEqualTo(1));
        assertThat(appenders.opened.getLast().flushed)
                .containsExactly("table(t)", "symbol(s=w2)", "long(v=2)", "at(2)");
    }

    /// An `Error` in a commit ends the request that ran it, and the others of its group are told their rows are not
    /// written instead of waiting for it; a row refused in that group stays the refusal it was; the table's queue goes
    /// on.
    @Test
    void anErrorInACommitReachesEveryRequestOfIt() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger flushes = new AtomicInteger();
        final Error broken = new AssertionError("broken");
        final Appenders appenders = new Appenders(() -> {
            final int flush = flushes.incrementAndGet();
            if (flush == 1) {
                await(release);
            } else if (flush == 2) {
                throw broken;
            }
        });
        // the first row of the second commit, whichever request it is of
        appenders.refuseAt = 1;
        final CommitQueue queue = new CommitQueue(appenders);
        final Writers writers = new Writers();

        writers.start(() -> queue.write(body("t", 0)));
        Waits.awaitTrue(() -> appenders.opened.size() == 1);
        for (int i = 1; i <= 3; i++) {
            final int n = i;
            writers.start(() -> queue.write(body("t", n)));
        }
        Waits.awaitTrue(() -> queue.queued("t") == 3);
        release.countDown();
        writers.join();
        appenders.refuseAt = 0;

        // the request that ran the commit gets the error itself, even when the refused row is its own
        assertThat(writers.failures).filteredOn(failure -> failure == broken).hasSize(1);
        assertThat(writers.failures).filteredOn(failure -> failure != broken).isNotEmpty().allSatisfy(failure ->
                assertThat(failure).isInstanceOf(IllegalStateException.class)
                        .hasMessage("cannot write rows [tables=1]").hasRootCause(broken));
        assertThat(writers.refusals.size() + writers.failures.size()).isEqualTo(3);
        assertThat(queue.write(body("t", 4))).isNull();
    }

    /// A request interrupted while its rows wait for another's commit is refused, its rows are in no commit, and its
    /// thread stays interrupted; the commit it waited for is not touched.
    @Test
    void anInterruptedWaitLeavesTheQueue() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final Appenders appenders = new Appenders(release);
        final CommitQueue queue = new CommitQueue(appenders);
        final Writers writers = new Writers();
        final AtomicBoolean interrupted = new AtomicBoolean();

        writers.start(() -> queue.write(body("t", 0)));
        Waits.awaitTrue(() -> appenders.opened.size() == 1);
        final Thread waiting = writers.start(() -> {
            try {
                return queue.write(body("t", 1));
            } finally {
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        Waits.awaitTrue(() -> queue.queued("t") == 1);
        waiting.interrupt();
        assertThat(waiting.join(Duration.ofSeconds(TIMEOUT_SECONDS))).isTrue();
        release.countDown();
        writers.join();

        assertThat(writers.failures).singleElement().satisfies(failure -> assertThat(failure)
                .isInstanceOf(CdbException.class).hasMessage("refuse write interrupted before its commit [table=t]"));
        assertThat(interrupted).isTrue();
        assertThat(appenders.opened).singleElement()
                .satisfies(a -> assertThat(a.flushed).contains("at(0)").doesNotContain("at(1)"));
    }

    /// A request interrupted once another's commit has its rows still answers what became of them, and its thread stays
    /// interrupted.
    @Test
    void anInterruptedRequestWaitsForItsRunningCommit() throws Exception {
        final CountDownLatch first = new CountDownLatch(1);
        final CountDownLatch second = new CountDownLatch(1);
        final AtomicReference<Thread> committer = new AtomicReference<>();
        final AtomicInteger flushes = new AtomicInteger();
        final Appenders appenders = new Appenders(() -> {
            if (flushes.incrementAndGet() == 1) {
                await(first);
            } else {
                committer.set(Thread.currentThread());
                await(second);
            }
        });
        final CommitQueue queue = new CommitQueue(appenders);
        final Writers writers = new Writers();
        final AtomicInteger interrupted = new AtomicInteger();

        writers.start(() -> queue.write(body("t", 0)));
        Waits.awaitTrue(() -> appenders.opened.size() == 1);
        final List<Thread> group = new ArrayList<>();
        for (int i = 1; i <= 2; i++) {
            final int n = i;
            group.add(writers.start(() -> {
                final CommitQueue.Refusal refusal = queue.write(body("t", n));
                interrupted.addAndGet(Thread.currentThread().isInterrupted() ? 1 : 0);
                return refusal;
            }));
        }
        Waits.awaitTrue(() -> queue.queued("t") == 2);
        first.countDown();
        Waits.awaitTrue(() -> committer.get() != null);
        final Thread waiting = group.get(committer.get() == group.getFirst() ? 1 : 0);
        waiting.interrupt();
        // the wait took the interrupt and went on waiting
        Waits.awaitTrue(() -> !waiting.isInterrupted());
        second.countDown();
        writers.join();

        assertThat(writers.failures).isEmpty();
        assertThat(writers.refusals).isEmpty();
        assertThat(interrupted).hasValue(1);
        assertThat(appenders.opened).hasSize(2);
        assertThat(appenders.opened.get(1).flushed).contains("at(1)", "at(2)");
    }

    /// A durable write interrupted once its rows are written says so, and not that they are lost; its thread stays
    /// interrupted.
    @Test
    void anInterruptedDurableWaitSaysTheRowsAreWritten() {
        final Appenders appenders = new Appenders(() -> { });
        final CommitQueue queue = new CommitQueue(appenders);

        Thread.currentThread().interrupt();
        final CommitQueue.NotDurableException thrown;
        final boolean interrupted;
        try {
            thrown = catchThrowableOfType(CommitQueue.NotDurableException.class,
                    () -> queue.write(body("t", 1), true));
        } finally {
            // cleared whatever happened: this thread runs the tests after this one
            interrupted = Thread.interrupted();
        }

        assertThat(thrown).hasMessage("wrote rows, not yet durable, wait interrupted [table=t]");
        assertThat(thrown.isInDoubt()).isFalse();
        assertThat(interrupted).isTrue();
        assertThat(appenders.opened).singleElement().satisfies(a -> assertThat(a.flushed).contains("at(1)"));
    }

    /// The durable requests one commit wrote wait for one force, not one each.
    @Test
    void aGroupWaitsForOneForce() throws Exception {
        final AtomicInteger forces = new AtomicInteger();

        final Writers writers = durableGroup(() -> forces.incrementAndGet() > 0);

        assertThat(writers.failures).isEmpty();
        assertThat(writers.refusals).isEmpty();
        assertThat(forces).hasValue(1);
    }

    /// A force that failed leaves every request of its commit in doubt, with the failure as the cause: the next one
    /// does not ask again and hear that all is well.
    @Test
    void aFailedForceLeavesItsWholeGroupInDoubt() throws Exception {
        final AtomicInteger forces = new AtomicInteger();
        final IllegalStateException disk = new IllegalStateException("device gone");

        final Writers writers = durableGroup(() -> {
            if (forces.incrementAndGet() == 1) {
                throw disk;
            }
            return true;
        });

        assertThat(writers.failures).hasSize(3).allSatisfy(failure -> {
            assertThat(failure).isInstanceOf(CommitQueue.NotDurableException.class).hasCause(disk)
                    .hasMessage("commit in doubt [table=t, error=device gone]");
            assertThat(((CommitQueue.NotDurableException) failure).isInDoubt()).isTrue();
        });
        assertThat(forces).hasValue(1);
    }

    /// Of two tables, one whose force failed and one whose force is late, the failed one is the answer, whichever the
    /// body named first: its rows may be lost, the other's are on their way.
    @Test
    void aFailedForceOutweighsALateOne() {
        for (final int failing : new int[] {1, 2}) {
            final AtomicInteger forces = new AtomicInteger();
            final Appenders appenders = new Appenders(() -> { });
            appenders.durable = () -> {
                if (forces.incrementAndGet() == failing) {
                    throw new IllegalStateException("device gone");
                }
                return false;
            };
            final CommitQueue.Body body = body("t1", 1);
            body.table("t2").longColumn("v", 2L).at(2L);

            final CommitQueue.NotDurableException thrown = catchThrowableOfType(CommitQueue.NotDurableException.class,
                    () -> new CommitQueue(appenders).write(body, true));

            assertThat(thrown).hasMessage("commit in doubt [table=t" + failing + ", error=device gone]");
            assertThat(thrown.isInDoubt()).isTrue();
            assertThat(forces).hasValue(2);
        }
    }

    /// A row of more fields than a batch starts with room for reaches the appender whole, arrays among them.
    @Test
    void aRowOfManyFieldsIsReplayedWhole() {
        final Appenders appenders = new Appenders(() -> { });
        final CommitQueue.Body body = new CommitQueue.Body();
        final List<String> expected = new ArrayList<>(List.of("table(t)"));
        final CdbAppender row = body.table("t");
        // 300: the room for fields grows more than once from any start that is not already a wide row's
        for (int i = 0; i < 300; i++) {
            if (i % 3 == 0) {
                row.longArrayColumn("c" + i, new long[] {i});
                expected.add("longArray(c" + i + "=[" + i + "])");
            } else {
                row.longColumn("c" + i, i);
                expected.add("long(c" + i + '=' + i + ')');
            }
        }
        row.at(1L);
        expected.add("at(1)");

        assertThat(new CommitQueue(appenders).write(body)).isNull();

        assertThat(appenders.opened).singleElement().satisfies(a -> assertThat(a.flushed).isEqualTo(expected));
    }

    /// Of rows refused in two tables the earlier in the body is the answer, whichever table the body named first.
    @Test
    void theEarliestRefusedRowIsTheAnswer() {
        // the rows of the body are t1, t2, t1: each appender refuses its own first or second row, so the refused rows
        // of the body are the second table's and the first's last, then the first's first and the second's only one
        for (final int[] refused : new int[][] {{2, 1, 1}, {1, 1, 0}}) {
            final AtomicInteger opened = new AtomicInteger();
            final CommitQueue queue = new CommitQueue(() -> {
                final int n = opened.getAndIncrement();
                return new RecordingAppender(n < 2 ? refused[n] : 0);
            });
            final CommitQueue.Body body = body("t1", 1);
            body.table("t2").longColumn("v", 2L).at(2L);
            body.table("t1").longColumn("v", 3L).at(3L);

            assertThat(queue.write(body).row()).isEqualTo(refused[2]);
        }
    }

    /// Of two tables whose commits failed, the one the body named first is the answer.
    @Test
    void theFirstFailedTableIsTheAnswer() {
        final AtomicInteger opened = new AtomicInteger();
        final CommitQueue queue = new CommitQueue(() -> {
            final int n = opened.incrementAndGet();
            return new RecordingAppender(0, () -> {
                throw new CdbException("refuse commit [n=" + n + ']', -1);
            });
        });
        final CommitQueue.Body body = body("t1", 1);
        body.table("t2").longColumn("v", 2L).at(2L);

        assertThatThrownBy(() -> queue.write(body)).isInstanceOf(CdbException.class).hasMessage("refuse commit [n=1]");
    }

    /// Of two tables whose durable waits both ended the same way, late or failed, the one the body named first is the
    /// answer, and both were waited for.
    @Test
    void ofTwoLikeDurableOutcomesTheFirstIsTheAnswer() {
        for (final boolean failed : new boolean[] {false, true}) {
            final AtomicInteger forces = new AtomicInteger();
            final Appenders appenders = new Appenders(() -> { });
            appenders.durable = () -> {
                forces.incrementAndGet();
                if (failed) {
                    throw new IllegalStateException("device gone");
                }
                return false;
            };
            final CommitQueue.Body body = body("t1", 1);
            body.table("t2").longColumn("v", 2L).at(2L);

            final CommitQueue.NotDurableException thrown = catchThrowableOfType(CommitQueue.NotDurableException.class,
                    () -> new CommitQueue(appenders).write(body, true));

            assertThat(thrown).hasMessageContaining("[table=t1, ");
            assertThat(thrown.isInDoubt()).isEqualTo(failed);
            assertThat(forces).hasValue(2);
        }
    }

    // three durable requests in one commit, each asking `durable` for its force; returns once all were answered
    private static Writers durableGroup(final BooleanSupplier durable) throws InterruptedException {
        final CountDownLatch release = new CountDownLatch(1);
        final Appenders appenders = new Appenders(release);
        appenders.durable = durable;
        final CommitQueue queue = new CommitQueue(appenders);
        final Writers writers = new Writers();
        writers.start(() -> queue.write(body("t", 0)));
        Waits.awaitTrue(() -> appenders.opened.size() == 1);
        for (int i = 1; i <= 3; i++) {
            final int n = i;
            writers.start(() -> queue.write(body("t", n), true));
        }
        Waits.awaitTrue(() -> queue.queued("t") == 3);
        release.countDown();
        writers.join();
        assertThat(appenders.opened).hasSize(2);
        return writers;
    }

    private static CommitQueue.Body body(final String table, final int n) {
        final CommitQueue.Body body = new CommitQueue.Body();
        body.table(table).symbol("s", "w" + n).longColumn("v", n).at(n);
        return body;
    }

    private static void await(final CyclicBarrier barrier) {
        try {
            barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (final Exception e) {
            throw new IllegalStateException("barrier not met", e);
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    /// Hands out recording appenders; the first one's flush waits for `release`, the others' run `beforeFlush`.
    private static final class Appenders implements Supplier<CdbAppender> {

        final List<RecordingAppender> opened = new CopyOnWriteArrayList<>();
        private final Runnable firstFlush;
        private final Runnable beforeFlush;
        // written by the test thread before any write, read by committers
        volatile int refuseAt;
        // what every appender's durable wait answers; written and read as refuseAt is
        volatile BooleanSupplier durable = () -> true;

        Appenders(final CountDownLatch release) {
            this.firstFlush = () -> await(release);
            this.beforeFlush = () -> { };
        }

        Appenders(final Runnable beforeFlush) {
            this.firstFlush = beforeFlush;
            this.beforeFlush = beforeFlush;
        }

        @Override
        public CdbAppender get() {
            final RecordingAppender recording = new RecordingAppender(opened.isEmpty() ? 0 : refuseAt);
            final Runnable hook = opened.isEmpty() ? firstFlush : beforeFlush;
            opened.add(recording);
            return new HookedAppender(recording, hook, () -> durable.getAsBoolean());
        }
    }

    /// Records through `delegate`, running `beforeFlush` first on each flush; `durable` answers the durable waits.
    private record HookedAppender(RecordingAppender delegate, Runnable beforeFlush, BooleanSupplier durable)
            implements CdbAppender {

        @Override
        public CdbAppender table(final String table) {
            delegate.table(table);
            return this;
        }

        @Override
        public CdbAppender symbol(final String column, final String value) {
            delegate.symbol(column, value);
            return this;
        }

        @Override
        public CdbAppender stringColumn(final String column, final String value) {
            delegate.stringColumn(column, value);
            return this;
        }

        @Override
        public CdbAppender longColumn(final String column, final long value) {
            delegate.longColumn(column, value);
            return this;
        }

        @Override
        public CdbAppender doubleColumn(final String column, final double value) {
            delegate.doubleColumn(column, value);
            return this;
        }

        @Override
        public CdbAppender booleanColumn(final String column, final boolean value) {
            delegate.booleanColumn(column, value);
            return this;
        }

        @Override
        public CdbAppender doubleArrayColumn(final String column, final double[] values) {
            delegate.doubleArrayColumn(column, values);
            return this;
        }

        @Override
        public CdbAppender longArrayColumn(final String column, final long[] values) {
            delegate.longArrayColumn(column, values);
            return this;
        }

        @Override
        public CdbAppender timestampColumn(final String column, final long micros) {
            delegate.timestampColumn(column, micros);
            return this;
        }

        @Override
        public void at(final long micros) {
            delegate.at(micros);
        }

        @Override
        public void discard() {
            delegate.discard();
        }

        @Override
        public void flush() {
            beforeFlush.run();
            delegate.flush();
        }

        @Override
        public boolean awaitDurable(final long timeoutMillis) {
            return durable.getAsBoolean();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    /// Writes on virtual threads; the outcomes are collected for the test thread to assert once all joined.
    private static final class Writers {

        final Queue<CommitQueue.Refusal> refusals = new ConcurrentLinkedQueue<>();
        final Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
        private final List<Thread> threads = new ArrayList<>();
        private final AtomicInteger started = new AtomicInteger();

        Thread start(final Supplier<CommitQueue.Refusal> write) {
            final String name = "commit-queue-test-" + started.getAndIncrement();
            final Thread thread = Thread.ofVirtual().name(name).start(() -> {
                try {
                    final CommitQueue.Refusal refusal = write.get();
                    if (refusal != null) {
                        refusals.add(refusal);
                    }
                } catch (final RuntimeException | Error e) {
                    failures.add(e);
                }
            });
            threads.add(thread);
            return thread;
        }

        void join() throws InterruptedException {
            for (final Thread thread : threads) {
                assertThat(thread.join(Duration.ofSeconds(TIMEOUT_SECONDS))).as(thread.getName()).isTrue();
            }
        }
    }
}
