package dev.marregui.cdb.internal.store;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;

/// The apply lock tells whether it is held and since when, by whichever method it was taken.
class ApplyLockTest {

    /// Each way to take the lock tells its time; taken again by its holder it keeps the first, and it is held until the
    /// last of them lets it go.
    @ParameterizedTest
    @EnumSource(Take.class)
    void everyWayToTakeItTellsSinceWhen(final Take take) throws InterruptedException {
        final ApplyLock lock = new ApplyLock();
        assertThat(lock.held()).as("held when made").isFalse();
        final long beforeNanos = System.nanoTime();
        take.on(lock);
        final long heldNanos = lock.heldNanos();
        assertThat(lock.held()).isTrue();
        assertThat(heldNanos - beforeNanos).as("nanos from before the take").isNotNegative();
        take.on(lock);
        assertThat(lock.heldNanos()).as("taken again").isEqualTo(heldNanos);
        lock.unlock();
        assertThat(lock.held()).as("held once more").isTrue();
        lock.unlock();
        assertThat(lock.held()).as("held when let go").isFalse();
    }

    /// A try that finds the lock held by another thread changes nothing.
    @ParameterizedTest
    @EnumSource(value = Take.class, names = {"TRY", "TIMED_TRY"})
    void aFailedTryTellsNothing(final Take take) throws InterruptedException {
        final ApplyLock lock = new ApplyLock();
        lock.lock();
        final long heldNanos = lock.heldNanos();
        final boolean[] taken = {true};
        final Thread other = Thread.ofPlatform().daemon().name("apply-lock-test").start(() -> {
            try {
                taken[0] = take.on(lock);
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        });
        other.join(TimeUnit.NANOSECONDS.toMillis(Eventually.EVENTUALLY_NANOS));
        assertThat(other.isAlive()).isFalse();
        assertThat(taken[0]).isFalse();
        assertThat(lock.held()).isTrue();
        assertThat(lock.heldNanos()).isEqualTo(heldNanos);
        lock.unlock();
    }

    /// The ways to take the lock.
    private enum Take {
        LOCK, INTERRUPTIBLY, TRY, TIMED_TRY;

        boolean on(final ApplyLock lock) throws InterruptedException {
            return switch (this) {
                case LOCK -> {
                    lock.lock();
                    yield true;
                }
                case INTERRUPTIBLY -> {
                    lock.lockInterruptibly();
                    yield true;
                }
                case TRY -> lock.tryLock();
                case TIMED_TRY -> lock.tryLock(1L, TimeUnit.MILLISECONDS);
            };
        }
    }
}
