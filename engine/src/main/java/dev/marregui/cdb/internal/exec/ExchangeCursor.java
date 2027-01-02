package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

/**
 * A {@link FrameSource}'s rows as one cursor, frame after frame in frame order: what an operator that streams its
 * input reads. Frames ahead of the one being read run on the pool, as one job of all the source's frames, so memory
 * stays bounded and the order is the serial scan's. Owns and closes its source.
 *
 * <p>A frame's partial is its pages; the job's window ({@link QueryPool}) lets the workers run at most the pool's
 * threads plus one frames past the one being read, so at most that many frames' pages are held. A close stops the
 * frames not started and waits for the ones running before it closes the source. The first failure of a frame closes
 * the job and the source and is thrown by this call and every later one. The pages handed out are the caller's
 * ({@link Page}).</p>
 *
 * <p>One that reads {@link #inTurn in turn} uses no worker: for a reader that stops after a page, which would wait for
 * whole frames of rows it leaves unread.</p>
 */
public final class ExchangeCursor implements FramedCursor {

    // the pages of the frames read ahead are counted from when a worker reads them until they are handed out; a frame
    // that finds no room, or has a value out of its range, is read here instead, a page at a time
    private final AheadPages ahead = new AheadPages();
    private final List<Field> fields;
    // what each frame's rows go through before they are read, on the thread that reads the frame; null for nothing
    private final Function<Cursor, Cursor> perFrame;
    private final FrameSource source;
    private final boolean inTurn;
    // submitted at the first next, so a cursor never read costs the pool nothing
    private Job<List<Page>> job;
    private int frame;
    private List<Page> pages;
    // the rows of the frame the workers left to this thread, else null
    private Cursor streaming;
    private int page;
    private boolean closed;
    private RuntimeException failedRuntime;
    private Error failedError;

    /** The rows of {@code source}; the cursor owns the source. */
    public ExchangeCursor(final FrameSource source) {
        this(source, source.fields(), null, false);
    }

    /**
     * The rows, of {@code fields}, that {@code perFrame} makes of each frame's; it is called on several threads at
     * once. The cursor owns the source.
     */
    ExchangeCursor(final FrameSource source, final List<Field> fields, final Function<Cursor, Cursor> perFrame) {
        this(source, fields, perFrame, false);
    }

    private ExchangeCursor(
            final FrameSource source,
            final List<Field> fields,
            final Function<Cursor, Cursor> perFrame,
            final boolean inTurn
    ) {
        this.source = source;
        this.fields = fields;
        this.perFrame = perFrame;
        this.inTurn = inTurn;
    }

    /** The rows of {@code source}, each page read on the calling thread when it is asked for; owns the source. */
    static ExchangeCursor inTurn(final FrameSource source) {
        return new ExchangeCursor(source, source.fields(), null, true);
    }

    @Override
    public List<Field> fields() {
        return fields;
    }

    @Override
    public QueryContext context() {
        return source.context();
    }

    @Override
    public FrameInput frames() {
        return perFrame == null ? source : new StagedFrames(source, perFrame);
    }

    @Override
    public Page next() {
        if (failedRuntime != null) {
            throw failedRuntime;
        }
        if (failedError != null) {
            throw failedError;
        }
        try {
            while (!closed) {
                if (pages != null && page < pages.size()) {
                    // the list lets go of a page handed out, so the frame's pages are freed as they are read
                    final Page out = pages.set(page++, null);
                    ahead.remove(out.heapBytes());
                    return out;
                }
                pages = null;
                if (streaming != null) {
                    source.context().check();
                    final Page out = streaming.next();
                    if (out != null) {
                        return out;
                    }
                    final Cursor finished = streaming;
                    streaming = null;
                    finished.close();
                    continue;
                }
                if (frame >= source.frames()) {
                    close();
                    return null;
                }
                source.context().check();
                if (inTurn) {
                    streaming = open(frame++);
                    continue;
                }
                if (job == null) {
                    job = source.context().pool().submit(source.frames(), this::pages, source.context());
                }
                pages = job.await(frame);
                if (pages == null) {
                    streaming = open(frame);
                }
                page = 0;
                frame++;
            }
            return null;
        } catch (final RuntimeException e) {
            failedRuntime = e;
            release(e);
            throw e;
        } catch (final Error e) {
            failedError = e;
            release(e);
            throw e;
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        pages = null;
        final Cursor open = streaming;
        streaming = null;
        try (open) {
            if (job != null) {
                job.close();
            }
        } finally {
            ahead.release();
            source.close();
        }
    }

    private Cursor open(final int f) {
        return frames().open(f);
    }

    /**
     * Frame {@code f}'s pages through the segment, on any thread; null when there is no room for them, or when a row
     * has a value out of its range: read a page at a time, the rows before it come first, and may be all that is asked
     * for.
     */
    private List<Page> pages(final int f) {
        final List<Page> out = new ArrayList<>();
        long bytes = 0L;
        try (final Cursor cursor = open(f)) {
            Page p;
            while ((p = cursor.next()) != null) {
                final long pageBytes = p.heapBytes();
                if (!ahead.add(pageBytes)) {
                    ahead.remove(bytes);
                    return null;
                }
                bytes += pageBytes;
                out.add(p);
                source.context().check();
            }
        } catch (final CdbException e) {
            RangeStop.ofRange(e);
            ahead.remove(bytes);
            return null;
        }
        return out;
    }

    /** Closes the job and the source after {@code failure}, which carries any failure of the close. */
    private void release(final Throwable failure) {
        try {
            close();
        } catch (final RuntimeException | Error closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }
}
