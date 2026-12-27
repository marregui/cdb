package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

/**
 * An ASOF join whose left side is a segment. The right side is read whole into an {@link AsOfTable}, then the left's
 * frames find their rows in it on the pool and leave in frame order, so the answer is {@link AsOfJoinCursor}'s.
 *
 * <p>The serial merge runs instead, over the pages already read and then the rest, when the right side has more than
 * {@link #MOST_RIGHT_ROWS} rows, finds no room in the query's memory, fails, or has too many keys. The merge reads
 * the right only up to the left's last time, so it meets the failure or the key limit only where a left row needs what
 * is behind it. Then the rows come through {@link #next} only; else {@link #frames} gives them. Owns and closes both
 * sides.</p>
 */
final class AsOfFramesCursor implements FramedCursor {

    /**
     * The right rows read before the first row leaves. Read and sorted, 1,100,000 rows held the first row back for
     * 100 ms where a LIMIT or a filter leaves few left rows; this many hold it back for about 6 ms.
     */
    static final int MOST_RIGHT_ROWS = 65_536;

    // the pages of the right side, with what the table takes for their rows
    private final AheadPages ahead = new AheadPages();
    private final Plan.AsOfJoin plan;
    private final Cursor right;
    private final List<Page> rightPages = new ArrayList<>();
    private final FrameSource source;
    private final boolean[] used;
    private boolean closed;
    private Cursor joined;
    private boolean merged;
    private int rightRows;

    /** The join over {@code source}'s frames; {@code used} marks the output columns read above it. */
    AsOfFramesCursor(
            final FrameSource source,
            final Cursor right,
            final Plan.AsOfJoin plan,
            final boolean[] used
    ) {
        this.source = source;
        this.right = right;
        this.plan = plan;
        this.used = used;
    }

    @Override
    public List<Field> fields() {
        return plan.fields();
    }

    @Override
    public QueryContext context() {
        return source.context();
    }

    @Override
    public FrameInput frames() {
        source.context().check();
        joined = open();
        return joined instanceof final ExchangeCursor probed ? probed.frames() : null;
    }

    @Override
    public Page next() {
        if (closed) {
            return null;
        }
        source.context().check();
        if (joined == null) {
            joined = open();
        }
        return joined.next();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try (right) {
            if (joined != null) {
                joined.close();
            } else {
                source.close();
            }
        } finally {
            ahead.release();
            rightPages.clear();
        }
    }

    /** True when the rows came from the serial merge. */
    @TestOnly
    boolean merged() {
        return merged;
    }

    // the heap a page of the right side takes, and the table for its rows
    private static long bytesOf(final Page page) {
        return page.heapBytes() + AsOfTable.ROW_BYTES * page.size;
    }

    private Cursor open() {
        final int mostRows = source.frames() == 0 ? 0 : MOST_RIGHT_ROWS;
        while (true) {
            source.context().check();
            final Page page;
            try {
                page = right.next();
            } catch (final RuntimeException e) {
                return merge(null, e);
            }
            if (page == null) {
                break;
            }
            if (rightRows + page.size > mostRows || rightPages.size() == AsOfTable.MAX_PAGES
                    || !ahead.add(bytesOf(page))) {
                return merge(page, null);
            }
            rightPages.add(page);
            rightRows += page.size;
        }
        final AsOfTable table = AsOfTable.of(rightPages, rightRows, plan,
                new AsOfTimes(source.fields(), right.fields(), plan), source.context());
        if (table == null) {
            return merge(null, null);
        }
        final int width = source.fields().size();
        final int[] leftColumns = AsOfJoinCursor.selected(used, width);
        final int[] rightColumns = AsOfJoinCursor.selected(Arrays.copyOfRange(used, width, used.length),
                used.length - width);
        return new ExchangeCursor(source, plan.fields(),
                rows -> new AsOfProbeCursor(rows, table, plan.fields(), leftColumns, rightColumns));
    }

    private Cursor merge(final Page uncounted, final RuntimeException failure) {
        merged = true;
        return new AsOfJoinCursor(new ExchangeCursor(source), new ReadRight(uncounted, failure), plan, used,
                source.context());
    }

    /** The right side again from its first row: the pages read, then the failure that ended them or the rest. */
    private final class ReadRight implements Cursor {

        private final RuntimeException failure;
        private int page;
        // the page there was no room for, else null
        private Page uncounted;

        ReadRight(final Page uncounted, final RuntimeException failure) {
            this.uncounted = uncounted;
            this.failure = failure;
        }

        @Override
        public List<Field> fields() {
            return right.fields();
        }

        @Override
        public Page next() {
            if (page < rightPages.size()) {
                final Page out = rightPages.set(page++, null);
                ahead.remove(bytesOf(out));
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
            return right.next();
        }

        @Override
        public void close() {
            // the join closes the right side itself
        }
    }
}
