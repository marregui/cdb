package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.agg.Aggregates;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * GROUP BY (or a whole-input aggregate when there are no keys): the keys, then the aggregates, one row per group in
 * first-seen order; without keys one row, even for no input. Reads the whole input on the first {@link #next}.
 */
final class GroupByCursor implements Cursor {

    // counts the partials not merged yet: each frame may hold every group, which would take the table's memory once per
    // thread
    private final AheadPages ahead = new AheadPages();
    private final Cursor child;
    private final List<Field> fields;
    // child when its frames may be aggregated apart, else null
    private final FramedCursor framed;
    private final VectorFn[] keyFns;
    private final List<CdbType> keyTypes;
    private final Vector[] keyVectors;
    private final long nowMicros;
    private final Plan.Aggregate spec;
    // the columns of which the one group wants sums alone; null for none, with keys, or without
    // frames
    private final boolean[] sums;
    private final AggTable table;
    private boolean closed;
    // set by a worker that finds no room for a partial, cleared by the consumer once it has made one itself, read by
    // the workers: a frame they come to while it is set is left to the consumer. It saves work; no result depends on it
    private volatile boolean crowded;
    private int emitted;
    private boolean read;

    GroupByCursor(final Cursor child, final Plan.Aggregate spec, final long nowMicros) {
        this(child, null, spec, nowMicros);
    }

    // framed is child or null; a failure closes the child
    private GroupByCursor(
            final Cursor child,
            final FramedCursor framed,
            final Plan.Aggregate spec,
            final long nowMicros
    ) {
        this.child = child;
        this.framed = framed;
        this.spec = spec;
        this.nowMicros = nowMicros;
        try {
            fields = spec.fields();
            sums = framed != null && spec.keys().isEmpty()
                    ? Aggregates.summedOnly(spec.aggs(), framed.fields().size()) : null;
            keyTypes = new ArrayList<>();
            for (final Bound key : spec.keys()) {
                keyTypes.add(key.type());
            }
            keyFns = compileKeys(spec.keys(), nowMicros);
            keyVectors = new Vector[keyFns.length];
            table = new AggTable(keyTypes, spec.aggs(), nowMicros);
            if (keyFns.length == 0) {
                table.addEmptyGroup();
            }
        } catch (final RuntimeException | Error e) {
            Rows.closeAfter(e, child::close);
            throw e;
        }
    }

    /**
     * GROUP BY over {@code child}'s frames: a partial aggregate table per frame, merged in frame order, the same bits
     * whatever the pool's size. A child that gives no frames is read as the serial operator reads it. Owns and closes
     * the child.
     */
    static Cursor parallel(final FramedCursor child, final Plan.Aggregate spec, final long nowMicros) {
        return new GroupByCursor(child, child, spec, nowMicros);
    }

    @Override
    public List<Field> fields() {
        return fields;
    }

    @Override
    public Page next() {
        if (!read) {
            readAll();
        }
        if (emitted >= table.groups()) {
            return null;
        }
        final Page out = Page.allocate(fields);
        final int keys = keyFns.length;
        while (emitted < table.groups() && !out.isFull()) {
            final int row = out.size;
            for (int k = 0; k < keys; k++) {
                table.writeKey(emitted, k, out.columns[k], row);
            }
            for (int a = 0; a < table.aggregates(); a++) {
                table.writeAggregate(emitted, a, out.columns[keys + a], row);
            }
            out.size++;
            emitted++;
        }
        return out;
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            table.release();
            child.close();
        }
    }

    private static void add(final Page page, final VectorFn[] fns, final Vector[] vectors, final AggTable into) {
        for (int k = 0; k < fns.length; k++) {
            vectors[k] = fns[k].eval(page);
        }
        into.add(page, vectors);
    }

    // the partial of a frame the workers left, after which they try again
    private AggTable alone(final FrameInput input, final int frame) {
        final AggTable partial = partial(input, frame, null);
        crowded = false;
        return partial;
    }

    private static VectorFn[] compileKeys(final List<Bound> keys, final long nowMicros) {
        final VectorFn[] fns = new VectorFn[keys.size()];
        for (int k = 0; k < fns.length; k++) {
            fns[k] = Functions.compile(keys.get(k), nowMicros);
        }
        return fns;
    }

    // a frame's partial, on a pool worker or the consuming thread: its key functions and table are its own, as a
    // compiled function reuses its output vector. Counted in `counted`, and null when that has no room for it; held by
    // the query when `counted` is null
    private AggTable partial(final FrameInput input, final int frame, final AheadPages counted) {
        final VectorFn[] fns = compileKeys(spec.keys(), nowMicros);
        final Vector[] vectors = new Vector[fns.length];
        final AggTable partial = new AggTable(keyTypes, spec.aggs(), nowMicros, counted);
        boolean given = false;
        try (final Cursor rows = sums == null ? input.open(frame) : input.openSums(frame, sums)) {
            Page page;
            while ((page = rows.borrow()) != null) {
                input.context().check();
                add(page, fns, vectors, partial);
                if (partial.isRefused()) {
                    crowded = true;
                    return null;
                }
            }
            given = true;
            return partial;
        } finally {
            if (!given) {
                partial.release();
            }
        }
    }

    private void readAll() {
        read = true;
        final FrameInput input = framed == null ? null : framed.frames();
        if (input == null) {
            Page page;
            while ((page = child.borrow()) != null) {
                add(page, keyFns, keyVectors, table);
            }
            return;
        }
        try {
            table.mergeFrames(input, frame -> crowded ? null : partial(input, frame, ahead),
                    frame -> alone(input, frame));
        } finally {
            ahead.release();
        }
        // the groups are complete: what a join below holds is let go before the first of them leaves
        child.close();
    }
}
