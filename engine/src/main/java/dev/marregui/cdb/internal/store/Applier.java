package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.Published;
import dev.marregui.cdb.internal.store.files.StoreDiagnostics;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.wal.BlockArenas;

/**
 * The store's applier: one platform thread (its batches write and force files, which pins a virtual thread) that writes
 * the commits each table's log answered into its column files, many at once, and publishes them; then hands the table
 * to its {@link Checkpointer} when its log holds enough. It serves the tables a commit queued, then the tables whose
 * deadline (schedule, retry, idle checkpoint) came, and parks until the earliest deadline or a signal: an idle store
 * costs no pass over its tables. A batch is one call of the commit's file code over the rows of contiguous commits in
 * log order, so it keeps the same rows as one commit at a time: dedup keeps the last row written, the sort is stable,
 * and the TTL's newest timestamp only grows. A failed batch is retried with the interval backed off; after
 * {@link #MAX_FAILURES} the table is suspended until the store reopens and replays its log.
 */
final class Applier {

    private static final System.Logger LOG = System.getLogger(Applier.class.getName());
    /** A batch takes at most this many rows: as {@code CommitQueue}'s largest group, so its heap stays bounded. */
    static final int MAX_BATCH_ROWS = 100_000;
    // failures before a table is suspended: three tries, the retries 1 s and 2 s after a failure; not measured, set so
    // a transient failure (a file descriptor or mapping limit freed meanwhile) gets two more chances in 3 s
    private static final int MAX_FAILURES = 3;
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(1L);
    // the longest the thread parks: a bound, not a poll, as every commit and reader signals it; also how soon a paused
    // applier looks again, the 1 s of the scan it replaced, the base interval of ApplySchedule
    private static final long IDLE_PARK_NANOS = TimeUnit.SECONDS.toNanos(1L);
    // a turn's answer when the table has nothing due: it keeps no deadline
    private static final long NOTHING_DUE = Long.MAX_VALUE;
    // how soon the thread looks again at a table whose apply lock another holds (a checkpoint, a direct commit, a
    // partition change that converts whole partitions): not measured, set short next to a read's wait and long enough
    // that a change of seconds costs at most a hundred skipped turns a second; the thread serves the other tables
    // meanwhile
    private static final long BUSY_RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(10L);
    // the checkpoints' worth of log, 64 MiB, at which a checkpoint drains it, as a stream of commits kept its cut from
    // running that long, and past which the commits of a table that waits for its checkpoint wait too; not measured
    private static final long DRAIN_CHECKPOINTS = 4L;
    // how often the checkpointer forces a table's folders ahead of one checkpoint: again for what commits wrote
    // meanwhile, but not for ever on a table whose commits keep up with it; not measured
    private static final int AHEAD_PASSES = 4;
    // the close waits this long for a batch and a checkpoint in flight, in all: as the store's wait for an open writer
    private static final long JOIN_MILLIS = 10_000L;

    private final Store store;
    private final Thread thread;
    private final Checkpointer checkpointer;
    // the estimated memory of the rows of every table's queued commits
    private final AtomicLong queuedBytes = new AtomicLong();
    // the tables a commit or a reader queued since their last turn, each once (inQueue): as many as the store's tables
    // at most, so never full. Offered by the threads that commit or read, polled by the thread
    private final Queue<TableState> queue = new ConcurrentLinkedQueue<>();
    private final Set<TableState> inQueue = ConcurrentHashMap.newKeySet();
    // the thread's alone: one entry per table whose apply, retry, idle checkpoint or pause is not yet due, the earliest
    // first; as many as the store's tables at most, so a removal's scan is short
    private final PriorityQueue<Deadline> deadlines = new PriorityQueue<>(
            (a, b) -> Long.compare(a.dueNanos() - b.dueNanos(), 0L));
    private final Map<TableState, Deadline> deadlineOf = new HashMap<>();
    // written by close, read by the thread and the checkpointer's; written before the unpark that wakes it
    private volatile boolean stopped;
    // written by commits and readers before their unpark, cleared by the thread before it serves
    private volatile boolean signalled;
    // written by wake (the queued commits press the budget) before its unpark, cleared by the thread before it serves
    // every table once
    private volatile boolean scanAll;
    // set by a commit that waits for the budget; cleared by whatever lowers the queued bytes under half the budget (a
    // batch applied by the applier, a direct commit or the close; a suspend; the waiting commit after its wait);
    // read by the status listing
    private volatile boolean waitedForBudget;
    // the thread's alone: when a pass next sweeps idle mappings, by System.nanoTime()
    private long sweepDueNanos;
    // written by the thread alone, read by tests: its loop's passes and the table turns it served
    private volatile long passes;
    private volatile long turns;
    // when the thread last began a turn, or wrote, forced or published something in one: written by the thread alone,
    // read by the reads whose table waits in the queue
    private volatile long progressNanos = System.nanoTime();

