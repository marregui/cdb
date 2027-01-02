package dev.marregui.cdb.internal.exec;

import java.util.concurrent.atomic.AtomicLong;

import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * The bytes of the pages, or of the partial tables, the pool's workers make ahead of one cursor, counted in the query's
 * memory from when a worker makes one until the cursor hands it out, merges it or closes. Workers add, the consumer
 * removes.
 */
final class AheadPages {

    // the pages counted now: changed by the workers and the consumer
    private final AtomicLong bytes = new AtomicLong();
    private final QueryMemory memory = QueryMemory.current();
    // the partial tables counted now: changed by the workers and the consumer
    private final AtomicLong partialBytes = new AtomicLong();

    /** Counts a page of {@code pageBytes}, true; false, counting nothing, when there is no room for it. */
    boolean add(final long pageBytes) {
        if (!memory.addAhead(pageBytes)) {
            return false;
        }
        bytes.addAndGet(pageBytes);
        return true;
    }

    /** {@link #add} for a page the query keeps to read again. */
    boolean addKept(final long pageBytes) {
        if (!memory.addKept(pageBytes)) {
            return false;
        }
        bytes.addAndGet(pageBytes);
        return true;
    }

    /** {@link #add} for a partial table's bytes, which may have room where a page has none. */
    boolean addPartial(final long tableBytes) {
        if (!memory.addPartial(tableBytes)) {
            return false;
        }
        partialBytes.addAndGet(tableBytes);
        return true;
    }

    /** Counts every page and table still counted no more; called once no worker of the cursor runs. */
    void release() {
        remove(bytes.get());
        removePartial(partialBytes.get());
    }

    void remove(final long pageBytes) {
        bytes.addAndGet(-pageBytes);
        memory.removeAhead(pageBytes);
    }

    void removePartial(final long tableBytes) {
        partialBytes.addAndGet(-tableBytes);
        memory.removePartial(tableBytes);
    }
}
