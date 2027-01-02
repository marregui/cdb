package dev.marregui.cdb.internal.vector;

import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;

/**
 * The heap one query holds: the rows, groups and results its operators keep, in estimated bytes. All queries of the
 * process draw on one {@link Budget}, as they share one heap. A query that would pass it is refused with an error,
 * before the heap runs out under every other query and the writers. When several queries fill the budget together, the
 * one that started first waits a moment while the others are refused and give theirs back, so one of them always ends.
 * A query that sends its rows while it runs counts so until it sends some, and later only while it waits for memory
 * ({@link #startSending}).
 *
 * <p>A query's first {@link #FREE_BYTES} are not drawn from the budget, so a small query runs however much the others
 * hold. What an operator is given a page at a time and does not keep is not counted, nor are the store's own
 * structures.</p>
 *
 * <p>The account is bound to the thread that runs the query and to each pool worker while it runs one of the query's
 * frames ({@link #within}); operators find it with {@link #current()} when they are built. Its counts are changed by
 * any of those threads.</p>
 */
public final class QueryMemory {

    /**
     * What a query holds without drawing on the budget: 1 MiB, some pages of an ordinary table. Its
     * partial tables may take as much again ({@link #addPartial}) before it holds anything. The servers run at most 144
     * queries at once, so at most 288 MiB is held outside the budget; set with the budget, not measured.
     */
    static final long FREE_BYTES = 1L << 20;

    // the part of the budget the pages read ahead may take, one query's and all queries' together, so that they leave
    // the rest to the rows the queries hold. At a half for all, up to three of eight loads at once of a file of large
    // dictionaries were refused at a heap of 512 MiB; at a quarter none
    private static final long AHEAD_SHARE = 4L;
    // the part of the budget in use up to which partial tables may pass that share: the other half is left to what
    // the queries hold. A choice, not tuned
    private static final long PARTIAL_SHARE = 2L;
    // how long the oldest query waits for the others to give memory back: as a request body waits for its budget
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(5L);
    // how often it looks: a refused query gives its memory back within milliseconds
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(2L);

    private static final ScopedValue<QueryMemory> CURRENT = ScopedValue.newInstance();
    // bound while the thread runs an op of withoutWaiting
    private static final ScopedValue<Boolean> UNWAITING = ScopedValue.newInstance();
    // the account of code that runs outside a query: it counts and refuses nothing
    private static final QueryMemory UNCOUNTED = new QueryMemory(null);
    // written by configure before queries run, read by every query as it starts
    private static volatile Budget shared = new Budget(defaultBytes());

    private final Budget budget;
    // the order the queries of a budget started in
    private final long number;
    // set once the statement was refused, as a refusal passes every scope it was run in
    private final AtomicBoolean refused = new AtomicBoolean();
    // the pages read ahead of the query and the dictionaries they point to, in the budget and in no part of held;
    // written under this account's monitor by the query's threads
    private long ahead;
    // the most `ahead` may be; guarded by this account's monitor
    private long aheadLimit;
    // written by the thread that runs the query before its operators are built, read by its threads while they wait
    // and in checkCancelled
    private volatile CdbCancel cancel;
    // the partial tables that are in neither the budget nor held, within the free bytes; guarded by this account's
    // monitor
    private long freePartials;
    // written under this account's monitor by the query's threads, read by any
    private volatile long held;
    // the partial tables in the budget past the share of what is read ahead; guarded by this account's monitor
    private long partials;
    // set as the query hands its first rows to a receiver; guarded by this account's monitor
    private boolean sending;
    // the query's threads that wait for memory; guarded by this account's monitor
    private int waiting;

    private QueryMemory(final Budget budget) {
        this.budget = budget;
        aheadLimit = budget == null ? 0L : budget.limitBytes / AHEAD_SHARE;
        number = budget == null ? 0L : budget.started.incrementAndGet();
    }

    /** The process's budget. */
    public static Budget budget() {
        return shared;
    }

    /** Throws once the statement this thread works for is cancelled; for work that is long within one page. */
    public static void checkCancelled() {
        current().refuseCancelled();
    }

    /** Sets the process's budget, {@code bytes} above 0; queries already running keep the one they started with. */
    public static void configure(final long bytes) {
        if (bytes <= 0L) {
            throw new IllegalArgumentException("refuse a query memory budget that is not positive [bytes=" + bytes
                    + ']');
        }
        shared = new Budget(bytes);
    }

    /** The account of the query this thread runs; one that counts nothing outside a query. */
    public static QueryMemory current() {
        return CURRENT.orElse(UNCOUNTED);
    }

    /** What the structure that asks keeps in the query's heap, nothing yet. */
    public static Holding hold() {
        return new Holding(current());
    }

