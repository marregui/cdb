package dev.marregui.cdb.internal.vector;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The account of a query's memory: free up to its first MiB, then drawn from the budget all queries share, refused
/// past it with nothing counted, and given back whole at the end.
class QueryMemoryTest {

    private static final long FREE = QueryMemory.FREE_BYTES;

    /// The free bytes leave the budget alone; what is past them draws on it; the end gives it back.
    @Test
    void theBudgetHoldsWhatIsPastTheFreeBytes() {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory memory = QueryMemory.current();
            memory.add(FREE);
            assertThat(budget.usedBytes()).isZero();
            memory.add(600L);
            assertThat(budget.usedBytes()).isEqualTo(600L);
            memory.remove(700L);
            assertThat(budget.usedBytes()).isZero();
            memory.add(900L);
            assertThat(budget.usedBytes()).isEqualTo(800L);
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
    }

    /// A query that needs more than the whole budget is refused as too large; the refusal counts none of its bytes.
    @Test
    void aQueryLargerThanTheBudgetIsRefused() {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory memory = QueryMemory.current();
            memory.add(FREE + 1_000L);
            assertThatThrownBy(() -> memory.add(1L)).isInstanceOfSatisfying(CdbException.class, e -> {
                assertThat(e.isOverMemory()).isTrue();
                assertThat(e.isMemoryBusy()).isFalse();
            });
            assertThat(memory.heldBytes()).isEqualTo(FREE + 1_000L);
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
        assertThat(budget.refused()).as("caught inside the statement").isZero();
        assertThatThrownBy(() -> QueryMemory.scoped(budget, () -> {
            QueryMemory.current().add(FREE + 1_001L);
            return null;
        })).isInstanceOf(CdbException.class);
        assertThat(budget.refused()).isEqualTo(1L);
    }

    /// A statement that fails inside its caller's account leaves what the caller held before it, so the budget is free
    /// while the error is sent; one that ends well leaves its result counted.
    @Test
    void aFailedStatementLeavesNothingToItsCaller() {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory memory = QueryMemory.current();
            memory.add(FREE + 100L);
            assertThatThrownBy(() -> QueryMemory.scoped(() -> {
                memory.add(500L);
                throw new CdbException("refused", -1);
            })).isInstanceOf(CdbException.class);
            assertThat(budget.usedBytes()).isEqualTo(100L);
            QueryMemory.scoped(() -> {
                memory.add(500L);
                return null;
            });
            assertThat(budget.usedBytes()).isEqualTo(600L);
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
    }

    /// While one query holds the budget another is refused as busy past its free bytes, and runs within them.
    @Test
    void aSmallQueryRunsWhileAnotherHoldsTheBudget() throws InterruptedException {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        final Thread holder = Thread.ofVirtual().name("test-holder").start(() -> QueryMemory.scoped(budget, () -> {
            QueryMemory.current().add(FREE + 900L);
            held.countDown();
            try {
                return done.await(10, TimeUnit.SECONDS);
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                return false;
            }
        }));
        assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
        QueryMemory.scoped(budget, () -> {
            final QueryMemory memory = QueryMemory.current();
            memory.add(FREE);
            memory.add(100L);
            assertThatThrownBy(() -> memory.add(1L)).isInstanceOfSatisfying(CdbException.class, e -> {
                assertThat(e.isMemoryBusy()).isTrue();
                assertThat(e.isOverMemory()).isFalse();
            });
            return null;
        });
        done.countDown();
        assertThat(holder.join(Duration.ofSeconds(10))).isTrue();
        assertThat(budget.usedBytes()).isZero();
    }

    /// Eight queries that fill the budget together, each needing most of it: the oldest waits while the others are
    /// refused and end, so at least one gets all it asks for, every time.
    @Test
    void oneOfManyHeavyQueriesAlwaysEnds() throws InterruptedException {
        for (int round = 0; round < 50; round++) {
            final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
            final int queries = 8;
            final CyclicBarrier start = new CyclicBarrier(queries);
            final AtomicInteger ended = new AtomicInteger();
            final AtomicInteger busy = new AtomicInteger();
            final List<Thread> threads = new ArrayList<>();
            for (int q = 0; q < queries; q++) {
                threads.add(Thread.ofPlatform().name("test-query-" + q).start(() -> {
                    try {
                        QueryMemory.<Void, Exception>scoped(budget, () -> {
                            QueryMemory.current().add(FREE);
                            start.await(10, TimeUnit.SECONDS);
                            for (int i = 0; i < 90; i++) {
                                QueryMemory.current().add(10L);
                                Thread.yield();
                            }
                            return null;
                        });
                        ended.incrementAndGet();
                    } catch (final CdbException e) {
                        busy.addAndGet(e.isMemoryBusy() ? 1 : 0);
                    } catch (final Exception e) {
                        throw new AssertionError(e);
                    }
                }));
            }
            for (final Thread thread : threads) {
                assertThat(thread.join(Duration.ofSeconds(30))).isTrue();
            }
            assertThat(ended.get()).isPositive();
            assertThat(ended.get() + busy.get()).isEqualTo(queries);
            assertThat(budget.usedBytes()).isZero();
        }
    }

