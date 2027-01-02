package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.KeySpan;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * An inner or left join whose condition gives a {@link KeySpan}, over a right side that is a segment: the rows are
 * {@link JoinCursor}'s, in its order. The right rows are held by key in time order, and a left row finds those in its
 * span by binary search. The terms of the condition that are neither a key nor an end of the span decide each pair so
 * found. A row whose key has a NULL that matches nothing is in no run, so no row of the other side finds it.
 *
 * <p>A right much larger than the left is read after it: its frames keep, on the pool, only the rows in a span some
 * left row of their key asks for. Any other right is read whole first, and the left streams. {@link JoinCursor} runs
 * instead when the right rows held find no room in the query's memory or have too many keys: an inner join then pairs
 * its rows by the first key, and the other terms filter them. Owns and closes both sides.</p>
 */
final class SpanJoinCursor implements FramedCursor {

    /**
     * The left rows held before the right is read, and the right rows read whole whatever the left has: as many as an
     * ASOF join holds of its right.
     */
    static final int MOST_ROWS_HELD = AsOfFramesCursor.MOST_RIGHT_ROWS;
    /**
     * The right is read after the left when it has this many times its rows. Chosen between two measurements: 65,000
     * left rows against 70,000 took 20 ms so and 10 ms the other way; 215 against 6.2 M, 21 ms and 1.8 s.
     */
    private static final int TIMES_LARGER = 8;

    // the pages of the left side held, with what the rows and the spans by key take for them
    private final AheadPages ahead = new AheadPages();
    private final QueryContext ctx;
    private final Plan.Join join;
    private final QueryMemory.Holding keyedBytes = QueryMemory.hold();
    private final Cursor left;
    private final List<Page> leftPages = new ArrayList<>();
    private final long nowMicros;
    // the columns of a pair the rest of the condition reads
    private final int[] read;
    private final FrameSource right;
    private final KeySpan span;
    private boolean closed;
    // what open failed with, thrown again by every later call
    private Error failedError;
    private RuntimeException failedRuntime;
    // the left's frames, null when it gives its rows through next only
    private FrameInput input;
    // whether JoinCursor runs instead
    private boolean instead;
    private RowsBuffer kept;
    // whether the right rows held are only those in the left's spans
    private boolean leftFirst;
    // whether leftPages holds all of the left
    private boolean leftHeld;
    // whether a left row's span is out of range: the right rows held are then those of the rows before it
    private boolean leftStopped;
    private int leftRows;
    private boolean opened;
    // the right rows held, by key; null when there are none
    private KeyedRows rights;
    // the join's rows, null until next asks for them or JoinCursor runs
    private Cursor rows;

    /** The join of {@code left} and {@code right}, whose condition gives {@code span}. */
    SpanJoinCursor(
            final Cursor left,
            final FrameSource right,
            final Plan.Join join,
            final KeySpan span,
            final long nowMicros,
            final QueryContext ctx
    ) {
        // the planner proved it: a search in rows of another order would find wrong ones
        assert right.risesByRow(span.rightTimestamp());
        this.left = left;
        this.right = right;
        this.join = join;
        this.span = span;
        this.nowMicros = nowMicros;
        this.ctx = ctx;
        final boolean[] reads = new boolean[join.fields().size()];
        if (span.rest() != null) {
            ColumnUse.mark(span.rest(), reads);
        }
        read = AsOfJoinCursor.selected(reads, reads.length);
    }

    /**
     * What the condition of {@code join} gives when this cursor can run it, else null: the right is then a segment
     * whose rows can be left unread, as no expression of it or of the condition fails.
     */
    static KeySpan spanOf(final Plan.Join join) {
        return FrameSource.isSegment(join.right()) && FrameSource.canSkipRows(join.right()) && join.on() != null
                && Functions.neverFails(join.on()) && Functions.rowLocal(join.on()) ? KeySpan.of(join) : null;
    }

    /**
     * The join under {@code filter} with the filter's predicate in its condition, which an inner join's pairs pass in
     * either place, when this cursor can run it ({@link #spanOf}) and answers the filter's rows so; else null.
     */
    static Plan.Join joined(final Plan.Filter filter) {
        if (!(filter.child() instanceof final Plan.Join join) || !"inner".equals(join.kind())) {
            return null;
        }
        final Plan.Join both = new Plan.Join(join.left(), join.right(), join.kind(), new Bound.Call("and",
                List.of(join.on(), filter.predicate()), CdbType.BOOLEAN), join.rightTimestamp(), join.fields());
        return spanOf(both) == null ? null : both;
    }