    /**
     * Runs {@code op} with an account of its own on the process's budget, given back whole when it ends. Inside an
     * account already bound it uses that one, so a caller that keeps a result while it sends it holds the result's
     * bytes until it is done; an {@code op} that fails leaves none, so the caller holds nothing while it sends the
     * error.
     */
    public static <R, X extends Throwable> R scoped(final ScopedValue.CallableOp<R, X> op) throws X {
        return scoped(shared, op);
    }

    /** {@link #scoped(ScopedValue.CallableOp)} on {@code budget}. */
    @TestOnly
    public static <R, X extends Throwable> R scoped(final Budget budget, final ScopedValue.CallableOp<R, X> op)
            throws X {
        if (CURRENT.isBound()) {
            final QueryMemory outer = current();
            final long before = outer.held;
            boolean ended = false;
            try {
                final R result = outer.within(op, true);
                ended = true;
                return result;
            } finally {
                if (!ended) {
                    outer.settle(before);
                }
            }
        }
        final QueryMemory memory = new QueryMemory(budget);
        try {
            return memory.within(op, true);
        } finally {
            memory.settle(0L);
        }
    }

    /**
     * Counts {@code bytes} more; past the budget it counts none of them and throws. The oldest of the queries that draw
     * on the budget waits first, up to {@link #WAIT_NANOS}, for the others to give theirs back.
     */
    public void add(final long bytes) {
        if (budget != null && bytes != 0L && !fits(bytes)) {
            if (UNWAITING.isBound()) {
                throw new NoRoomException();
            }
            await(bytes);
        }
    }

    /**
     * Counts {@code bytes} that a reader holds beside the query's own, true: a page or a row group read before the
     * query asks for it, or the dictionary its pages point to. Or counts nothing, false, when the budget has no room
     * for them, or what is read ahead, for the query or for all queries, would pass its share, {@link #AHEAD_SHARE},
     * or the query's the less {@link #limitAhead} sets. The reader then does without: it reads the page again when the
     * query comes to it, and copies the dictionary's texts, so reading ahead never refuses a query.
     */
    public boolean addAhead(final long bytes) {
        if (budget == null) {
            return true;
        }
        synchronized (this) {
            if (ahead + bytes > aheadLimit || !budget.drawAhead(bytes)) {
                return false;
            }
            ahead += bytes;
            return true;
        }
    }

    /**
     * {@link #addAhead} for the rows a query keeps to read again, up to {@link #mostKeptBytes}, which is less under
     * {@link #limitAhead}, so that this does not hold them. {@link #removeAhead} gives them back.
     */
    public boolean addKept(final long bytes) {
        if (budget == null) {
            return true;
        }
        synchronized (this) {
            if (!budget.drawAhead(bytes)) {
                return false;
            }
            ahead += bytes;
            return true;
        }
    }

    /**
     * Counts {@code bytes} of a part of a total, true, or nothing, false, where there is no room. The query takes it in
     * before it hands out its first row, so no reader can keep it waiting and {@link #limitAhead} does not hold it. It
     * counts as read ahead. Once others have taken that share, it has room as long as no more than half the budget is
     * in use, and past that within the query's {@link #FREE_BYTES}, so that a small total is worked out on all
     * threads whatever the others hold. {@link #removePartial} gives it back.
     */
    public boolean addPartial(final long bytes) {
        if (budget == null) {
            return true;
        }
        synchronized (this) {
            if (budget.drawAhead(bytes)) {
                ahead += bytes;
            } else if (budget.draw(bytes, budget.limitBytes / PARTIAL_SHARE - budget.limitBytes)) {
                partials += bytes;
            } else if (held + freePartials + bytes <= FREE_BYTES) {
                freePartials += bytes;
            } else {
                return false;
            }
            return true;
        }
    }

    /** Ends a wait for memory, and {@link #checkCancelled}, once {@code by}, which may be null, is cancelled. */
    public void cancelledBy(final CdbCancel by) {
        if (budget != null) {
            cancel = by;
        }
    }

    /** The bytes the query holds. */
    public long heldBytes() {
        return held;
    }

    /**
     * Holds the query's pages read ahead to {@code bytes}, when that is less than their share of the budget: for a
     * query whose reader may be slow, which would else keep that share from the others for as long.
     */
    public void limitAhead(final long bytes) {
        if (budget != null) {
            synchronized (this) {
                aheadLimit = Math.min(aheadLimit, bytes);
            }
        }
    }

    /**
     * The most a query keeps of one result to read it again: half of what all queries may have read ahead, so that
     * the other half is left to the pages and partial totals its operators make on several threads. An eighth of it
     * under {@link #limitAhead}, as a slow reader keeps the query, and so these rows, for as long as it likes: a guess
     * that leaves several such queries room beside each other.
     */
    public long mostKeptBytes() {
        if (budget == null) {
            return Long.MAX_VALUE;
        }
        final long share = budget.limitBytes / AHEAD_SHARE;
        synchronized (this) {
            return aheadLimit < share ? share / 8L : share / 2L;
        }
    }

