package dev.marregui.cdb.internal.exec;

import java.util.concurrent.atomic.AtomicLong;

import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * The bytes of the pages the pool's workers read ahead of one cursor, counted in the query's memory from when a worker
 * reads a page until the cursor hands it out or closes. Workers add, the consumer removes.
 */
final class AheadPages {

    // what is counted now: changed by the workers and the consumer
    private final AtomicLong bytes = new AtomicLong();
    private final QueryMemory memory = QueryMemory.current();

    /** Counts a page of {@code pageBytes}, true; false, counting nothing, when there is no room for it. */
    boolean add(final long pageBytes) {
        if (!memory.addAhead(pageBytes)) {
            return false;
        }
        bytes.addAndGet(pageBytes);
        return true;
    }

    /** Counts every page still counted no more; called once no worker of the cursor runs. */
    void release() {
        remove(bytes.get());
    }

    void remove(final long pageBytes) {
        bytes.addAndGet(-pageBytes);
        memory.removeAhead(pageBytes);
    }
}
