package dev.marregui.cdb.internal.exec;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;

/**
 * A segment of a plan that runs per frame: a {@link Plan.Scan} with only {@link Plan.Filter} and {@link Plan.Project}
 * nodes above it, none of them depending on rows outside the one being computed. An operator over a segment opens one
 * of these instead of a child cursor, and either asks for each frame's rows ({@link #open(int)}) or hands per-frame
 * work to the pool ({@link #submit(IntFunction)}) and merges the partials in frame order.
 *
 * <p>The source owns the table reader, one snapshot for every frame: it is closed by {@link #close()}, which the
 * operator calls after closing every {@link Job} and frame cursor it opened, so no partition is released under a
 * frame. Frame cursors do not close the reader. Frames of one source may be read on several threads at once: they
 * share the snapshot's partitions, whose reads are stateless, the {@link RuntimeBound} of {@link #bind}, which is safe
 * for any thread, and nothing else.</p>
 */
public final class FrameSource implements AutoCloseable, FrameInput {

    private final Plan segment;
    private final Plan.Scan scan;
    private final long nowMicros;
    private final Map<Plan.Scan, boolean[]> reads;
    private final QueryContext ctx;
    private final TableReader reader;
    private final List<Frames.Frame> frames;
    // what the scan decides of the filter just above it; null when there is none or it decides nothing
    private final ScanFilter scanFilter;
    // false when the reader is borrowed and its lender closes it
    private final boolean ownsReader;
    // the bounds the frames' scans apply, null for none, and the scan position they are on; set while no frame is open
    private RuntimeBound bound;
    private int boundPosition = -1;
    private boolean closed;

    private FrameSource(
            final Plan segment,
            final TableReader reader,
            final int frameRows,
            final long nowMicros,
            final Map<Plan.Scan, boolean[]> reads,
            final QueryContext ctx,
            final boolean ownsReader
    ) {
        this.segment = segment;
        this.ownsReader = ownsReader;
        this.nowMicros = nowMicros;
        this.reads = reads;
        this.ctx = ctx;
        this.reader = reader;
        try {
            scan = scan(segment);
            scanFilter = scanFilter(segment, scan, nowMicros);
            frames = List.copyOf(Frames.of(scan, reader, frameRows));
        } catch (final RuntimeException | Error e) {
            Rows.closeAfter(e, this::close);
            throw e;
        }
    }

    /** The source of {@code plan} when it is a segment, else null; the caller closes it. */
    static FrameSource of(
            final Plan plan,
            final Store store,
            final long nowMicros,
            final Map<Plan.Scan, boolean[]> reads,
            final QueryContext ctx
    ) {
        if (!isSegment(plan)) {
            return null;
        }
        return new FrameSource(plan, store.reader(scan(plan).table()), Frames.FRAME_ROWS, nowMicros, reads, ctx,
                true);
    }

    /**
     * The source of segment {@code plan} over {@code reader}, which it owns from here, cut in frames of
     * {@code frameRows} rows.
     */
    @TestOnly
    static FrameSource of(final Plan plan, final TableReader reader, final int frameRows, final QueryContext ctx) {
        return new FrameSource(plan, reader, frameRows, 0L, Map.of(), ctx, true);
    }

    /**
     * The source of segment {@code plan} over {@code reader}, which stays its caller's: {@link #close()} leaves it
     * open, so the caller may read the snapshot after the frames are done.
     */
    static FrameSource borrowing(
            final Plan plan,
            final TableReader reader,
            final long nowMicros,
            final Map<Plan.Scan, boolean[]> reads,
            final QueryContext ctx
    ) {
        return new FrameSource(plan, reader, Frames.FRAME_ROWS, nowMicros, reads, ctx, false);
    }

