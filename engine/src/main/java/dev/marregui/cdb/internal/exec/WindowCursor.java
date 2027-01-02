package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.IntFunction;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.agg.Accumulator;
import dev.marregui.cdb.internal.agg.Aggregates;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.expr.Cast;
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
 * Window functions: the input's columns, then one per call, rows in input order. {@code lag(x[, n[, default]])},
 * {@code lead(x[, n[, default]])} and {@code row_number()} walk each partition in {@code ORDER BY} order (input order
 * when there is none); an aggregate with {@code ORDER BY} is running over the rows so far, those that tie with the
 * current row included, as in PostgreSQL, without it the value of its whole partition. {@code first_value(x)} and
 * {@code last_value(x)} are the aggregates {@code first} and {@code last} over that frame, NULL included: with
 * {@code ORDER BY} the partition's first row and the last that ties with the current one, without it the partition's
 * first and last row.
 * Reads the whole input on the first {@link #next}. Every phase after that, the sorts included, asks for a cancel at
 * each partition or at each page's worth of rows.
 */
final class WindowCursor implements Cursor {

    // how many values are written to a text result between two measures; not measured
    private static final int MEASURE_VALUES = 64;

    private final Bound.WindowCall[] calls;
    private final Cursor child;
    private final List<Field> fields;
    private final long nowMicros;
    /** Asked for a cancel while the calls are computed; null for a window that cannot be cancelled. */
    private final QueryContext ctx;
    /** Whether a call with PARTITION BY computes its partitions on the pool of {@link #ctx}, else on this thread. */
    private final boolean pooled;
    private final List<Page> pages = new ArrayList<>();
    // the input's pages and each call's results
    private final QueryMemory.Holding kept = QueryMemory.hold();
    // what one call's evaluation keeps besides its result: its arguments, sort keys and row orders
    private final QueryMemory.Holding working = QueryMemory.hold();
    // the value of every partition of an aggregate evaluated on the calling thread
    private final QueryMemory.Holding accumulated = QueryMemory.hold();
    private boolean closed;
    private int emitted;
    private int[] pageStarts;
    // the bytes of the text result being written when last measured, and the values written since
    private long measured;
    private int unmeasured;
    private Vector[] results;

    @TestOnly
    WindowCursor(final Cursor child, final Plan.Window spec, final long nowMicros) {
        this(child, spec, nowMicros, null);
    }

    WindowCursor(final Cursor child, final Plan.Window spec, final long nowMicros, final QueryContext ctx) {
        this(child, spec, nowMicros, ctx, false);
    }

    private WindowCursor(
            final Cursor child,
            final Plan.Window spec,
            final long nowMicros,
            final QueryContext ctx,
            final boolean pooled
    ) {
        this.child = child;
        this.ctx = ctx;
        this.pooled = pooled;
        fields = spec.fields();
        calls = spec.calls().toArray(new Bound.WindowCall[0]);
        this.nowMicros = nowMicros;
    }

    /**
     * Window functions over {@code source}'s frames: the input read per frame through the exchange; a call with
     * PARTITION BY computes each partition as its own task on the source's pool, one without it on the consumer in one
     * ordered pass. The answer is the serial operator's, the same bits whatever the pool's size: a partition's rows are
     * taken in the order the serial operator takes them. Owns and closes the source.
     */
    static Cursor parallel(final FrameSource source, final Plan.Window spec, final long nowMicros) {
        return new WindowCursor(new ExchangeCursor(source), spec, nowMicros, source.context(), true);
    }

    @Override
    public List<Field> fields() {
        return fields;
    }

    @Override
    public Page next() {
        if (results == null) {
            compute();
        }
        if (emitted >= pages.size()) {
            return null;
        }
        final Page page = pages.get(emitted);
        final int base = pageStarts[emitted];
        emitted++;
        final int inputs = page.columns.length;
        final Vector[] columns = new Vector[inputs + calls.length];
        System.arraycopy(page.columns, 0, columns, 0, inputs);
        for (int c = 0; c < calls.length; c++) {
            final Vector slice = Vector.of(results[c].type, page.size);
            for (int i = 0; i < page.size; i++) {
                slice.copy(results[c], base + i, i);
            }
            columns[inputs + c] = slice;
        }
        return new Page(columns, page.size);
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            pages.clear();
            kept.release();
            working.release();
            accumulated.release();
            child.close();
        }
    }

    /** True when {@code b} reads no column and answers the same for every row. */
    private static boolean isConstant(final Bound b) {
        return switch (b) {
            case Bound.Constant(final Object value, final CdbType _) -> !(value instanceof Bound.Subquery);
            case final Bound.Call call -> Functions.rowLocal(call)
                    && call.args().stream().allMatch(WindowCursor::isConstant);
            default -> false;
        };
    }

    private static boolean isLong(final CdbType type) {
        return type == CdbType.LONG || type.isTimestamp();
    }

    private Vector constant(final Bound arg, final CdbType type) {
        final Vector v = Vector.of(type, 1);
        // an array or BINARY has no literal: its constants are calls over constants, the same for every row
        if (!Vector.isKeyType(type) && arg.type() == type && arg instanceof Bound.Call && isConstant(arg)) {
            if (pages.isEmpty()) {
                v.setNull(0);
            } else {
                v.copy(Functions.compile(arg, nowMicros).eval(pages.getFirst()), 0, 0);
            }
            return v;
        }
        if (!(arg instanceof Bound.Constant(Object value, CdbType _))) {
            throw new CdbException("cannot take a non-constant window argument [type=" + type + ']', -1);
        }
        switch (value) {
            case null -> v.setNull(0);
            case Number n when type == CdbType.DOUBLE -> v.setDouble(0, n.doubleValue());
            // as a cast: NULL outside a long's range
            case Double d when isLong(type) -> v.setLong(0, Cast.doubleToLong(d));
            case Number n when isLong(type) -> v.setLong(0, type == CdbType.TIMESTAMP_NS
                    && arg.type() == CdbType.TIMESTAMP ? Timestamps.nanosSaturated(n.longValue()) : n.longValue());
            case Boolean b when type == CdbType.BOOLEAN -> v.setBoolean(0, b);
            case String s when type.isText() -> v.setText(0, s);
            case UUID u when type == CdbType.UUID ->
                    v.setUuid(0, u.getMostSignificantBits(), u.getLeastSignificantBits());
            default -> throw new CdbException("cannot use this window default [value=" + value + ", type=" + type
                    + ']', -1);
        }
        return v;
    }

    private static Vector nullOf(final CdbType type) {
        final Vector v = Vector.of(type, 1);
        v.setNull(0);
        return v;
    }

    /** True for a type whose values a vector appends to one byte buffer: text, a SYMBOL's included, arrays, BINARY. */
    private static boolean sharesBuffer(final CdbType type) {
        return type.isText() || type.isVariable();
    }

    private void check() {
        if (ctx != null) {
            ctx.check();
        }
    }

    private void compute() {
        int n = 0;
        Page page;
        while ((page = child.next()) != null) {
            final Page own = page.trimmed();
            kept.add(own.heapBytes());
            pages.add(own);
            n = Math.addExact(n, page.size);
        }
        pageStarts = new int[pages.size()];
        for (int p = 1; p < pageStarts.length; p++) {
            pageStarts[p] = pageStarts[p - 1] + pages.get(p - 1).size;
        }
        final Vector[] computed = new Vector[calls.length];
        for (int c = 0; c < calls.length; c++) {
            // per row the partition, the order and its scratch copies, an int each
            working.set(4L * Integer.BYTES * n);
            measured = 0L;
            unmeasured = 0;
            kept.add((long) Long.BYTES * n);
            computed[c] = pooled && !calls[c].partitionBy().isEmpty()
                    ? evaluateByPartition(calls[c], n)
                    : evaluate(calls[c], n);
            // a number a row is counted above; a text result is measured once it is whole
            working.release();
            accumulated.release();
            kept.add(Math.max(0L, computed[c].heapBytes() - (long) Long.BYTES * n));
        }
        results = computed;
    }

    private Vector evaluate(final Bound.WindowCall call, final int n) {
        final int[] partition = new int[n];
        final int partitions = partition(call.partitionBy(), partition);
        final List<Plan.SortKey> orderBy = call.orderBy();
        final Vector[] sortColumns = sortColumns(orderBy, n);
        final Vector out = Vector.ofKept(call.type(), Math.max(n, 1));
        switch (call.function()) {
            case "row_number" -> {
                final int[] order = order(partition, sortColumns, orderBy, n);
                long number = 0;
                for (int pos = 0; pos < n; pos++) {
                    if ((pos & Rows.ROW_MASK) == 0) {
                        check();
                    }
                    final int row = order[pos];
                    number = pos > 0 && partition[order[pos - 1]] == partition[row] ? number + 1 : 1;
                    out.setLong(row, number);
                }
            }
            case "lag", "lead" -> shift(call, partition, order(partition, sortColumns, orderBy, n), out, n);
            default -> aggregate(call, partition, partitions, sortColumns, orderBy.isEmpty() ? null
                    : order(partition, sortColumns, orderBy, n), out, n);
        }
        return out;
    }

    /**
     * {@code call}, which has PARTITION BY, one task per partition on the context's pool. The partitions, the sort
     * keys and the argument are read here; a task sorts its partition's rows, in input order, by the call's ORDER BY
     * (stable, as the serial sort's ties) and writes only those rows of the output, so the tasks share no state but
     * what they read. A text or array output is written by one thread, the consumer: its values share one byte buffer.
     */
    private Vector evaluateByPartition(final Bound.WindowCall call, final int n) {
        final int[] partition = new int[n];
        final int partitions = partition(call.partitionBy(), partition);
        // members[starts[p] .. starts[p + 1]) are partition p's rows in input order. starts and fill are counted in
        // working, with the order a task makes: the longest partition's rows and the partitions are at most n + 1
        final int[] starts = new int[partitions + 1];
        for (int row = 0; row < n; row++) {
            starts[partition[row] + 1]++;
        }
        for (int p = 0; p < partitions; p++) {
            starts[p + 1] += starts[p];
        }
        final int[] members = new int[n];
        final int[] fill = Arrays.copyOf(starts, partitions);
        for (int row = 0; row < n; row++) {
            members[fill[partition[row]]++] = row;
        }
        final List<Plan.SortKey> orderBy = call.orderBy();
        final Vector[] sortColumns = sortColumns(orderBy, n);
        final Vector out = Vector.ofKept(call.type(), Math.max(n, 1));
        final IntFunction<Boolean> task = switch (call.function()) {
            case "row_number" -> p -> {
                final int[] order = partitionOrder(members, starts[p], starts[p + 1], sortColumns, orderBy, ctx);
                for (int pos = 0; pos < order.length; pos++) {
                    if ((pos & Rows.ROW_MASK) == 0) {
                        check();
                    }
                    out.setLong(order[pos], pos + 1);
                }
                return Boolean.TRUE;
            };
            case "lag", "lead" -> {
                final Shift shift = shift(call, n);
                yield p -> {
                    final int[] order = partitionOrder(members, starts[p], starts[p + 1], sortColumns, orderBy, ctx);
                    shift.write(this, order, 0, order.length, out);
                    return Boolean.TRUE;
                };
            }
            default -> {
                final Bound.Agg agg = aggregateOf(call);
                // created here once so an unknown function fails on this thread before any task, as the serial one
                Aggregates.create(agg);
                final Vector value = call.args().isEmpty() ? null : gather(call.args().getFirst(), n);
                yield p -> {
                    final Accumulator accumulator = Aggregates.create(agg);
                    accumulator.ensure(1);
                    final int[] order = partitionOrder(members, starts[p], starts[p + 1], sortColumns, orderBy, ctx);
                    if (!orderBy.isEmpty()) {
                        int pos = 0;
                        while (pos < order.length) {
                            final int end = tiesEnd(sortColumns, order, pos, order.length);
                            together(accumulator, 0, value, order, pos, end, out, null);
                            pos = end;
                        }
                        return Boolean.TRUE;
                    }
                    together(accumulator, 0, value, order, 0, order.length, out, null);
                    return Boolean.TRUE;
                };
            }
        };
        if (partitions > 0 && sharesBuffer(call.type())) {
            // the vector appends every value to one byte buffer, so tasks writing rows of it at once would race:
            // the partitions run here, in order, which gives the same values the pool would
            for (int p = 0; p < partitions; p++) {
                check();
                task.apply(p);
            }
        } else if (partitions > 0) {
            // each await hands over the rows its task wrote on a worker, published by the task's completion
            try (final Job<Boolean> job = ctx.pool().submit(partitions, task, ctx)) {
                for (int p = 0; p < partitions; p++) {
                    job.await(p);
                }
            }
        }
        return out;
    }

    /** The rows {@code members[from .. to)}, in input order, sorted by {@code keys}; ties keep input order. */
    private static int[] partitionOrder(
            final int[] members,
            final int from,
            final int to,
            final Vector[] columns,
            final List<Plan.SortKey> keys,
            final QueryContext ctx
    ) {
        if (keys.isEmpty()) {
            return Arrays.copyOfRange(members, from, to);
        }
        final int[] index = AggSort.sorted(to - from,
                (a, b) -> compareKeys(columns, keys, members[from + a], members[from + b]), ctx);
        for (int i = 0; i < index.length; i++) {
            index[i] = members[from + index[i]];
        }
        return index;
    }

    private static int compareKeys(final Vector[] columns, final List<Plan.SortKey> keys, final int a, final int b) {
        for (int k = 0; k < columns.length; k++) {
            final Plan.SortKey key = keys.get(k);
            final int c = Rows.sortCompare(columns[k], a, columns[k], b, key.nullsLargest());
            if (c != 0) {
                return key.descending() ? -c : c;
            }
        }
        return 0;
    }

    // whether the rows a and b are equal in every column. A long is compared as it is: on an M2 Max a window over a
    // million times took 30 ms so, 35 with compareKeys, and 23 without a look for ties (2027-01-02)
    private static boolean ties(final Vector[] columns, final int a, final int b) {
        for (final Vector column : columns) {
            if (isLong(column.type) ? column.getLong(a) != column.getLong(b)
                    : Rows.sortCompare(column, a, column, b, false) != 0) {
                return false;
            }
        }
        return true;
    }

    private Vector[] sortColumns(final List<Plan.SortKey> orderBy, final int n) {
        final Vector[] columns = new Vector[orderBy.size()];
        for (int k = 0; k < columns.length; k++) {
            final int column = orderBy.get(k).column();
            columns[k] = gather(new Bound.Column(column, fields.get(column).type()), n);
        }
        return columns;
    }

    private void aggregate(
            final Bound.WindowCall call,
            final int[] partition,
            final int partitions,
            final Vector[] sortColumns,
            final int[] order,
            final Vector out,
            final int n
    ) {
        final Accumulator accumulator = Aggregates.create(aggregateOf(call));
        accumulator.ensure(Math.max(partitions, 1));
        final Vector value = call.args().isEmpty() ? null : gather(call.args().getFirst(), n);
        if (order != null) {
            int from = 0;
            while (from < n) {
                final int group = partition[order[from]];
                int to = partitions == 1 ? n : from + 1;
                while (to < n && partition[order[to]] == group) {
                    if ((to & Rows.ROW_MASK) == 0) {
                        check();
                    }
                    to++;
                }
                int pos = from;
                while (pos < to) {
                    final int end = tiesEnd(sortColumns, order, pos, to);
                    together(accumulator, group, value, order, pos, end, out, accumulated);
                    pos = end;
                }
                from = to;
            }
            return;
        }
        for (int row = 0; row < n; row++) {
            if ((row & Rows.ROW_MASK) == 0) {
                check();
                accumulated.set(accumulator.heapBytes());
            }
            accumulator.add(partition[row], value, row);
        }
        accumulated.set(accumulator.heapBytes());
        for (int row = 0; row < n; row++) {
            if ((row & Rows.ROW_MASK) == 0) {
                check();
            }
            accumulator.write(partition[row], out, row);
            wrote(out);
        }
    }

    /**
     * The end of the rows that tie with the one at {@code pos} of {@code order} in every one of {@code columns}, among
     * those before {@code to}, which are all of one partition.
     */
    private int tiesEnd(
            final Vector[] columns,
            final int[] order,
            final int pos,
            final int to
    ) {
        int end = pos + 1;
        while (end < to && ties(columns, order[pos], order[end])) {
            if ((end & Rows.ROW_MASK) == 0) {
                check();
            }
            end++;
        }
        return end;
    }

    /**
     * Adds the rows {@code order[from .. to)} to {@code group}, then writes its value to each of them. {@code counted}
     * holds what the accumulator keeps; null on a worker, whose one value is not counted.
     */
    private void together(
            final Accumulator accumulator,
            final int group,
            final Vector value,
            final int[] order,
            final int from,
            final int to,
            final Vector out,
            final QueryMemory.Holding counted
    ) {
        for (int pos = from; pos < to; pos++) {
            if ((pos & Rows.ROW_MASK) == 0) {
                check();
                if (counted != null) {
                    counted.set(accumulator.heapBytes());
                }
            }
            accumulator.add(group, value, order[pos]);
        }
        for (int pos = from; pos < to; pos++) {
            if ((pos & Rows.ROW_MASK) == 0) {
                check();
            }
            accumulator.write(group, out, order[pos]);
            wrote(out);
        }
    }

    private Vector gather(final Bound expr, final int n) {
        final VectorFn fn = Functions.compile(expr, nowMicros);
        final long fixedBytes = (long) Long.BYTES * n;
        working.add(fixedBytes);
        final long before = working.bytes();
        final Vector all = Vector.ofKept(expr.type(), Math.max(n, 1));
        for (int p = 0; p < pages.size(); p++) {
            check();
            final Page page = pages.get(p);
            final Vector values = fn.eval(page);
            final int base = pageStarts[p];
            for (int i = 0; i < page.size; i++) {
                all.copy(values, i, base + i);
            }
            working.set(before + Math.max(0L, all.heapBytes() - fixedBytes));
        }
        return all;
    }

    /** {@code lag} or {@code lead}, every partition walked in {@code order}. */
    private void shift(
            final Bound.WindowCall call,
            final int[] partition,
            final int[] order,
            final Vector out,
            final int n
    ) {
        final Shift shift = shift(call, n);
        int runStart = 0;
        for (int pos = 1; pos <= n; pos++) {
            if (pos == n || partition[order[pos - 1]] != partition[order[pos]]) {
                shift.write(this, order, runStart, pos, out);
                runStart = pos;
            }
        }
    }

    /** {@code lag}'s or {@code lead}'s argument read, its offset and default checked, on this thread. */
    private Shift shift(final Bound.WindowCall call, final int n) {
        final String function = call.function();
        final List<Bound> args = call.args();
        if (args.isEmpty()) {
            throw new CdbException("cannot run a window function without its argument [function=" + function + ']',
                    -1);
        }
        final Vector value = gather(args.getFirst(), n);
        final long offset = args.size() > 1 ? constant(args.get(1), CdbType.LONG).getLong(0) : 1;
        if (offset < 0) {
            throw new CdbException("cannot shift by a negative offset [function=" + function + ", offset=" + offset
                    + ']', -1);
        }
        final Vector fallback = args.size() > 2 ? constant(args.get(2), call.type()) : nullOf(call.type());
        return new Shift(value, offset, "lead".equals(function), fallback);
    }

    // a value was written to out: a text or array result is measured as it grows, as one long value may be repeated in
    // every row. Such results are written by the consumer alone; a pool task writes numbers and changes nothing here
    private void wrote(final Vector out) {
        if (sharesBuffer(out.type) && ++unmeasured == MEASURE_VALUES) {
            unmeasured = 0;
            final long now = out.heapBytes();
            working.add(now - measured);
            measured = now;
        }
    }

    /** The aggregate a window call runs: {@code first_value} runs {@code first}, {@code last_value} {@code last}. */
    private static Bound.Agg aggregateOf(final Bound.WindowCall call) {
        final String function = switch (call.function()) {
            case "first_value" -> "first";
            case "last_value" -> "last";
            default -> call.function();
        };
        return new Bound.Agg(function, call.args(), false, call.type());
    }

    private int[] order(final int[] partition, final Vector[] columns, final List<Plan.SortKey> keys, final int n) {
        return AggSort.sorted(n, (a, b) -> {
            final int byPartition = Integer.compare(partition[a], partition[b]);
            return byPartition != 0 ? byPartition : compareKeys(columns, keys, a, b);
        }, ctx);
    }

    private int partition(final List<Bound> partitionBy, final int[] partition) {
        if (partitionBy.isEmpty()) {
            return 1;
        }
        final List<CdbType> types = new ArrayList<>();
        final VectorFn[] fns = new VectorFn[partitionBy.size()];
        for (int k = 0; k < fns.length; k++) {
            types.add(partitionBy.get(k).type());
            fns[k] = Functions.compile(partitionBy.get(k), nowMicros);
        }
        final AggKeys keys = new AggKeys(types);
        // counted already and not made yet: three of the four ints a row in working, and the result's long in kept. The
        // keys take their place first, as they are let go before those are made
        final long before = working.bytes();
        final long made = before - (3L * Integer.BYTES + Long.BYTES) * partition.length;
        final Vector[] vectors = new Vector[fns.length];
        for (int p = 0; p < pages.size(); p++) {
            check();
            final Page page = pages.get(p);
            for (int k = 0; k < fns.length; k++) {
                vectors[k] = fns[k].eval(page);
            }
            final int base = pageStarts[p];
            for (int i = 0; i < page.size; i++) {
                partition[base + i] = keys.groupOf(vectors, i);
            }
            working.set(Math.max(before, made + keys.heapBytes()));
        }
        working.set(before);
        return keys.size();
    }

    /**
     * {@code lag}'s or {@code lead}'s argument over every row, its offset, its direction ({@code ahead} for
     * {@code lead}) and its default; only read once built.
     */
    private record Shift(Vector value, long offset, boolean ahead, Vector fallback) {

        /** Writes the rows {@code order[from .. to)}, one partition walked in its order. */
        void write(final WindowCursor cursor, final int[] order, final int from, final int to, final Vector out) {
            for (int pos = from; pos < to; pos++) {
                if ((pos & Rows.ROW_MASK) == 0) {
                    cursor.check();
                }
                final int row = order[pos];
                // compared as distances, so an offset near Long.MAX_VALUE does not overflow
                final boolean inside = ahead ? offset < to - pos : offset <= pos - from;
                if (inside) {
                    out.copy(value, order[(int) (ahead ? pos + offset : pos - offset)], row);
                } else {
                    out.copy(fallback, 0, row);
                }
                cursor.wrote(out);
            }
        }
    }
}