    @Override
    public List<Field> fields() {
        return join.fields();
    }

    @Override
    public QueryContext context() {
        return ctx;
    }

    @Override
    public FrameInput frames() {
        open();
        if (closed) {
            return null;
        }
        if (instead) {
            return rows instanceof final FramedCursor framed ? framed.frames() : null;
        }
        return leftHeld ? new HeldFrames() : input == null ? null : new StagedFrames(input, Pairs::new);
    }

    @Override
    public Page next() {
        open();
        if (closed) {
            return null;
        }
        ctx.check();
        if (rows == null) {
            rows = leftHeld ? new Pairs(new Held(leftPages))
                    : input instanceof final FrameSource source
                            ? new ExchangeCursor(source, join.fields(), Pairs::new)
                            : new Pairs(leftAgain(null, null));
        }
        final Page page = rows.next();
        if (page == null) {
            close();
        }
        return page;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try (left; right; final Cursor _ = rows) {
            rights = null;
        } finally {
            letGo();
            ahead.release();
        }
    }

    /** True when {@link JoinCursor} ran instead. */
    @TestOnly
    boolean ranInstead() {
        return instead;
    }

    /** True when the left was read first. */
    @TestOnly
    boolean readLeftFirst() {
        return leftFirst;
    }

    // the heap a page of the left takes, and its rows and spans by key
    private static long bytesOf(final Page page) {
        return page.heapBytes() + (KeyedRows.ROW_BYTES + KeySpans.ROW_BYTES + 2L * Long.BYTES) * page.size;
    }

    private static boolean isForMemory(final CdbException failure) {
        return failure.isOverMemory() || failure.isMemoryBusy();
    }

    private void open() {
        if (failedRuntime != null) {
            throw failedRuntime;
        }
        if (failedError != null) {
            throw failedError;
        }
        if (opened || closed) {
            return;
        }
        opened = true;
        try {
            ctx.check();
            final long rightRows = right.rowsFrom(0);
            Cursor again = null;
            if (rightRows > MOST_ROWS_HELD) {
                input = left instanceof final FramedCursor framed ? framed.frames() : null;
                final FrameSource large = input instanceof final FrameSource source
                        && source.rowsFrom(0) > rightRows / TIMES_LARGER ? source : null;
                if (large == null || isHeldFirst(large)) {
                    again = input == null ? holdPages() : holdFrames();
                    leftHeld = again == null;
                    leftFirst = leftHeld && leftRows <= rightRows / TIMES_LARGER;
                }
            } else if (left instanceof final FramedCursor framed) {
                input = framed.frames();
            }
            hold(again);
        } catch (final RuntimeException e) {
            failedRuntime = e;
            throw e;
        } catch (final Error e) {
            failedError = e;
            throw e;
        }
    }

    // whether the left, a large table's rows, is read before the right: its filter may keep few. An inner join's scan
    // of it then leaves out the keys outside the right's, as it does after the right, or it would read the whole table
    private boolean isHeldFirst(final FrameSource large) {
        if (FrameSource.keepsEveryRow(large.segment())) {
            return false;
        }
        final int key = span.leftKeys()[0];
        final CdbType type = large.fields().get(key).type();
        if (!"inner".equals(join.kind()) || !KeyRange.supports(type)) {
            return true;
        }
        final RuntimeBound bound = new RuntimeBound(key, type);
        if (!large.bind(bound)) {
            return true;
        }
        if (!FrameSource.keepsEveryRow(right.segment())) {
            // the right's filter would run twice, for the keys and for the rows
            return false;
        }
        KeyRange.of(right, span.rightKeys()[0]).narrow(bound);
        return true;
    }

    // holds the left's rows, read through next; null when it has them all, else the left again from its first row
    private Cursor holdPages() {
        while (true) {
            final Page page;
            try {
                ctx.check();
                page = left.next();
            } catch (final RuntimeException e) {
                return leftAgain(null, e);
            }
            if (page == null) {
                return null;
            }
            final long bytes = bytesOf(page);
            if (leftRows + page.size > MOST_ROWS_HELD || !ahead.add(bytes)) {
                return leftAgain(page, null);
            }
            leftPages.add(page);
            leftRows += page.size;
        }
    }