    /**
     * True when {@code plan} is a scan under filters and projections only, each of whose expressions is
     * row-local ({@link Functions#rowLocal}).
     */
    static boolean isSegment(final Plan plan) {
        return switch (plan) {
            case Plan.Scan _ -> true;
            case Plan.Filter f -> Functions.rowLocal(f.predicate()) && isSegment(f.child());
            case Plan.Project p -> Functions.rowLocal(p.exprs()) && isSegment(p.child());
            case Plan.Source _, Plan.FileScan _, Plan.Aggregate _, Plan.SampleBy _, Plan.LatestOn _,
                 Plan.Distinct _, Plan.Sort _,
                 Plan.Limit _, Plan.SetOp _, Plan.Join _, Plan.AsOfJoin _, Plan.JsonEach _, Plan.Window _,
                 Plan.Shared _, Plan.ViewScan _, Plan.Explain _,
                 Plan.Change _ -> false;
        };
    }

    /** True when segment {@code plan} gives a row for each of its scan's, and none can fail. */
    static boolean keepsEveryRow(final Plan plan) {
        Plan below = plan;
        while (below instanceof Plan.Project p && Functions.neverFails(p.exprs())) {
            below = p.child();
        }
        return below instanceof Plan.Scan scan && scan.terms().isEmpty();
    }

    public List<Field> fields() {
        return segment.fields();
    }

    /**
     * The source of this one's segment with its scan as {@code to} makes it, over the snapshot of this one, which is
     * closed after it.
     */
    FrameSource rescanned(final UnaryOperator<Plan.Scan> to) {
        final Map<Plan.Scan, boolean[]> read = new IdentityHashMap<>();
        return borrowing(rescanned(segment, to, read), reader, nowMicros, read, ctx);
    }

    /**
     * The source of output column {@code field} of this one alone, whose scan reads that column and those the segment's
     * expressions need, over the snapshot of this one, which is closed after it.
     */
    FrameSource only(final int field) {
        final Field column = segment.fields().get(field);
        final Plan only = new Plan.Project(segment, List.of(new Bound.Column(field, column.type())), List.of(column));
        return borrowing(only, reader, nowMicros, ColumnUse.of(only), ctx);
    }

    /** The plan each frame's rows go through. */
    Plan segment() {
        return segment;
    }

    /** The context the source's frames run in. */
    @Override
    public QueryContext context() {
        return ctx;
    }

    /** The number of frames, at least 1 (an empty frame when the scan has no row). */
    @Override
    public int frames() {
        return Math.max(1, frames.size());
    }

