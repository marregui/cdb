package dev.marregui.cdb.internal.exec;

import java.io.Serial;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.IntStream;

import org.jetbrains.annotations.VisibleForTesting;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.ViewPlanner;
import dev.marregui.cdb.internal.store.PartitionInfo;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.files.StoreDiagnostics;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * Runs the statements that create, change, refresh and drop materialised views. A refresh replaces the stored rows of
 * the output it computes, newest partition first and one commit per partition, each holding the writer of the view's
 * table from before its inputs are read until the view's state says what the commit stored. Buckets whose input rows
 * are gone keep their stored rows.
 *
 * <p><b>The marks a refresh uses up.</b> The view's state marks the output to compute again and the changes of its
 * inputs. A commit clears the output it stored, and of the changes of an input those alone that lie wholly in that
 * output and are of transactions the refresh had noted before it opened the input: a change that comes while the query
 * runs stays marked, though its rows may have been read, and is computed again. A change that reaches over several
 * commits is cleared once the last of them is done.
 *
 * <p><b>A refresh that fails.</b> What is committed stays stored, and clean; everything else stays marked, so that
 * computing it again is always enough. A partition that is refused does not stop the next, until a bounded number of
 * them was: the first failure is thrown at the end. A failure of the whole view, such as a cancel, ends the refresh at
 * once. A commit whose marks could not be cleared is computed again, which stores the same rows.
 *
 * <p><b>A plan that changed meanwhile.</b> Rows are stored only while the view and its inputs are defined as the query
 * was planned with. When a column changed since, nothing of that commit is stored and it is planned again, a bounded
 * number of times. A view dropped meanwhile gets nothing, nor does one made anew under its name: the refresh is
 * refused. When input rows of the output left meanwhile, the commit is undone and done again without that output.
 */
final class ViewRunner {

    /**
     * Run by a refresh each time it has planned a commit, before it waits for the writer of the view's table: a test
     * drops the view there. Unbound outside tests.
     */
    static final ScopedValue<Runnable> AFTER_PLAN = ScopedValue.newInstance();
    /**
     * Run each time a change of columns has had a view planned again, before the view's state follows the plan.
     * Unbound outside tests.
     */
    static final ScopedValue<Runnable> AFTER_REPLAN = ScopedValue.newInstance();
    /**
     * Run by a refresh once its commits are done, before the view's state says which changes of its inputs they
     * reflect. Unbound outside tests.
     */
    static final ScopedValue<Runnable> BEFORE_REFLECTED = ScopedValue.newInstance();
    /** Run by a refresh before it first waits for the writer of the view's table. Unbound outside tests. */
    static final ScopedValue<Runnable> BEFORE_WRITER = ScopedValue.newInstance();

    private static final System.Logger LOG = System.getLogger(ViewRunner.class.getName());
    // the most ranges one commit replaces, the nearest joined past it: the query runs once for each. Not measured;
    // joined ranges only compute clean time again
    private static final int MAX_RANGES = 64;
    // the buckets too large for the memory budget and the partitions that fail otherwise a refresh tries from the
    // newest, and as many from another place, before it stops: not measured, each cost a query that read until it was
    // refused, and where 8 fail the others seldom do not
    private static final int MAX_REFUSED = 8;
    // how the reason starts of a view whose query no longer plans
    private static final String NOT_PLANNED = "query no longer plans: ";
    // what the views are listed as that no refresh helps
    private static final String INVALID = "invalid";
    // the reason shown of a view stored by release 1.16.0, which took a bucket such as '1-'
    private static final String NO_UNIT = "its bucket has no unit of time: it can be neither read nor refreshed, drop"
            + " it and create it again";
    // the reason shown of a view whose rows no table can hold
    private static final String NULL_TIME = "its query gives a row with a NULL time, which cannot be stored: every read"
            + " computes the view";
    // the plans of one commit a column change overtakes before the refresh fails: as many as a statement's
    private static final int PLAN_ATTEMPTS = 8;
    // how long a refresh in the background waits for the writer of the view's table: not measured, far less than a
    // close waits for the thread, which tries again later
    private static final long BACKGROUND_WAIT_MILLIS = 1_000L;

    private ViewRunner() {
    }

    /** The whole buckets that hold {@code spans}. */
    static TimeSpans aligned(final ViewDef view, final TimeSpans spans) {
        for (final ViewInput in : view.inputs()) {
            if (in.bucketCount() > 0) {
                return ViewSpans.touched(new ViewInput(in.table(), ViewMapping.EXACT, in.bucketCount(), in.bucketUnit(),
                        0L, 0L), spans);
            }
        }
        return spans;
    }

