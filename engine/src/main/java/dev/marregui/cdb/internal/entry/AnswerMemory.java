package dev.marregui.cdb.internal.entry;

import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * The memory a statement and its answer hold, for a server that keeps the rows while it sends them: counted with the
 * engine's own in the budget all queries share, and refused with a {@link dev.marregui.cdb.CdbException} past it.
 */
public final class AnswerMemory {

    private final QueryMemory memory;

    private AnswerMemory(final QueryMemory memory) {
        this.memory = memory;
    }

    /** The account of the statement this thread runs or answers, which {@link #scoped} opened. */
    public static AnswerMemory current() {
        return new AnswerMemory(QueryMemory.current());
    }

    /** What one structure of the current account keeps, nothing yet. */
    public static Held hold() {
        return new Held(QueryMemory.hold());
    }

    /** Runs {@code op} with an account of its own, in which the statements it runs count, given back when it ends. */
    public static <R, X extends Throwable> R scoped(final ScopedValue.CallableOp<R, X> op) throws X {
        return QueryMemory.scoped(op);
    }

    /** What all queries hold now, and may. */
    public static Use use() {
        final QueryMemory.Budget budget = QueryMemory.budget();
        return new Use(budget.limitBytes(), budget.usedBytes(), budget.refused());
    }

    public void add(final long bytes) {
        memory.add(bytes);
    }

    public long heldBytes() {
        return memory.heldBytes();
    }

    public void remove(final long bytes) {
        memory.remove(bytes);
    }

    /** From now on no other query waits for this one to end: its client may be slow to take the rows. */
    public void startSending() {
        memory.startSending();
    }

    /** What one structure keeps, restated as it grows. Used by one thread at a time. */
    public static final class Held {

        private final QueryMemory.Holding holding;

        private Held(final QueryMemory.Holding holding) {
            this.holding = holding;
        }

        public void add(final long more) {
            holding.add(more);
        }

        public long bytes() {
            return holding.bytes();
        }

        /** Counts nothing any more: the structure is let go. */
        public void release() {
            holding.release();
        }

        /** Restates what is kept as {@code now} bytes. */
        public void set(final long now) {
            holding.set(now);
        }
    }

    /** The queries' memory: what they may hold together, what they hold, and how many were refused for want of it. */
    public record Use(long limitBytes, long usedBytes, long refused) {
    }
}
