package dev.marregui.cdb.internal.exec;

import java.util.List;
import java.util.function.Function;
import java.util.function.IntFunction;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The input sorted by its keys, stable; NULLs first ascending, last descending (a descending key reverses the
 * ascending order), except a DOUBLE NULL, which QuestDB orders as the largest value (its NaN): last ascending, first
 * descending; text by {@link String#compareTo}. The first {@link #next()} reads the whole input and closes it, then
 * pages are emitted.
 *
 * <p>With a limit of k, at least 0, only the first k rows of that order are kept and emitted: the first k input rows
 * are buffered as read; from row k + 1 on they form a max-heap (the row that sorts last at the root, ties broken by
 * input order), and a later row replaces the root only when it sorts strictly before it, so it costs one comparison
 * unless it enters. The k rows held are then sorted by key and input order. Its gain over the full sort is not
 * measured.
 *
 * <p>The sort asks for a cancel before each run of a page's rows or more, and at every page's worth of rows merged.
 */
final class SortCursor implements Cursor {

    /** Runs this short are insertion-sorted: a merge below it costs more than it saves (the usual cut-over). */
    private static final int INSERTION_RUN = 32;

    private final Cursor child;
    // the columns that hold text, and the others
    private final int[] textColumns;
    private final int[] plainColumns;
    private final int[] keyColumns;
    private final boolean[] descending;
    // the rows to keep, -1 for all
    private final int limit;
    // the bounds the kept rows put on the first key, shared with the other frames' sorts; null for none
    private final RuntimeBound bound;
    // asked for a cancel while the rows are sorted; null for a sort that cannot be cancelled
    private final QueryContext ctx;
    // the order's bytes, its scratch copy's while it is sorted, and the heap's
    private final QueryMemory.Holding indexes = QueryMemory.hold();
    private RowsBuffer rows;
    // the input order of each held row once the heap replaced one, else null and a row's index is its input order
    private long[] sequence;
    private int[] order;
    // true when no page of these rows can reach its bound of text, so none is looked at row by row
    private boolean shortTexts;
    private int emitted;

    @TestOnly
    SortCursor(final Cursor child, final List<Plan.SortKey> keys) {
        this(child, keys, -1);
    }

    @TestOnly
    SortCursor(final Cursor child, final List<Plan.SortKey> keys, final long limit) {
        this(child, keys, limit, null, null);
    }

    SortCursor(final Cursor child, final List<Plan.SortKey> keys, final long limit, final QueryContext ctx) {
        this(child, keys, limit, null, ctx);
    }

    // bound, null for none, is on the first key's column
    private SortCursor(
            final Cursor child,
            final List<Plan.SortKey> keys,
            final long limit,
            final RuntimeBound bound,
            final QueryContext ctx
    ) {
        this.child = child;
        this.bound = bound;
        this.ctx = ctx;
        textColumns = Rows.columns(child.fields(), true);
        plainColumns = Rows.columns(child.fields(), false);
        keyColumns = new int[keys.size()];
        descending = new boolean[keys.size()];
        for (int k = 0; k < keyColumns.length; k++) {
            keyColumns[k] = keys.get(k).column();
            descending[k] = keys.get(k).descending();
        }
        // a buffer holds fewer than 2^31 rows, so a larger limit keeps them all
        this.limit = limit < 0 || limit > Integer.MAX_VALUE ? -1 : (int) limit;
    }

    /**
     * ORDER BY, with or without a limit over {@code source}'s frames: each frame sorted stably (or its first
     * {@code limit} rows kept) on the pool, the runs merged with ties in frame order. The answer is the serial
     * operator's, the same bits whatever the pool's size. Owns and closes the source.
     *
     * <p>With a limit of k, a frame that holds k rows needs no row of any frame whose first key sorts after that of the
     * worst of them: k rows sort before it. That key bounds what the scans of all the frames still read; a row equal
     * on it stays, as the other keys or the input order may let it in.</p>
     */
    static Cursor parallel(final FrameSource source, final List<Plan.SortKey> keys, final long limit) {
        final QueryContext ctx = source.context();
        return new Merged(source.fields(), keys, limit, bound(source, keys, limit), ctx, source.frames(),
                f -> new Checked(source.open(f), ctx), source::submit, source::close);
    }

    /**
     * The merge of {@link #parallel}, over {@code frames} frames read by {@code open} and run as one job by
     * {@code submit}; {@code closeSource} releases what the frames read, after the job is closed.
     */
    @TestOnly
    static Cursor merged(
            final List<Field> fields,
            final List<Plan.SortKey> keys,
            final long limit,
            final int frames,
            final IntFunction<Cursor> open,
            final Function<IntFunction<SortCursor>, Job<SortCursor>> submit,
            final Runnable closeSource
    ) {
        return new Merged(fields, keys, limit, null, null, frames, open, submit, closeSource);
    }

    // the bounds on the first key that the source's scans read, null where they can use none
    private static RuntimeBound bound(final FrameSource source, final List<Plan.SortKey> keys, final long limit) {
        if (limit <= 0 || keys.isEmpty()) {
            return null;
        }
        final int column = keys.getFirst().column();
        final CdbType type = source.fields().get(column).type();
        if (!RuntimeBound.supports(type)) {
            return null;
        }
        final RuntimeBound bound = new RuntimeBound(column, type);
        return source.bind(bound) ? bound : null;
    }

    @Override
    public List<Field> fields() {
        return child.fields();
    }

    @Override
    public Page next() {
        if (order == null) {
            sort();
        }
        final int n = order.length;
        if (emitted == n) {
            return null;
        }
        final Page out = Page.allocate(child.fields());
        final int most = Math.min(Page.CAPACITY, n - emitted);
        // the texts first, as they decide how many rows the page takes: row by row only when they may fill it
        if (shortTexts || textsFit(most, out.textRoom())) {
            gather(out, textColumns, most);
            out.size = most;
        }
        while (out.size < most && !out.isFull()) {
            final int row = order[emitted + out.size];
            final Page from = rows.pageOf(row);
            for (final int c : textColumns) {
                out.columns[c].copy(from.columns[c], row & Rows.ROW_MASK, out.size);
            }
            out.size++;
        }
        gather(out, plainColumns, out.size);
        emitted += out.size;
        if (emitted == n) {
            letGo();
        }
        return out;
    }

    @Override
    public void close() {
        letGo();
        child.close();
    }

    private void letGo() {
        if (rows != null) {
            rows.release();
            rows = null;
        }
        indexes.release();
    }

    private void sort() {
        final RowsBuffer buffer = new RowsBuffer(child.fields());
        rows = buffer;
        final int[] heap;
        if (limit < 0) {
            readAll(buffer);
            heap = null;
        } else {
            heap = keepFirst(buffer);
        }
        child.close();
        shortTexts = shortTexts(textColumns, buffer);
        if (heap != null) {
            // the heap and the scratch copy, an int a row each, and the input order, a long
            indexes.set((2L * Integer.BYTES + Long.BYTES) * heap.length);
            if (heap.length > 1) {
                mergeSort(heap, new int[heap.length], 0, heap.length);
            }
            indexes.set((long) (Integer.BYTES + Long.BYTES) * heap.length);
            order = heap;
            return;
        }
        final int n = buffer.rowCount();
        indexes.set(2L * Integer.BYTES * n);
        final int[] index = new int[n];
        for (int i = 0; i < n; i++) {
            index[i] = i;
        }
        if (keyColumns.length > 0 && n > 1) {
            mergeSort(index, new int[n], 0, n);
        }
        order = index;
        indexes.set((long) Integer.BYTES * n);
    }

    /** True when a page of any {@link Page#CAPACITY} rows of the buffers has room left for text. */
    private static boolean shortTexts(final int[] textColumns, final RowsBuffer... buffers) {
        long row = 0L;
        for (final int c : textColumns) {
            int longest = 0;
            SymbolDictionary dictionary = null;
            for (final RowsBuffer buffer : buffers) {
                for (int p = 0; p < buffer.pageCount(); p++) {
                    final Vector texts = buffer.page(p).columns[c];
                    final SymbolDictionary own = texts.symbolDictionary();
                    if (own != null && dictionary != null && own != dictionary) {
                        // a page takes one dictionary's values as keys and another's as text, of any length
                        return false;
                    }
                    dictionary = own == null ? dictionary : own;
                    longest = Math.max(longest, texts.longestText());
                }
            }
            row += longest;
        }
        return row * Page.CAPACITY < Page.TEXT_BYTES;
    }

    private void readAll(final RowsBuffer buffer) {
        Page page;
        while ((page = child.borrow()) != null) {
            buffer.addAll(page);
        }
    }

    /**
     * Reads the input keeping the first {@link #limit} rows of the order; returns the heap of their row indexes, or
     * null when the input held no more than {@link #limit} rows, all of them in the buffer in input order.
     */
    private int[] keepFirst(final RowsBuffer buffer) {
        int[] heap = null;
        long base = 0;
        Page page;
        while ((page = child.borrow()) != null) {
            int r = 0;
            if (heap == null) {
                final int room = limit - buffer.rowCount();
                if (page.size <= room) {
                    buffer.addAll(page);
                    base += page.size;
                    continue;
                }
                for (; r < room; r++) {
                    buffer.add(page, r);
                }
                // the heap, an int a row, and the input order, a long
                indexes.set((long) (Integer.BYTES + Long.BYTES) * buffer.rowCount());
                heap = heapOf(buffer.rowCount());
            }
            if (heap.length > 0 && keyColumns.length > 0) {
                for (; r < page.size; r++) {
                    final int root = heap[0];
                    if (compare(page, r, rows.pageOf(root), root & Rows.ROW_MASK) < 0) {
                        buffer.set(root, page, r);
                        sequence[root] = base + r;
                        siftDown(heap, 0, heap.length);
                    }
                }
            }
            base += page.size;
            if (bound != null && heap.length > 0) {
                narrow(heap[0]);
            }
        }
        return heap;
    }

    // no row whose first key sorts after that of row worst, the last of limit held rows, is among the first limit
    private void narrow(final int worst) {
        final Vector key = rows.pageOf(worst).columns[keyColumns[0]];
        final int row = worst & Rows.ROW_MASK;
        if (key.type == CdbType.DOUBLE) {
            // a NULL, the largest value, narrows nothing: ascending every number sorts before it, descending every
            // number after it, and those are left to the heap
            final double value = key.getDouble(row);
            bound.narrow(descending[0] ? value : Double.NEGATIVE_INFINITY,
                    descending[0] ? Double.POSITIVE_INFINITY : value);
        } else {
            // a NULL is the smallest long, which is also where it sorts
            final long value = key.getLong(row);
            bound.narrow(descending[0] ? value : Long.MIN_VALUE, descending[0] ? Long.MAX_VALUE : value);
        }
    }

    // the columns of the next n rows of the order, into out from its first row
    private void gather(final Page out, final int[] columns, final int n) {
        for (final int c : columns) {
            final Vector dst = out.columns[c];
            for (int i = 0; i < n; i++) {
                final int row = order[emitted + i];
                dst.copy(rows.pageOf(row).columns[c], row & Rows.ROW_MASK, i);
            }
        }
    }

    // true when the texts of the next n rows of the order surely leave some of room
    private boolean textsFit(final int n, final long room) {
        long bytes = 0L;
        for (final int c : textColumns) {
            for (int i = 0; i < n; i++) {
                final int row = order[emitted + i];
                bytes += rows.pageOf(row).columns[c].mostTextBytes(row & Rows.ROW_MASK);
            }
        }
        return bytes < room;
    }

    private void check() {
        if (ctx != null) {
            ctx.check();
        }
    }

    /** The rows {@code 0..n-1}, held in input order, as a max-heap. */
    private int[] heapOf(final int n) {
        final int[] heap = new int[n];
        sequence = new long[n];
        for (int i = 0; i < n; i++) {
            heap[i] = i;
            sequence[i] = i;
        }
        for (int i = (n >>> 1) - 1; i >= 0; i--) {
            if ((i & Rows.ROW_MASK) == 0) {
                check();
            }
            siftDown(heap, i, n);
        }
        return heap;
    }

    private void siftDown(final int[] heap, final int from, final int n) {
        final int moving = heap[from];
        int i = from;
        while (true) {
            int larger = 2 * i + 1;
            if (larger >= n) {
                break;
            }
            if (larger + 1 < n && compare(heap[larger + 1], heap[larger]) > 0) {
                larger++;
            }
            if (compare(heap[larger], moving) <= 0) {
                break;
            }
            heap[i] = heap[larger];
            i = larger;
        }
        heap[i] = moving;
    }

    /** Sorts {@code a[from, to)} stably, {@code aux} as scratch of the same length. */
    private void mergeSort(final int[] a, final int[] aux, final int from, final int to) {
        if (to - from <= INSERTION_RUN) {
            for (int i = from + 1; i < to; i++) {
                final int v = a[i];
                int j = i - 1;
                while (j >= from && compare(a[j], v) > 0) {
                    a[j + 1] = a[j];
                    j--;
                }
                a[j + 1] = v;
            }
            return;
        }
        if (to - from > Rows.ROW_MASK) {
            check();
        }
        final int mid = (from + to) >>> 1;
        mergeSort(a, aux, from, mid);
        mergeSort(a, aux, mid, to);
        if (compare(a[mid - 1], a[mid]) <= 0) {
            return;
        }
        System.arraycopy(a, from, aux, from, to - from);
        int i = from;
        int j = mid;
        int k = from;
        while (k < to) {
            // the check stays out of the loop over the rows, which it slows
            final int stop = Math.min(to, k + Page.CAPACITY);
            for (; k < stop; k++) {
                if (j >= to || i < mid && compare(aux[i], aux[j]) <= 0) {
                    a[k] = aux[i++];
                } else {
                    a[k] = aux[j++];
                }
            }
            if (k < to) {
                check();
            }
        }
    }

    /** Held rows {@code x} and {@code y} by key, then by input order once {@link #sequence} holds it. */
    private int compare(final int x, final int y) {
        final int r = compare(rows.pageOf(x), x & Rows.ROW_MASK, rows.pageOf(y), y & Rows.ROW_MASK);
        return r != 0 || sequence == null ? r : Long.compare(sequence[x], sequence[y]);
    }

    private int compare(final Page px, final int rx, final Page py, final int ry) {
        for (int k = 0; k < keyColumns.length; k++) {
            final int c = keyColumns[k];
            final int r = Rows.sortCompare(px.columns[c], rx, py.columns[c], ry);
            if (r != 0) {
                return descending[k] ? -r : r;
            }
        }
        return 0;
    }

    // a frame's input that checks the query's context at each page, so a cancel reaches a frame that reads its rows;
    // the sort of the rows read checks the context itself
    private static final class Checked implements Cursor {

        private final Cursor input;
        private final QueryContext ctx;

        Checked(final Cursor input, final QueryContext ctx) {
            this.input = input;
            this.ctx = ctx;
        }

        @Override
        public List<Field> fields() {
            return input.fields();
        }

        @Override
        public Page next() {
            ctx.check();
            return input.next();
        }

        @Override
        public Page borrow() {
            ctx.check();
            return input.borrow();
        }

        @Override
        public void close() {
            input.close();
        }
    }

    /**
     * The frames sorted on the pool, one serial {@link SortCursor} per frame, then k-way merged on the consumer: a
     * min-heap of the runs by their next row, ties to the lower frame, so the order is the stable sort of the frames
     * read one after the other. Every frame is awaited before the first row is emitted, as any frame may hold it; the
     * job and the source are closed once the last run is in, so the snapshot is released before rows are emitted.
     */
    private static final class Merged implements Cursor {

        private final List<Field> fields;
        private final List<Plan.SortKey> keys;
        private final long limit;
        // shared by the frames' sorts, null for none
        private final RuntimeBound bound;
        private final QueryContext ctx;
        private final int frames;
        private final IntFunction<Cursor> open;
        private final Function<IntFunction<SortCursor>, Job<SortCursor>> submit;
        private final Runnable closeSource;
        // the columns that hold text, and the others
        private final int[] textColumns;
        private final int[] plainColumns;
        private Job<SortCursor> job;
        private boolean inputsClosed;
        // the failure of the load, thrown again by every later call, as the job does
        private RuntimeException failedRuntime;
        private Error failedError;
        // the sorted run of each frame, null until every frame is in and after the last row
        private SortCursor[] runs;
        // the next position in each run's order
        private int[] position;
        // runs with rows left, a min-heap by their next row then by frame
        private int[] heap;
        private int heapSize;
        private long remaining;
        // true when no page of the runs' rows can reach its bound of text
        private boolean shortTexts;
        // the next rows of the merge, each its run and its row in that run's buffer: those from pick to picked are not
        // yet in a page
        private int[] pickRun;
        private int[] pickRow;
        private int pick;
        private int picked;

        Merged(
                final List<Field> fields,
                final List<Plan.SortKey> keys,
                final long limit,
                final RuntimeBound bound,
                final QueryContext ctx,
                final int frames,
                final IntFunction<Cursor> open,
                final Function<IntFunction<SortCursor>, Job<SortCursor>> submit,
                final Runnable closeSource
        ) {
            this.fields = fields;
            this.keys = keys;
            this.limit = limit;
            this.bound = bound;
            this.ctx = ctx;
            this.frames = frames;
            this.open = open;
            this.submit = submit;
            this.closeSource = closeSource;
            textColumns = Rows.columns(fields, true);
            plainColumns = Rows.columns(fields, false);
        }

        @Override
        public List<Field> fields() {
            return fields;
        }

        @Override
        public Page next() {
            if (failedRuntime != null) {
                throw failedRuntime;
            }
            if (failedError != null) {
                throw failedError;
            }
            if (runs == null) {
                if (inputsClosed) {
                    return null;
                }
                load();
            }
            final Page out = Page.allocate(fields);
            // the picks a full page leaves open the next one, so a page is built of two spans of picks at most
            while (!out.isFull() && (pick < picked || pickMore())) {
                fill(out);
            }
            if (out.size == 0) {
                release();
                return null;
            }
            return out;
        }

        @Override
        public void close() {
            release();
            closeInputs();
        }

        // the picked rows into out, until it is full; the texts first, as in the serial sort
        private void fill(final Page out) {
            final int first = pick;
            final int at = out.size;
            final int most = Math.min(picked - pick, Page.CAPACITY - at);
            if (shortTexts || textsFit(most, out.textRoom())) {
                pick += most;
                gather(out, at, textColumns, first);
                out.size += most;
            }
            while (pick < picked && !out.isFull()) {
                final int row = pickRow[pick];
                final Page from = runs[pickRun[pick]].rows.pageOf(row);
                for (final int c : textColumns) {
                    out.columns[c].copy(from.columns[c], row & Rows.ROW_MASK, out.size);
                }
                pick++;
                out.size++;
            }
            gather(out, at, plainColumns, first);
        }

        // the columns of the picks from first to pick, into out from row at
        private void gather(final Page out, final int at, final int[] columns, final int first) {
            for (final int c : columns) {
                final Vector dst = out.columns[c];
                for (int i = first; i < pick; i++) {
                    final int row = pickRow[i];
                    dst.copy(runs[pickRun[i]].rows.pageOf(row).columns[c], row & Rows.ROW_MASK, at + i - first);
                }
            }
        }

        // the next rows of the merge into the picks, all of which are in a page; false after the last row
        private boolean pickMore() {
            final int count = (int) Math.min(pickRow.length, remaining);
            int n = 0;
            while (n < count && heapSize > 0) {
                final int run = heap[0];
                final int[] order = runs[run].order;
                pickRun[n] = run;
                pickRow[n] = order[position[run]++];
                n++;
                if (position[run] == order.length) {
                    heap[0] = heap[--heapSize];
                }
                if (heapSize > 1) {
                    siftDown(0);
                }
            }
            remaining -= n;
            pick = 0;
            picked = n;
            return n > 0;
        }

        // true when the texts of the next n picks surely leave some of room
        private boolean textsFit(final int n, final long room) {
            long bytes = 0L;
            for (final int c : textColumns) {
                for (int i = pick; i < pick + n; i++) {
                    final int row = pickRow[i];
                    bytes += runs[pickRun[i]].rows.pageOf(row).columns[c].mostTextBytes(row & Rows.ROW_MASK);
                }
            }
            return bytes < room;
        }

        /** Sorts every frame, awaiting them in frame order, then closes the job and the source. */
        private void load() {
            job = submit.apply(this::sortFrame);
            final SortCursor[] sorted = new SortCursor[frames];
            try {
                for (int i = 0; i < frames; i++) {
                    // await hands over the run a worker built: its buffer and order are read here after it
                    sorted[i] = job.await(i);
                }
            } catch (final RuntimeException e) {
                failedRuntime = e;
                closeAfter(e);
                throw e;
            } catch (final Error e) {
                failedError = e;
                closeAfter(e);
                throw e;
            }
            closeInputs();
            final RowsBuffer[] buffers = new RowsBuffer[frames];
            long total = 0;
            position = new int[frames];
            heap = new int[frames];
            for (int i = 0; i < frames; i++) {
                buffers[i] = sorted[i].rows;
                final int rows = sorted[i].order.length;
                total += rows;
                if (rows > 0) {
                    heap[heapSize++] = i;
                }
            }
            shortTexts = shortTexts(textColumns, buffers);
            runs = sorted;
            // every run applies the limit as the serial operator reads it, -1 for all
            final int kept = sorted.length == 0 ? -1 : sorted[0].limit;
            remaining = kept < 0 ? total : Math.min(kept, total);
            for (int i = (heapSize >>> 1) - 1; i >= 0; i--) {
                siftDown(i);
            }
            final int page = (int) Math.min(Page.CAPACITY, remaining);
            pickRun = new int[page];
            pickRow = new int[page];
        }

        /** Closes the inputs after {@code failure}, a failure of the close suppressed into it. */
        private void closeAfter(final Throwable failure) {
            try {
                closeInputs();
            } catch (final RuntimeException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
        }

        /** Frame {@code frame} sorted, on any thread; its input is closed whether or not the sort succeeds. */
        private SortCursor sortFrame(final int frame) {
            final Cursor input = open.apply(frame);
            try {
                final SortCursor run = new SortCursor(input, keys, limit, bound, ctx);
                run.sort();
                return run;
            } catch (final RuntimeException | Error e) {
                try {
                    input.close();
                } catch (final RuntimeException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
                throw e;
            }
        }

        private void siftDown(final int from) {
            final int moving = heap[from];
            int i = from;
            while (true) {
                int smaller = 2 * i + 1;
                if (smaller >= heapSize) {
                    break;
                }
                if (smaller + 1 < heapSize && compareHeads(heap[smaller + 1], heap[smaller]) < 0) {
                    smaller++;
                }
                if (compareHeads(heap[smaller], moving) >= 0) {
                    break;
                }
                heap[i] = heap[smaller];
                i = smaller;
            }
            heap[i] = moving;
        }

        /** The next rows of runs {@code a} and {@code b} by key, then the lower frame first. */
        private int compareHeads(final int a, final int b) {
            final SortCursor ra = runs[a];
            final SortCursor rb = runs[b];
            final int x = ra.order[position[a]];
            final int y = rb.order[position[b]];
            final int r = ra.compare(ra.rows.pageOf(x), x & Rows.ROW_MASK, rb.rows.pageOf(y), y & Rows.ROW_MASK);
            return r != 0 ? r : Integer.compare(a, b);
        }

        private void release() {
            if (runs != null) {
                for (final SortCursor run : runs) {
                    run.letGo();
                }
            }
            runs = null;
            position = null;
            heap = null;
            heapSize = 0;
            remaining = 0;
        }

        /** Closes the job, then the source, once; a failure of either is thrown after both were tried. */
        private void closeInputs() {
            if (inputsClosed) {
                return;
            }
            inputsClosed = true;
            final Job<SortCursor> j = job;
            job = null;
            RuntimeException failure = null;
            if (j != null) {
                try {
                    j.close();
                } catch (final RuntimeException e) {
                    failure = e;
                }
            }
            try {
                closeSource.run();
            } catch (final RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}