    // holds the left's rows, its frames read on the pool; null when it has them all, else the left again
    private Cursor holdFrames() {
        boolean all = true;
        try (final Job<List<Page>> job = ctx.pool().submit(input.frames(), f -> pages(input.open(f)), ctx)) {
            for (int f = 0; all && f < input.frames(); f++) {
                final List<Page> pages = job.await(f);
                all = pages != null;
                for (int p = 0; all && p < pages.size(); p++) {
                    leftPages.add(pages.get(p));
                    leftRows += pages.get(p).size;
                    all = leftRows <= MOST_ROWS_HELD;
                }
            }
        } catch (final RuntimeException _) {
            // the join meets the failure again, unless an inner one has no right row and reads no left one
            ctx.check();
            all = false;
        }
        if (all) {
            return null;
        }
        // no worker runs any more, so what they counted for pages not handed over goes too
        leftPages.clear();
        ahead.release();
        return leftAgain(null, null);
    }

    // a frame's pages, on any thread, counted; null when they have more rows than are held or no room
    private List<Page> pages(final Cursor frame) {
        final List<Page> pages = new ArrayList<>();
        try (frame) {
            int rows = 0;
            Page page;
            while ((page = frame.next()) != null) {
                rows += page.size;
                if (rows > MOST_ROWS_HELD || !ahead.add(bytesOf(page))) {
                    return null;
                }
                pages.add(page);
                ctx.check();
            }
        }
        return pages;
    }

    // the left from its first row, for a join that reads its frames or its rows: after the pages held come uncounted
    // and failed, unless they are null
    private Cursor leftAgain(final Page uncounted, final RuntimeException failed) {
        return input != null ? new FramesAgain(input, left)
                : opened && (!leftPages.isEmpty() || uncounted != null || failed != null)
                        ? new ReadAgain(leftPages, ahead, SpanJoinCursor::bytesOf, uncounted, failed, left) : left;
    }

    // holds the right's rows, those in the left's spans or all; again is the left from its first row, null when it is
    // held or untouched
    private void hold(final Cursor again) {
        boolean held;
        try {
            held = leftFirst ? holdSpans() : holdAll(new ExchangeCursor(right.rescanned(scan -> scan)));
        } catch (final CdbException e) {
            if (!isForMemory(e)) {
                throw e;
            }
            held = false;
        }
        if (!held) {
            letGo();
            instead = true;
            if (leftHeld && input != null) {
                leftPages.clear();
                ahead.release();
            }
            rows = instead(again == null ? leftAgain(null, null) : again);
        } else if (rights == null && "inner".equals(join.kind()) && !leftStopped) {
            // as JoinCursor: an inner join without a right row reads no left one. A left that stopped is read up to its
            // error, as the rows after it may have pairs
            close();
        } else if (again != null && input == null) {
            rows = new Pairs(again);
        } else if (!leftHeld && input instanceof final FrameSource source && "inner".equals(join.kind())) {
            JoinCursor.FrameJoin.boundLeft(source, span.leftKeys()[0], kept, span.rightKeys()[0]);
        }
    }

    // stops holding right rows
    private void letGo() {
        if (kept != null) {
            kept.release();
            kept = null;
        }
        rights = null;
        keyedBytes.release();
    }

    private Cursor instead(final Cursor again) {
        final Cursor all = new ExchangeCursor(right);
        final boolean inner = "inner".equals(join.kind());
        final Bound pairing = inner ? span.equality() : join.on();
        final Function<Cursor, Cursor> condition = pairs -> new FilterCursor(pairs,
                Functions.compile(span.unpaired(), nowMicros));
        if (again instanceof final FramedCursor framed) {
            final Cursor pairs = JoinCursor.parallel(framed, all, join.kind(), pairing, nowMicros, join.fields());
            return inner ? new FrameStageCursor((FramedCursor) pairs, condition) : pairs;
        }
        final Cursor pairs = JoinCursor.open(again, all, join.kind(), pairing, nowMicros, join.fields(), ctx);
        return inner ? condition.apply(pairs) : pairs;
    }

