package dev.marregui.cdb.internal.exec;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * inner, left and cross joins: the left's columns, then the right's; on null for cross. The first {@link #next()}
 * reads the whole right input and closes it; the left streams. Rows come out in left order, and for one left row in
 * right order. A left row with no match is padded with NULLs in a left join. {@link #open} hash-joins an {@code on}
 * that is one {@code =} or {@code not_distinct_from} between an expression of the left and one of the right: a NULL key
 * matches nothing under the first, and NULL under the second. Every other {@code on} is evaluated per left row over
 * each page of the right. A cancel ends the join however few rows match: the query's context is checked at each page of
 * a nested loop and every {@link #CHECK_STEPS} steps along the chains. Where a left row, or the condition for a pair,
 * has a value out of its type's range, the pairs before it come first, and the error when the next is asked for.
 */
final class JoinCursor implements Cursor {

    /** Steps along hash chains between two cancel checks, as often as a page of rows; a power of two. */
    private static final int CHECK_STEPS = Page.CAPACITY;

    private final QueryContext ctx;
    private final Cursor left;
    private final RangedInput lefts;
    /** The right input, read whole at the first {@link #next()}; null when the right was built by the caller. */
    private final Cursor right;
    private final Kind kind;
    /** The predicate of a nested-loop join; null for a hash join and for every pair. */
    private final VectorFn on;
    /** The key of a hash join over a page of the left; null for a nested loop. */
    private final VectorFn leftKey;
    /** The two sides' keys of a hash join; null for a nested loop. */
    private final Keys keys;
    private final long nowMicros;
    private final List<Field> fields;
    private final int leftWidth;
    private final RowsPacker packer;
    /** The right built by the caller, shared with other cursors; null when this cursor builds its own. */
    private final Table shared;
    /** The right this cursor built, null until then and when it is shared. */
    private Table own;
    private RowsBuffer rows;
    /** Hash join: the right rows' keys, column {@link #keyColumn} of rows in the order of {@link #rows}. */
    private RowsBuffer keyRows;
    private int keyColumn;
    /** Hash join: the current left page's keys. */
    private Vector leftKeys;
    /** Hash join: bucket heads and the chain to the next row, both as row index + 1, 0 at the end. */
    private int[] heads;
    private int[] chain;
    private int mask;
    /** Nested loop: the left row repeated, then the right page's columns, as the predicate's input. */
    private Page probe;
    private boolean[] matches;
    private Page page;
    private int row;
    private boolean rowStarted;
    private boolean matched;
    /** Hash join: the next candidate row + 1 of the current left row's chain. */
    private int candidate;
    /** Hash join: the steps taken along all chains; only its low bits are read. */
    private int steps;
    /** Nested loop: the right page and row the current left row resumes at. */
    private int rightPage;
    private int rightRow;
    /** Nested loop: the rows of the right page whose pairs are decided, from its first. */
    private int decided;
    private boolean evaluated;
    private boolean done;

    JoinCursor(
            final Cursor left,
            final Cursor right,
            final String kind,
            final VectorFn on,
            final List<Field> fields,
            final QueryContext ctx
    ) {
        this(left, right, null, kind, on, null, 0L, fields, ctx);
    }

    private JoinCursor(
            final Cursor left,
            final Cursor right,
            final Table shared,
            final String kind,
            final VectorFn on,
            final Keys keys,
            final long nowMicros,
            final List<Field> fields,
            final QueryContext ctx
    ) {
        this.ctx = ctx;
        this.left = left;
        lefts = new RangedInput(left);
        this.right = right;
        this.shared = shared;
        this.on = on;
        this.keys = keys;
        this.nowMicros = nowMicros;
        this.fields = fields;
        leftWidth = left.fields().size();
        try {
            leftKey = keys == null ? null : Functions.compile(keys.left(), nowMicros);
            this.kind = kind(kind);
            if (right != null) {
                checkWidths(fields, leftWidth, right.fields().size());
            }
        } catch (final RuntimeException | Error e) {
            Rows.closeAfter(e, this::closeInputs);
            throw e;
        }
        packer = new RowsPacker(fields);
    }

    /** True when {@code join} matches its rows by hash, false when it tests every pair. */
    static boolean byHash(final Plan.Join join) {
        return keys(join.left().fields(), join.right().fields(), join.on()) != null;
    }

    /**
     * The join of {@code left} and {@code right}: a hash join when {@code on} gives {@link #keys}, else a nested loop
     * over {@code on} compiled.
     */
    static JoinCursor open(
            final Cursor left,
            final Cursor right,
            final String kind,
            final Bound on,
            final long nowMicros,
            final List<Field> fields,
            final QueryContext ctx
    ) {
        final Keys keys = keys(left.fields(), right.fields(), on);
        if (keys != null) {
            return new JoinCursor(left, right, null, kind, null, keys, nowMicros, fields, ctx);
        }
        final VectorFn compiled;
        try {
            compiled = on == null ? null : Functions.compile(on, nowMicros);
        } catch (final RuntimeException | Error e) {
            Rows.closeAfter(e, () -> Rows.close(left, right));
            throw e;
        }
        return new JoinCursor(left, right, kind, compiled, fields, ctx);
    }

    /**
     * A join over {@code source}'s frames, as {@link #parallel(FramedCursor, Cursor, String, Bound, long, List)}. Owns
     * and closes the source and {@code right}.
     */
    @TestOnly
    static Cursor parallel(
            final FrameSource source,
            final Cursor right,
            final String kind,
            final Bound on,
            final long nowMicros,
            final List<Field> fields
    ) {
        return parallel(new ExchangeCursor(source), right, kind, on, nowMicros, fields);
    }

    /**
     * A join over {@code left}'s frames: the right input read once on the consumer and shared read-only, each left
     * frame joined on the pool by a cursor of its own, rows out in left frame order. The answer is the serial
     * operator's, the same bits whatever the pool's size; pages end at frame ends, so a page before the last may be
     * short. A left that gives no frames is joined on the consumer. Owns and closes both sides.
     */
    static Cursor parallel(
            final FramedCursor left,
            final Cursor right,
            final String kind,
            final Bound on,
            final long nowMicros,
            final List<Field> fields
    ) {
        try {
            final Keys keys = keys(left.fields(), right.fields(), on);
            if (keys == null && on != null) {
                // compiled here only so a condition that cannot run fails as the serial join's does, before a frame
                Functions.compile(on, nowMicros);
            }
            final boolean leftJoin = kind(kind) == Kind.LEFT;
            checkWidths(fields, left.fields().size(), right.fields().size());
            return new FrameJoin(left, right, kind, leftJoin, keys == null ? on : null, keys, nowMicros, fields);
        } catch (final RuntimeException | Error e) {
            Rows.closeAfter(e, () -> FrameJoin.close(null, right, left));
            throw e;
        }
    }

    @Override
    public List<Field> fields() {
        return fields;
    }

    @Override
    public Page next() {
        if (done) {
            return lefts.end(null);
        }
        if (rows == null) {
            if (shared == null) {
                own = build(right, keys, leftWidth, nowMicros);
            }
            adopt(shared != null ? shared : own);
            if (rows.rowCount() == 0 && kind != Kind.LEFT) {
                return finish();
            }
        }
        while (true) {
            if (page == null) {
                // the packer copies a row's values out, and the page is done before the next one is asked for
                page = lefts.borrow();
                if (page != null && leftKey != null) {
                    page = lefts.upTo(page, this::key);
                }
                if (page == null) {
                    return finish();
                }
                row = 0;
                rowStarted = false;
            }
            final Page in = page;
            while (row < in.size) {
                if (!rowStarted) {
                    startRow();
                }
                if (leftKey != null ? hashRow() : loopRow()) {
                    if (on != null && lefts.isStopped()) {
                        // at a pair of this row: a left that stopped itself gave no page after
                        return finish();
                    }
                    if (!matched && kind == Kind.LEFT) {
                        packer.appendJoined(in, row, null, 0);
                    }
                    row++;
                    rowStarted = false;
                }
                final Page full = packer.full();
                if (full != null) {
                    if (row == in.size) {
                        page = null;
                    }
                    return full;
                }
            }
            page = null;
        }
    }

    @Override
    public void close() {
        done = true;
        page = null;
        rows = null;
        keyRows = null;
        closeInputs();
    }

    private static Kind kind(final String kind) {
        return switch (kind) {
            case "inner" -> Kind.INNER;
            case "left" -> Kind.LEFT;
            case "cross" -> Kind.CROSS;
            default -> throw new CdbException("cannot run an unknown join [kind=" + kind + "]", -1);
        };
    }

    private static void checkWidths(final List<Field> fields, final int leftWidth, final int rightWidth) {
        if (fields.size() != leftWidth + rightWidth) {
            throw new CdbException("cannot join into a different number of columns [fields=" + fields.size()
                    + ", left=" + leftWidth + ", right=" + rightWidth + "]", -1);
        }
    }

    /**
     * The two sides' keys of a hash join when {@code on} is one {@code =} or {@code not_distinct_from} between an
     * expression that reads only the left's columns and one that reads only the right's, whose values are stored
     * alike and are not JSON, which compares by value; else null. A TIMESTAMP key and a TIMESTAMP_NS key hold
     * their instants in different units, so their equality converts and is left to the compiled condition. Keys
     * that are not both columns must never fail ({@link Functions#neverFails}): the hash join computes a side's keys
     * where the other side has no row to pair them with, which the nested loop does not.
     */
    private static Keys keys(final List<Field> leftFields, final List<Field> rightFields, final Bound on) {
        if (!(on instanceof Bound.Call(final String function, final List<Bound> args, final CdbType type))) {
            return null;
        }
        final boolean nullMatches = "not_distinct_from".equals(function);
        if (!nullMatches && !"=".equals(function) || args.size() != 2) {
            return null;
        }
        final int width = leftFields.size();
        final Bound a = args.getFirst();
        final Bound b = args.getLast();
        final Keys keys;
        if (reads(a, 0, width) && reads(b, width, width + rightFields.size())) {
            keys = new Keys(a, b, nullMatches);
        } else if (reads(b, 0, width) && reads(a, width, width + rightFields.size())) {
            keys = new Keys(b, a, nullMatches);
        } else {
            return null;
        }
        final boolean columns = a instanceof Bound.Column && b instanceof Bound.Column;
        // either function takes the same operands, and fails for the same
        return hashable(keys.left().type(), keys.right().type()) && (columns || keys.right().type() != CdbType.JSON
                && Functions.neverFails(new Bound.Call("=", args, type))) ? keys : null;
    }

    /** True when {@code b} reads a column, and only columns {@code from} to {@code to}, the last not included. */
    private static boolean reads(final Bound b, final int from, final int to) {
        final int[] span = {Integer.MAX_VALUE, -1};
        Bound.columns(b, span);
        return span[1] >= 0 && span[0] >= from && span[1] < to;
    }

    private static boolean hashable(final CdbType left, final CdbType right) {
        return Rows.sameStorage(left, right) && left != CdbType.JSON && Vector.isKeyType(left)
                && !(left.isTimestamp() && right.isTimestamp() && left != right);
    }

    /**
     * Reads the whole of {@code right} and closes it; for a hash join ({@code keys} not null) computes its rows' keys
     * and chains the rows, those with a NULL key only when NULL matches: no left row looks at the others, NULL being
     * the same as no value. {@code leftWidth} is the index of the right's first column in {@code keys}.
     */
    private static Table build(final Cursor right, final Keys keys, final int leftWidth, final long nowMicros) {
        final RowsBuffer buffer = new RowsBuffer(right.fields());
        final int rightWidth = right.fields().size();
        // a key that is a column is read from the rows themselves
        final VectorFn computed = keys == null || keys.right() instanceof Bound.Column ? null
                : Functions.compile(keys.right(), nowMicros);
        final RowsBuffer keyRows = computed == null ? buffer
                : new RowsBuffer(List.of(new Field("key", keys.right().type())));
        Page in;
        while ((in = right.next()) != null) {
            buffer.addAll(in);
            if (computed != null) {
                // the key's columns count from the left's first
                final Vector[] columns = new Vector[leftWidth + rightWidth];
                System.arraycopy(in.columns, 0, columns, leftWidth, rightWidth);
                keyRows.addAll(new Page(new Vector[] {computed.eval(new Page(columns, in.size))}, in.size));
            }
        }
        right.close();
        if (keys == null) {
            return new Table(buffer, null, 0, null, null, 0, QueryMemory.hold());
        }
        final int keyColumn = keys.right() instanceof Bound.Column(final int column, _) ? column - leftWidth : 0;
        final int n = buffer.rowCount();
        int capacity = 2;
        while (capacity < 2L * n && capacity < 1 << 30) {
            capacity <<= 1;
        }
        final QueryMemory.Holding index = QueryMemory.hold();
        index.set((long) Integer.BYTES * ((long) capacity + n));
        final int[] heads = new int[capacity];
        final int[] chain = new int[n];
        final int mask = capacity - 1;
        // from the last row back, so a chain lists its rows in right order
        for (int r = n - 1; r >= 0; r--) {
            final Vector key = keyRows.pageOf(r).columns[keyColumn];
            final int bucket = (int) Rows.hash(key, r & Rows.ROW_MASK) & mask;
            chain[r] = heads[bucket];
            heads[bucket] = r + 1;
        }
        if (!keys.nullMatches()) {
            unchainNulls(keyRows, keyColumn, keys.right().type(), heads, chain);
        }
        return new Table(buffer, keyRows, keyColumn, heads, chain, mask, index);
    }

    // takes the rows with a NULL key out of their one chain, as a test of each row would cost every join
    private static void unchainNulls(
            final RowsBuffer keyRows,
            final int keyColumn,
            final CdbType type,
            final int[] heads,
            final int[] chain
    ) {
        final Vector none = Vector.of(type, 1);
        none.setNull(0);
        final int bucket = (int) Rows.hash(none, 0) & heads.length - 1;
        int last = 0;
        for (int at = heads[bucket]; at != 0; at = chain[at - 1]) {
            if (keyRows.pageOf(at - 1).columns[keyColumn].isNull(at - 1 & Rows.ROW_MASK)) {
                continue;
            }
            if (last == 0) {
                heads[bucket] = at;
            } else {
                chain[last - 1] = at;
            }
            last = at;
        }
        if (last == 0) {
            heads[bucket] = 0;
        } else {
            chain[last - 1] = 0;
        }
    }

    private void adopt(final Table table) {
        rows = table.rows();
        keyRows = table.keyRows();
        keyColumn = table.keyColumn();
        heads = table.heads();
        chain = table.chain();
        mask = table.mask();
        if (on != null) {
            final Vector[] columns = new Vector[fields.size()];
            for (int c = 0; c < leftWidth; c++) {
                columns[c] = Vector.of(fields.get(c).type(), Page.CAPACITY);
            }
            probe = new Page(columns, 0);
            matches = new boolean[Page.CAPACITY];
        }
    }

    private void closeInputs() {
        if (own != null) {
            own.release();
            own = null;
        }
        if (right == null) {
            left.close();
        } else {
            Rows.close(left, right);
        }
    }

    private Page finish() {
        done = true;
        page = null;
        rows = null;
        keyRows = null;
        closeInputs();
        return lefts.end(packer.flush());
    }

    // in, with the key of each row
    private Page key(final Page in) {
        leftKeys = leftKey.eval(in);
        return in;
    }

    private void startRow() {
        rowStarted = true;
        matched = false;
        if (leftKey != null) {
            final long hash = Rows.hash(leftKeys, row);
            final int bucket = (int) hash & mask;
            candidate = heads[bucket];
            return;
        }
        rightPage = 0;
        rightRow = 0;
        evaluated = false;
        if (probe != null) {
            final int n = Math.min(rows.rowCount(), Page.CAPACITY);
            for (int c = 0; c < leftWidth; c++) {
                final Vector dst = probe.columns[c];
                // the rows share the bytes of one text, however long; without the clear, the array would hold the
                // text of the row before beside it
                dst.clear();
                dst.copy(page.columns[c], row, 0);
                for (int i = 1; i < n; i++) {
                    dst.copy(dst, 0, i);
                }
            }
        }
    }

    /** Emits the current left row's matches until the packer fills; true once the row has no more. */
    private boolean hashRow() {
        while (candidate != 0) {
            if ((++steps & CHECK_STEPS - 1) == 0) {
                ctx.check();
            }
            final int r = candidate - 1;
            candidate = chain[r];
            final int rr = r & Rows.ROW_MASK;
            if (Rows.same(leftKeys, row, keyRows.pageOf(r).columns[keyColumn], rr)) {
                packer.appendJoined(page, row, rows.pageOf(r), rr);
                matched = true;
                if (packer.isFull()) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Emits the current left row's matches until the packer fills; true once the row has no more, or none before the
     * pair the condition failed for.
     */
    private boolean loopRow() {
        while (rightPage < rows.pageCount()) {
            final Page rp = rows.page(rightPage);
            if (!evaluated) {
                ctx.check();
                evaluate(rp);
                evaluated = true;
                rightRow = 0;
            }
            while (rightRow < decided) {
                final int r = rightRow++;
                if (on == null || matches[r]) {
                    packer.appendJoined(page, row, rp, r);
                    matched = true;
                    if (packer.isFull()) {
                        return false;
                    }
                }
            }
            if (decided < rp.size) {
                return true;
            }
            rightPage++;
            evaluated = false;
        }
        return true;
    }

    private void evaluate(final Page rp) {
        decided = rp.size;
        if (on == null) {
            return;
        }
        for (int c = leftWidth; c < probe.columns.length; c++) {
            probe.columns[c] = rp.columns[c - leftWidth];
        }
        probe.size = rp.size;
        final Page pairs = lefts.upTo(probe, this::decide);
        decided = pairs == null ? 0 : pairs.size;
    }

    // pairs, with the condition's answer for each
    private Page decide(final Page pairs) {
        final Vector result = on.eval(pairs);
        if (result.type != CdbType.BOOLEAN) {
            throw new CdbException("cannot join on a condition that is not BOOLEAN [type=" + result.type + "]", -1);
        }
        for (int i = 0, n = pairs.size; i < n; i++) {
            matches[i] = result.getBoolean(i);
        }
        return pairs;
    }

    private enum Kind {
        INNER,
        LEFT,
        CROSS
    }

    /**
     * The two sides' keys of a hash join, both over the join's columns: the left's, then the right's.
     *
     * @param left        the key of a left row
     * @param right       the key of a right row
     * @param nullMatches whether NULL matches NULL; else a NULL key matches nothing
     */
    private record Keys(Bound left, Bound right, boolean nullMatches) {
    }

    /**
     * The right's rows and, for a hash join, their keys and buckets ({@code keyRows}, {@code heads} and
     * {@code chain} null for a nested loop). Row {@code r}'s key is column {@code keyColumn} of row {@code r} of
     * {@code keyRows}, which is {@code rows} when the key is a column. Written once by the thread that builds it, then
     * only read, by any number of frame cursors.
     */
    private record Table(
            RowsBuffer rows,
            RowsBuffer keyRows,
            int keyColumn,
            int[] heads,
            int[] chain,
            int mask,
            QueryMemory.Holding index
    ) {

        /** Stops counting the table: it is let go by the cursor that built it. */
        void release() {
            rows.release();
            if (keyRows != null && keyRows != rows) {
                keyRows.release();
            }
            index.release();
        }
    }

    /**
     * The join over a left side's frames. The first {@link #next()} builds the right on the consumer; then each left
     * frame is joined by a {@link JoinCursor} of its own over the shared {@link Table}, on the pool, and at most
     * {@link #FRAME_ROWS} of its rows are kept until the consumer reaches the frame, and no more bytes of them than
     * {@link AheadPages} has room for. A frame that joins to more is dropped by its worker and joined again by the
     * consumer when its turn comes, a page at a time: a join that multiplies rows (a cross join, a key many right rows
     * share) holds no more than the bound per frame, and a consumer that stops early (a LIMIT above) stops it. Frames
     * are submitted one job each, a bounded window ahead of the one being emitted. Every page out checks the query's
     * cancel. An operator that takes {@link #frames()} joins and reads each frame in one go instead, and nothing is
     * kept. Used by one consumer thread.
     */
    static final class FrameJoin implements FramedCursor {

        /**
         * Frames joined ahead of the one being emitted, per pool thread: the exchange's read-ahead bound, two per
         * worker, so a worker that finishes a frame finds the next one queued. Not measured for joins; a join
         * benchmark at pool sizes 1 to 11 would settle it.
         */
        private static final int AHEAD_PER_THREAD = 2;

        /**
         * The most rows a frame's job keeps for the consumer, a frame of the left at one match a row: a count of rows,
         * not of pages, as long texts fill a page with a few rows. Set with the window ahead to bound what a fan-out
         * join holds, not measured; a frame past it costs the consumer the join of those rows again.
         */
        static final int FRAME_ROWS = 64 * Page.CAPACITY;

        // the pages of the frames joined ahead are counted from when a worker joins them until they are handed out
        private final AheadPages aheadPages = new AheadPages();
        private final FramedCursor left;
        private final Cursor right;
        private final String kind;
        private final boolean leftJoin;
        /** A nested loop's condition, compiled per frame: a compiled function reuses its vectors between calls. */
        private final Bound on;
        private final Keys keys;
        private final long nowMicros;
        private final List<Field> fields;
        private final int ahead;
        /** The frames submitted and not yet emitted, in frame order. */
        private final ArrayDeque<Job<Output>> jobs = new ArrayDeque<>();
        private Table table;
        /** The left's frames, null until the right is built and when the left gives none. */
        private FrameInput input;
        private List<Page> pages;
        private int emitted;
        /** The frame the consumer joins itself, a page at a time, when its job gave up at the bound; else null. */
        private Cursor streaming;
        private int submitted;
        private int mostHeld;
        private boolean done;
        private boolean closed;

        FrameJoin(
                final FramedCursor left,
                final Cursor right,
                final String kind,
                final boolean leftJoin,
                final Bound on,
                final Keys keys,
                final long nowMicros,
                final List<Field> fields
        ) {
            this.left = left;
            this.right = right;
            this.kind = kind;
            this.leftJoin = leftJoin;
            this.on = on;
            this.keys = keys;
            this.nowMicros = nowMicros;
            this.fields = fields;
            ahead = AHEAD_PER_THREAD * Math.max(1, left.context().pool().threads());
        }

        /** Closes {@code first} unless null, then {@code right}, then {@code left}; a failure skips no other close. */
        static void close(final Cursor first, final Cursor right, final Cursor left) {
            RuntimeException failure = null;
            if (first != null) {
                try {
                    first.close();
                } catch (final RuntimeException e) {
                    failure = e;
                }
            }
            try {
                right.close();
            } catch (final RuntimeException e) {
                failure = merge(failure, e);
            }
            try {
                left.close();
            } catch (final RuntimeException e) {
                failure = merge(failure, e);
            }
            if (failure != null) {
                throw failure;
            }
        }

        private static RuntimeException merge(final RuntimeException failure, final RuntimeException next) {
            if (failure == null) {
                return next;
            }
            failure.addSuppressed(next);
            return failure;
        }

        @Override
        public List<Field> fields() {
            return fields;
        }

        @Override
        public QueryContext context() {
            return left.context();
        }

        @Override
        public FrameInput frames() {
            start(true);
            if (input == null) {
                return null;
            }
            // complete before the first frame is submitted, which publishes it to the workers; frames only read it
            final Table built = table;
            return new StagedFrames(input, rows -> join(built, rows));
        }

        @Override
        public Page next() {
            while (!done) {
                if (table == null) {
                    // a left that is a join streams: its frames joined ahead of the rows read would join in vain past
                    // the bounds of both joins, and a LIMIT above needs few of them
                    start(left instanceof ExchangeCursor);
                    if (done) {
                        return null;
                    }
                    submit();
                }
                if (streaming != null) {
                    left.context().check();
                    final Page out = streaming.next();
                    if (out != null) {
                        return out;
                    }
                    final Cursor finished = streaming;
                    streaming = null;
                    finished.close();
                } else if (pages != null && emitted < pages.size()) {
                    left.context().check();
                    final Page out = pages.get(emitted);
                    pages.set(emitted++, null);
                    aheadPages.remove(out.heapBytes());
                    return out;
                } else {
                    final Job<Output> job = jobs.peekFirst();
                    if (job == null) {
                        close();
                        return null;
                    }
                    // the job's await hands over the pages its frame wrote on a worker, published by the job's
                    // completion
                    final Output output = job.await(0);
                    jobs.pollFirst();
                    job.close();
                    mostHeld = Math.max(mostHeld, output.held());
                    pages = output.pages();
                    emitted = 0;
                    if (pages == null) {
                        final Table built = table;
                        streaming = Executor.over(input.open(output.frame()), in -> join(built, in));
                    }
                    submit();
                }
            }
            return null;
        }

        /** Stops the frames in flight and waits for them, then closes both sides; idempotent. */
        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            done = true;
            // every frame stopped before the left: a frame reads its snapshot
            try {
                Job<Output> job;
                while ((job = jobs.pollFirst()) != null) {
                    job.close();
                }
            } finally {
                aheadPages.release();
            }
            final Cursor frame = streaming;
            streaming = null;
            pages = null;
            if (table != null) {
                table.release();
                table = null;
            }
            close(frame, right, left);
        }

        /** The most pages one frame held at once, on its worker or for the consumer. */
        @TestOnly
        int mostPagesHeld() {
            return mostHeld;
        }

        /**
         * Builds the right, then takes the left's frames when {@code byFrame}, or the left itself as the one input when
         * not or when it gives none.
         */
        private void start(final boolean byFrame) {
            table = build(right, keys, left.fields().size(), nowMicros);
            if (table.rows().rowCount() == 0 && !leftJoin) {
                // as the serial join: an inner or cross join with an empty right reads no left row
                close();
                return;
            }
            input = byFrame ? left.frames() : null;
            if (input == null) {
                streaming = join(table, left);
            } else if (input instanceof final FrameSource source && keys != null && !leftJoin
                    && keys.left() instanceof Bound.Column(final int column, _)) {
                boundLeft(source, column, table.keyRows(), table.keyColumn());
            }
        }

        /**
         * Lets the left's scans leave out the keys outside the lowest and highest of column {@code keyColumn} of
         * {@code keyRows}, which match no row of an inner join; {@code column} is the left's key. A NULL key still
         * comes through, as some joins match it; with only NULL keys on the right, no other key does. DOUBLE keys are
         * not bounded, nor is a key the left computes.
         */
        static void boundLeft(
                final FrameSource source,
                final int column,
                final RowsBuffer keyRows,
                final int keyColumn
        ) {
            final CdbType type = source.fields().get(column).type();
            if (!KeyRange.supports(type)) {
                return;
            }
            final RuntimeBound bound = new RuntimeBound(column, type);
            if (!source.bind(bound)) {
                return;
            }
            final KeyRange range = new KeyRange();
            for (int p = 0; p < keyRows.pageCount(); p++) {
                final Page in = keyRows.page(p);
                range.add(in.columns[keyColumn], in.size);
            }
            range.narrow(bound);
        }

        /** Submits frames until the window ahead is full or every frame is submitted. */
        private void submit() {
            if (input == null) {
                return;
            }
            final QueryContext ctx = left.context();
            // the table is complete before the first submit, and the pool's hand-off of a job publishes it to the
            // worker that runs the frame; frames only read it
            final Table built = table;
            while (jobs.size() < ahead && submitted < input.frames()) {
                final int frame = submitted++;
                jobs.addLast(ctx.pool().submit(1, _ -> pages(built, frame), ctx));
            }
        }

        /** {@code rows} of the left joined to {@code built}, a page at a time, on the calling thread. */
        private Cursor join(final Table built, final Cursor rows) {
            final VectorFn compiled = on == null ? null : Functions.compile(on, nowMicros);
            return new JoinCursor(rows, null, built, kind, compiled, keys, nowMicros, fields, left.context());
        }

        /**
         * Frame {@code frame}'s rows joined to {@code built}, on any thread; no pages past a bound, or when a row has
         * a value out of its range: joined by the consumer, the rows before it come first.
         */
        private Output pages(final Table built, final int frame) {
            final QueryContext ctx = left.context();
            final List<Page> out = new ArrayList<>();
            long bytes = 0L;
            int rows = 0;
            try (final Cursor cursor = Executor.over(input.open(frame), in -> join(built, in))) {
                Page page;
                while ((page = cursor.next()) != null) {
                    ctx.check();
                    final long pageBytes = page.heapBytes();
                    if (rows + page.size > FRAME_ROWS || !aheadPages.add(pageBytes)) {
                        // the page past a bound: dropped with the rest, the consumer joins the frame again
                        aheadPages.remove(bytes);
                        return new Output(frame, null, out.size() + 1);
                    }
                    bytes += pageBytes;
                    rows += page.size;
                    out.add(page);
                }
            } catch (final CdbException e) {
                RangeStop.ofRange(e);
                aheadPages.remove(bytes);
                return new Output(frame, null, out.size());
            }
            return new Output(frame, out, out.size());
        }

        /**
         * A frame's join as its job hands it to the consumer.
         *
         * @param frame the frame's index
         * @param pages its pages, or null when the consumer joins it: more rows than a job keeps, or one that fails
         * @param held the most pages the job held at once
         */
        private record Output(int frame, List<Page> pages, int held) {
        }
    }
}