    /**
     * False only when no row the frames read can be NULL in output column {@code field}: it is a table column as it is,
     * and no partition a frame reads holds a NULL in that ({@link PartitionReader#mayHoldNull}).
     */
    public boolean mayHoldNull(final int field) {
        final int position = scanPosition(field);
        if (position < 0) {
            return true;
        }
        final int column = scan.columns()[position];
        final List<PartitionReader> partitions = reader.partitions();
        int last = -1;
        for (final Frames.Frame frame : frames) {
            if (frame.partition() != last) {
                ctx.check();
                last = frame.partition();
                if (partitions.get(last).mayHoldNull(column)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * True when output column {@code field} is the table's designated timestamp as it is and the frames run in time
     * order: its values then never fall from one row of a frame to the next.
     */
    boolean risesByRow(final int field) {
        final int position = scanPosition(field);
        final int timestamp = reader.def().timestampIndex();
        return position >= 0 && !scan.newestFirst() && timestamp >= 0 && scan.columns()[position] == timestamp;
    }

    /** A lower bound on the timestamps of the scan, in their column's unit, before filters. */
    long oldestTimestampBound() {
        if (frames.isEmpty()) {
            return scan.fromColumnUnit();
        }
        return Math.max(scan.fromColumnUnit(), reader.partitions().get(frames.getFirst().partition()).minTimestamp());
    }

    /** The rows of the frames from {@code firstFrame} on, before filters. */
    long rowsFrom(final int firstFrame) {
        long rows = 0;
        for (int i = firstFrame; i < frames.size(); i++) {
            rows += frames.get(i).toRow() - frames.get(i).fromRow();
        }
        return rows;
    }

    /** True when leaving a frame unread cannot hide an error evaluating its filters or projections. */
    boolean canSkipRows() {
        return canSkipRows(segment);
    }

    /** {@link #canSkipRows()} of a source of {@code segment}. */
    static boolean canSkipRows(final Plan segment) {
        Plan plan = segment;
        while (!(plan instanceof Plan.Scan)) {
            if (plan instanceof Plan.Filter f && Functions.neverFails(f.predicate())) {
                plan = f.child();
            } else if (plan instanceof Plan.Project p && Functions.neverFails(p.exprs())) {
                plan = p.child();
            } else {
                return false;
            }
        }
        return true;
    }

    /**
     * Lets the scans of the frames leave out rows {@code runtimeBound} rules out, as it stands when they read each
     * chunk; called while no frame is open, and a later bound takes the place of this one. Does nothing, and answers
     * false, where the bounded output column is not a column of the scan as it is, or where an expression of the
     * segment can fail: it then sees the rows it always saw, so the same error comes.
     */
    boolean bind(final RuntimeBound runtimeBound) {
        int position = runtimeBound.field;
        Plan plan = segment;
        while (!(plan instanceof Plan.Scan)) {
            if (plan instanceof Plan.Filter f && Functions.neverFails(f.predicate())) {
                plan = f.child();
            } else if (plan instanceof Plan.Project p && Functions.neverFails(p.exprs())
                    && p.exprs().get(position) instanceof Bound.Column(final int index, final CdbType _)) {
                position = index;
                plan = p.child();
            } else {
                return false;
            }
        }
        if (scan.columns()[position] < 0 || scan.fields().get(position).type() != runtimeBound.type()) {
            return false;
        }
        boundPosition = position;
        bound = runtimeBound;
        return true;
    }

    /**
     * Frame {@code frame}'s rows through the segment, in scan order, a page at a time; on any thread, one thread per
     * cursor. The caller closes it; it does not close the reader.
     */
    @Override
    public Cursor open(final int frame) {
        final int count = frames();
        if (frame < 0 || frame >= count) {
            throw new IndexOutOfBoundsException("frame out of range [frame=" + frame + ", frames=" + count + ']');
        }
        return chain(segment, frames.isEmpty() ? new Frames.Frame(0, 0, 0) : frames.get(frame));
    }

    /**
     * {@link #open} for a reader that takes of output column {@code timestamp}, one that {@link #risesByRow}, only the
     * bucket of {@code strideMicros} microseconds, above 0, each row is in, and reads it at the first and the last row
     * of a page: where the whole page is in one bucket, the values between them may be unset, and those two may be
     * another row's of that bucket. The pages hold the rows {@link #open}'s hold, so a sum that is rounded page by page
     * is the same. Of the columns {@code sums} marks, null for none, such a page may hold the sum alone, as one of
     * {@link #openSums} does.
     */
    Cursor openBuckets(final int frame, final int timestamp, final long strideMicros, final boolean[] sums) {
        if (!isWholeScan()) {
            return open(frame);
        }
        return new ScanCursor(scan, reader, reads.get(scan), frames.get(frame), timestamp, strideMicros, sums);
    }

    @Override
    public Cursor openSums(final int frame, final boolean[] sums) {
        return openBuckets(frame, -1, 0L, sums);
    }

    /** Per-frame work on the context's pool: frame {@code i}'s partial is {@code work.apply(i)}. */
    public <P> Job<P> submit(final IntFunction<P> work) {
        return ctx.pool().submit(frames(), work, ctx);
    }

    /**
     * Releases the snapshot when the source owns it; idempotent. Called by the consumer once no frame of the source
     * runs.
     */
    @Override
    public void close() {
        if (!closed) {
            closed = true;
            if (ownsReader) {
                reader.close();
            }
        }
    }

    // whether the frames give every row of a scan, as it is
    private boolean isWholeScan() {
        return segment == scan && scan.terms().isEmpty() && bound == null && !frames.isEmpty();
    }

    // the scan's column that output column field is as it is, -1 for one the segment computes
    private int scanPosition(final int field) {
        int position = field;
        Plan plan = segment;
        while (!(plan instanceof Plan.Scan)) {
            if (plan instanceof Plan.Filter f) {
                plan = f.child();
            } else if (plan instanceof Plan.Project p
                    && p.exprs().get(position) instanceof Bound.Column(final int index, final CdbType _)) {
                position = index;
                plan = p.child();
            } else {
                return -1;
            }
        }
        return position;
    }

    private Plan rescanned(
            final Plan plan,
            final UnaryOperator<Plan.Scan> to,
            final Map<Plan.Scan, boolean[]> read
    ) {
        if (plan instanceof Plan.Filter(final Plan child, final Bound predicate)) {
            return new Plan.Filter(rescanned(child, to, read), predicate);
        }
        if (plan instanceof Plan.Project(final Plan child, final List<Bound> exprs, final List<Field> fields)) {
            return new Plan.Project(rescanned(child, to, read), exprs, fields);
        }
        final Plan.Scan changed = to.apply(scan);
        read.put(changed, reads.get(scan));
        return changed;
    }

    private static ScanFilter scanFilter(final Plan segment, final Plan.Scan scan, final long nowMicros) {
        Plan plan = segment;
        while (!(plan instanceof Plan.Scan)) {
            if (plan instanceof Plan.Filter(final Plan child, final Bound predicate)) {
                if (child == scan) {
                    return ScanFilter.of(predicate, scan, nowMicros);
                }
                plan = child;
            } else {
                plan = ((Plan.Project) plan).child();
            }
        }
        return null;
    }

    /** The scan at the bottom of segment {@code plan}. */
    private static Plan.Scan scan(final Plan plan) {
        return switch (plan) {
            case Plan.Scan s -> s;
            case Plan.Filter f -> scan(f.child());
            case Plan.Project p -> scan(p.child());
            case Plan.Source _, Plan.FileScan _, Plan.Aggregate _, Plan.SampleBy _, Plan.LatestOn _,
                 Plan.Distinct _, Plan.Sort _,
                 Plan.Limit _, Plan.SetOp _, Plan.Join _, Plan.AsOfJoin _, Plan.JsonEach _, Plan.Window _,
                 Plan.Shared _, Plan.ViewScan _, Plan.Explain _,
                 Plan.Change _ ->
                    throw new IllegalStateException("not a segment [plan=" + plan + ']');
        };
    }

    // each frame compiles its own expressions: a compiled function reuses its vectors, so two frames never share one
    private Cursor chain(final Plan plan, final Frames.Frame frame) {
        return switch (plan) {
            case Plan.Scan s -> new ScanCursor(s, reader, reads.get(s), frame,
                    scanFilter == null ? null : scanFilter.open(), bound, boundPosition);
            case Plan.Filter f when f.child() == scan && scanFilter != null -> scanFilter.above() == null
                    ? chain(scan, frame)
                    : Executor.over(chain(scan, frame),
                            c -> Executor.filter(new Plan.Filter(scan, scanFilter.above()), c, nowMicros));
            case Plan.Filter f -> Executor.over(chain(f.child(), frame), c -> Executor.filter(f, c, nowMicros));
            case Plan.Project p -> Executor.over(chain(p.child(), frame), c -> Executor.project(p, c, nowMicros));
            case Plan.Source _, Plan.FileScan _, Plan.Aggregate _, Plan.SampleBy _, Plan.LatestOn _,
                 Plan.Distinct _, Plan.Sort _,
                 Plan.Limit _, Plan.SetOp _, Plan.Join _, Plan.AsOfJoin _, Plan.JsonEach _, Plan.Window _,
                 Plan.Shared _, Plan.ViewScan _, Plan.Explain _,
                 Plan.Change _ ->
                    throw new IllegalStateException("not a segment [plan=" + plan + ']');
        };
    }
}