    // the right rows in a span a left row of their key asks for; false when they have too many keys
    private boolean holdSpans() {
        final Ends ends = new Ends();
        final List<Page> spanned = new ArrayList<>(leftPages.size());
        // up to a row whose span has an end out of range, where the pairs end too
        final RangedInput held = new RangedInput(new Held(leftPages));
        int rowCount = 0;
        Page page;
        while ((page = held.next()) != null) {
            final Page withEnds = held.upTo(page, ends::beside);
            if (withEnds != null) {
                spanned.add(withEnds);
                rowCount += withEnds.size;
            }
        }
        leftStopped = held.isStopped();
        final int width = left.fields().size();
        final KeyedRows lefts = KeyedRows.of(spanned, rowCount, span.leftKeys(), withoutNull(span.leftKeys()),
                span.rightKeys(), width, ctx);
        if (lefts == null) {
            return false;
        }
        final int timestamp = span.rightTimestamp();
        final KeySpans spans = new KeySpans(lefts, width + 1,
                right.fields().get(timestamp).type() == CdbType.TIMESTAMP_NS, ctx);
        return spans.isEmpty() || holdAll(new ExchangeCursor(right.rescanned(scan -> within(scan, spans.all())),
                right.fields(), frame -> new FilterCursor(frame, spans.test(timestamp))));
    }

    // all rows of in, which it closes; false when they have too many keys
    private boolean holdAll(final Cursor in) {
        kept = new RowsBuffer(right.fields());
        try (in) {
            Page page;
            while ((page = in.next()) != null) {
                kept.addAll(page);
            }
        }
        if (kept.rowCount() == 0) {
            return true;
        }
        final List<Page> pages = new ArrayList<>(kept.pageCount());
        for (int p = 0; p < kept.pageCount(); p++) {
            pages.add(kept.page(p));
        }
        keyedBytes.set(KeyedRows.BUILD_BYTES * kept.rowCount());
        rights = KeyedRows.of(pages, kept.rowCount(), span.rightKeys(), withoutNull(span.rightKeys()), span.leftKeys(),
                span.rightTimestamp(), ctx);
        if (rights == null) {
            return false;
        }
        keyedBytes.set(rights.heapBytes());
        return true;
    }

    // those of a side's key columns in which NULL matches nothing
    private int[] withoutNull(final int[] keys) {
        final int[] columns = new int[keys.length];
        int n = 0;
        for (int k = 0; k < keys.length; k++) {
            if (!span.nullMatches()[k]) {
                columns[n++] = keys[k];
            }
        }
        return Arrays.copyOf(columns, n);
    }

    // scan over what it and ranges both hold, or more: of two lists of ranges its own stays
    private static Plan.Scan within(final Plan.Scan scan, final Plan.TimeRanges ranges) {
        final long last = ranges.to()[ranges.to().length - 1];
        return new Plan.Scan(scan.table(), scan.columns(), Math.max(scan.fromColumnUnit(), ranges.from()[0]),
                last == Long.MAX_VALUE ? scan.toColumnUnit() : Math.min(scan.toColumnUnit(), last + 1), scan.terms(),
                scan.newestFirst(), scan.fields(), scan.nanosecondBounds(),
                scan.spans() == null ? ranges : scan.spans());
    }

    /** The ends of the left rows' spans, for one thread: compiled expressions reuse their vectors. */
    private final class Ends {

        private final VectorFn[] ends = new VectorFn[2 * span.ends().size()];

        Ends() {
            for (int e = 0; e < ends.length; e++) {
                final KeySpan.Ends of = span.ends().get(e >> 1);
                final Bound end = (e & 1) == 0 ? of.first() : of.second();
                ends[e] = end == null ? null : Functions.compile(end, nowMicros);
            }
        }

        /**
         * {@code page} with two columns more: the earliest and the latest right time each row asks for. Both are NULL
         * for a row that asks for none, as an end is NULL or the ends leave nothing between them: no right time is
         * NULL.
         */
        Page beside(final Page page) {
            final CdbType type = right.fields().get(span.rightTimestamp()).type();
            final Vector low = Vector.of(type, page.size);
            final Vector high = Vector.of(type, page.size);
            for (int r = 0; r < page.size; r++) {
                low.setLong(r, Vector.NULL_LONG + 1);
                high.setLong(r, Long.MAX_VALUE);
            }
            for (int e = 0; e < ends.length; e += 2) {
                final Vector first = ends[e] == null ? null : ends[e].eval(page);
                final Vector second = ends[e + 1] == null ? null : ends[e + 1].eval(page);
                final boolean strict = span.ends().get(e >> 1).strict();
                final boolean symmetric = span.ends().get(e >> 1).symmetric();
                for (int r = 0; r < page.size; r++) {
                    long from = first == null ? Vector.NULL_LONG + 1 : first.getLong(r);
                    long to = second == null ? Long.MAX_VALUE : second.getLong(r);
                    if (from == Vector.NULL_LONG || to == Vector.NULL_LONG) {
                        from = Long.MAX_VALUE;
                        to = Vector.NULL_LONG;
                    } else if (strict) {
                        // one end: the next time after it, or before, with none after the last
                        if (second == null && from == Long.MAX_VALUE) {
                            to = Vector.NULL_LONG;
                        } else if (second == null) {
                            from++;
                        } else {
                            to--;
                        }
                    } else if (from > to && symmetric) {
                        final long larger = from;
                        from = to;
                        to = larger;
                    }
                    low.setLong(r, Math.max(low.getLong(r), from));
                    high.setLong(r, Math.min(high.getLong(r), to));
                }
            }
            for (int r = 0; r < page.size; r++) {
                if (low.getLong(r) > high.getLong(r)) {
                    low.setNull(r);
                    high.setNull(r);
                }
            }
            final Vector[] columns = Arrays.copyOf(page.columns, page.columns.length + 2);
            columns[page.columns.length] = low;
            columns[page.columns.length + 1] = high;
            return new Page(columns, page.size);
        }
    }

