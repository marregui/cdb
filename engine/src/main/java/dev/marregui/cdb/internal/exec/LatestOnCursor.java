package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.agg.Values;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * LATEST ON … PARTITION BY: per distinct value of the partition columns, the row with the largest timestamp (the later
 * row on a tie), output in timestamp order, the earlier winner first on a tie. Reads the whole input on the first
 * {@link #next}.
 *
 * <p>When the plan says the input arrives newest first (descending timestamp, rows of one timestamp in the reverse of
 * their ascending order), the first row of a key is its answer: it is copied once, a later row of a seen key costs one
 * hash lookup, and the keys, numbered in first-seen order, are emitted last to first. Otherwise the best row of each
 * key in a page is tracked by its offset and copied once, when the page is done (2 M timestamp-ordered rows, 2 keys:
 * 131 ms before, 97 ms after, the client time of a whole query, best of 3; the newest-first path not measured).
 *
 * <p>Newest first over one SYMBOL key ({@link #newestFirst}), the first {@link #SERIAL_FRAMES} frames are read in order
 * on the calling thread and the read stops once the keys found are as many as the values the column can hold: the
 * dictionary's keys, plus NULL when a partition read may hold one. Every later row then belongs to a key already
 * answered. When the serial frames end without that (a dictionary key no row read holds, a filter no row of a key
 * passes), the other frames' partials run on the pool as {@link #parallel} runs them, the answer unchanged.
 */
final class LatestOnCursor implements Cursor {

    /** The most values of a single text key found by a scan before the hash lookup takes over; a few cache lines. */
    private static final int FEW_KEYS = 16;
    // frames read serially before the rest go to the pool, set by the design: 4 frames of 65,536 rows hold every key of
    // a few-key table; measured 1e8 rows, 3 keys, one key no row passes: 1.4 s serial to the end, 270 ms on the pool
    static final int SERIAL_FRAMES = 4;

    private final Cursor child;
    // asked for a cancel while the keys are sorted
    private final QueryContext ctx;
    private final List<Field> fields;
    // newest first, emit the keys in first-seen order: a frame's partial, which the merge reads newest first again
    private final boolean firstSeenOrder;
    private final boolean newestFirst;
    // newest first: 1 when a NULL key may be read, so the read stops at the dictionary's size plus this; -1 never stops
    private final int nullGroups;
    private final QueryMemory.Holding holding = QueryMemory.hold();
    private final AggKeys partitions;
    private final int[] partitionColumns;
    private final Values[] rows;
    private final int timestampColumn;
    private long[] bestMicros = new long[16];
    // the offset in the current page of each key's best row, read for the keys in touched
    private int[] bestRow = new int[16];
    private boolean closed;
    // whether no row left unread can hold a key not found
    private boolean complete;
    private int emitted;
    private int[] order;
    private int pageCount;
    private long[] sequence = new long[16];
    // the touchedCount keys whose best row is in the current page; touchedIn holds the page that last listed each key
    private int[] touched = new int[16];
    private int touchedCount;
    private int[] touchedIn = new int[16];

    @TestOnly
    LatestOnCursor(final Cursor child, final Plan.LatestOn spec) {
        this(child, spec, QueryContext.uncancellable());
    }

    LatestOnCursor(final Cursor child, final Plan.LatestOn spec, final QueryContext ctx) {
        this(child, spec, false, -1, ctx);
    }

    private LatestOnCursor(final Cursor child, final Plan.LatestOn spec, final boolean firstSeenOrder,
            final int nullGroups, final QueryContext ctx) {
        this.child = child;
        this.ctx = ctx;
        this.firstSeenOrder = firstSeenOrder;
        this.nullGroups = nullGroups;
        try {
            fields = child.fields();
            timestampColumn = spec.timestampColumn();
            partitionColumns = spec.partitionColumns().clone();
            newestFirst = spec.newestFirst();
            final List<CdbType> keyTypes = new ArrayList<>();
            for (final int column : partitionColumns) {
                keyTypes.add(fields.get(column).type());
            }
            partitions = new AggKeys(keyTypes);
            rows = new Values[fields.size()];
            for (int c = 0; c < rows.length; c++) {
                rows[c] = new Values(fields.get(c).type());
            }
        } catch (final RuntimeException | Error e) {
            Rows.closeAfter(e, child::close);
            throw e;
        }
    }

    /**
     * LATEST ON over {@code source}'s frames: each frame's latest row per key ({@link #partial}), the frame order
     * deciding ties. The answer is the serial operator's, the same bits whatever the pool's size: the partials read in
     * frame order are an input this operator answers as it answers the whole. In time order a key's later frame wins a
     * timestamp tie, as the later row does, and the winners sort by (timestamp, position among the partials), which
     * orders them as their rows' input positions do; newest first a key's earliest frame wins. Owns and closes the
     * source.
     */
    static Cursor parallel(final FrameSource source, final Plan.LatestOn spec) {
        final QueryContext ctx = source.context();
        return new LatestOnCursor(DistinctCursor.FramePartials.of(source, frame -> partial(frame, spec, ctx)), spec,
                ctx);
    }

    /**
     * LATEST ON over {@code source}'s frames when the plan reads newest first by one SYMBOL key: the first
     * {@link #SERIAL_FRAMES} frames on the calling thread with the early stop of the class comment, the rest on the
     * pool; otherwise {@link #parallel}. Owns and closes the source.
     */
    static Cursor newestFirst(final FrameSource source, final Plan.LatestOn spec) {
        final int[] partition = spec.partitionColumns();
        if (!spec.newestFirst() || partition.length != 1
                || source.fields().get(partition[0]).type() != CdbType.SYMBOL) {
            return parallel(source, spec);
        }
        final int nullGroups;
        try {
            nullGroups = source.mayHoldNull(partition[0]) ? 1 : 0;
        } catch (final RuntimeException | Error e) {
            Rows.closeAfter(e, source::close);
            throw e;
        }
        return new LatestOnCursor(new InOrder(source, spec, true), spec, false, nullGroups, source.context());
    }

    /**
     * LATEST ON by one SYMBOL key over {@code source}, which reads newest first: the rows of its newest
     * {@link #SERIAL_FRAMES} frames alone, on the calling thread, {@link #isComplete} once the first page is read when
     * they hold every key there is. Owns and closes the source.
     */
    static LatestOnCursor newestFrames(final FrameSource source, final Plan.LatestOn spec) {
        final boolean mayHoldNull;
        try {
            mayHoldNull = source.mayHoldNull(spec.partitionColumns()[0]);
        } catch (final RuntimeException | Error e) {
            Rows.closeAfter(e, source::close);
            throw e;
        }
        final LatestOnCursor cursor = new LatestOnCursor(new InOrder(source, spec, false), spec, false,
                mayHoldNull ? 1 : 0, source.context());
        cursor.complete = source.frames() <= SERIAL_FRAMES;
        return cursor;
    }

    /** True when {@link #newestFrames} found the last row of every key. */
    boolean isComplete() {
        return complete;
    }

    /**
     * A frame's partial: its latest row per key, in timestamp order (ties in input order) or, newest first, in the
     * keys' first-seen order, so the partial is itself newest first. Closes {@code frame}.
     */
    static List<Page> partial(final Cursor frame, final Plan.LatestOn spec, final QueryContext ctx) {
        return DistinctCursor.FramePartials.drain(new LatestOnCursor(frame, spec, true, -1, ctx));
    }

    @Override
    public List<Field> fields() {
        return fields;
    }

    @Override
    public Page next() {
        if (order == null) {
            if (newestFirst) {
                readNewestFirst();
            } else {
                readAll();
            }
        }
        if (emitted >= order.length) {
            return null;
        }
        final Page out = Page.allocate(fields);
        while (emitted < order.length && !out.isFull()) {
            final int group = order[emitted++];
            for (int c = 0; c < rows.length; c++) {
                rows[c].write(group, out.columns[c], out.size);
            }
            out.size++;
        }
        return out;
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            holding.release();
            child.close();
        }
    }

    private void readAll() {
        final Vector[] keys = new Vector[partitionColumns.length];
        long seen = 0;
        Page page;
        while ((page = child.borrow()) != null) {
            for (int k = 0; k < keys.length; k++) {
                keys[k] = page.columns[partitionColumns[k]];
            }
            final Vector micros = page.columns[timestampColumn];
            final int stamp = ++pageCount;
            for (int i = 0; i < page.size; i++) {
                final int before = partitions.size();
                final int group = partitions.groupOf(keys, i);
                if (group == before) {
                    grow(group + 1);
                }
                final long at = micros.getLong(i);
                if (group == before || at >= bestMicros[group]) {
                    bestMicros[group] = at;
                    sequence[group] = seen;
                    bestRow[group] = i;
                    if (touchedIn[group] != stamp) {
                        touchedIn[group] = stamp;
                        touched[touchedCount++] = group;
                    }
                }
                seen++;
            }
            for (int t = 0; t < touchedCount; t++) {
                final int group = touched[t];
                final int best = bestRow[group];
                for (int c = 0; c < rows.length; c++) {
                    rows[c].set(group, page.columns[c], best);
                }
            }
            touchedCount = 0;
            holding.set(heapBytes());
        }
        final int n = partitions.size();
        final long held = heapBytes();
        // the order and its scratch copy, an int a key each
        holding.set(held + 2L * Integer.BYTES * n);
        order = AggSort.sorted(n, (a, b) -> {
            final int byTime = Long.compare(bestMicros[a], bestMicros[b]);
            return byTime != 0 ? byTime : Long.compare(sequence[a], sequence[b]);
        }, ctx);
        holding.set(held + (long) Integer.BYTES * n);
    }

    /**
     * The first row of a key is its latest, and the first-seen order of the keys descends by (timestamp, ascending
     * input order), so its reverse is the order {@link #readAll} sorts the same keys into.
     */
    private void readNewestFirst() {
        final Vector[] keys = new Vector[partitionColumns.length];
        // one text key with few values: a row of a key already seen is skipped by a scan of those values, by dictionary
        // key where both sides carry one of the same dictionary; past FEW_KEYS values, the hash lookup
        final boolean oneText = keys.length == 1 && fields.get(partitionColumns[0]).type().isText();
        final FewTexts few = new FewTexts(oneText ? fields.get(partitionColumns[0]).type() : CdbType.VARCHAR);
        // the read stops at target keys; the dictionary's size is read after the snapshot, so it bounds every key read
        SymbolDictionary dictionary = null;
        int target = -1;
        Page page;
        reading:
        while ((page = child.borrow()) != null) {
            for (int k = 0; k < keys.length; k++) {
                keys[k] = page.columns[partitionColumns[k]];
            }
            if (nullGroups >= 0 && target != Integer.MAX_VALUE) {
                final SymbolDictionary carried = keys[0].symbolDictionary();
                if (carried == null || dictionary != null && carried != dictionary) {
                    // values of another dictionary, or of none: their count is not bounded by the first's size
                    target = Integer.MAX_VALUE;
                } else if (dictionary == null) {
                    dictionary = carried;
                    target = carried.size() + nullGroups;
                }
            }
            for (int i = 0; i < page.size; i++) {
                if (oneText && few.count <= FEW_KEYS) {
                    if (few.seen(keys[0], i)) {
                        continue;
                    }
                    few.add(keys[0], i);
                }
                final int group = partitions.size();
                if (partitions.groupOf(keys, i) == group) {
                    for (int c = 0; c < rows.length; c++) {
                        rows[c].ensure(group + 1);
                        rows[c].set(group, page.columns[c], i);
                    }
                    if (group + 1 == target) {
                        complete = true;
                        break reading;
                    }
                }
            }
            holding.set(heapBytes());
        }
        final int n = partitions.size();
        holding.set(heapBytes() + (long) Integer.BYTES * n);
        order = new int[n];
        for (int i = 0; i < n; i++) {
            order[i] = firstSeenOrder ? i : n - 1 - i;
        }
    }

    private long heapBytes() {
        long bytes = partitions.heapBytes()
                + (2L * Long.BYTES + 3L * Integer.BYTES) * bestMicros.length;
        for (final Values column : rows) {
            bytes += column.heapBytes();
        }
        return bytes;
    }

    // AggKeys refuses a key table past 2^30 slots, so groups stay below 2^29 and doubling cannot overflow
    private void grow(final int groups) {
        if (groups > bestMicros.length) {
            final int capacity = bestMicros.length * 2;
            bestMicros = Arrays.copyOf(bestMicros, capacity);
            sequence = Arrays.copyOf(sequence, capacity);
            bestRow = Arrays.copyOf(bestRow, capacity);
            touched = Arrays.copyOf(touched, capacity);
            touchedIn = Arrays.copyOf(touchedIn, capacity);
        }
        for (final Values column : rows) {
            column.ensure(groups);
        }
    }

    /**
     * The first {@link #SERIAL_FRAMES} frames of a source in order, each opened when the one before is done, then the
     * partials of the others in frame order, submitted to the pool only when the serial frames are read; owns and
     * closes the source.
     */
    private static final class InOrder implements Cursor {
        private final boolean all;
        private final FrameSource source;
        private final int serial;
        private final DistinctCursor.FramePartials rest;
        private Cursor frame;
        private int next;
        private boolean closed;

        /** The frames of {@code source}, or only the first ones unless {@code all}. */
        InOrder(final FrameSource source, final Plan.LatestOn spec, final boolean all) {
            this.all = all;
            this.source = source;
            serial = Math.min(SERIAL_FRAMES, source.frames());
            final int remaining = source.frames() - serial;
            final int first = serial;
            rest = new DistinctCursor.FramePartials(source.fields(),
                    () -> source.context().pool().submit(remaining, i -> partial(source.open(first + i), spec,
                            source.context()),
                            source.context()),
                    source::close);
        }

        @Override
        public List<Field> fields() {
            return source.fields();
        }

        @Override
        public Page next() {
            return read(false);
        }

        // a lent page is the frame's or the partials' own, refilled on their next call, as this one's is
        @Override
        public Page borrow() {
            return read(true);
        }

        private Page read(final boolean lent) {
            while (!closed) {
                if (frame == null) {
                    if (next == serial && !all) {
                        return null;
                    }
                    if (next == serial) {
                        return lent ? rest.borrow() : rest.next();
                    }
                    source.context().check();
                    frame = source.open(next++);
                }
                source.context().check();
                final Page page = lent ? frame.borrow() : frame.next();
                if (page != null) {
                    return page;
                }
                frame.close();
                frame = null;
            }
            return null;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                try {
                    if (frame != null) {
                        frame.close();
                    }
                } finally {
                    rest.close();
                }
            }
        }
    }

    /**
     * Up to {@link #FEW_KEYS} text values, each copied out of its page into a vector of their own, so a row is matched
     * by its bytes (or its dictionary key, for a SYMBOL of the same dictionary) without a String; {@code count} goes
     * one past FEW_KEYS when a value no longer fits, which ends the scan.
     */
    private static final class FewTexts {
        private final Vector values;
        private int count;

        FewTexts(final CdbType type) {
            values = Vector.of(type, FEW_KEYS);
        }

        void add(final Vector v, final int i) {
            if (count < FEW_KEYS) {
                values.copy(v, i, count);
            }
            count++;
        }

        /** True when text value {@code i} of {@code v} is one of the values held; NULL equals NULL. */
        boolean seen(final Vector v, final int i) {
            final int n = Math.min(count, FEW_KEYS);
            final boolean isNull = v.isNull(i);
            for (int j = 0; j < n; j++) {
                if (values.isNull(j) ? isNull : !isNull && v.textEquals(i, values, j)) {
                    return true;
                }
            }
            return false;
        }
    }
}