    Applier(final Store store, final String name) {
        this.store = store;
        this.thread = Thread.ofPlatform().daemon().name("cdb-applier-" + name).unstarted(this::run);
        this.checkpointer = new Checkpointer(this, name);
    }

    void start() {
        checkpointer.start();
        thread.start();
    }

    /**
     * Stops the thread after its batch in flight and the checkpointer after its checkpoint in progress, waiting for
     * both within one bound; idempotent. Tables still waiting for a checkpoint are left to the close.
     */
    void stop() {
        stopped = true;
        LockSupport.unpark(thread);
        checkpointer.stop();
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(JOIN_MILLIS);
        try {
            join(thread, deadlineNanos);
            join(checkpointer.thread(), deadlineNanos);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private static void join(final Thread thread, final long deadlineNanos) throws InterruptedException {
        // a thread that never started, its store's open having failed, is not alive
        if (thread.isAlive() && Thread.currentThread() != thread) {
            thread.join(Duration.ofNanos(Math.max(0L, deadlineNanos - System.nanoTime())));
        }
    }

    /**
     * Called by a commit once queued: queues its table for the thread, and when the store's queued commits are over
     * budget waits up to the read wait for the thread to bring them under half of it, so a writer faster than the
     * applier slows to it. Over half the budget every table with queued commits is due, so the thread serves them all.
     * A commit also waits, no longer in all, while its table is handed to the checkpointer and its log has outgrown
     * what a checkpoint drains: its rows are applied meanwhile, so the budget alone would let the log grow without end.
     */
    void committed(final TableState state, final long bytes) {
        final long total = queuedBytes.addAndGet(bytes);
        if (total > store.queuedBudgetBytes / 2L) {
            wake();
        } else {
            enqueue(state);
        }
        final long deadlineNanos = System.nanoTime() + store.readWaitNanos;
        if (total > store.queuedBudgetBytes) {
            waitedForBudget = true;
            // an interrupted thread's park returns at once: the commit is answered, its wait given up
            while (queuedBytes.get() > store.queuedBudgetBytes / 2L && !stopped
                    && !Thread.currentThread().isInterrupted()) {
                final long leftNanos = deadlineNanos - System.nanoTime();
                if (leftNanos <= 0L) {
                    break;
                }
                wake();
                LockSupport.parkNanos(Math.min(leftNanos, TimeUnit.MILLISECONDS.toNanos(1L)));
            }
            // the batch that brought the bytes under half may have been applied between this commit's add and its
            // flag, so no later batch clears it: the commit clears it itself once under half
            clearPressureWhenUnderHalf();
        }
        // a table given up is checkpointed no more, so its log is not cut
        while (logToDrain(state) && checkpointer.has(state) && !state.suspended() && !state.poisoned() && !stopped
                && !Thread.currentThread().isInterrupted()) {
            final long leftNanos = deadlineNanos - System.nanoTime();
            if (leftNanos <= 0L) {
                break;
            }
            LockSupport.parkNanos(checkpointer, Math.min(leftNanos, TimeUnit.MILLISECONDS.toNanos(1L)));
        }
    }

    private boolean logToDrain(final TableState state) {
        return state.wal.bytes() >= DRAIN_CHECKPOINTS * store.checkpointBytes;
    }

    /**
     * Takes the commits queued in {@code state}, a dropped table, off the queued budget unless its suspend already
     * did, the caller holding its {@link TableState#applyLock}: they are freed with the table, never applied, as a
     * turn that takes the lock after the caller lets it go applies nothing.
     */
    void forget(final TableState state) {
        state.forget();
        queuedBytes.addAndGet(-state.takeBudgetBytes());
        clearPressureWhenUnderHalf();
    }

    /** Has the thread serve {@code state} after the tables already queued: a reader waits for its commits. */
    void demanded(final TableState state) {
        enqueue(state);
    }

    /**
     * When what {@code state}'s reads wait for last went on, by {@link System#nanoTime()}: the table itself, and while
     * it waits for a turn behind others, the thread with them when that is later. A turn has an end, so a table that
     * waits for one gets it. Once its turn found the apply lock held, only the holder can help the reads: until the
     * lock is free, what the thread does for others does not count, or a holder that stands still would keep them
     * waiting without end.
     */
    long progressBefore(final TableState state) {
        // the table's own progress is read last: the thread tells it before it takes the table off the queue and before
        // it sets the flag, and has the lock, whose taking is progress, before it clears the flag
        final boolean behindOthers = state.lockedOut ? !state.applyLock.held() : inQueue.contains(state);
        final long othersNanos = progressNanos;
        final long ownNanos = state.progressNanos();
        return behindOthers && othersNanos - ownNanos > 0L ? othersNanos : ownNanos;
    }

    /** Wakes the thread to serve every table once: the queued commits press the budget. */
    void wake() {
        scanAll = true;
        signalled = true;
        LockSupport.unpark(thread);
    }

    // the set before the queue, so a table is queued once; the thread takes it off the set before its turn, so a
    // commit during the turn queues it again
    private void enqueue(final TableState state) {
        try {
            if (inQueue.add(state)) {
                queue.offer(state);
            }
        } catch (final OutOfMemoryError _) {
            // the commit stands: off the set, so the next one queues the table, and served by a pass over every table
            inQueue.remove(state);
            scanAll = true;
        }
        signalled = true;
        LockSupport.unpark(thread);
    }

    // the check and the clear are two volatile accesses, not one: a commit that sets the flag between them is cleared
    // with the others and shows as 0 or 1 until its own wait ends, when it clears or keeps the flag by this same test
    private void clearPressureWhenUnderHalf() {
        if (queuedBytes.get() <= store.queuedBudgetBytes / 2L) {
            waitedForBudget = false;
        }
    }

    /** 0 below half the queued budget, 1 above it, 2 once a commit waited for the applier. */
    int memoryPressure() {
        if (waitedForBudget) {
            return 2;
        }
        return queuedBytes.get() > store.queuedBudgetBytes / 2L ? 1 : 0;
    }

    /** The heap estimate of every table's queued commits, as the budget counts it. */
    @TestOnly
    long queuedBytes() {
        return queuedBytes.get();
    }

    /** The passes of the thread's loop so far. */
    @TestOnly
    long passes() {
        return passes;
    }

    /** The table turns the thread served so far. */
    @TestOnly
    long turns() {
        return turns;
    }

    /**
     * Applies every queued commit of {@code state}, in batches, the caller holding its {@link TableState#applyLock}:
     * a direct commit, the store's checkpoint and close. Throws when a batch fails.
     */
    void applyAllHeld(final TableState state, final boolean demanded) {
        while (applyBatchHeld(state, demanded)) {
            // until the queue is empty
        }
    }

    // serves the queued tables, then the due deadlines, then parks until the earliest deadline or a signal; a wake
    // first serves every table once
    private void run() {
        sweepDueNanos = System.nanoTime() + Store.MAP_SWEEP_NANOS;
        while (!stopped) {
            try {
                pass();
            } catch (final Throwable t) {
                // every logged commit relies on this thread: it goes on, after a pause, and serves every table once,
                // so one whose turn this pass took off the queue is not missed
                report("applier pass failed, it goes on", t);
                scanAll = true;
                LockSupport.parkNanos(this, BUSY_RETRY_NANOS);
            }
        }
    }

    private void pass() {
        passes++;
        signalled = false;
        if (scanAll) {
            scanAll = false;
            for (final TableState state : store.states()) {
                if (stopped) {
                    break;
                }
                turn(state);
            }
        }
        // the tables queued by now, no more: one that commits without a pause comes back at once, and the deadlines
        // below are due meanwhile. One queued later raised the signal, so the next pass follows without a park
        TableState queued;
        for (int left = inQueue.size(); left > 0 && !stopped && (queued = queue.poll()) != null; left--) {
            if (!queued.lockedOut) {
                // the thread has come to it
                queued.progressed();
            }
            inQueue.remove(queued);
            turn(queued);
        }
        // a turn's new deadline is at least 1 ns after the clock it read, so the due ones end
        final long nowNanos = System.nanoTime();
        while (!stopped && !deadlines.isEmpty() && deadlines.peek().dueNanos() - nowNanos <= 0L) {
            final Deadline due = deadlines.poll();
            deadlineOf.remove(due.state());
            turn(due.state());
        }
        // idle versions' mappings and an idle row-block epoch released here, on the applier's own pass: unmapping a
        // few files or closing one arena is short next to an apply, and the pass comes at least once a second
        if (!stopped && nowNanos - sweepDueNanos >= 0L) {
            sweepDueNanos = nowNanos + Store.MAP_SWEEP_NANOS;
            store.sweepIdle(nowNanos);
            BlockArenas.shared().sweep();
        }
        if (!signalled && !stopped) {
            final Deadline next = deadlines.peek();
            final long parkNanos = next == null
                    ? IDLE_PARK_NANOS
                    : Math.min(IDLE_PARK_NANOS, Math.max(0L, next.dueNanos() - System.nanoTime()));
            LockSupport.parkNanos(this, parkNanos);
        }
    }

    // called where a throw would end the thread: the log line itself may fail when memory ran out
    static void report(final String message, final Throwable failure) {
        try {
            LOG.log(System.Logger.Level.ERROR, message, failure);
        } catch (final Throwable _) {
            // nothing is left to report it with
        }
    }

    // one table's turn, then its deadline set to its next due time, or dropped when nothing is due
    private void turn(final TableState state) {
        turns++;
        progressNanos = System.nanoTime();
        long untilNanos;
        try {
            untilNanos = serve(state);
        } catch (final Throwable t) {
            giveUp(state, t);
            untilNanos = NOTHING_DUE;
        }
        final Deadline next = untilNanos == NOTHING_DUE
                ? null
                : new Deadline(System.nanoTime() + Math.max(1L, untilNanos), state);
        final Deadline old = next == null ? deadlineOf.remove(state) : deadlineOf.put(state, next);
        if (old != null) {
            deadlines.remove(old);
        }
        if (next != null) {
            deadlines.add(next);
        }
    }

    // an Error (out of memory, a mapping limit) leaves the table's files half-written: it is suspended, as after
    // repeated failures, and the thread that met it goes on serving the others
    private void giveUp(final TableState state, final Throwable failure) {
        // first, and without allocating: what describes the failure may fail of it too
        state.suspend("apply failed");
        queuedBytes.addAndGet(-state.takeBudgetBytes());
        clearPressureWhenUnderHalf();
        try {
            state.failed(String.valueOf(failure));
            StoreDiagnostics.log(LOG, System.Logger.Level.ERROR,
                    "suspend table, its apply failed, log kept [table=" + StoreDiagnostics.printable(state.key) + ']',
                    failure);
        } catch (final Throwable unreported) {
            report("cannot report suspended table", unreported);
        }
    }

    // applies the table when due and hands it to the checkpointer when its log holds enough; the nanos until its next
    // turn is due
    private long serve(final TableState state) {
        if (state.suspended()) {
            return NOTHING_DUE;
        }
        if (store.applierPaused) {
            return IDLE_PARK_NANOS;
        }
        final long nowNanos = System.nanoTime();
        if (state.failures > 0 && nowNanos - state.retryNanos < 0L) {
            // a failed batch is retried after its back-off, even when a reader waits or the budget presses
            return state.retryNanos - nowNanos;
        }
        final long oldestNanos = state.oldestQueuedNanos(Long.MIN_VALUE);
        if (oldestNanos == Long.MIN_VALUE) {
            // the one that held the lock applied what the turn came for
            state.lockedOut = false;
        }
        if (oldestNanos != Long.MIN_VALUE) {
            final boolean pressed = queuedBytes.get() > store.queuedBudgetBytes / 2L;
            if (!state.schedule.due(nowNanos, oldestNanos, state.demanded(), pressed)) {
                return state.schedule.untilDueNanos(nowNanos, oldestNanos);
            }
            // the holder may run for seconds: waiting here would stop every other table's applies
            if (!state.applyLock.tryLock()) {
                if (!state.lockedOut) {
                    // the reads count from now: until here the table waited behind others
                    state.progressed();
                    state.lockedOut = true;
                }
                return BUSY_RETRY_NANOS;
            }
            state.lockedOut = false;
            try {
                // dropped since this turn read the table's queue: its folder takes no more writes
                if (state.forgotten()) {
                    return NOTHING_DUE;
                }
                final boolean demanded = state.takeDemand();
                final long startNanos = System.nanoTime();
                // what is logged by now, no more: a commit during the turn queued the table again, behind the others,
                // which one that commits faster than it is applied would otherwise keep waiting without end
                final long last = state.loggedTxn();
                while (state.appliedTxn() < last && applyBatchHeld(state, demanded)) {
                    // until that one is applied
                }
                state.schedule.applied(System.nanoTime() - startNanos, demanded);
                state.failures = 0;
                if (dueForCheckpoint(state)) {
                    checkpointer.hand(state);
                }
            } catch (final RuntimeException e) {
                failed(state, e);
            } finally {
                state.applyLock.unlock();
            }
        } else if (!checkpointer.has(state) && dueForCheckpoint(state)) {
            if (!state.applyLock.tryLock()) {
                return BUSY_RETRY_NANOS;
            }
            try {
                if (state.forgotten()) {
                    return NOTHING_DUE;
                }
                checkpointer.hand(state);
            } finally {
                state.applyLock.unlock();
            }
        }
        return untilDueNanos(state);
    }

    // the nanos until the table's next turn: its retry, its queued commits' schedule or its idle checkpoint
    private long untilDueNanos(final TableState state) {
        if (state.suspended()) {
            return NOTHING_DUE;
        }
        final long nowNanos = System.nanoTime();
        if (state.failures > 0 && nowNanos - state.retryNanos < 0L) {
            return state.retryNanos - nowNanos;
        }
        final long oldestNanos = state.oldestQueuedNanos(Long.MIN_VALUE);
        if (oldestNanos != Long.MIN_VALUE) {
            return state.schedule.untilDueNanos(nowNanos, oldestNanos);
        }
        // a table handed over is looked at again once its checkpoint ends (checkpointEnded), so it keeps no deadline.
        // One due and not handed over, as memory ran out, waits at least the pause of a busy one: never a turn after
        // another
        if (checkpointPending(state) && !checkpointer.has(state)) {
            return Math.max(BUSY_RETRY_NANOS, store.checkpointIdleNanos - (nowNanos - state.checkpointNanos()));
        }
        return NOTHING_DUE;
    }

    /**
     * The checkpointer's turn of {@code state}, on its thread: false when the table's {@link TableState#applyLock}
     * stayed held for {@code waitMillis}, else true, the table checkpointed if it is still due. Not due any more, and
     * left as it is: a table dropped, closed, poisoned or suspended since it was handed over, one whose failed batch
     * waits for its retry, and any while the applier is paused or once the store closes, which checkpoints them itself.
     * An Error suspends the table, as in the applier's turn.
     *
     * <p>When the checkpoint has many files to force, most are forced before it, without the lock: commits are applied
     * and read meanwhile, and the checkpoint forces only what they wrote.</p>
     */
    boolean checkpointHanded(final TableState state, final long waitMillis) {
        try {
            if (!forceAhead(state, waitMillis) || !state.tryApplyLock(waitMillis)) {
                return false;
            }
            try {
                if (mayCheckpoint(state)) {
                    checkpointIfDue(state);
                }
            } catch (final RuntimeException e) {
                failed(state, e);
            } finally {
                state.applyLock.unlock();
            }
        } catch (final Throwable t) {
            giveUp(state, t);
        }
        return true;
    }

    // called with applyLock held: false for a table to leave as it is
    private boolean mayCheckpoint(final TableState state) {
        final boolean retrying = state.failures > 0 && state.oldestQueuedNanos(Long.MIN_VALUE) != Long.MIN_VALUE;
        return !stopped && !state.forgotten() && !state.suspended() && !retrying && !store.applierPaused;
    }

    // forces the folders the table's next checkpoint needs while they are more than it should force itself; false when
    // the apply lock, taken to list them, stayed held for waitMillis
    private boolean forceAhead(final TableState state, final long waitMillis) {
        for (int pass = 0; pass < AHEAD_PASSES; pass++) {
            if (!state.tryApplyLock(waitMillis)) {
                return false;
            }
            final List<String> folders;
            final TableState.Snapshot held;
            try {
                if (!mayCheckpoint(state) || !dueForCheckpoint(state)) {
                    return true;
                }
                final TableState.Snapshot current = state.current();
                folders = Checkpoint.unforced(state, current);
                if (Checkpoint.forces(current, folders) <= store.aheadForces) {
                    return true;
                }
                // held, so no commit that replaces a partition deletes its folder under the forces
                held = state.acquire(true);
            } finally {
                state.applyLock.unlock();
            }
            try {
                for (final String folder : folders) {
                    if (!forceAhead(state, held, folder)) {
                        return true;
                    }
                }
            } finally {
                state.release(held, true);
            }
        }
        return true;
    }

    // forces one folder of the held snapshot; false when the others are not to be forced: a checkpoint on another
    // thread waits for the files, the force failed, or the table takes no checkpoint of this thread's any more
    private boolean forceAhead(
            final TableState state,
            final TableState.Snapshot held,
            final String folder
    ) {
        if (state.forceLock.hasQueuedThreads() || !state.forceLock.tryLock()) {
            return false;
        }
        try {
            // read under the lock: a close that has had it knows that no force follows
            if (stopped || state.closed() || state.poisoned() || state.suspended()) {
                return false;
            }
            state.forcingAhead(folder);
            final Path dir = state.dir.resolve(folder);
            StoreFiles.forceFiles(dir);
            StoreFiles.forceFolder(dir);
            state.recordForcedAhead();
            return true;
        } catch (final IOException | RuntimeException e) {
            // before the lock is let go: a checkpoint that waits for it must not force these files again
            checkpointFailed(state, held, e);
            return false;
        } finally {
            state.forceLock.unlock();
        }
    }

    /** Runs the tests' hook between a table's return by the checkpointer and {@link #checkpointEnded}. */
    void beforeCheckpointEnded() {
        store.beforeCheckpointEnded.run();
    }

    /**
     * Called by the checkpointer once {@code state} is no longer handed over: a table with commits queued meanwhile,
     * or published after the checkpoint's snapshot, gets a turn of the thread, which sets its next deadline.
     */
    void checkpointEnded(final TableState state) {
        if (state.oldestQueuedNanos(Long.MIN_VALUE) != Long.MIN_VALUE || checkpointPending(state)) {
            enqueue(state);
        }
    }

    // called with applyLock held, by the applier's thread or the checkpointer's
    private void failed(final TableState state, final RuntimeException e) {
        state.schedule.failed();
        final int failures = state.failures + 1;
        final long backoffNanos = RETRY_NANOS << (failures - 1);
        // before the count, whose reader without the lock then reads this failure's retry
        state.retryNanos = System.nanoTime() + backoffNanos;
        state.failures = failures;
        final String error = e.getMessage();
        if (failures >= MAX_FAILURES) {
            state.suspend(error);
            // its commits stay queued until the reopen replays them: they no longer press the other tables
            queuedBytes.addAndGet(-state.takeBudgetBytes());
            clearPressureWhenUnderHalf();
            StoreDiagnostics.log(LOG, System.Logger.Level.ERROR,
                    "suspend table, cannot apply its logged commits, log kept [table="
                            + StoreDiagnostics.printable(state.key) + ", failures=" + failures + ']', e);
        } else {
            state.failed(error);
            LOG.log(System.Logger.Level.WARNING, "cannot apply logged commits, retrying [table="
                    + StoreDiagnostics.printable(state.key) + ", failures=" + failures + ", retryMillis="
                    + TimeUnit.NANOSECONDS.toMillis(backoffNanos) + ", cause=" + StoreDiagnostics.cause(e) + ']');
        }
    }

    // called with applyLock held: the oldest queued commits, as one commit of the file code; false when none
    private boolean applyBatchHeld(final TableState state, final boolean demanded) {
        final List<TableState.Queued> batch = state.peekQueued(MAX_BATCH_ROWS);
        if (batch.isEmpty()) {
            return false;
        }
        final long startNanos = System.nanoTime();
        final long last = batch.getLast().txn();
        long rows = 0L;
        final Runnable written = Thread.currentThread() != thread ? state::progressed : () -> {
            state.progressed();
            progressNanos = System.nanoTime();
        };
        try (final DefaultWriter writer = new DefaultWriter(store, state, true)) {
            for (final TableState.Queued q : batch) {
                writer.addRows(q.rows());
                rows += q.rows().size;
            }
            ScopedValue.where(StoreFiles.WRITTEN, written).run(() -> writer.commitAs(last));
        }
        // published, so dequeued: the queue's blocks are closed by their owner, the batch that applied them
        for (final TableState.Queued q : batch) {
            q.rows().close();
        }
        queuedBytes.addAndGet(-state.takeReleasedBytes());
        clearPressureWhenUnderHalf();
        // counted as admitted before the queue lets go of them, so no measure of the root misses them
        final long landed = state.releasedDiskBytes();
        store.landed(landed);
        state.countedDiskBytes(landed);
        final long micros = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - startNanos);
        state.countApply(batch.size(), rows, micros, demanded);
        LOG.log(System.Logger.Level.DEBUG, "applied logged commits [table=" + state.key + ", txns=" + batch.size()
                + ", rows=" + rows + ", txn=" + last + ", micros=" + micros + ']');
        return true;
    }

    // a commit published since the last checkpoint, on a table that may still checkpoint
    private static boolean checkpointPending(final TableState state) {
        final TableState.Snapshot named = state.checkpointed();
        final TableState.Snapshot current = state.current();
        return current != null && named != null && !state.poisoned() && current.txn() != named.txn();
    }

    private boolean dueForCheckpoint(final TableState state) {
        if (!checkpointPending(state)) {
            return false;
        }
        // a drop between the two reads, outside the apply lock, leaves the table without a snapshot
        final TableState.Snapshot current = state.current();
        if (current == null) {
            return false;
        }
        // commits since the last checkpoint, not the log's records: a cut kept for a queued commit leaves older ones
        return current.txn() - state.checkpointed().txn() >= store.checkpointRecords
                || state.wal.bytes() >= store.checkpointBytes
                || System.nanoTime() - state.checkpointNanos() >= store.checkpointIdleNanos;
    }

    /**
     * Called with applyLock held, by the checkpointer or by a commit that applies on its own thread, to checkpoint the
     * published snapshot when due. Past the drain threshold, this holds the log's monitor while applying queued
     * commits and checkpointing.
     */
    void checkpointIfDue(final TableState state) {
        if (!dueForCheckpoint(state)) {
            return;
        }
        // the drain holds the log's monitor, so appends wait for it (one apply and one checkpoint) and the cut follows
        if (logToDrain(state)) {
            state.wal.holdingAppends(() -> {
                applyAllHeld(state, false);
                checkpoint(state);
            });
        } else {
            checkpoint(state);
        }
    }

    /**
     * Called with applyLock held: a failure refuses the table's further commits until the store reopens, as a failed
     * checkpoint after a logged commit did: the page cache cannot be trusted after a failed force. A view's state that
     * cannot be written fails no force of the table: the log keeps the commits, and a later checkpoint tries again.
     */
    void checkpoint(final TableState state) {
        final TableState.Snapshot published = state.current();
        if (published == null) {
            return;
        }
        try {
            if (Checkpoint.run(store, state, published) instanceof Published.NotForced(final IOException cause)) {
                checkpointFailed(state, published, cause);
            }
        } catch (final Views.UnwrittenException e) {
            if (state.postponeCheckpoint()) {
                StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, "cannot checkpoint table, a view that reads it "
                        + "cannot write its state, log kept and tried again [table="
                        + StoreDiagnostics.printable(state.key) + ", txn=" + published.txn() + ", cause="
                        + StoreDiagnostics.cause(e) + ']');
            }
        } catch (final IOException | RuntimeException e) {
            checkpointFailed(state, published, e);
        }
    }