    /// The oldest query's wait ends as soon as its statement is cancelled.
    @Test
    void aCancelEndsTheWait() {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        final CdbCancel cancel = new CdbCancel();
        cancel.cancel();
        QueryMemory.scoped(budget, () -> {
            final QueryMemory first = QueryMemory.current();
            first.cancelledBy(cancel);
            // another query, started later, holds the budget: its account is reached from a thread of its own
            final AtomicReference<QueryMemory> second = new AtomicReference<>();
            final CountDownLatch held = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(1);
            final Thread other = Thread.ofVirtual().name("test-other").start(() -> QueryMemory.scoped(budget, () -> {
                second.set(QueryMemory.current());
                second.get().add(FREE + 900L);
                held.countDown();
                try {
                    return done.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }));
            try {
                assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
                first.add(FREE + 50L);
                assertThatThrownBy(() -> first.add(500L)).isInstanceOfSatisfying(CdbException.class,
                        e -> assertThat(e.isCancellation()).isTrue());
                done.countDown();
                assertThat(other.join(Duration.ofSeconds(10))).isTrue();
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
    }

    /// The pages all queries read ahead take a quarter of the budget together: a second query reads none ahead while
    /// the first has that much, holds rows all the same, and reads ahead once the first gave its pages back or ended.
    @Test
    void allQueriesShareTheRoomToReadAhead() throws InterruptedException {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        final List<Boolean> answers = Collections.synchronizedList(new ArrayList<>());
        final Runnable second = () -> QueryMemory.scoped(budget, () -> {
            final QueryMemory memory = QueryMemory.current();
            memory.add(FREE + 500L);
            answers.add(memory.addAhead(100L));
            return null;
        });
        QueryMemory.scoped(budget, () -> {
            final QueryMemory memory = QueryMemory.current();
            assertThat(memory.addAhead(250L)).isTrue();
            assertThat(memory.addAhead(1L)).isFalse();
            run(second);
            memory.removeAhead(150L);
            run(second);
            assertThat(budget.usedBytes()).isEqualTo(100L);
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
        QueryMemory.scoped(budget, () -> {
            assertThat(QueryMemory.current().addAhead(250L)).isTrue();
            return null;
        });
        assertThat(answers).containsExactly(false, true);
    }

    /// Threads of one query adding and removing around the free bytes leave the budget exact: the steps sum.
    @Test
    void concurrentChangesLeaveTheBudgetExact() throws InterruptedException {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1L << 40);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        QueryMemory.<Void, InterruptedException>scoped(budget, () -> {
            final QueryMemory memory = QueryMemory.current();
            memory.add(FREE - 50L);
            final int threads = 8;
            final CyclicBarrier start = new CyclicBarrier(threads);
            final List<Thread> workers = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                workers.add(Thread.ofPlatform().name("test-adder-" + t).start(() -> {
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        for (int i = 0; i < 50_000; i++) {
                            memory.add(37L);
                            memory.remove(37L);
                        }
                        memory.add(10L);
                    } catch (final Exception e) {
                        failure.set(e);
                    }
                }));
            }
            for (final Thread worker : workers) {
                assertThat(worker.join(Duration.ofSeconds(30))).isTrue();
            }
            assertThat(memory.heldBytes()).isEqualTo(FREE + 30L);
            assertThat(budget.usedBytes()).isEqualTo(30L);
            return null;
        });
        assertThat(failure.get()).isNull();
        assertThat(budget.usedBytes()).isZero();
    }

    /// Outside a query nothing is counted, and a scope inside a scope is the same account.
    @Test
    void scopesNestAndNoneCountsNothing() {
        QueryMemory.current().add(Long.MAX_VALUE);
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory outer = QueryMemory.current();
            QueryMemory.scoped(() -> {
                assertThat(QueryMemory.current()).isSameAs(outer);
                QueryMemory.current().add(5L);
                return null;
            });
            assertThat(outer.heldBytes()).isEqualTo(5L);
            return null;
        });
    }

    // op as another query's thread runs it, to its end
    private static void run(final Runnable op) throws InterruptedException {
        final Thread thread = Thread.ofVirtual().name("test-second").start(op);
        assertThat(thread.join(Duration.ofSeconds(30L))).isTrue();
    }
}