    /**
     * Runs {@code change}, a change of the columns of {@code table}, then plans again every view that reads the table:
     * one whose query no longer gives its columns becomes invalid, one that does again becomes valid. Also after a
     * change that failed, whose columns can be the table's all the same; that failure is the one thrown.
     */
    static void changeColumns(final String table, final Store s, final Runnable change) {
        // a reader that comes before this thread has planned the views plans them itself
        s.views().columnsChanging(table);
        try {
            try {
                change.run();
            } catch (final RuntimeException | Error e) {
                try {
                    s.views().columnsChanged(table);
                } catch (final RuntimeException | Error again) {
                    if (again != e) {
                        e.addSuppressed(again);
                    }
                }
                throw e;
            }
            s.views().columnsChanged(table);
        } catch (final RuntimeException | Error e) {
            try {
                revalidateReaders(table, s);
            } catch (final RuntimeException | Error again) {
                if (again != e) {
                    e.addSuppressed(again);
                }
            }
            throw e;
        }
        revalidateReaders(table, s);
    }

    /** Creates the view's table, empty and all of it yet to be stored; returns 0. */
    static long create(final Plan.CreateView c, final Store s) {
        final TableDef def = c.def();
        if (s.create(def, c.ifNotExists()) && def.view().refresh().kind() != RefreshPolicy.Kind.ON_READ) {
            // all of it is marked already: this tells the refresher
            s.views().markOwn(def.name(), TimeSpans.ALL);
        }
        return 0;
    }

    /** Drops the view and its table; returns 0. */
    static long drop(final Plan.DropView d, final Store s) {
        if (!s.dropView(d.view(), TableChange.WAIT_MILLIS) && !d.ifExists()) {
            throw new CdbException("cannot find materialized view [view=" + d.view() + ']', d.pos());
        }
        return 0;
    }

    /**
     * What a drop of partitions of a view loses for good, as a line of its plan: the stored time whose input rows are
     * gone. Null when it loses none, and for any other table or change.
     */
    static String frozenNote(final Plan.DropPartitions d, final Store s) {
        final TableDef def = s.def(d.table());
        if (d.action() != PartitionAction.DROP || def == null || def.view() == null) {
            return null;
        }
        TimeSpans dropped = TimeSpans.NONE;
        for (final PartitionInfo partition : s.partitionListing(def.name()).partitions()) {
            if (!partition.detached() && partition.rows() > 0 && drops(d, extent(partition.minTimestampMicros(),
                    def.partitionBy()))) {
                dropped = dropped.union(TimeSpans.of(partition.minTimestampMicros(), partition.maxTimestampMicros()));
            }
        }
        final TimeSpans lost = frozen(def.view(), s.views().dirty(def.name())).intersect(dropped);
        if (lost.isEmpty()) {
            return null;
        }
        final StringBuilder note = new StringBuilder("loses for good the buckets whose input rows are gone [ranges=");
        for (int i = 0; i < lost.fromMicros().length; i++) {
            note.append(i == 0 ? "" : ", ").append(instant(lost.fromMicros()[i])).append("..")
                    .append(instant(lost.toMicros()[i]));
        }
        return note.append(']').toString();
    }

    /** {@link #revalidate} when the columns of an input of {@code view} changed since its last plan. */
    static void planChanged(final String view, final Store s) {
        s.views().plan(view, () -> revalidate(view, s));
    }

    /** Runs {@code r} on the caller's thread; returns the number of rows stored. */
    static long refresh(final Plan.RefreshView r, final Store s, final long nowMicros, final QueryContext ctx) {
        final TableDef def = viewDef(r.view(), s);
        // before a repair, which would say that the view is refreshed again
        refuseWithoutUnit(def);
        planChanged(def.name(), s);
        final TimeSpans output;
        if (r.full()) {
            repair(def, s);
            output = TimeSpans.ALL;
        } else if (r.range() != null) {
            output = r.range();
        } else {
            output = ViewSpans.dirty(def.view(), s.views().dirty(def.name()));
        }
        return refresh(def.name(), output, s, nowMicros, ctx);
    }

    /**
     * Computes {@code output} of {@code view} and replaces its stored rows there, one commit per partition of the view;
     * returns the number of rows stored. A part the memory budget refuses is halved and tried again, one that fails
     * otherwise is left out; what cannot be computed stays to be computed, and the first refusal is thrown once the
     * rest is stored. What fails for the whole view, as when it is dropped or its query no longer plans, ends the
     * refresh at once.
     */
    static long refresh(
            final String view,
            final TimeSpans output,
            final Store s,
            final long nowMicros,
            final QueryContext ctx
    ) {
        return refresh(view, output, s, nowMicros, ctx, false);
    }