    /** Counts {@code bytes} less. */
    public void remove(final long bytes) {
        add(-bytes);
    }

    /** Counts {@code bytes} of {@link #addAhead} no more: the query has come to them, or their reader let them go. */
    public void removeAhead(final long bytes) {
        if (budget != null) {
            synchronized (this) {
                ahead -= bytes;
                budget.returnAhead(bytes);
            }
        }
    }

    /** Counts {@code bytes} of {@link #addPartial} no more: the part is merged or dropped. */
    public void removePartial(final long bytes) {
        if (budget != null) {
            synchronized (this) {
                // which part was counted where does not matter: what others may use again goes back last
                final long free = Math.min(bytes, freePartials);
                final long past = Math.min(bytes - free, partials);
                freePartials -= free;
                partials -= past;
                budget.used.addAndGet(-past);
                ahead -= bytes - free - past;
                budget.returnAhead(bytes - free - past);
            }
        }
    }

    /**
     * Refuses the query, as {@link #add} does, when it could not hold {@code bytes} more now, and counts nothing: asked
     * before an array is made whose owner counts it once it is written.
     */
    public void require(final long bytes) {
        add(bytes);
        remove(bytes);
    }

    /**
     * Refuses the query when an array of {@code bytes} would by itself pass the whole budget, and counts nothing: asked
     * for a page the query passes on, as a long text repeated in every row outgrows the heap within one.
     */
    void requirePassing(final long bytes) {
        if (budget != null) {
            refuseTooLarge(bytes);
        }
    }

    /**
     * Sets what the query holds to {@code bytes}, no more than it does, and nothing read ahead: its operators have
     * ended.
     */
    public void settle(final long bytes) {
        if (budget == null) {
            return;
        }
        synchronized (this) {
            budget.returnAhead(ahead);
            budget.used.addAndGet(-partials);
            ahead = 0L;
            partials = 0L;
            freePartials = 0L;
            fits(Math.min(0L, bytes - held));
        }
        budget.running.remove(number);
    }

    /**
     * Tells that the query hands its rows to a receiver from now on, which may take them slowly or not at all: the
     * query is the oldest for no other any more, as each of them would be refused for as long. When it needs more
     * itself, it counts among them again for as long as it waits: else several such queries would each wait as the
     * oldest, and all be refused.
     */
    public void startSending() {
        if (budget != null) {
            synchronized (this) {
                sending = true;
                if (waiting == 0) {
                    budget.running.remove(number);
                }
            }
        }
    }

    /** Runs {@code op}, a part of this account's query, on the calling thread. */
    public <R, X extends Throwable> R within(final ScopedValue.CallableOp<R, X> op) throws X {
        return within(op, false);
    }

    /**
     * {@link #within} for work that can be done again later: where it would wait for memory, or be refused, it ends
     * with a {@link NoRoomException}. For a thread that others wait for to give memory back.
     */
    public <R, X extends Throwable> R withoutWaiting(final ScopedValue.CallableOp<R, X> op) throws X {
        return ScopedValue.where(UNWAITING, true).call(() -> within(op));
    }

    // half the heap: the rest is for the commits waiting to be applied and the request bodies, 64 MiB each, and for
    // what is not counted
    private static long defaultBytes() {
        return Math.max(1L, Runtime.getRuntime().maxMemory() / 2L);
    }

    // counts bytes once there is room, waiting for it when the query is the oldest; else throws
    private void await(final long bytes) {
        final long needed = held + bytes;
        refuseTooLarge(needed);
        final long startNanos = System.nanoTime();
        startWaiting();
        try {
            while (budget.isOldest(number) && System.nanoTime() - startNanos < WAIT_NANOS
                    && !Thread.currentThread().isInterrupted()) {
                refuseCancelled();
                LockSupport.parkNanos(this, POLL_NANOS);
                if (fits(bytes)) {
                    return;
                }
            }
        } finally {
            endWaiting();
        }
        throw CdbException.overMemory("cannot hold the query's rows in memory while other queries use it"
                + " [neededBytes=" + needed + ", limitBytes=" + (budget.limitBytes + FREE_BYTES) + ']', true);
    }

    private void countRefusal() {
        if (refused.compareAndSet(false, true)) {
            budget.refused.increment();
        }
    }

    private synchronized void endWaiting() {
        waiting--;
        if (sending && waiting == 0) {
            budget.running.remove(number);
        }
    }

    private void refuseCancelled() {
        final CdbCancel by = cancel;
        if (by != null && by.cancelled()) {
            throw CdbException.queryCancelled();
        }
    }