    /** The left again from its first frame, for a join that reads its frames or its rows. */
    private static final class FramesAgain implements FramedCursor {

        private final List<Field> fields;
        private final FrameInput input;
        private Cursor current;
        private int frame;

        FramesAgain(final FrameInput input, final Cursor left) {
            this.input = input;
            fields = left.fields();
        }

        @Override
        public List<Field> fields() {
            return fields;
        }

        @Override
        public QueryContext context() {
            return input.context();
        }

        @Override
        public FrameInput frames() {
            return input;
        }

        @Override
        public Page next() {
            while (current != null || frame < input.frames()) {
                input.context().check();
                if (current == null) {
                    current = input.open(frame++);
                }
                final Page page = current.next();
                if (page != null) {
                    return page;
                }
                close();
            }
            return null;
        }

        /** Closes the frame being read; the join that read the left first closes the left. */
        @Override
        public void close() {
            final Cursor open = current;
            current = null;
            if (open != null) {
                open.close();
            }
        }
    }

    /** Pages held, in order; each is handed out as it is. */
    private final class Held implements Cursor {

        private final List<Page> pages;
        private int page;

        Held(final List<Page> pages) {
            this.pages = pages;
        }

        @Override
        public List<Field> fields() {
            return left.fields();
        }

        @Override
        public Page next() {
            return page < pages.size() ? pages.get(page++) : null;
        }

        @Override
        public void close() {
            // the join lets the pages go
        }
    }

    /** The pairs of each left page held, a frame of its own. */
    private final class HeldFrames implements FrameInput {

        @Override
        public QueryContext context() {
            return ctx;
        }

        @Override
        public int frames() {
            return Math.max(1, leftPages.size());
        }

        @Override
        public Cursor open(final int frame) {
            return new Pairs(new Held(leftPages.isEmpty() ? leftPages : leftPages.subList(frame, frame + 1)));
        }
    }

    /**
     * The pairs of the left rows it is given: candidates are found for left row after left row of a page until a page
     * of them is full, the rest of the condition decides them together, and those it keeps are copied out, with the
     * left rows that have none in a left join. Where a left row, or the condition for a pair, has a value
     * out of its type's range, the pairs before it come first. Closes the left it is given.
     */
    private final class Pairs implements Cursor {

        private final VectorFn condition = span.rest() == null ? null : Functions.compile(span.rest(), nowMicros);
        private final Ends ends = new Ends();
        private final Cursor from;
        private final RangedInput input;
        private final KeyedRows.Lookup keys = rights == null ? null : rights.lookup();
        private final boolean leftJoin = "left".equals(join.kind());
        private final RowsPacker packer = new RowsPacker(join.fields());
        // the candidates: what the rest of the condition reads of each, and its rows
        private final Page candidates = new Page(new Vector[join.fields().size()], 0);
        private final int[] leftRow = new int[Page.CAPACITY];
        private final int[] rightRow = new int[Page.CAPACITY];
        // the page of the left, and with its spans' ends beside its columns; null before the first
        private Page lefts;
        private Page in;
        // the left row whose candidates are looked for, its next one's place in the run of its key, and its run's end
        private int row;
        private int at;
        private int end;
        // whether the candidates found are not all copied out yet; which of them hold, null for all; the next to copy
        private boolean found;
        private Vector holds;
        private int next;
        // the first left row that may still have a pair, and whether it has had one
        private int pending;
        private boolean matched;
        // whether the condition failed for the candidate after the last one decided
        private boolean failed;