    /**
     * {@link #refresh(String, TimeSpans, Store, long, QueryContext)}; one {@code inBackground} leaves out the
     * partitions the view's TTL would drop as they are stored, and waits less for the table's writer.
     */
    static long refresh(
            final String view,
            final TimeSpans output,
            final Store s,
            final long nowMicros,
            final QueryContext ctx,
            final boolean inBackground
    ) {
        viewDef(view, s);
        final Views.Status status = status(view, s);
        if (status != null && status.invalidityOrNull() != null) {
            throw new CdbException("cannot refresh an invalid materialized view [view=" + view + ", reason="
                    + status.reason() + ']', -1);
        }
        if (output.isEmpty()) {
            return 0;
        }
        // what a commit answered before this must be read, as the state then says it is reflected
        return ScopedValue.where(Store.READ_MAX_LAG_MILLIS, 0L)
                .where(Store.VIEW_WRITE, view)
                .call(() -> new Refresh(view, s, nowMicros, ctx, inBackground).run(output));
    }

    /**
     * Refuses a read or a refresh of {@code def}, a view, when its bucket has no unit: no row of it was ever stored or
     * can be computed, so an answer without rows would be wrong as soon as an input has one.
     */
    static void refuseWithoutUnit(final TableDef def) {
        if (lacksUnit(def.view())) {
            throw new CdbException("cannot read or refresh a materialized view [view=" + def.name() + ", reason="
                    + NO_UNIT + ']', -1);
        }
    }

    /**
     * Makes the view what its plan says: invalid when its query no longer gives its columns, valid when it does again.
     * A view whose bucket has no unit gets its reason and is not planned, as it is refused whatever its query gives.
     * Nothing for a view that is gone.
     */
    @VisibleForTesting
    static void revalidate(final String view, final Store s) {
        while (true) {
            final Views.Status status = status(view, s);
            if (status == null) {
                return;
            }
            if (lacksUnit(status.def().view())) {
                s.views().invalid(view, null, NO_UNIT);
                return;
            }
            final boolean ended = status.invalidityOrNull() == Views.Invalidity.NOT_PLANNED;
            if (status.invalidityOrNull() != null && !ended) {
                // another failure than of its plan: a plan says nothing of it
                return;
            }
            String failureOrNull = null;
            try {
                ViewPlanner.scan(status.def(), s.plannedDefs(), nowMicros());
            } catch (final CdbException e) {
                if (e.isCancellation()) {
                    throw e;
                }
                failureOrNull = NOT_PLANNED + e.getMessage();
            }
            if (AFTER_REPLAN.isBound()) {
                AFTER_REPLAN.get().run();
            }
            if (failureOrNull == null ? !ended : failureOrNull.equals(status.reason())) {
                return;
            }
            if (failureOrNull == null) {
                s.views().valid(view);
                // a column dropped and added again has other values than the stored rows were computed of
                s.views().markOwn(view, TimeSpans.ALL);
            } else {
                s.views().invalid(view, Views.Invalidity.NOT_PLANNED, failureOrNull);
                logNotPlanned(view, failureOrNull);
            }
            // again: another thread can have changed the columns since this plan, and set the state before this did.
            // Once they stay, the next plan agrees with the state and ends it
        }
    }

    /**
     * Plans every view of the store again, as {@link #changeColumns} does those of one table, when a server starts: one
     * that is still not planned, for the reason stored, is named in the log of this process too.
     */
    static void revalidateAll(final Store s) {
        for (final Views.Status before : s.views().statuses()) {
            final String view = before.def().name();
            revalidate(view, s);
            final Views.Status after = before.invalidityOrNull() == Views.Invalidity.NOT_PLANNED ? status(view, s)
                    : null;
            if (after != null && after.invalidityOrNull() == Views.Invalidity.NOT_PLANNED
                    && after.reason().equals(before.reason())) {
                logNotPlanned(view, after.reason());
            }
        }
    }

    private static void logNotPlanned(final String view, final String reason) {
        StoreDiagnostics.log(LOG, System.Logger.Level.WARNING, "cannot plan the query of a materialized view, it "
                + "answers what it has stored [view=" + StoreDiagnostics.printable(view) + ", reason="
                + StoreDiagnostics.printable(reason) + ']');
    }

    /** Sets when the view is refreshed; returns 0. */
    static long setRefresh(final Plan.SetRefresh r, final Store s) {
        final TableDef def = viewDef(r.view(), s);
        try (final TableWriter writer = s.writer(def.name(), TableChange.WAIT_MILLIS)) {
            writer.setRefresh(r.refresh());
            TableChange.commitCheckpoint(writer);
        }
        if (r.refresh().kind() != RefreshPolicy.Kind.ON_READ
                && !ViewSpans.dirty(def.view(), s.views().dirty(def.name())).isEmpty()) {
            // marks nothing more: this tells the refresher
            s.views().markOwn(def.name(), TimeSpans.NONE);
        }
        return 0;
    }

