package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.PartitionInfo;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

/**
 * Turns a read of a materialised view into a plan the executor builds: stored rows where they are current. An instance
 * reads each view's state once, so every use of a view in one plan is cut the same way; used by one thread.
 */
final class ViewReads {

    /**
     * Run by each expansion of a plan that reads a view, after it read the views' states and before a scan opens: a
     * test commits there. Unbound outside tests.
     */
    static final ScopedValue<Runnable> AFTER_CAPTURE = ScopedValue.newInstance();

    private final Map<String, Read> reads = new LinkedHashMap<>();
    private final Store store;

    private ViewReads(final Store store) {
        this.store = store;
    }

    /**
     * {@code rows}, the answer of {@code read}'s plan: hands what each view had to compute to its refresher, and
     * records one sample per such view when the cursor closes. {@code rows} itself when nothing was computed; closed
     * when this fails.
     */
    static Cursor answered(
            final Cursor rows,
            final Expanded read,
            final Store store,
            final long nowMicros,
            final long openNanos
    ) {
        try {
            final Map<String, Long> bucketsByView = new LinkedHashMap<>();
            for (final Read view : read.reads()) {
                if (!view.computed.isEmpty()) {
                    bucketsByView.put(view.view, buckets(view.inputs, view.computed, store));
                    store.views().request(view.view, view.computed);
                }
            }
            return bucketsByView.isEmpty() ? rows : new Metered(rows, bucketsByView, store, nowMicros, openNanos);
        } catch (final RuntimeException | Error e) {
            try {
                rows.close();
            } catch (final RuntimeException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    /**
     * The buckets of {@code computed}, which is not empty, those before the first or after the last row of
     * {@code inputs} left out; for a view without buckets, the spans.
     */
    static long buckets(final List<ViewInput> inputs, final TimeSpans computed, final Store store) {
        final int n = computed.fromMicros().length;
        ViewInput bucketed = null;
        for (final ViewInput in : inputs) {
            if (in.bucketCount() > 0) {
                bucketed = in;
            }
        }
        if (bucketed == null) {
            return n;
        }
        final boolean open = computed.fromMicros()[0] == Long.MIN_VALUE || computed.toMicros()[n - 1] == Long.MAX_VALUE;
        final TimeSpans counted = open ? computed.intersect(held(inputs, store)) : computed;
        final String unit = bucketed.bucketUnit();
        final long months = "M".equals(unit) ? bucketed.bucketCount()
                : "y".equals(unit) ? Math.multiplyExact(bucketed.bucketCount(), 12L) : 0L;
        long buckets = 0;
        for (int i = 0; i < counted.fromMicros().length; i++) {
            final long from = counted.fromMicros()[i];
            final long to = counted.toMicros()[i];
            if (months > 0) {
                buckets += Math.floorDiv(AggBuckets.monthOf(to) - AggBuckets.monthOf(from), months) + 1L;
            } else {
                final TimeSpans first = ViewSpans.touched(bucketOf(bucketed), TimeSpans.of(from, from));
                final long width = first.toMicros()[0] - first.fromMicros()[0] + 1L;
                // no width when the bucket cannot be calculated and is all of time
                buckets += width > 0L ? (to - from) / width + 1L : 1L;
            }
        }
        return buckets;
    }

    /**
     * {@code plan} with each {@link Plan.ViewScan} replaced by the pieces of its output in time order, each the stored
     * rows or, where inputs changed, the query; and the state of each view it read, so the caller can tell whether one
     * moved before its scans opened. {@code plan} itself when it reads no view. A view an input of which got a column
     * is planned again first.
     *
     * @throws Store.DefinitionChanged when a view is no longer the one {@code plan} was made for
     */
    static Expanded expand(final Plan plan, final Store store) {
        final ViewReads views = new ViewReads(store);
        final Plan expanded = rewritten(plan, views::expanded, new IdentityHashMap<>());
        if (!views.reads.isEmpty() && AFTER_CAPTURE.isBound()) {
            AFTER_CAPTURE.get().run();
        }
        return new Expanded(expanded, List.copyOf(views.reads.values()));
    }

    /** The output the rows {@code inputs} hold can reach. */
    static TimeSpans held(final List<ViewInput> inputs, final Store store) {
        TimeSpans held = TimeSpans.NONE;
        for (final ViewInput in : inputs) {
            for (final PartitionInfo p : store.partitionListing(in.table()).partitions()) {
                if (!p.detached() && p.rows() > 0) {
                    held = held.union(ViewSpans.touched(in,
                            TimeSpans.of(p.minTimestampMicros(), p.maxTimestampMicros())));
                }
            }
        }
        return held;
    }

    /**
     * What a read of {@code v} would do now, for {@code EXPLAIN}: the pieces it reads stored and those it computes.
     *
     * @throws Store.DefinitionChanged when the view was dropped meanwhile
     */
    static String note(final Plan.ViewScan v, final Store store) {
        ViewRunner.planChanged(v.view(), store);
        final TableDef def = store.def(v.view());
        // a table can have been made since under its name
        if (def == null || def.view() == null) {
            throw Views.changed(v.view());
        }
        final TimeSpans asked = asked(v.stored());
        final TimeSpans computed = computed(v.inputs(), asked, toCompute(v.view(), store.viewState(v.view()), store));
        // a range that holds no time is still one scan
        final int stored = computed.isEmpty() ? 1 : asked.minus(computed).fromMicros().length;
        return "pieces: " + stored + " stored, " + computed.fromMicros().length + " computed";
    }

    /**
     * The view's query for its output from {@code fromMicros} to {@code toMicros}, both included: its rows filtered to
     * them, and its scans of the inputs narrowed to what they read. The rows are in the query's order, which need not
     * be that of time.
     */
    static Plan restricted(final Plan.ViewScan v, final long fromMicros, final long toMicros) {
        final Plan query = rewritten(v.query(),
                leaf -> leaf instanceof final Plan.Scan s ? needed(s, v.inputs(), fromMicros, toMicros) : leaf,
                new IdentityHashMap<>());
        final CdbType type = v.fields().get(v.timestamp()).type();
        final boolean nanos = type == CdbType.TIMESTAMP_NS;
        final Bound time = new Bound.Column(v.timestamp(), type);
        final Bound from = fromMicros == Long.MIN_VALUE ? null : new Bound.Call(">=", List.of(time,
                new Bound.Constant(start(fromMicros, nanos), type)), CdbType.BOOLEAN);
        final Bound to = toMicros == Long.MAX_VALUE ? null : new Bound.Call("<", List.of(time,
                new Bound.Constant(end(toMicros, nanos), type)), CdbType.BOOLEAN);
        if (from == null && to == null) {
            return query;
        }
        return new Plan.Filter(query, from == null ? to : to == null ? from
                : new Bound.Call("and", List.of(from, to), CdbType.BOOLEAN));
    }

    /**
     * The view's query for {@code output}, which is not empty, one run of it for each span. The rows are in no order:
     * a table's writer puts them in that of time.
     */
    static Plan restricted(final Plan.ViewScan v, final TimeSpans output) {
        final List<Plan> pieces = new ArrayList<>();
        for (int i = 0; i < output.fromMicros().length; i++) {
            pieces.add(restricted(v, output.fromMicros()[i], output.toMicros()[i]));
        }
        return inOrder(pieces);
    }

    // whether the rows of plan, a view's query, come in ascending order of its field column
    private static boolean ascending(final Plan plan, final int column, final Store store) {
        return switch (plan) {
            case Plan.Scan s -> {
                final TableDef def = store.def(s.table());
                // the view was dropped since its state was read, and then this input
                if (def == null) {
                    throw Views.changed(s.table());
                }
                yield !s.newestFirst() && s.columns()[column] == def.timestampIndex();
            }
            case Plan.Project p -> p.exprs().get(column) instanceof Bound.Column(final int from, final CdbType _)
                    && ascending(p.child(), from, store);
            case Plan.Filter f -> ascending(f.child(), column, store);
            case Plan.Limit l -> ascending(l.child(), column, store);
            case Plan.Sort s -> !s.keys().isEmpty() && s.keys().getFirst().column() == column
                    && !s.keys().getFirst().descending();
            // its first field is the bucket's start, and the buckets come in order
            case Plan.SampleBy _ -> column == 0;
            case Plan.AsOfJoin j -> j.leftTimestamp() == column;
            case Plan.Join j -> column < j.left().fields().size() && ascending(j.left(), column, store);
            case Plan.JsonEach e -> column < e.child().fields().size() && ascending(e.child(), column, store);
            case Plan.Source _, Plan.FileScan _, Plan.ViewScan _, Plan.Aggregate _, Plan.LatestOn _, Plan.Distinct _,
                 Plan.SetOp _, Plan.Window _, Plan.Shared _, Plan.Explain _, Plan.Change _ -> false;
        };
    }

    // the time range scan reads
    private static TimeSpans asked(final Plan.Scan scan) {
        final long from = scan.fromColumnUnit();
        final long to = scan.toColumnUnit();
        if (from >= to) {
            return TimeSpans.NONE;
        }
        final boolean nanos = scan.nanosecondBounds();
        return TimeSpans.of(nanos ? Timestamps.microsFloor(from) : from,
                to == Long.MAX_VALUE ? to : nanos ? Timestamps.microsFloor(to - 1L) : to - 1L);
    }

    // in without its reach: what it touches is the buckets of the times themselves
    private static ViewInput bucketOf(final ViewInput in) {
        return new ViewInput(in.table(), ViewMapping.EXACT, in.bucketCount(), in.bucketUnit(), 0L, 0L);
    }

    // the part of toCompute a read of asked needs, in whole buckets: a filter above drops the rows not asked for
    private static TimeSpans computed(
            final List<ViewInput> inputs,
            final TimeSpans asked,
            final TimeSpans toCompute
    ) {
        TimeSpans whole = asked;
        for (final ViewInput in : inputs) {
            whole = ViewSpans.touched(bucketOf(in), whole);
        }
        return toCompute.intersect(whole);
    }

    // the exclusive end, in the column's unit, of a range that ends with toMicros
    private static long end(final long toMicros, final boolean nanos) {
        return toMicros == Long.MAX_VALUE ? toMicros : start(toMicros + 1L, nanos);
    }

    // plans in their order under UNION ALL, as a tree as low as it can be: a view can have a thousand pieces
    private static Plan inOrder(final List<Plan> plans) {
        final int n = plans.size();
        return n == 1 ? plans.getFirst()
                : new Plan.SetOp("union all", inOrder(plans.subList(0, n / 2)), inOrder(plans.subList(n / 2, n)));
    }

    // scan within the times from fromMicros to toMicros, both included; its spans only leave out rows of that range
    private static Plan.Scan narrowed(final Plan.Scan scan, final long fromMicros, final long toMicros) {
        final boolean nanos = scan.nanosecondBounds();
        final long to = Math.min(scan.toColumnUnit(), end(toMicros, nanos));
        // Keep a disjoint interval empty: Long.MAX_VALUE as an upper bound includes the final instant.
        final long from = Math.min(to, Math.max(scan.fromColumnUnit(), start(fromMicros, nanos)));
        return new Plan.Scan(scan.table(), scan.columns(), from, to, scan.terms(), scan.newestFirst(), scan.fields(),
                nanos, scan.spans());
    }

    // scan narrowed to the rows that the output from fromMicros to toMicros reads of its table, whichever its input
    private static Plan.Scan needed(
            final Plan.Scan scan,
            final List<ViewInput> inputs,
            final long fromMicros,
            final long toMicros
    ) {
        long from = Long.MAX_VALUE;
        long to = Long.MIN_VALUE;
        for (final ViewInput in : inputs) {
            if (in.table().equalsIgnoreCase(scan.table())) {
                final TimeSpans needed = ViewSpans.needed(in, fromMicros, toMicros);
                from = Math.min(from, needed.fromMicros()[0]);
                to = Math.max(to, needed.toMicros()[0]);
            }
        }
        return from > to || from == Long.MIN_VALUE && to == Long.MAX_VALUE ? scan : narrowed(scan, from, to);
    }

    /**
     * {@code plan} with {@code leaf}'s answer for each scan of a table or a view in it; {@code plan} itself when every
     * answer is the scan. {@code shared} holds what each shared query became, so that its uses stay one node. The IN
     * subquery of an expression is a plan of its own, opened by {@link Subqueries}, and is not entered.
     */
    private static Plan rewritten(
            final Plan plan,
            final UnaryOperator<Plan> leaf,
            final Map<Plan.Shared, Plan> shared
    ) {
        return switch (plan) {
            case Plan.Scan _, Plan.ViewScan _ -> leaf.apply(plan);
            case Plan.Source _, Plan.FileScan _, Plan.Explain _, Plan.Change _ -> plan;
            case Plan.Filter(final Plan child, final Bound predicate) -> {
                final Plan c = rewritten(child, leaf, shared);
                yield c == child ? plan : new Plan.Filter(c, predicate);
            }
            case Plan.Project(final Plan child, final List<Bound> exprs, final List<Field> fields) -> {
                final Plan c = rewritten(child, leaf, shared);
                yield c == child ? plan : new Plan.Project(c, exprs, fields);
            }
            case Plan.Aggregate(final Plan child, final List<Bound> keys, final List<Bound.Agg> aggs,
                                final List<Field> fields) -> {
                final Plan c = rewritten(child, leaf, shared);
                yield c == child ? plan : new Plan.Aggregate(c, keys, aggs, fields);
            }
            case final Plan.SampleBy s -> s.withChild(rewritten(s.child(), leaf, shared));
            case Plan.LatestOn(final Plan child, final int timestampColumn, final int[] partitionColumns,
                               final boolean newestFirst) -> {
                final Plan c = rewritten(child, leaf, shared);
                yield c == child ? plan : new Plan.LatestOn(c, timestampColumn, partitionColumns, newestFirst);
            }
            case Plan.Distinct(final Plan child) -> {
                final Plan c = rewritten(child, leaf, shared);
                yield c == child ? plan : new Plan.Distinct(c);
            }
            case Plan.Sort(final Plan child, final List<Plan.SortKey> keys, final long limit) -> {
                final Plan c = rewritten(child, leaf, shared);
                yield c == child ? plan : new Plan.Sort(c, keys, limit);
            }
            case Plan.Limit(final Plan child, final long lo, final long hi) -> {
                final Plan c = rewritten(child, leaf, shared);
                yield c == child ? plan : new Plan.Limit(c, lo, hi);
            }
            case Plan.SetOp(final String op, final Plan left, final Plan right) -> {
                final Plan l = rewritten(left, leaf, shared);
                final Plan r = rewritten(right, leaf, shared);
                yield l == left && r == right ? plan : new Plan.SetOp(op, l, r);
            }
            case Plan.Join(final Plan left, final Plan right, final String kind, final Bound on,
                           final int rightTimestamp, final List<Field> fields) -> {
                final Plan l = rewritten(left, leaf, shared);
                final Plan r = rewritten(right, leaf, shared);
                yield l == left && r == right ? plan : new Plan.Join(l, r, kind, on, rightTimestamp, fields);
            }
            case Plan.AsOfJoin(final Plan left, final Plan right, final int leftTimestamp, final int rightTimestamp,
                               final List<Plan.AsOfKey> keys, final long toleranceMicros, final List<Field> fields) -> {
                final Plan l = rewritten(left, leaf, shared);
                final Plan r = rewritten(right, leaf, shared);
                yield l == left && r == right ? plan
                        : new Plan.AsOfJoin(l, r, leftTimestamp, rightTimestamp, keys, toleranceMicros, fields);
            }
            case Plan.JsonEach(final Plan child, final Bound array, final boolean outer, final List<Field> fields) -> {
                final Plan c = rewritten(child, leaf, shared);
                yield c == child ? plan : new Plan.JsonEach(c, array, outer, fields);
            }
            case final Plan.Shared use -> {
                final Plan seen = shared.get(use);
                if (seen != null) {
                    yield seen;
                }
                final Plan c = rewritten(use.child(), leaf, shared);
                final Plan made = c == use.child() ? use : new Plan.Shared(use.name(), c);
                shared.put(use, made);
                yield made;
            }
            case Plan.Window(final Plan child, final List<Bound.WindowCall> calls, final List<Field> fields) -> {
                final Plan c = rewritten(child, leaf, shared);
                yield c == child ? plan : new Plan.Window(c, calls, fields);
            }
        };
    }

    // the first instant of micros, in the column's unit
    private static long start(final long micros, final boolean nanos) {
        return nanos ? Timestamps.nanosSaturated(micros) : micros;
    }

    // what view has to compute in state; nothing for one marked invalid, which answers what it has stored
    private static TimeSpans toCompute(final String view, final Views.Dirty state, final Store store) {
        final TableDef def = store.def(view);
        // dropped since state was read, or a table made since under its name
        if (def == null || def.view() == null) {
            throw Views.changed(view);
        }
        final TimeSpans toCompute = ViewSpans.dirty(def.view(), state);
        if (toCompute.isEmpty()) {
            return toCompute;
        }
        for (final Views.Status status : store.views().statuses()) {
            if (status.invalidityOrNull() != null && status.def().name().equals(view)) {
                return TimeSpans.NONE;
            }
        }
        return toCompute;
    }

    // plans the view again if it is to be, and returns the number of the one checked, which is still there under its
    // name once the read's scans are open, or the read is refused
    private long checked(final String view) {
        final long created = store.views().created(view);
        if (isPlannedAgain()) {
            final TableDef planned = Store.PLANNED_UNDER.get().apply(view);
            final TableDef current = store.def(view);
            if (planned == null || current == null || !Objects.equals(planned.view(), current.view())) {
                throw Views.changed(view);
            }
        }
        final TableDef def = store.def(view);
        // one that is gone is refused once the scans are open
        if (def != null && def.view() != null) {
            ViewRunner.refuseWithoutUnit(def);
        }
        ViewRunner.planChanged(view, store);
        return created;
    }

    private Plan expanded(final Plan leaf) {
        if (leaf instanceof final Plan.ViewScan v) {
            return pieces(v);
        }
        if (leaf instanceof final Plan.Scan s) {
            // a view whose query does not plan is a scan of its stored rows
            final TableDef def = store.def(s.table());
            if (def != null && def.view() != null) {
                reads.computeIfAbsent(def.name(), view -> storedRead(view, def.view().inputs()));
            }
        }
        return leaf;
    }

    // whether what opens the plan holds the definitions it was planned under, and plans it again when they changed
    private boolean isPlannedAgain() {
        return Store.PLANNED_UNDER.isBound() && Store.PLANNED_UNDER.get().store() == store;
    }

    private Plan pieces(final Plan.ViewScan v) {
        final Read read = reads.computeIfAbsent(v.view(), view -> {
            final long created = checked(view);
            final Views.Dirty state = store.viewState(view);
            return new Read(view, created, v.inputs(), state.version(), toCompute(view, state, store));
        });
        final TimeSpans asked = asked(v.stored());
        final TimeSpans computed = computed(v.inputs(), asked, read.toCompute);
        if (computed.isEmpty()) {
            return v.stored();
        }
        read.computed = read.computed.union(computed);
        final TimeSpans stored = asked.minus(computed);
        final List<Plan> pieces = new ArrayList<>();
        int s = 0;
        int c = 0;
        while (s < stored.fromMicros().length || c < computed.fromMicros().length) {
            if (c == computed.fromMicros().length
                    || s < stored.fromMicros().length && stored.fromMicros()[s] < computed.fromMicros()[c]) {
                pieces.add(narrowed(v.stored(), stored.fromMicros()[s], stored.toMicros()[s]));
                s++;
            } else {
                final Plan rows = restricted(v, computed.fromMicros()[c], computed.toMicros()[c]);
                pieces.add(ascending(rows, v.timestamp(), store) ? rows
                        : new Plan.Sort(rows, List.of(new Plan.SortKey(v.timestamp(), false, true)), -1));
                c++;
            }
        }
        return inOrder(pieces);
    }

    // a read of the stored rows alone, right for a view that is invalid: a statement that can be planned again is, when
    // the view no longer is; a scan opened by itself asked for the stored rows
    private Read storedRead(final String view, final List<ViewInput> inputs) {
        final long created = checked(view);
        final long version = store.viewState(view).version();
        if (isPlannedAgain()) {
            final Views.Status status = ViewRunner.status(view, store);
            if (status == null || status.invalidityOrNull() == null) {
                throw Views.changed(view);
            }
        }
        return new Read(view, created, inputs, version, TimeSpans.NONE);
    }

    /** A plan without {@link Plan.ViewScan} nodes, and what it read of each view's state. */
    record Expanded(Plan plan, List<Read> reads) {

        /**
         * Whether a view's state is no longer the one the plan was cut by.
         *
         * @throws Store.DefinitionChanged when a view was dropped since, or made again under its name
         */
        boolean isStale(final Store store) {
            for (final Read read : reads) {
                if (store.views().created(read.view) != read.created) {
                    throw Views.changed(read.view);
                }
            }
            for (final Read read : reads) {
                if (store.views().dirty(read.view).version() != read.version) {
                    return true;
                }
            }
            return false;
        }
    }

    /** One view in one plan. */
    static final class Read {

        // what the plan computes of it; grows while the plan is expanded
        private TimeSpans computed = TimeSpans.NONE;
        private final long created;
        private final List<ViewInput> inputs;
        private final TimeSpans toCompute;
        private final long version;
        private final String view;

        private Read(
                final String view,
                final long created,
                final List<ViewInput> inputs,
                final long version,
                final TimeSpans toCompute
        ) {
            this.view = view;
            this.created = created;
            this.inputs = inputs;
            this.version = version;
            this.toCompute = toCompute;
        }
    }

    /**
     * The rows of a read that computed part of a view: counts them and the time spent on them here, its opening
     * included, and records both with the view's buckets once it closes. A read of several such views records its rows
     * and its time under each.
     */
    private static final class Metered implements Cursor {

        private final Map<String, Long> bucketsByView;
        private boolean closed;
        private final long nowMicros;
        private long rowCount;
        private final Cursor rows;
        private long spentNanos;
        private final Store store;

        Metered(
                final Cursor rows,
                final Map<String, Long> bucketsByView,
                final Store store,
                final long nowMicros,
                final long openNanos
        ) {
            this.rows = rows;
            this.bucketsByView = bucketsByView;
            this.store = store;
            this.nowMicros = nowMicros;
            this.spentNanos = System.nanoTime() - openNanos;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                bucketsByView.forEach((view, buckets) -> store.views().record(view,
                        new Views.Sample(nowMicros, true, buckets, rowCount, spentNanos)));
            } finally {
                rows.close();
            }
        }

        @Override
        public List<Field> fields() {
            return rows.fields();
        }

        @Override
        public Page next() {
            final long startNanos = System.nanoTime();
            final Page page = rows.next();
            spentNanos += System.nanoTime() - startNanos;
            rowCount += page == null ? 0 : page.size;
            return page;
        }
    }
}