    private static void checkpointFailed(
            final TableState state,
            final TableState.Snapshot snapshot,
            final Exception failure
    ) {
        state.poison(failure.toString(), failure);
        StoreDiagnostics.log(LOG, System.Logger.Level.ERROR,
                "refuse further commits, cannot checkpoint table, log kept [table="
                        + StoreDiagnostics.printable(state.key) + ", txn=" + snapshot.txn() + ']', failure);
    }

    /**
     * A read's failure to see the commits answered before it: the wait ran out, and a later read may see them, or the
     * applier gave up on the table, and none does until cdb restarts, or the table was dropped or the store closed.
     */
    static CdbException notApplied(final TableState state, final long txn) {
        if (state.current() == null) {
            return new CdbException("cannot read table, it was dropped or its store closed [table=" + state.key + ']',
                    -1);
        }
        final boolean suspended = state.suspended();
        final String message = "cannot read table, its logged commits are not applied" + (suspended ? "" : " yet")
                + " [table=" + state.key + ", appliedTxn=" + state.appliedTxn() + ", loggedTxn=" + txn
                + ", suspended=" + suspended + ']';
        return suspended ? new CdbException(message, -1) : CdbException.notYetApplied(message);
    }

    // the thread's next turn of one table
    private record Deadline(long dueNanos, TableState state) {
    }
}