    /**
     * The state to show of the view {@code status} is of: {@code valid} as well when what its table lacks is time no
     * refresh can store, as its input rows are gone, its partition is detached or its TTL has ended; {@code invalid}
     * as well when its bucket has no unit, as no read or refresh of it can run.
     */
    static String state(final Views.Status status, final Store s) {
        final TableDef def = status.def();
        if (lacksUnit(def.view())) {
            return INVALID;
        }
        if (status.invalidityOrNull() != null || status.dirty().own().isEmpty()
                || s.degradedDefinition(def.name()) != null) {
            return status.state();
        }
        final Store.PartitionListing listing;
        try {
            listing = s.partitionListing(def.name());
        } catch (final CdbException e) {
            if (e.isCancellation()) {
                throw e;
            }
            // dropped since it was listed, or its rows are not to be read: what its marks say
            return status.state();
        }
        TimeSpans left = status.dirty().own();
        if (!ViewSpans.isStoredWhole(def.view())) {
            left = left.minus(frozen(def.view(), status.dirty())).minus(extents(listing, true));
        }
        final long cutoff = cutoffMicros(listing.def(), newestMicros(listing));
        if (cutoff != Long.MIN_VALUE) {
            left = left.minus(aligned(def.view(), TimeSpans.of(Long.MIN_VALUE, cutoff - 1L)));
        }
        return left.isEmpty() ? Views.VALID : status.state();
    }

    // null for a view that is gone
    static Views.Status status(final String view, final Store s) {
        for (final Views.Status status : s.views().statuses()) {
            if (status.def().name().equalsIgnoreCase(view)) {
                return status;
            }
        }
        return null;
    }

    // where the view's TTL ends: a partition that starts before it is dropped by the commit that stores it.
    // Long.MIN_VALUE when none is
    private static long cutoffMicros(final TableDef def, final long newestMicros) {
        final long ttl = def.ttlMicrosOrMonths();
        final PartitionBy by = def.partitionBy();
        if (ttl == 0L || by == PartitionBy.NONE || newestMicros == Long.MIN_VALUE) {
            return Long.MIN_VALUE;
        }
        final long reference = Retention.referenceMicros(newestMicros);
        long lower = Retention.floor(ttl > 0L ? reference - ttl : reference, by);
        long before = Retention.floor(lower - 1L, by);
        while (!Retention.expired(before, by, ttl, reference)) {
            lower = before;
            before = Retention.floor(lower - 1L, by);
        }
        return lower;
    }

    // whether a partition of that extent leaves: a range holds the whole of each partition it drops
    private static boolean drops(final Plan.DropPartitions d, final TimeSpans extent) {
        for (int i = 0; i < d.fromMicros().length; i++) {
            if (d.fromMicros()[i] <= extent.fromMicros()[0] && d.toMicros()[i] >= extent.toMicros()[0]) {
                return true;
            }
        }
        return false;
    }

    private static TimeSpans extent(final long micros, final PartitionBy by) {
        final long lower = Retention.floor(micros, by);
        final long next = Retention.next(lower, by);
        return TimeSpans.of(lower, next == Long.MAX_VALUE ? next : next - 1L);
    }

    // the time the partitions of a view's table span, those attached or those detached
    private static TimeSpans extents(final Store.PartitionListing listing, final boolean detached) {
        TimeSpans extents = TimeSpans.NONE;
        for (final PartitionInfo partition : listing.partitions()) {
            if (partition.detached() == detached) {
                extents = extents.union(extent(partition.minTimestampMicros(), listing.def().partitionBy()));
            }
        }
        return extents;
    }

    // the output whose input rows are gone: computed again it would lose what is stored
    private static TimeSpans frozen(final ViewDef view, final Views.Dirty state) {
        return TimeSpans.ALL.minus(ViewSpans.dirty(view,
                new Views.Dirty(state.version(), TimeSpans.ALL, Map.of(), state.removed())));
    }

    private static String instant(final long micros) {
        return Instant.EPOCH.plus(micros, ChronoUnit.MICROS).toString();
    }

    // whether a bucket of the view is of a unit there is none of
    static boolean lacksUnit(final ViewDef view) {
        return view.inputs().stream().anyMatch(in -> in.bucketCount() > 0 && in.bucketUnit() == null);
    }

    // the newest time of the table's attached rows, Long.MIN_VALUE for none
    private static long newestMicros(final Store.PartitionListing listing) {
        long newest = Long.MIN_VALUE;
        for (final PartitionInfo partition : listing.partitions()) {
            if (!partition.detached() && partition.rows() > 0) {
                newest = Math.max(newest, partition.maxTimestampMicros());
            }
        }
        return newest;
    }