    private void refuseTooLarge(final long needed) {
        if (needed - FREE_BYTES > budget.limitBytes) {
            throw CdbException.overMemory("cannot hold the query's rows in memory [neededBytes=" + needed
                    + ", limitBytes=" + (budget.limitBytes + FREE_BYTES) + ']', false);
        }
    }

    // counts bytes when they are given back, free, or within the budget; else counts nothing and is false. The budget
    // moves by what the query holds past its free bytes. The query's own pages read ahead and partial tables leave it
    // room: the thread that would use them up may be the one that asks
    private synchronized boolean fits(final long bytes) {
        final long now = held + bytes;
        final long drawn = Math.max(0L, now - FREE_BYTES) - Math.max(0L, held - FREE_BYTES);
        if (drawn > 0L) {
            if (!sending) {
                budget.running.add(number);
            }
            if (!budget.draw(drawn, ahead + partials)) {
                return false;
            }
        } else {
            budget.used.addAndGet(drawn);
        }
        held = now;
        return true;
    }

    private synchronized void startWaiting() {
        waiting++;
        budget.running.add(number);
    }

    // `whole` for a statement, false for a part of one
    private <R, X extends Throwable> R within(final ScopedValue.CallableOp<R, X> op, final boolean whole) throws X {
        if (budget == null) {
            return op.call();
        }
        try {
            return ScopedValue.where(CURRENT, this).call(op);
        } catch (final CdbException e) {
            // counted where the statement ends, as the refusal of a part passes through here first
            if (whole && (e.isMemoryBusy() || e.isOverMemory())) {
                countRefusal();
            }
            throw e;
        }
    }

    /** The bytes the queries of the process may hold together, and what they hold now. */
    public static final class Budget {

        // the part of used that is read ahead; changed by every query's threads
        private final AtomicLong ahead = new AtomicLong();
        private final long limitBytes;
        private final LongAdder refused = new LongAdder();
        // the numbers of the queries that draw on the budget and have not ended; a result still being sent is
        // no part, and a query that sends its rows as it finds them only while it waits for memory
        private final ConcurrentSkipListSet<Long> running = new ConcurrentSkipListSet<>();
        private final AtomicLong started = new AtomicLong();
        // changed by every query's threads
        private final AtomicLong used = new AtomicLong();

        /** A budget of {@code limitBytes}. */
        public Budget(final long limitBytes) {
            this.limitBytes = limitBytes;
        }

        public long limitBytes() {
            return limitBytes;
        }

        /** The queries refused for want of memory. */
        public long refused() {
            return refused.sum();
        }

        public long usedBytes() {
            return used.get();
        }

        // draws bytes, true; or draws nothing, false, when they would pass the limit, `own` bytes of the budget aside;
        // below 0, `own` lowers the limit
        private boolean draw(final long bytes, final long own) {
            long now = used.get();
            while (now - own + bytes <= limitBytes) {
                if (used.compareAndSet(now, now + bytes)) {
                    return true;
                }
                now = used.get();
            }
            return false;
        }

        // draws bytes read ahead, true; or draws nothing, false, when they would pass the limit or, with those
        // of the other queries, their share of it
        private boolean drawAhead(final long bytes) {
            if (ahead.addAndGet(bytes) <= limitBytes / AHEAD_SHARE && draw(bytes, 0L)) {
                return true;
            }
            ahead.addAndGet(-bytes);
            return false;
        }

        private void returnAhead(final long bytes) {
            used.addAndGet(-bytes);
            ahead.addAndGet(-bytes);
        }

        // a query whose last bytes were just given back may leave the set empty
        private boolean isOldest(final long number) {
            final Long oldest = running.ceiling(0L);
            return oldest == null || oldest >= number;
        }
    }

    /** Ends work run {@link #withoutWaiting} that found no room; it says nothing of the query, which goes on. */
    public static final class NoRoomException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        // no stack: it is thrown to be caught by the one that ran the work
        private NoRoomException() {
            super("no room in the query's memory", null, false, false);
        }
    }

    /** What one structure keeps, restated as it grows. Used by one thread at a time. */
    public static final class Holding {

        private final QueryMemory memory;
        private long bytes;

        private Holding(final QueryMemory memory) {
            this.memory = memory;
        }

        /** Counts {@code more} bytes on top of what is kept. */
        public void add(final long more) {
            set(bytes + more);
        }

        public long bytes() {
            return bytes;
        }

        /** Counts nothing any more: the structure is let go. */
        public void release() {
            set(0L);
        }

        /** Restates what is kept as {@code now} bytes. */
        public void set(final long now) {
            if (now != bytes) {
                memory.add(now - bytes);
                bytes = now;
            }
        }
    }
}
