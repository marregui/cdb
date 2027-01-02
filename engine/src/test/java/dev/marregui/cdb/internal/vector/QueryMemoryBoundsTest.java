package dev.marregui.cdb.internal.vector;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/// The account of memory outside a query, which refuses nothing, and who waits for the budget as the oldest query.
class QueryMemoryBoundsTest {

    // a bound no test reaches: each step takes milliseconds
    private static final Duration BOUND = Duration.ofSeconds(30);
    private static final long FREE = QueryMemory.FREE_BYTES;

    /// A budget must be able to hold something.
    @Test
    void refusesABudgetThatIsNotPositive() {
        assertThatThrownBy(() -> QueryMemory.configure(0L)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("refuse a query memory budget that is not positive [bytes=0]");
    }

    /// Work outside any query has no budget: it may read ahead, keep any result and send, and counts nothing.
    @Test
    void outsideAQueryNothingIsBounded() {
        final QueryMemory memory = QueryMemory.current();
        memory.cancelledBy(new CdbCancel());
        memory.limitAhead(0L);
        memory.startSending();
        memory.settle(0L);
        assertThat(memory.addAhead(Long.MAX_VALUE)).isTrue();
        assertThat(memory.addKept(Long.MAX_VALUE)).isTrue();
        assertThat(memory.addPartial(Long.MAX_VALUE)).isTrue();
        memory.removePartial(Long.MAX_VALUE);
        assertThat(memory.mostKeptBytes()).isEqualTo(Long.MAX_VALUE);
        assertThat(memory.heldBytes()).isZero();
    }

    /// A partial table has room in the share of what is read ahead, then while half the budget is free, then in the
    /// query's free bytes; what the query holds itself has room beside its partial tables. All of it is given back.
    @Test
    void aPartialTableHasRoomPastTheShareOfWhatIsReadAhead() {
        final long limitBytes = 8L * FREE;
        final QueryMemory.Budget budget = new QueryMemory.Budget(limitBytes);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory memory = QueryMemory.current();
            assertThat(memory.addPartial(limitBytes / 4L)).isTrue();
            assertThat(memory.addAhead(1L)).isFalse();
            assertThat(memory.addKept(1L)).isFalse();
            assertThat(memory.addPartial(limitBytes / 4L)).isTrue();
            assertThat(budget.usedBytes()).isEqualTo(limitBytes / 2L);
            assertThat(memory.addPartial(FREE + 1L)).isFalse();
            assertThat(memory.addPartial(FREE)).isTrue();
            assertThat(memory.addPartial(1L)).isFalse();
            assertThat(budget.usedBytes()).isEqualTo(limitBytes / 2L);
            memory.add(FREE + limitBytes);
            memory.remove(FREE + limitBytes);
            memory.removePartial(limitBytes / 2L);
            assertThat(budget.usedBytes()).isEqualTo(FREE);
            memory.removePartial(FREE);
            assertThat(budget.usedBytes()).isZero();
            assertThat(memory.addAhead(limitBytes / 4L)).isTrue();
            memory.removeAhead(limitBytes / 4L);
            // all that is counted goes as the operators end, and once: the free bytes have room again
            for (int turn = 0; turn < 2; turn++) {
                assertThat(memory.addPartial(limitBytes / 4L)).isTrue();
                assertThat(memory.addPartial(limitBytes / 4L)).isTrue();
                memory.add(FREE / 2L);
                assertThat(memory.addPartial(FREE / 2L + 1L)).isFalse();
                assertThat(memory.addPartial(FREE / 2L)).isTrue();
                memory.settle(0L);
                memory.settle(0L);
                assertThat(budget.usedBytes()).isZero();
            }
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
    }

    /// The oldest query waits for a younger one to give its bytes back, also once it has started to send. While it
    /// waits it stays the oldest: the younger one, which needs more too, is refused at once and does not wait as well.
    @Test
    void theOldestQueryWaitsForMemoryToComeBack() throws InterruptedException {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory oldest = QueryMemory.current();
            final Thread waiter = Thread.currentThread();
            oldest.add(FREE + 300L);
            final AtomicReference<Throwable> refusal = new AtomicReference<>();
            final AtomicLong refusedNanos = new AtomicLong();
            final Thread holder = holder(budget, () -> {
                final boolean waits = LockSupport.getBlocker(waiter) == oldest;
                if (waits) {
                    oldest.startSending();
                    final long startNanos = System.nanoTime();
                    refusal.set(catchThrowable(() -> QueryMemory.current().add(200L)));
                    refusedNanos.set(System.nanoTime() - startNanos);
                }
                return waits;
            });
            oldest.startSending();
            // 300 and the other's 600 leave no room for it
            oldest.add(200L);
            assertThat(refusal.get()).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("cannot hold the query's rows in memory while other queries use it");
            // a query that waits as the oldest does so for 5 s
            assertThat(refusedNanos.get()).isLessThan(TimeUnit.SECONDS.toNanos(3L));
            assertThat(oldest.heldBytes()).isEqualTo(FREE + 500L);
            assertThat(budget.usedBytes()).isEqualTo(500L);
            assertThat(holder.join(BOUND)).isTrue();
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
    }

    /// A query that sends no rows yet and got the bytes it waited for is the oldest still: a younger one that needs
    /// more is refused at once, and does not wait as the oldest.
    @Test
    void aQueryThatHasWaitedIsTheOldestStill() throws InterruptedException {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory oldest = QueryMemory.current();
            final Thread waiter = Thread.currentThread();
            oldest.add(FREE + 300L);
            final CountDownLatch waited = new CountDownLatch(1);
            final AtomicReference<Throwable> refusal = new AtomicReference<>();
            final AtomicLong refusedNanos = new AtomicLong();
            final Thread holder = holder(budget, () -> {
                if (LockSupport.getBlocker(waiter) != oldest) {
                    return false;
                }
                QueryMemory.current().remove(200L);
                try {
                    if (!waited.await(BOUND.toNanos(), TimeUnit.NANOSECONDS)) {
                        return true;
                    }
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return true;
                }
                final long startNanos = System.nanoTime();
                refusal.set(catchThrowable(() -> QueryMemory.current().add(200L)));
                refusedNanos.set(System.nanoTime() - startNanos);
                return true;
            });
            oldest.add(250L);
            waited.countDown();
            assertThat(holder.join(BOUND)).isTrue();
            assertThat(refusal.get()).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("cannot hold the query's rows in memory while other queries use it");
            // a query that waits as the oldest does so for 5 s
            assertThat(refusedNanos.get()).isLessThan(TimeUnit.SECONDS.toNanos(3L));
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
    }

    /// Two threads of a query that sends its rows wait at once. The first to get its bytes leaves the other waiting as
    /// the oldest query still: a younger one is refused at once, and the other gets its bytes when that one ends.
    @Test
    void aQueryStaysTheOldestWhileOneOfItsThreadsWaits() throws InterruptedException {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory oldest = QueryMemory.current();
            final Thread waiter = Thread.currentThread();
            oldest.add(FREE + 300L);
            final AtomicReference<Thread> second = new AtomicReference<>();
            final AtomicReference<Throwable> refusal = new AtomicReference<>();
            final AtomicLong refusedNanos = new AtomicLong();
            final AtomicReference<Boolean> waiterWaits = new AtomicReference<>(false);
            final AtomicReference<Boolean> secondWaits = new AtomicReference<>(false);
            final Thread holder = holder(budget, () -> {
                if (LockSupport.getBlocker(waiter) == oldest) {
                    waiterWaits.set(true);
                }
                if (second.get() != null && LockSupport.getBlocker(second.get()) == oldest) {
                    secondWaits.set(true);
                }
                if (!waiterWaits.get() || !secondWaits.get()) {
                    return false;
                }
                // room for the second thread's 150, not for the first's 500
                QueryMemory.current().remove(100L);
                try {
                    if (!second.get().join(BOUND)) {
                        return true;
                    }
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return true;
                }
                final long startNanos = System.nanoTime();
                refusal.set(catchThrowable(() -> QueryMemory.current().add(200L)));
                refusedNanos.set(System.nanoTime() - startNanos);
                return true;
            });
            oldest.startSending();
            second.set(Thread.ofPlatform().name("test-memory-second").start(() -> oldest.within(() -> {
                oldest.add(150L);
                return null;
            })));
            try {
                oldest.add(500L);
            } finally {
                // both have ended, unless it was refused
                second.get().interrupt();
                holder.interrupt();
                assertThat(second.get().join(BOUND) && holder.join(BOUND)).isTrue();
            }
            assertThat(refusal.get()).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("cannot hold the query's rows in memory while other queries use it");
            // a query that waits as the oldest does so for 5 s
            assertThat(refusedNanos.get()).isLessThan(TimeUnit.SECONDS.toNanos(3L));
            assertThat(oldest.heldBytes()).isEqualTo(FREE + 950L);
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
    }

    /// An interrupted wait refuses the query at once, and the thread stays interrupted.
    @Test
    void anInterruptEndsTheWait() throws InterruptedException {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        final CountDownLatch release = new CountDownLatch(1);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory oldest = QueryMemory.current();
            final Thread holder = holder(budget, () -> release.getCount() == 0L);
            Thread.currentThread().interrupt();
            final long startNanos = System.nanoTime();
            final Throwable refusal = catchThrowable(() -> oldest.add(FREE + 600L));
            final long refusedNanos = System.nanoTime() - startNanos;
            final boolean interrupted = Thread.interrupted();
            release.countDown();
            assertThat(refusal).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("cannot hold the query's rows in memory while other queries use it");
            // without the interrupt it waits 5 s
            assertThat(refusedNanos).isLessThan(TimeUnit.SECONDS.toNanos(3L));
            assertThat(interrupted).isTrue();
            assertThat(holder.join(BOUND)).isTrue();
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
    }

    /// Nothing is read ahead while the budget is full, though the share for it is free, and again once there is room.
    @Test
    void nothingIsReadAheadOfAFullBudget() {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory memory = QueryMemory.current();
            memory.add(FREE + 1_000L);
            assertThat(memory.addAhead(10L)).isFalse();
            memory.remove(10L);
            assertThat(memory.addAhead(10L)).isTrue();
            memory.removeAhead(10L);
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
    }

    /// A query cancelled while it waits stops waiting, though there is still no room.
    @Test
    void aCancelEndsTheWait() throws InterruptedException {
        final QueryMemory.Budget budget = new QueryMemory.Budget(1_000L);
        final CountDownLatch release = new CountDownLatch(1);
        QueryMemory.scoped(budget, () -> {
            final QueryMemory oldest = QueryMemory.current();
            final CdbCancel cancel = new CdbCancel();
            oldest.cancelledBy(cancel);
            final Thread waiter = Thread.currentThread();
            final Thread holder = holder(budget, () -> {
                if (LockSupport.getBlocker(waiter) == oldest) {
                    cancel.cancel();
                }
                return release.getCount() == 0L;
            });
            try {
                assertThatThrownBy(() -> oldest.add(FREE + 600L)).isInstanceOf(CdbException.class)
                        .hasMessage(CdbException.queryCancelled().getMessage());
            } finally {
                release.countDown();
            }
            assertThat(holder.join(BOUND)).isTrue();
            return null;
        });
        assertThat(budget.usedBytes()).isZero();
    }

    // a second query that holds 600 bytes of the budget until `until` is true
    private static Thread holder(final QueryMemory.Budget budget, final BooleanSupplier until)
            throws InterruptedException {
        final CountDownLatch holds = new CountDownLatch(1);
        final Thread thread = Thread.ofPlatform().name("test-memory-holder").start(() -> QueryMemory.scoped(budget,
                () -> {
                    QueryMemory.current().add(FREE + 600L);
                    holds.countDown();
                    final long startNanos = System.nanoTime();
                    while (!until.getAsBoolean() && !Thread.currentThread().isInterrupted()
                            && System.nanoTime() - startNanos < BOUND.toNanos()) {
                        Thread.onSpinWait();
                    }
                    return null;
                }));
        assertThat(holds.await(BOUND.toNanos(), TimeUnit.NANOSECONDS)).isTrue();
        return thread;
    }
}
