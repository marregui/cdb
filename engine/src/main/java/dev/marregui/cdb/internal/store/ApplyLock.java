package dev.marregui.cdb.internal.store;

import java.io.Serial;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A table's apply lock, which tells the reads that wait for the table whether it is held and since when: behind a
 * holder they count its progress alone, and from when it took the lock. Its conditions are not for use: a wait on one
 * would let the lock go untold.
 */
final class ApplyLock extends ReentrantLock {

    @Serial
    private static final long serialVersionUID = 1L;

    // when the lock was last taken, by System.nanoTime(): written by its holder before held, read by waiting reads
    private volatile long heldNanos = System.nanoTime();
    // written by the holder once it has the lock and before it lets it go, read by waiting reads
    private volatile boolean held;

    @Override
    public void lock() {
        super.lock();
        taken();
    }

    @Override
    public void lockInterruptibly() throws InterruptedException {
        super.lockInterruptibly();
        taken();
    }

    @Override
    public boolean tryLock() {
        final boolean locked = super.tryLock();
        if (locked) {
            taken();
        }
        return locked;
    }

    @Override
    public boolean tryLock(final long timeout, final TimeUnit unit) throws InterruptedException {
        final boolean locked = super.tryLock(timeout, unit);
        if (locked) {
            taken();
        }
        return locked;
    }

    @Override
    public void unlock() {
        if (getHoldCount() == 1) {
            held = false;
        }
        super.unlock();
    }

    /** True while a thread holds the lock and {@link #heldNanos} tells since when. */
    boolean held() {
        return held;
    }

    /** When the lock was last taken, by {@link System#nanoTime()}; when it was made, before that. */
    long heldNanos() {
        return heldNanos;
    }

    // called by the holder
    private void taken() {
        if (getHoldCount() == 1) {
            heldNanos = System.nanoTime();
            held = true;
        }
    }
}
