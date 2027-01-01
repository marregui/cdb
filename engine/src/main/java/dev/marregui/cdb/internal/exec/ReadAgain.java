package dev.marregui.cdb.internal.exec;

import java.util.List;
import java.util.function.ToLongFunction;

import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

/**
 * One side of a join again from its first row: the pages already read, then the failure that ended them or the rest.
 * The join that read them closes the side itself, so a close does nothing.
 */
final class ReadAgain implements Cursor {

    private final AheadPages ahead;
    private final ToLongFunction<Page> bytesOf;
    private final RuntimeException failure;
    private final List<Page> pages;
    private final Cursor rest;
    private int page;
    // the page there was no room for, else null
    private Page uncounted;

    /**
     * The rows of {@code pages}, each counted in {@code ahead} by {@code bytesOf} until it is handed out, then those of
     * {@code uncounted} unless it is null, then {@code failure} or, when that is null, the rows left in {@code rest}.
     */
    ReadAgain(
            final List<Page> pages,
            final AheadPages ahead,
            final ToLongFunction<Page> bytesOf,
            final Page uncounted,
            final RuntimeException failure,
            final Cursor rest
    ) {
        this.pages = pages;
        this.ahead = ahead;
        this.bytesOf = bytesOf;
        this.uncounted = uncounted;
        this.failure = failure;
        this.rest = rest;
    }

    @Override
    public List<Field> fields() {
        return rest.fields();
    }

    @Override
    public Page next() {
        if (page < pages.size()) {
            final Page out = pages.set(page++, null);
            ahead.remove(bytesOf.applyAsLong(out));
            return out;
        }
        if (uncounted != null) {
            final Page out = uncounted;
            uncounted = null;
            return out;
        }
        if (failure != null) {
            throw failure;
        }
        return rest.next();
    }

    @Override
    public void close() {
        // the join closes the side
    }
}
