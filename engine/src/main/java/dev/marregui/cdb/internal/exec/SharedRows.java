package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The rows of a {@link Plan.Shared}, kept from its first reader for the others. Every use has a reader with a cursor of
 * its own, opened with the query as if nothing were shared, and the readers of one query are all built before the first
 * of them is read.
 *
 * <p>Rows read as frames are kept frame by frame: the readers share the frames of the first, on one snapshot, and a
 * frame that is not kept is computed again. Rows read one page after the other are kept as a whole: a reader that comes
 * before they are complete, or after they found no room, reads its own cursor instead, so no reader ever takes part of
 * its rows from another's snapshot. A reader that takes frames gets such pages cut in frames, when they fill more than
 * one.</p>
 *
 * <p>What is kept counts as read ahead ({@link QueryMemory#addPartial}), up to {@link QueryMemory#mostKeptBytes}, which
 * leaves the query the room its other rows need: without room for more, the query runs as if nothing were shared. It
 * stays until the last reader closes. Readers are built, started and closed by the query's thread; the frames are read
 * on any.</p>
 */
final class SharedRows {

    // the pages of a frame of kept pages: the 65,536 rows of a scan's frame, when the pages are full
    private static final int FRAME_PAGES = 64;

    private final AheadPages ahead = new AheadPages();
    private final QueryContext ctx;
    // what the logs hold, changed by the threads that read frames
    private final AtomicLong keptBytes = new AtomicLong();
    private final long mostKeptBytes = QueryMemory.current().mostKeptBytes();
    // the frames every reader shares, null until a reader takes its own as frames
    private KeptFrames frames;
    // the cursor `frames` reads, closed after the last reader
    private Cursor lender;
    private int open;
    // the pages of the first reader that reads one after the other, else null
    private Log pages;
    private boolean pagesComplete;
    // set once a reader's own cursor gave no frames: no other one's will
    private boolean unframed;
    // the readers that have not started: what is kept is for them
    private int waiting;

    SharedRows(final QueryContext ctx) {
        this.ctx = ctx;
    }

    /** One more use, over {@code own}, the query's cursor for this use, which the reader owns. */
    FramedCursor reader(final Cursor own) {
        open++;
        waiting++;
        return new Reader(own);
    }

    private void close(final Cursor own) {
        open--;
        final boolean last = open == 0;
        if (last) {
            pages = null;
            frames = null;
            ahead.release();
        }
        if (own == lender) {
            if (last) {
                own.close();
            }
        } else if (last && lender != null) {
            Rows.close(own, lender);
        } else {
            own.close();
        }
    }

    // the pages of a reader that read them all, null when there are none or not all of them were kept
    private List<Page> complete() {
        return pagesComplete && pages != null ? pages.pages() : null;
    }

    // a copy whose reader may change it
    private static Page copy(final Page page) {
        final Vector[] columns = new Vector[page.columns.length];
        for (int c = 0; c < columns.length; c++) {
            columns[c] = Vector.of(page.columns[c].type, page.size);
            Rows.copyRange(page.columns[c], 0, columns[c], 0, page.size);
        }
        return new Page(columns, page.size);
    }

    private void start() {
        waiting--;
        if (waiting == 0 && pages != null && !pagesComplete) {
            // nobody is left to read them
            pages.drop();
        }
    }

    /** The frames of {@code input}, the pages of each kept as it is read to its end. */
    private final class KeptFrames implements FrameInput {

        private final List<Field> fields;
        private final FrameInput input;
        // a frame's pages, set by the thread that read it to its end and read by any
        private final AtomicReferenceArray<Log> kept;
        // written by the query's thread as readers start, read by the threads that open frames: a frame opened before
        // they see it is kept for nobody, which costs its room only
        private volatile boolean wanted;

        KeptFrames(final FrameInput input, final List<Field> fields) {
            this.input = input;
            this.fields = fields;
            kept = new AtomicReferenceArray<>(input.frames());
        }

        @Override
        public QueryContext context() {
            return input.context();
        }

        @Override
        public int frames() {
            return input.frames();
        }

        @Override
        public Cursor open(final int frame) {
            final Log log = kept.get(frame);
            final List<Page> read = log == null ? null : log.pages();
            if (read != null) {
                return new Replay(fields, read);
            }
            final Cursor rows = input.open(frame);
            return wanted ? new Keeping(rows, frame) : rows;
        }

        // every frame's pages in frame order, null when one is not kept
        List<Page> all() {
            final List<Page> out = new ArrayList<>();
            for (int f = 0; f < kept.length(); f++) {
                final Log log = kept.get(f);
                final List<Page> read = log == null ? null : log.pages();
                if (read == null) {
                    return null;
                }
                out.addAll(read);
            }
            return out;
        }

        /** One frame's rows, kept once its last page is read; used by one thread. */
        private final class Keeping implements Cursor {

            private final int frame;
            private final Cursor rows;
            // null once the frame is done
            private Log log = new Log();

            Keeping(final Cursor rows, final int frame) {
                this.rows = rows;
                this.frame = frame;
            }

            @Override
            public List<Field> fields() {
                return rows.fields();
            }

            @Override
            public Page next() {
                final Page page = rows.next();
                return keep(page) ? copy(page) : page;
            }

            /** {@link #next}'s page uncopied, as the reader does not change it. */
            @Override
            public Page borrow() {
                final Page page = rows.next();
                keep(page);
                return page;
            }

            @Override
            public void close() {
                if (log != null) {
                    log.drop();
                    log = null;
                }
                rows.close();
            }

            // true when the kept page is page itself
            private boolean keep(final Page page) {
                if (page != null) {
                    return log != null && log.add(page);
                }
                if (log != null && log.pages() != null && kept.compareAndSet(frame, null, log)) {
                    log = null;
                }
                return false;
            }
        }
    }

    /** Pages kept in reading order; used by the thread that reads them, then only read, by any. */
    private final class Log {

        // null once dropped
        private List<Page> read = new ArrayList<>();
        private long bytes;

        /** Keeps {@code page}, or drops every page when it finds no room; true when it keeps the very page, no copy. */
        boolean add(final Page page) {
            if (read == null) {
                return false;
            }
            final Page mine = page.trimmed();
            final long pageBytes = mine.heapBytes();
            if (keptBytes.addAndGet(pageBytes) > mostKeptBytes || !ahead.addPartial(pageBytes)) {
                keptBytes.addAndGet(-pageBytes);
                drop();
                return false;
            }
            bytes += pageBytes;
            read.add(mine);
            return mine == page;
        }

        void drop() {
            if (read != null) {
                read = null;
                keptBytes.addAndGet(-bytes);
                ahead.remove(bytes);
            }
        }

        /** The pages kept, null once dropped. */
        List<Page> pages() {
            return read;
        }
    }

    /** One use of the shared query. */
    private final class Reader implements FramedCursor {

        private final Cursor own;
        private boolean closed;
        // where the pages read go for the other readers, null for nowhere
        private Log keeping;
        // what next reads: the reader's own cursor or the kept pages; null until the first page is asked for
        private Cursor source;
        private boolean started;

        Reader(final Cursor own) {
            this.own = own;
        }

        @Override
        public List<Field> fields() {
            return own.fields();
        }

        @Override
        public QueryContext context() {
            return ctx;
        }

        @Override
        public FrameInput frames() {
            final List<Page> kept = complete();
            if (kept != null) {
                if (kept.size() <= FRAME_PAGES) {
                    // one frame: next reads them
                    return null;
                }
                begin();
                return new PageFrames(ctx, own.fields(), kept);
            }
            if (unframed) {
                return null;
            }
            if (frames == null) {
                final FrameInput input = own instanceof final FramedCursor framed ? framed.frames() : null;
                if (input == null) {
                    unframed = true;
                    return null;
                }
                frames = new KeptFrames(input, own.fields());
                lender = own;
            }
            begin();
            frames.wanted = waiting > 0;
            return frames;
        }

        @Override
        public Page next() {
            final Page page = source().next();
            return keep(page) ? copy(page) : page;
        }

        @Override
        public Page borrow() {
            final Cursor from = source();
            if (keeping == null) {
                return from.borrow();
            }
            final Page page = from.next();
            keep(page);
            return page;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (!started) {
                begin();
            }
            if (keeping != null) {
                // it stopped before its last page
                keeping.drop();
                keeping = null;
                pages = null;
            }
            SharedRows.this.close(own);
        }

        private void begin() {
            started = true;
            start();
        }

        // true when the kept page is page itself
        private boolean keep(final Page page) {
            if (keeping == null) {
                return false;
            }
            if (page == null) {
                keeping = null;
                pagesComplete = true;
                return false;
            }
            return keeping.add(page);
        }

        private Cursor source() {
            if (source == null) {
                begin();
                List<Page> kept = complete();
                if (kept == null && frames != null) {
                    kept = frames.all();
                }
                source = kept == null ? own : new Replay(own.fields(), kept);
                if (pages == null && frames == null && waiting > 0) {
                    pages = new Log();
                    keeping = pages;
                }
            }
            return source;
        }
    }

    /** Kept pages in frames of {@link #FRAME_PAGES}, in reading order. */
    private record PageFrames(QueryContext context, List<Field> fields, List<Page> kept) implements FrameInput {

        @Override
        public int frames() {
            return Math.ceilDiv(kept.size(), FRAME_PAGES);
        }

        @Override
        public Cursor open(final int frame) {
            final int from = frame * FRAME_PAGES;
            return new Replay(fields, kept.subList(from, Math.min(from + FRAME_PAGES, kept.size())));
        }
    }

    /** Kept pages, one after the other. */
    private static final class Replay implements Cursor {

        private final List<Field> fields;
        private final List<Page> kept;
        private int next;

        Replay(final List<Field> fields, final List<Page> kept) {
            this.fields = fields;
            this.kept = kept;
        }

        @Override
        public List<Field> fields() {
            return fields;
        }

        @Override
        public Page next() {
            final Page page = borrow();
            return page == null ? null : copy(page);
        }

        /** The kept page itself. */
        @Override
        public Page borrow() {
            return next < kept.size() ? kept.get(next++) : null;
        }

        @Override
        public void close() {
            next = kept.size();
        }
    }
}