        Pairs(final Cursor from) {
            this.from = from;
            input = new RangedInput(from);
            for (final int c : read) {
                candidates.columns[c] = Vector.of(join.fields().get(c).type(), Page.CAPACITY);
            }
        }

        @Override
        public List<Field> fields() {
            return join.fields();
        }

        @Override
        public Page next() {
            while (true) {
                if (!found) {
                    if (in == null || pending == in.size) {
                        lefts = input.next();
                        in = lefts == null ? null : input.upTo(lefts, ends::beside);
                        if (in == null) {
                            return input.end(packer.flush());
                        }
                        row = -1;
                        pending = 0;
                    }
                    ctx.check();
                    find();
                    if (condition != null) {
                        decide();
                    }
                    next = 0;
                    found = true;
                }
                if (!copy()) {
                    return packer.full();
                }
                found = false;
                if (failed) {
                    in = null;
                }
            }
        }

        @Override
        public void close() {
            from.close();
        }

        // fills the candidates, from where it stopped
        private void find() {
            for (final int c : read) {
                // else the texts of the candidates before would be held beside the new ones
                candidates.columns[c].clear();
            }
            int n = 0;
            while (true) {
                while (at < end && n < Page.CAPACITY) {
                    leftRow[n] = row;
                    rightRow[n++] = rights.row(at++);
                }
                if (at < end || row + 1 >= in.size) {
                    break;
                }
                seek(++row);
            }
            if (at == end && row + 1 >= in.size) {
                row = in.size;
            }
            final int width = left.fields().size();
            for (final int c : read) {
                final Vector out = candidates.columns[c];
                for (int i = 0; i < n; i++) {
                    if (c < width) {
                        out.copy(in.columns[c], leftRow[i], i);
                    } else {
                        out.copy(rights.pageOf(rightRow[i]).columns[c - width], rightRow[i] & Rows.ROW_MASK, i);
                    }
                }
            }
            candidates.size = n;
        }

        // which candidates hold; those before the first the condition fails for, whose left row is then the last
        private void decide() {
            final int all = candidates.size;
            final Page decided = input.upTo(candidates, this::held);
            final int size = decided == null ? 0 : decided.size;
            if (size < all) {
                failed = true;
                row = leftRow[size];
                candidates.size = size;
            }
        }

        // pairs, with the condition's answer for each
        private Page held(final Page pairs) {
            holds = condition.eval(pairs);
            return pairs;
        }

        // the run of the candidates of left row r
        private void seek(final int r) {
            at = 0;
            end = 0;
            final int width = left.fields().size();
            final long low = in.columns[width].getLong(r);
            final int group = keys == null || low == Vector.NULL_LONG ? KeyedRows.NONE : keys.groupOf(in, r);
            if (group != KeyedRows.NONE) {
                at = firstAfter(group, low - 1);
                end = firstAfter(group, in.columns[width + 1].getLong(r));
            }
        }

        // the first place in the key's run of a row later than the time
        private int firstAfter(final int group, final long timeInUnit) {
            int from = rights.start(group);
            int to = rights.start(group + 1);
            while (from < to) {
                final int middle = (from + to) >>> 1;
                if (rights.timeInUnit(middle) > timeInUnit) {
                    to = middle;
                } else {
                    from = middle + 1;
                }
            }
            return from;
        }

        // copies out the candidates that hold and the left rows without any; false when a page is full before the end
        private boolean copy() {
            while (next < candidates.size) {
                if (!settle(leftRow[next])) {
                    return false;
                }
                final int i = next++;
                if (holds == null || holds.getBoolean(i)) {
                    packer.appendJoined(lefts, leftRow[i], rights.pageOf(rightRow[i]), rightRow[i] & Rows.ROW_MASK);
                    matched = true;
                    if (packer.isFull()) {
                        return false;
                    }
                }
            }
            // the row whose candidates are not all found yet stays pending
            return settle(row);
        }

        // passes the pending left rows before row: one without a pair comes out alone in a left join
        private boolean settle(final int row) {
            while (pending < row) {
                final boolean alone = leftJoin && !matched;
                if (alone) {
                    packer.appendJoined(lefts, pending, null, 0);
                }
                pending++;
                matched = false;
                if (alone && packer.isFull()) {
                    return false;
                }
            }
            return true;
        }
    }
}