    private static long nowMicros() {
        return ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
    }

    private static Plan.TimeRanges ranges(final TimeSpans spans, final boolean nanos) {
        if (!nanos) {
            return new Plan.TimeRanges(spans.fromMicros(), spans.toMicros(), false);
        }
        final int n = spans.fromMicros().length;
        final long[] from = new long[n];
        final long[] to = new long[n];
        for (int i = 0; i < n; i++) {
            from[i] = Timestamps.nanosSaturated(spans.fromMicros()[i]);
            final long last = spans.toMicros()[i];
            final long end = last == Long.MAX_VALUE ? last : Timestamps.nanosSaturated(last + 1L);
            to[i] = end == Long.MAX_VALUE ? end : end - 1L;
        }
        return new Plan.TimeRanges(from, to, true);
    }

    // makes a view whose state could not be read one to refresh whole, but for what can no longer be computed. What was
    // dropped is not known any more: the stored rows with no partition of an input left to compute them from stand for
    // it. An input a join only looks rows up in gives no output by itself, so its partitions say nothing of that
    private static void repair(final TableDef def, final Store s) {
        final Views.Status status = status(def.name(), s);
        if (status == null || status.invalidityOrNull() != Views.Invalidity.STATE_UNREADABLE) {
            return;
        }
        final List<ViewInput> parts = def.view().inputs().stream().filter(in -> in.mapping() != ViewMapping.FULL)
                .toList();
        final List<ViewInput> own = parts.stream().filter(in -> in.afterMicros() == 0L).toList();
        final List<ViewInput> giving = own.isEmpty() ? parts : own;
        // every repair takes the writers in one order
        final Set<String> tables = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        giving.forEach(in -> tables.add(in.table()));
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TableChange.WAIT_MILLIS);
        // whatever lag the statement reads with: a row answered before is in the listings, and one of a commit from
        // here on waits for the writers, so its mark comes after what is said to be gone
        ScopedValue.where(Store.READ_MAX_LAG_MILLIS, 0L).run(() -> withWriters(tables.iterator(), s, deadlineNanos,
                () -> {
                    TimeSpans gone = aligned(def.view(), stored(def.name(), s));
                    for (final ViewInput in : giving) {
                        gone = gone.minus(ViewSpans.touched(in, extents(s.partitionListing(in.table()), false)));
                    }
                    final Map<String, TimeSpans> removed = new HashMap<>();
                    for (final ViewInput in : giving) {
                        removed.merge(in.table(), ViewSpans.covered(in, gone), TimeSpans::intersect);
                    }
                    s.views().repaired(def.name(), gone, removed);
                }));
    }

    // plans every view that reads the table, whatever becomes of the others: the first failure is thrown at the end,
    // and its view is planned by whoever goes by its state next
    private static void revalidateReaders(final String table, final Store s) {
        Throwable failureOrNull = null;
        for (final String view : s.views().readers(table)) {
            try {
                s.views().tryPlan(view, () -> revalidate(view, s));
            } catch (final RuntimeException | Error e) {
                if (failureOrNull == null) {
                    failureOrNull = e;
                } else if (failureOrNull != e) {
                    failureOrNull.addSuppressed(e);
                }
            }
        }
        if (failureOrNull instanceof final Error error) {
            throw error;
        }
        if (failureOrNull != null) {
            throw (RuntimeException) failureOrNull;
        }
    }

    // the time of the rows table holds, a span for each partition
    private static TimeSpans stored(final String table, final Store s) {
        TimeSpans stored = TimeSpans.NONE;
        for (final PartitionInfo partition : s.partitionListing(table).partitions()) {
            if (!partition.detached() && partition.rows() > 0) {
                stored = stored.union(TimeSpans.of(partition.minTimestampMicros(), partition.maxTimestampMicros()));
            }
        }
        return stored;
    }

    private static TableDef viewDef(final String view, final Store s) {
        return viewDef(view, s::def);
    }

    private static TableDef viewDef(final String view, final Function<String, TableDef> defs) {
        final TableDef def = defs.apply(view);
        if (def == null || def.view() == null) {
            throw new CdbException("cannot find materialized view [view=" + view + ']', -1);
        }
        return def;
    }

    // runs then with the writer of each of tables held
    private static void withWriters(
            final Iterator<String> tables,
            final Store s,
            final long deadlineNanos,
            final Runnable then
    ) {
        if (!tables.hasNext()) {
            then.run();
            return;
        }
        final long leftMillis = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
        try (final TableWriter _ = s.writer(tables.next(), leftMillis)) {
            withWriters(tables, s, deadlineNanos, then);
        }
    }

    /** Thrown to undo a commit about to replace buckets whose input rows left since it was planned. */
    private static final class Frozen extends RuntimeException {

        @Serial
        private static final long serialVersionUID = 1L;

        Frozen() {
            super("output to replace lost its input rows", null, false, false);
        }
    }

    /** One refresh of one view, on the thread that runs it. */
    private static final class Refresh {

        private long buckets;
        // the view refreshed: another one made under its name since is none of this refresh's
        private final long created;
        private final QueryContext ctx;
        private TimeSpans done = TimeSpans.NONE;
        private final boolean inBackground;
        private final long nowMicros;
        private CdbException refusal;
        private int refusals;
        private long rows;
        private final Store store;
        private final String view;
        private final Views views;
        private final long waitMillis;
        // whether a commit waits for the writer of the view's table
        private boolean waiting;

        Refresh(final String view, final Store store, final long nowMicros, final QueryContext ctx,
                final boolean inBackground) {
            this.view = view;
            this.store = store;
            this.views = store.views();
            this.created = views.created(view);
            this.nowMicros = nowMicros;
            this.ctx = ctx;
            this.inBackground = inBackground;
            this.waitMillis = inBackground ? BACKGROUND_WAIT_MILLIS : TableChange.WAIT_MILLIS;
        }

        long run(final TimeSpans asked) {
            final long startNanos = System.nanoTime();
            final Map<String, Long> txns;
            final TableDef def;
            final boolean whole;
            final TimeSpans frozen;
            final TimeSpans todo;
            TimeSpans empty = TimeSpans.NONE;
            if (BEFORE_WRITER.isBound()) {
                BEFORE_WRITER.get().run();
            }
            // with the writer held no other refresh is between its rows and its marks: begun there, this one would let
            // the other clear marks it did not cover
            try (final TableWriter _ = store.writer(view, waitMillis)) {
                // before the listings below: a row they do not show is of a later transaction, whose mark stays
                txns = views.begin(view);
                def = viewDef(view, store);
                whole = ViewSpans.isStoredWhole(def.view());
                final Store.PartitionListing own = store.partitionListing(view);
                // a detached partition takes no rows until it is attached or dropped: its time stays to be computed
                final TimeSpans detached = extents(own, true);
                frozen = frozen(def.view(), views.dirty(view));
                if (whole) {
                    final boolean left = inBackground && expired(asked.toMicros()[asked.toMicros().length - 1]);
                    todo = detached.isEmpty() && !left ? TimeSpans.ALL : TimeSpans.NONE;
                } else {
                    final TimeSpans free = aligned(def.view(), asked).minus(frozen).minus(detached);
                    final TimeSpans held = extents(own, false).union(ViewReads.held(def.view().inputs(), store));
                    empty = free.minus(held);
                    todo = free.intersect(held);
                    views.cleared(view, empty, Map.of(), Map.of());
                }
            }
            if (!whole) {
                storeParts(def, todo, frozen);
            } else if (todo.isEmpty() || !storeWhole()) {
                return 0L;
            }
            if (BEFORE_REFLECTED.isBound()) {
                BEFORE_REFLECTED.get().run();
            }
            // a change that reaches over two parts is reflected once both are stored, which neither's commit can tell
            views.cleared(view, TimeSpans.NONE, covered(def.view(), done.union(empty).union(frozen)), txns);
            views.record(view, new Views.Sample(nowMicros, false, buckets, rows, System.nanoTime() - startNanos));
            if (refusal != null) {
                throw refusal;
            }
            return rows;
        }

        // spans by the partition of the view that holds their buckets' starts, the newest first
        private Collection<TimeSpans> byPartition(final TableDef def, final TimeSpans spans) {
            final Map<Long, TimeSpans> parts = new TreeMap<>();
            for (int i = 0; i < spans.fromMicros().length; i++) {
                final long from = spans.fromMicros()[i];
                long to = spans.toMicros()[i];
                while (true) {
                    final long bucket = aligned(def.view(), TimeSpans.of(to, to)).fromMicros()[0];
                    final long lower = Retention.floor(bucket, def.partitionBy());
                    final TimeSpans first = aligned(def.view(), TimeSpans.of(lower, lower));
                    final long start = Math.max(from,
                            first.fromMicros()[0] == lower ? lower : first.toMicros()[0] + 1L);
                    parts.merge(lower, TimeSpans.of(start, to), TimeSpans::union);
                    if (start == from) {
                        break;
                    }
                    to = start - 1L;
                }
            }
            return new ArrayList<>(parts.values()).reversed();
        }

        // what the changes of each input must touch no more than, for output to reflect them
        private Map<String, TimeSpans> covered(final ViewDef def, final TimeSpans output) {
            final Map<String, TimeSpans> covered = new HashMap<>();
            for (final ViewInput in : def.inputs()) {
                covered.merge(in.table(), ViewSpans.covered(in, output), TimeSpans::intersect);
            }
            return covered;
        }

        // whether a failure is that of every partition: of the view, of its query, or of the wait for its writer
        private boolean endsAll(final CdbException e) {
            if (e.isCancellation() || waiting || views.created(view) != created) {
                return true;
            }
            final Views.Status status = status(view, store);
            return status == null || status.invalidityOrNull() != null;
        }

        private boolean expired(final long micros) {
            final Store.PartitionListing listing = store.partitionListing(view);
            return micros < cutoffMicros(listing.def(), newestMicros(listing));
        }

        // whether the view's query gives a row no table can hold
        private boolean hasNullTime() {
            final Store.PlannedDefs defs = store.plannedDefs();
            final Plan.ViewScan scan = planned(viewDef(view, defs), defs);
            final Bound time = new Bound.Column(scan.timestamp(), scan.fields().get(scan.timestamp()).type());
            final Plan rows = new Plan.Limit(new Plan.Filter(scan.query(),
                    new Bound.Call("is_null", List.of(time), CdbType.BOOLEAN)), 0L, 1L);
            return ScopedValue.where(Store.PLANNED_UNDER, defs).call(() -> {
                try (final Cursor cursor = Executor.openWhole(rows, store, nowMicros, ctx)) {
                    Page page;
                    while ((page = cursor.next()) != null) {
                        if (page.size > 0) {
                            return true;
                        }
                    }
                    return false;
                }
            });
        }

        // the later buckets of spans, about half its time; none for a single bucket
        private TimeSpans laterHalf(final TimeSpans spans) {
            final long from = spans.fromMicros()[0];
            final long to = spans.toMicros()[spans.toMicros().length - 1];
            final long mid = (from & to) + ((from ^ to) >> 1);
            final TimeSpans bucket = aligned(viewDef(view, store).view(), TimeSpans.of(mid, mid));
            if (bucket.fromMicros()[0] > from) {
                return spans.intersect(TimeSpans.of(bucket.fromMicros()[0], to));
            }
            return bucket.toMicros()[0] < to ? spans.intersect(TimeSpans.of(bucket.toMicros()[0] + 1L, to))
                    : TimeSpans.NONE;
        }

        private Plan.ViewScan planned(final TableDef def, final Store.PlannedDefs defs) {
            try {
                return ViewPlanner.scan(def, defs, nowMicros);
            } catch (final CdbException e) {
                if (!e.isCancellation()) {
                    revalidate(view, store);
                }
                throw e;
            }
        }

        // replaces one part in one commit, planned again when a column change overtakes it, less what froze meanwhile
        private void store(final TimeSpans part) {
            TimeSpans left = part;
            int attempts = 0;
            while (!left.isEmpty()) {
                ctx.check();
                final Store.PlannedDefs defs = store.plannedDefs();
                final TableDef def = viewDef(view, defs);
                final TimeSpans output = left;
                final Plan.ViewScan scan = planned(def, defs);
                if (AFTER_PLAN.isBound()) {
                    AFTER_PLAN.get().run();
                }
                // the stored rows' fields are the query's, in the order of the table's columns
                final Plan.Insert insert = new Plan.Insert(def.name(), IntStream.range(0, def.columns().size())
                        .toArray(), ranges(output, def.hasNanosecondTimestamp()),
                        List.of(ViewReads.restricted(scan, output)));
                try {
                    rows += ScopedValue.where(Store.PLANNED_UNDER, defs).call(() -> stored(insert, def, output));
                    done = done.union(output);
                    buckets += ViewReads.buckets(def.view().inputs(), output, store);
                    return;
                } catch (final Frozen _) {
                    left = left.minus(frozen(def.view(), views.dirty(view)));
                } catch (final Store.DefinitionChanged e) {
                    if (++attempts == PLAN_ATTEMPTS) {
                        throw new CdbException("cannot refresh a materialized view while table definitions keep"
                                + " changing [view=" + view + ", attempts=" + attempts + ']', e);
                    }
                }
            }
        }

        // the rows of one commit, whose memory goes back at its end: inside a statement's account as well
        private long stored(final Plan.Insert insert, final TableDef def, final TimeSpans output) {
            final QueryMemory outer = QueryMemory.current();
            final long before = outer.heldBytes();
            final long stored = QueryMemory.scoped(() -> {
                QueryMemory.current().cancelledBy(ctx.cancel());
                waiting = true;
                return InsertRunner.run(insert, store, nowMicros, ctx, true, waitMillis, new Commit(def, output));
            });
            outer.settle(before);
            return stored;
        }

        // spans by partition of the view, the newest first; returns what was not tried once too many were refused
        private TimeSpans storeNewest(final TableDef def, final TimeSpans spans, final TimeSpans frozen) {
            TimeSpans untried = TimeSpans.NONE;
            for (final TimeSpans part : byPartition(def, spans)) {
                if (!inBackground || !expired(part.fromMicros()[0])) {
                    untried = untried.union(storeOrHalve(part.coalesced(MAX_RANGES).minus(frozen), true));
                }
            }
            return untried;
        }

        // the newest first, and once too many of them are refused from another place in each refresh: those refused
        // every time do not keep the older ones from being stored
        private void storeParts(final TableDef def, final TimeSpans todo, final TimeSpans frozen) {
            final TimeSpans untried = storeNewest(def, todo, frozen);
            if (untried.isEmpty()) {
                return;
            }
            refusals = 0;
            final long first = untried.fromMicros()[0];
            final long length = untried.toMicros()[untried.toMicros().length - 1] - first;
            // spreads the times of two refreshes, near each other, over the whole of it
            final long place = first + Math.floorMod(nowMicros * 0x9E3779B97F4A7C15L, Math.max(1L, length));
            final TimeSpans older = untried.intersect(aligned(def.view(), TimeSpans.of(first, place)));
            storeNewest(def, older, frozen);
            storeNewest(def, untried.minus(older), frozen);
        }

        // returns what was not tried once too many were refused
        private TimeSpans storeOrHalve(final TimeSpans part, final boolean divisible) {
            final Deque<TimeSpans> left = new ArrayDeque<>();
            left.push(part);
            while (!left.isEmpty() && refusals < MAX_REFUSED) {
                final TimeSpans next = left.pop();
                try {
                    store(next);
                } catch (final CdbException e) {
                    final boolean memory = e.isOverMemory() || e.isMemoryBusy();
                    if (!memory && (!divisible || endsAll(e))) {
                        throw e;
                    }
                    // half of a part that fails otherwise is no likelier to be stored
                    final TimeSpans later = divisible && memory ? laterHalf(next) : TimeSpans.NONE;
                    if (later.isEmpty()) {
                        refusals++;
                        refusal = refusal == null ? e : refusal;
                    } else {
                        left.push(next.minus(later));
                        left.push(later);
                    }
                }
            }
            TimeSpans untried = TimeSpans.NONE;
            for (final TimeSpans next : left) {
                untried = untried.union(next);
            }
            return untried;
        }

        // all of the output in one commit; false when it has a row no table can hold, which the view's reason then says
        private boolean storeWhole() {
            try {
                // indivisible: any failure but for want of memory is thrown
                storeOrHalve(TimeSpans.ALL, false);
            } catch (final CdbException e) {
                if (e.isCancellation() || !hasNullTime()) {
                    throw e;
                }
                final Views.Status status = status(view, store);
                if (status != null && status.invalidityOrNull() == null && !NULL_TIME.equals(status.reason())) {
                    views.invalid(view, null, NULL_TIME);
                }
                return false;
            }
            final Views.Status status = status(view, store);
            if (refusal == null && status != null && status.invalidityOrNull() == null && status.reason() != null) {
                views.valid(view);
            }
            return true;
        }

        /**
         * The view's state around one commit, all of it with the writer of the view's table held, so a drop of its
         * partitions, which marks them, comes before or after the whole of it.
         */
        private final class Commit implements InsertRunner.Steps {

            private Store.PartitionListing before;
            private final TableDef def;
            private final TimeSpans output;
            private Map<String, Long> txns;

            Commit(final TableDef def, final TimeSpans output) {
                this.def = def;
                this.output = output;
            }

            @Override
            public void taken() {
                if (views.created(view) != created) {
                    throw new CdbException("cannot refresh a materialized view dropped meanwhile [view=" + view + ']',
                            -1);
                }
                txns = views.begin(view);
                before = store.partitionListing(view);
                waiting = false;
            }

            @Override
            public void read() {
                // marked before a reader can miss the rows: whatever the query did not find is known here
                if (!frozen(def.view(), views.dirty(view)).intersect(output).isEmpty()) {
                    throw new Frozen();
                }
            }

            @Override
            public void stored() {
                final Store.PartitionListing after = store.partitionListing(view);
                final long cutoff = cutoffMicros(after.def(), Math.max(newestMicros(before), newestMicros(after)));
                TimeSpans expired = TimeSpans.NONE;
                if (cutoff != Long.MIN_VALUE) {
                    // the commit dropped them, those just stored too: what reads them computes them
                    expired = output.union(extents(before, false))
                            .intersect(TimeSpans.of(Long.MIN_VALUE, cutoff - 1L));
                }
                if (!expired.isEmpty()) {
                    views.markOwn(view, expired);
                }
                views.cleared(view, output.minus(expired), covered(def.view(), output), txns);
            }
        }
    }
}
