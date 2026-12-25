import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** The requests that failed: those the kill cut short and the reads refused too early are counted, others kept. */
final class Faults {

    /** Enough to see what went wrong; the count tells how often. */
    private static final int KEPT = 20;

    private final AtomicLong cutAttempts = new AtomicLong();
    private final AtomicLong cutRequests = new AtomicLong();
    private final AtomicLong readsNotApplied = new AtomicLong();
    private final List<String> unexpected = new ArrayList<>();
    private long unexpectedCount;

    /**
     * Whether {@code fault} is the refusal of a read that waited 10 s for writes to be applied. Only the text tells it
     * from a wrong query: the server answers both with the same status and the same SQLSTATE.
     */
    static boolean isNotApplied(final String fault) {
        return fault.contains("cannot read table, its logged commits are not applied");
    }

    /** Counts an attempt that the kill cut short; {@code first} when it is the first one of its request. */
    void cut(final boolean first) {
        cutAttempts.incrementAndGet();
        if (first) {
            cutRequests.incrementAndGet();
        }
    }

    long cutAttempts() {
        return cutAttempts.get();
    }

    long cutRequests() {
        return cutRequests.get();
    }

    /** The first unexpected failures, in the order they came. */
    synchronized List<String> kept() {
        return List.copyOf(unexpected);
    }

    /** Counts a read that {@link #isNotApplied} tells. */
    void readNotApplied() {
        readsNotApplied.incrementAndGet();
    }

    long readsNotApplied() {
        return readsNotApplied.get();
    }

    synchronized void unexpected(final String client, final String fault) {
        unexpectedCount++;
        if (unexpected.size() < KEPT) {
            unexpected.add(client + ": " + fault);
        }
    }

    synchronized long unexpectedCount() {
        return unexpectedCount;
    }
}
