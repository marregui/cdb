package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.catalog.Catalog;
import dev.marregui.cdb.internal.catalog.FileCursor;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

/** Builds the cursor tree of a query plan, and runs the plans that change the store. */
public final class Executor {

    /**
     * The most rows an IN subquery's set holds: the most a result holds (the server's row limit, which a test in its
     * package ties to this one), as the set is held whole in memory.
     */
    public static final int IN_SUBQUERY_MAX_ROWS = 1_000_000;

    /**
     * The most times a read of a view is opened again because the view's state moved while its scans opened: 3. A
     * chosen limit, not a measured one: a base table that commits faster than the read opens must not hold it for ever.
     */
    static final int VIEW_REBUILDS_MAX = 3;

    /**
     * A limit from the end is read from the end while it names at most one in this many of its scan's rows: 32.
     * Measured over 1,000,000 rows on 11 threads: three fixed-width columns cost about the same at 31,000 rows and
     * 18 % more from the end at 62,000, as every page is turned twice; with texts the two meet at 100,000.
     */
    static final int TAIL_SHARE = 32;

    private Executor() {
    }

    /**
     * The rows of {@code plan}, a query; the caller closes the cursor. Each scan reads only the columns the plan above
     * it reads ({@link ColumnUse}).
     */
    public static Cursor open(final Plan plan, final Store store, final long nowMicros) {
        return open(plan, store, nowMicros, QueryContext.uncancellable());
    }

    /**
     * As {@link #open(Plan, Store, long)}, the query's frames running in {@code ctx}: on its pool, given up once its
     * cancel is cancelled. An operator whose input is a segment ({@link FrameSource#isSegment}) works per frame; over
     * any other input it runs as before, on the calling thread. The query's IN subqueries run here, each once, before
     * the cursor is returned, and its scalar subqueries are given {@code ctx}. A materialised view is read as the rows
     * it has stored and, where its inputs changed since, its query ({@link ViewReads}).
     */
    public static Cursor open(final Plan plan, final Store store, final long nowMicros, final QueryContext ctx) {
        return open(plan, store, nowMicros, expanded -> {
            final Plan ran = new Subqueries(store, nowMicros, ctx).run(expanded);
            return build(ran, store, nowMicros, ColumnUse.analyse(ran), new IdentityHashMap<>(), ctx);
        });
    }

    /**
     * {@link #open(Plan, Store, long, QueryContext)} for a caller that reads every row and takes a text by its
     * {@code symbolKey}: a VARCHAR column that comes straight from a file may be carried as keys of the file's
     * dictionaries, another one in each block of rows. A SYMBOL column that is only a VARCHAR one renamed so may come
     * as VARCHAR, and the other way round: {@link Cursor#fields} says which.
     */
    static Cursor openWhole(final Plan plan, final Store store, final long nowMicros, final QueryContext ctx) {
        return open(uncast(plan), store, nowMicros, expanded -> buildWhole(expanded, store, nowMicros, ctx));
    }

    /**
     * The rows of {@code plan}, which {@code built} opens once it reads no view. The snapshots of a view and of its
     * inputs are taken one by one: when the view's state moved while they were, one can hold a commit another lacks, so
     * they are taken again, at most {@link #VIEW_REBUILDS_MAX} times. After that the read answers with what it has.
     *
     * @throws Store.DefinitionChanged when a view is no longer the one the statement was planned for
     */
    private static Cursor open(
            final Plan plan,
            final Store store,
            final long nowMicros,
            final Function<Plan, Cursor> built
    ) {
        final long openNanos = System.nanoTime();
        for (int rebuilds = 0;; rebuilds++) {
            final ViewReads.Expanded read = ViewReads.expand(plan, store);
            final Cursor rows = built.apply(read.plan());
            if (read.reads().isEmpty()) {
                return rows;
            }
            final boolean answers;
            try {
                answers = !read.isStale(store) || rebuilds == VIEW_REBUILDS_MAX;
            } catch (final RuntimeException | Error e) {
                try {
                    rows.close();
                } catch (final RuntimeException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
                throw e;
            }
            if (answers) {
                return ViewReads.answered(rows, read, store, nowMicros, openNanos);
            }
            rows.close();
        }
    }

    private static Cursor buildWhole(
            final Plan plan,
            final Store store,
            final long nowMicros,
            final QueryContext ctx
    ) {
        final Plan ran = new Subqueries(store, nowMicros, ctx).run(plan);
        final ColumnUse use = ColumnUse.analyse(ran);
        if (ran instanceof final Plan.FileScan s) {
            final boolean[] keyed = new boolean[s.fields().size()];
            for (int i = 0; i < keyed.length; i++) {
                keyed[i] = s.fields().get(i).type() == CdbType.VARCHAR;
            }
            return FileCursor.whole(s, use.fileScans().get(s), keyed, ctx);
        }
        if (ran instanceof final Plan.Project p && p.child() instanceof final Plan.FileScan s) {
            return over(FileCursor.whole(s, use.fileScans().get(s), keyed(p, s), ctx), c -> project(p, c, nowMicros));
        }
        return build(ran, store, nowMicros, use, new IdentityHashMap<>(), ctx);
    }

    /**
     * The rows of segment {@code segment} read frame after frame on the calling thread, in serial scan order: the input
     * a test gives a serial operator to compare with the operator's parallel answer.
     */
    @TestOnly
    static Cursor serialSegment(
            final Plan segment,
            final Store store,
            final long nowMicros,
            final Map<Plan.Scan, boolean[]> reads
    ) {
        return new ExchangeCursor(FrameSource.of(segment, store, nowMicros, reads, new QueryContext(null,
                QueryPool.of(0))));
    }

    // the VARCHAR columns of scan that p passes on and computes nothing from: only the plan's reader takes keys
    private static boolean[] keyed(final Plan.Project p, final Plan.FileScan scan) {
        final boolean[] keyed = new boolean[scan.fields().size()];
        final List<Bound> computed = new ArrayList<>();
        for (final Bound expr : p.exprs()) {
            if (expr instanceof Bound.Column(final int index, final CdbType type)) {
                keyed[index] = type == CdbType.VARCHAR;
            } else {
                computed.add(expr);
            }
        }
        final boolean[] read = ColumnUse.analyse(new Plan.Project(scan, computed, p.fields())).fileScans().get(scan);
        for (int i = 0; i < keyed.length; i++) {
            keyed[i] &= !read[i];
        }
        return keyed;
    }

    // plan, its root's casts of a SYMBOL or VARCHAR column to the other left out, as both hold the same texts, and a
    // projection below a root that then only passes columns on, each once, merged into it where every value it
    // computes is still computed, in its order: any may refuse a row, and the first to do so names the refusal
    private static Plan uncast(final Plan plan) {
        if (!(plan instanceof Plan.Project(final Plan child, final List<Bound> exprs, final List<Field> fields))) {
            return plan;
        }
        final List<Bound> values = new ArrayList<>(exprs.size());
        final List<Field> given = new ArrayList<>(exprs.size());
        final boolean[] taken = new boolean[child.fields().size()];
        boolean passes = true;
        for (int i = 0; i < exprs.size(); i++) {
            final Bound value = uncast(exprs.get(i));
            values.add(value);
            given.add(value == exprs.get(i) ? fields.get(i) : new Field(fields.get(i).name(), value.type()));
            if (value instanceof Bound.Column(final int index, final CdbType type) && !taken[index]
                    && type == given.getLast().type()) {
                taken[index] = true;
            } else {
                passes = false;
            }
        }
        if (!passes || !(child instanceof final Plan.Project inner) || !computesAll(values, inner.exprs())) {
            return new Plan.Project(child, List.copyOf(values), List.copyOf(given));
        }
        for (int i = 0; i < values.size(); i++) {
            values.set(i, inner.exprs().get(((Bound.Column) values.get(i)).index()));
        }
        return uncast(new Plan.Project(inner.child(), List.copyOf(values), List.copyOf(given)));
    }

    // whether the columns taken take every computed value of exprs, in the order of exprs
    private static boolean computesAll(final List<Bound> taken, final List<Bound> exprs) {
        int next = 0;
        for (final Bound value : taken) {
            final int index = ((Bound.Column) value).index();
            if (isComputed(exprs.get(index))) {
                while (!isComputed(exprs.get(next))) {
                    next++;
                }
                if (index != next) {
                    return false;
                }
                next++;
            }
        }
        while (next < exprs.size() && !isComputed(exprs.get(next))) {
            next++;
        }
        return next == exprs.size();
    }

    private static boolean isComputed(final Bound value) {
        return !(value instanceof Bound.Column || value instanceof Bound.Constant);
    }

    private static Bound uncast(final Bound value) {
        return value instanceof Bound.Call(final String function, final List<Bound> args, final CdbType to)
                && "cast".equals(function) && (to == CdbType.SYMBOL || to == CdbType.VARCHAR)
                && args.getFirst() instanceof final Bound.Column column
                && (column.type() == CdbType.SYMBOL || column.type() == CdbType.VARCHAR) ? column : value;
    }

    private static Cursor build(
            final Plan plan,
            final Store store,
            final long nowMicros,
            final ColumnUse use,
            final Map<Plan.Shared, SharedRows> shared,
            final QueryContext ctx
    ) {
        final Map<Plan.Scan, boolean[]> reads = use.scans();
        return switch (plan) {
            case Plan.Scan s -> exchange(s, store, nowMicros, reads, ctx);
            case Plan.Filter f when FrameSource.isSegment(f) -> exchange(f, store, nowMicros, reads, ctx);
            case Plan.Project p when FrameSource.isSegment(p) -> exchange(p, store, nowMicros, reads, ctx);
            case Plan.Source s -> {
                if (Catalog.MATERIALIZED_VIEWS.equalsIgnoreCase(s.function())) {
                    store.views().all().forEach(view -> ViewRunner.planChanged(view.name(), store));
                }
                yield Catalog.open(s, store, ctx, ViewRunner::state);
            }
            case Plan.FileScan s -> new FileCursor(s, use.fileScans().get(s), ctx);
            case Plan.Filter f when SpanJoinCursor.joined(f) != null ->
                    spanJoin(SpanJoinCursor.joined(f), store, nowMicros, use, shared, ctx);
            case Plan.Filter f -> over(build(f.child(), store, nowMicros, use, shared, ctx),
                    c -> stage(f, c, rows -> filter(f, rows, nowMicros)));
            case Plan.Project p -> over(build(p.child(), store, nowMicros, use, shared, ctx),
                    c -> stage(p, c, rows -> project(p, rows, nowMicros)));
            case Plan.Aggregate a -> over(build(a.child(), store, nowMicros, use, shared, ctx),
                    c -> overFrames(splittable(a.keys(), a.aggs()), a.child())
                            ? GroupByCursor.parallel((FramedCursor) c, a, nowMicros)
                            : new GroupByCursor(c, a, nowMicros));
            case Plan.SampleBy s -> parallel(s.child(), splittable(s.keys(), s.aggs()), store, nowMicros, use, shared,
                    ctx,
                    src -> SampleByCursor.parallel(src, s, nowMicros),
                    c -> new SampleByCursor(c, s, nowMicros, ctx));
            case Plan.LatestOn l -> parallel(l.child(), true, store, nowMicros, use, shared, ctx,
                    src -> LatestOnCursor.newestFirst(src, l),
                    c -> new LatestOnCursor(c, l, ctx));
            case Plan.Distinct d -> parallel(d.child(), true, store, nowMicros, use, shared, ctx,
                    DistinctCursor::parallel,
                    DistinctCursor::new);
            case Plan.Sort s when LateReadCursor.applies(s, reads) ->
                    LateReadCursor.open(s, store, nowMicros, reads, ctx);
            case Plan.Sort s -> parallel(s.child(), true, store, nowMicros, use, shared, ctx,
                    src -> SortCursor.parallel(src, s.keys(), s.limit()),
                    c -> new SortCursor(c, s.keys(), s.limit(), ctx));
            case Plan.Limit l when readsFromEnd(l, reads) -> lastRows(l, store, nowMicros, reads, ctx);
            case Plan.Limit l -> parallel(l.child(), true, store, nowMicros, use, shared, ctx,
                    src -> LimitCursor.parallel(src, l.lo(), l.hi()),
                    c -> new LimitCursor(c, l.lo(), l.hi()));
            case Plan.SetOp s -> over(build(s.right(), store, nowMicros, use, shared, ctx),
                    r -> parallel(s.left(), true, store, nowMicros, use, shared, ctx,
                            src -> SetOpCursor.parallel(s.op(), src, r),
                            l -> new SetOpCursor(s.op(), l, r)));
            case Plan.Join j when SpanJoinCursor.spanOf(j) != null ->
                    spanJoin(j, store, nowMicros, use, shared, ctx);
            case Plan.Join j -> over(build(j.right(), store, nowMicros, use, shared, ctx),
                    r -> over(build(j.left(), store, nowMicros, use, shared, ctx),
                            l -> overFrames(splittable(j), j.left())
                                    ? JoinCursor.parallel((FramedCursor) l, r, j.kind(), j.on(), nowMicros, j.fields())
                                    : JoinCursor.open(l, r, j.kind(), j.on(), nowMicros, j.fields(), ctx)));
            case Plan.AsOfJoin j -> over(AsOfRight.applies(j)
                            ? overSource(FrameSource.of(j.right(), store, nowMicros, reads, ctx),
                                    src -> new AsOfRight(src, j))
                            : build(j.right(), store, nowMicros, use, shared, ctx),
                    r -> parallel(j.left(), true, store, nowMicros, use, shared, ctx,
                            src -> new AsOfFramesCursor(src, r, j, use.asOfOutput(j)),
                            l -> new AsOfJoinCursor(l, r, j, use.asOfOutput(j), ctx)));
            case Plan.JsonEach e -> over(build(e.child(), store, nowMicros, use, shared, ctx),
                    c -> new JsonEachCursor(c, e, nowMicros, ctx));
            case Plan.Shared s -> over(build(s.child(), store, nowMicros, use, shared, ctx),
                    c -> shared.computeIfAbsent(s, _ -> new SharedRows(ctx)).reader(c));
            case Plan.Window w -> parallel(w.child(), Functions.splittable(w.calls()), store, nowMicros, use, shared,
                    ctx,
                    src -> WindowCursor.parallel(src, w, nowMicros),
                    c -> new WindowCursor(c, w, nowMicros, ctx));
            case Plan.CreateTable _ -> throw new CdbException("cannot query a CREATE TABLE", -1);
            case Plan.Update _ -> throw new CdbException("cannot query an UPDATE", -1);
            case Plan.Insert _ -> throw new CdbException("cannot query an INSERT", -1);
            case Plan.AddColumns _ -> throw new CdbException("cannot query an ALTER TABLE", -1);
            case Plan.SetTtl _, Plan.SetCompression _, Plan.SetJsonSchema _ ->
                    throw new CdbException("cannot query an ALTER TABLE", -1);
            case Plan.DropTable _, Plan.Truncate _, Plan.DropPartitions _, Plan.Delete _ ->
                    throw new CdbException("cannot query a DROP, TRUNCATE or DELETE", -1);
            case Plan.DropColumn _, Plan.RenameColumn _, Plan.Backup _ ->
                    throw new CdbException("cannot query an ALTER TABLE or a BACKUP", -1);
            case Plan.CreateView _, Plan.DropView _, Plan.SetRefresh _, Plan.RefreshView _ ->
                    throw new CdbException("cannot query a statement on a materialized view", -1);
            case Plan.ViewScan v -> throw new IllegalStateException("cannot build a view's read before it is cut into"
                    + " pieces [view=" + v.view() + ']');
            case Plan.Explain(final Plan inner, final List<Field> fields) ->
                    new LinesCursor(fields, explain(inner, store, nowMicros).split("\n"));
        };
    }

    /** The rows of {@code join}, which {@link SpanJoinCursor} runs. */
    private static Cursor spanJoin(
            final Plan.Join join,
            final Store store,
            final long nowMicros,
            final ColumnUse use,
            final Map<Plan.Shared, SharedRows> shared,
            final QueryContext ctx
    ) {
        return over(build(join.left(), store, nowMicros, use, shared, ctx),
                l -> overSource(FrameSource.of(join.right(), store, nowMicros, use.scans(), ctx),
                        r -> new SpanJoinCursor(l, r, join, SpanJoinCursor.spanOf(join), nowMicros, ctx)));
    }

    /** Segment {@code segment}'s rows, frame after frame, the frames ahead of the one read running on the pool. */
    private static Cursor exchange(
            final Plan segment,
            final Store store,
            final long nowMicros,
            final Map<Plan.Scan, boolean[]> reads,
            final QueryContext ctx
    ) {
        return new ExchangeCursor(FrameSource.of(segment, store, nowMicros, reads, ctx));
    }

    /**
     * The rows of {@code limit}, for which {@link #readsFromEnd} holds: its segment read newest first, which is table
     * order turned round, ties included, until it gave as many rows as the limit names, and those turned back. A limit
     * of more than a page and more than one in {@link #TAIL_SHARE} of the scan's rows reads the segment as it is.
     */
    private static Cursor lastRows(
            final Plan.Limit limit,
            final Store store,
            final long nowMicros,
            final Map<Plan.Scan, boolean[]> reads,
            final QueryContext ctx
    ) {
        final Map<Plan.Scan, boolean[]> newestFirstReads = new IdentityHashMap<>();
        final Plan segment = newestFirst(limit.child(), reads, newestFirstReads);
        // Long.MIN_VALUE, which has no positive, names more rows than any table has
        final long rows = -Math.max(limit.lo(), -Long.MAX_VALUE);
        final FrameSource source = FrameSource.of(segment, store, nowMicros, newestFirstReads, ctx);
        if (rows > Math.max(Page.CAPACITY, source.rowsFrom(0) / TAIL_SHARE)) {
            source.close();
            return overSource(FrameSource.of(limit.child(), store, nowMicros, reads, ctx),
                    src -> LimitCursor.parallel(src, limit.lo(), limit.hi()));
        }
        return over(overSource(source, src -> LimitCursor.parallel(src, 0, rows)), ReversedCursor::new);
    }

    /**
     * Segment {@code plan} with its scan turned to newest first, whose column use goes from {@code reads} into
     * {@code newestFirstReads}; null when the scan is so already, or when a filter or a projection can fail: a row
     * left unread must not hide an error.
     */
    private static Plan newestFirst(
            final Plan plan,
            final Map<Plan.Scan, boolean[]> reads,
            final Map<Plan.Scan, boolean[]> newestFirstReads
    ) {
        return switch (plan) {
            case Plan.Scan s when !s.newestFirst() -> {
                final Plan.Scan scan = new Plan.Scan(s.table(), s.columns(), s.fromColumnUnit(), s.toColumnUnit(),
                        s.terms(), true, s.fields(), s.nanosecondBounds(), s.spans());
                newestFirstReads.put(scan, reads.get(s));
                yield scan;
            }
            case Plan.Filter f when Functions.neverFails(f.predicate()) -> {
                final Plan child = newestFirst(f.child(), reads, newestFirstReads);
                yield child == null ? null : new Plan.Filter(child, f.predicate());
            }
            case Plan.Project p when Functions.neverFails(p.exprs()) -> {
                final Plan child = newestFirst(p.child(), reads, newestFirstReads);
                yield child == null ? null : new Plan.Project(child, p.exprs(), p.fields());
            }
            case Plan.Scan _, Plan.Filter _, Plan.Project _, Plan.Source _, Plan.FileScan _, Plan.Aggregate _,
                 Plan.SampleBy _, Plan.LatestOn _, Plan.Distinct _, Plan.Sort _, Plan.Limit _, Plan.SetOp _,
                 Plan.Join _, Plan.AsOfJoin _, Plan.JsonEach _, Plan.Shared _, Plan.Window _, Plan.ViewScan _,
                 Plan.Explain _, Plan.Change _ -> null;
        };
    }

    /**
     * True when {@code limit} names the last rows of a segment, in table order, whose expressions cannot fail: they
     * are then read from the end, the rows before them never, unless they are a large share ({@link #lastRows}).
     */
    private static boolean readsFromEnd(final Plan.Limit limit, final Map<Plan.Scan, boolean[]> reads) {
        return limit.lo() < 0 && limit.hi() == 0 && FrameSource.isSegment(limit.child())
                && newestFirst(limit.child(), reads, new IdentityHashMap<>()) != null;
    }

    /**
     * The operator over {@code child}: built by {@code perFrame} from a {@link FrameSource} when {@code child} is a
     * segment and {@code splittable} says the operator's own expressions may run once per frame
     * ({@link Functions#splittable}), else by {@code serial} over the child's cursor, so a generator in them keeps the
     * operator on the calling thread over the child's rows in serial order. A failure to build closes what was opened
     * below.
     */
    private static Cursor parallel(
            final Plan child,
            final boolean splittable,
            final Store store,
            final long nowMicros,
            final ColumnUse use,
            final Map<Plan.Shared, SharedRows> shared,
            final QueryContext ctx,
            final Function<FrameSource, Cursor> perFrame,
            final Function<Cursor, Cursor> serial
    ) {
        if (perFrame(splittable, child)) {
            return overSource(FrameSource.of(child, store, nowMicros, use.scans(), ctx), perFrame);
        }
        return over(build(child, store, nowMicros, use, shared, ctx), serial);
    }

    /** The cursor {@code build} makes over {@code source}; a failure to build closes the source. */
    private static Cursor overSource(final FrameSource source, final Function<FrameSource, Cursor> build) {
        try {
            return build.apply(source);
        } catch (final RuntimeException | Error e) {
            try {
                source.close();
            } catch (final RuntimeException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    /**
     * True when the operator over {@code child} runs per frame on the query's pool: {@code child} is a segment and the
     * operator's own expressions are {@code splittable}; else it runs over the child's cursor on the calling thread.
     */
    private static boolean perFrame(final boolean splittable, final Plan child) {
        return splittable && FrameSource.isSegment(child);
    }

    /**
     * True when the operator over {@code child} works on each of its frames: as {@link #perFrame}, or over a join's
     * rows ({@link #isFramed}).
     */
    private static boolean overFrames(final boolean splittable, final Plan child) {
        return splittable && (FrameSource.isSegment(child) || isFramed(child));
    }

    /**
     * True when {@code plan} is a join that runs over its left side's frames, under filters and projections whose
     * expressions are row-local: {@link #build} then makes a {@link FramedCursor} of it.
     */
    private static boolean isFramed(final Plan plan) {
        return switch (plan) {
            case Plan.Filter f -> Functions.rowLocal(f.predicate()) && isFramed(f.child());
            case Plan.Project p -> Functions.rowLocal(p.exprs()) && isFramed(p.child());
            case Plan.Join j -> overFrames(splittable(j), j.left());
            case Plan.AsOfJoin j -> perFrame(true, j.left());
            case Plan.Shared s -> overFrames(true, s.child());
            case Plan.Scan _, Plan.Source _, Plan.FileScan _, Plan.Aggregate _, Plan.SampleBy _, Plan.LatestOn _,
                 Plan.Distinct _, Plan.Sort _, Plan.Limit _, Plan.SetOp _, Plan.JsonEach _, Plan.Window _,
                 Plan.ViewScan _, Plan.Explain _, Plan.Change _ -> false;
        };
    }

    // plan, a filter or a projection, over the cursor of its child: on each frame when the child gives frames
    private static Cursor stage(final Plan plan, final Cursor child, final Function<Cursor, Cursor> made) {
        return isFramed(plan) ? new FrameStageCursor((FramedCursor) child, made) : made.apply(child);
    }

    private static boolean splittable(final Plan.Join join) {
        return join.on() == null || Functions.splittable(join.on());
    }

    private static boolean splittable(final List<Bound> keys, final List<Bound.Agg> aggs) {
        return Functions.splittable(keys) && Functions.splittable(aggs);
    }

    /**
     * Runs {@code plan}, a statement that changes the store; returns the rows it changed (0 for DDL). The IN
     * subqueries of an {@code UPDATE} or {@code DELETE} run first, each once, on snapshots they take before the
     * statement takes the table's writer: a commit between the two is not in the subquery's set.
     */
    @TestOnly
    public static long execute(final Plan.Change plan, final Store store, final long nowMicros) {
        return execute(plan, store, nowMicros, QueryContext.uncancellable());
    }

    /**
     * As {@link #execute(Plan.Change, Store, long)}, with cancellation checked around the change's subqueries,
     * during INSERT through its final check before commit, and inside a LIKE over long texts.
     */
    public static long execute(
            final Plan.Change plan,
            final Store store,
            final long nowMicros,
            final QueryContext ctx
    ) {
        ctx.check();
        final Plan.Change ran = new Subqueries(store, nowMicros, ctx).run(plan);
        ctx.check();
        return switch (ran) {
            case Plan.CreateTable c -> {
                store.create(c.def(), c.ifNotExists());
                yield 0;
            }
            case Plan.Update u -> UpdateRunner.run(u, store, nowMicros);
            case Plan.Insert i -> InsertRunner.run(i, store, nowMicros, ctx, false);
            case Plan.AddColumns a -> AlterRunner.addColumns(a, store);
            case Plan.SetTtl t -> AlterRunner.setTtl(t, store);
            case Plan.SetCompression c -> AlterRunner.setCompression(c, store);
            case Plan.SetJsonSchema s -> AlterRunner.setJsonSchema(s, store);
            case Plan.DropTable d -> DropRunner.dropTable(d, store);
            case Plan.Truncate t -> DropRunner.truncate(t, store);
            case Plan.DropPartitions d -> DropRunner.dropPartitions(d, store);
            case Plan.Delete d -> DeleteRunner.run(d, store, nowMicros);
            case Plan.DropColumn d -> ColumnRunner.dropColumn(d, store);
            case Plan.RenameColumn r -> ColumnRunner.renameColumn(r, store);
            case Plan.Backup b -> BackupRunner.run(b, store, ParquetPartition.Origin.CDB, ctx::check);
            case Plan.CreateView c -> ViewRunner.create(c, store);
            case Plan.DropView d -> ViewRunner.drop(d, store);
            case Plan.SetRefresh r -> ViewRunner.setRefresh(r, store);
            case Plan.RefreshView r -> ViewRunner.refresh(r, store, nowMicros, ctx);
        };
    }

    /**
     * {@code plan}'s text ({@link PlanText}) with the executor's choices as {@code -- } notes on each node's line: the
     * columns each scan reads ({@link ColumnUse}), whether each operator runs per frame on the query's pool or serially
     * on the calling thread, a sort read late ({@link LateReadCursor#applies}), a limit read from the end, a join's
     * build side and whether it finds its pairs by hash, how many stored and computed pieces a view's read has now.
     * Nothing is opened or run, a change included; every other choice is made from the plan alone, so {@code store} is
     * asked only for the state of a view and the partitions it and its inputs have, and {@code nowMicros} is not read.
     */
    public static String explain(final Plan plan, final Store store, final long nowMicros) {
        final Map<Plan, String> notes = new IdentityHashMap<>();
        noteStatement(plan, store, notes);
        return PlanText.of(plan, node -> node instanceof final Plan.ViewScan v ? ViewReads.note(v, store)
                : notes.get(node));
    }

    /** Notes a statement: a query, or the queries an {@code INSERT} reads, each with its own column use. */
    private static void noteStatement(final Plan plan, final Store store, final Map<Plan, String> notes) {
        switch (plan) {
            case Plan.Explain(final Plan inner, final List<Field> _) -> noteStatement(inner, store, notes);
            case Plan.Insert(final String _, final int[] _, final Plan.TimeRanges _, final List<Plan> sources) -> {
                for (final Plan source : sources) {
                    noteStatement(source, store, notes);
                }
            }
            case Plan.Update(final String _, final int[] _, final List<Bound> values, final Bound where) -> {
                for (final Bound v : values) {
                    noteSubqueries(v, store, notes);
                }
                if (where != null) {
                    noteSubqueries(where, store, notes);
                }
            }
            case Plan.Delete(final String _, final Bound where) -> {
                if (where != null) {
                    noteSubqueries(where, store, notes);
                }
            }
            case final Plan.DropPartitions d -> {
                final String note = ViewRunner.frozenNote(d, store);
                if (note != null) {
                    notes.put(d, note);
                }
            }
            case Plan.Change _ -> {
                // its runner reads the table itself
            }
            case Plan.Scan _, Plan.Source _, Plan.FileScan _, Plan.Filter _, Plan.Project _, Plan.Aggregate _,
                 Plan.SampleBy _, Plan.LatestOn _, Plan.Distinct _, Plan.Sort _, Plan.Limit _, Plan.SetOp _,
                 Plan.Join _, Plan.AsOfJoin _, Plan.JsonEach _, Plan.Shared _, Plan.Window _, Plan.ViewScan _ -> {
                final ColumnUse use = ColumnUse.analyse(plan);
                use.fileScans().forEach((scan, read) ->
                        notes.put(scan, "reads " + names(scan.fields(), read)
                                + ("read_parquet".equals(scan.function()) ? ", row groups on the pool" : ", serial")));
                noteQuery(plan, use.scans(), notes);
            }
        }
    }

    /** Notes {@code plan}'s nodes with the choices {@link #build} makes for them. */
    private static void noteQuery(
            final Plan plan,
            final Map<Plan.Scan, boolean[]> reads,
            final Map<Plan, String> notes
    ) {
        switch (plan) {
            case Plan.Scan s -> notes.put(s, columnsRead(s, reads)
                    + (s.terms().isEmpty() ? "" : ", selects on " + names(s.fields(), termColumns(s)))
                    + ", frames on the pool");
            case Plan.Filter f when FrameSource.isSegment(f) -> {
                notes.put(f, "per frame on the pool");
                noteQuery(f.child(), reads, notes);
                noteSubqueries(f.predicate(), reads, notes);
            }
            case Plan.Project p when FrameSource.isSegment(p) -> {
                notes.put(p, "per frame on the pool");
                noteQuery(p.child(), reads, notes);
            }
            case Plan.Source s -> notes.put(s, "serial");
            case Plan.FileScan _ -> {
                // noted with its statement, from the columns the statement reads
            }
            case Plan.Filter f when SpanJoinCursor.joined(f) != null -> {
                final Plan.Join j = (Plan.Join) f.child();
                notes.put(f, "decided with the join's condition");
                noteOverFrames(j, j.left(), splittable(j), pairing(SpanJoinCursor.joined(f)), reads, notes);
                noteQuery(j.right(), reads, notes);
                noteSubqueries(f.predicate(), reads, notes);
            }
            case Plan.Filter f -> {
                notes.put(f, "serial");
                noteQuery(f.child(), reads, notes);
                noteSubqueries(f.predicate(), reads, notes);
            }
            case Plan.Project p -> {
                notes.put(p, "serial");
                noteQuery(p.child(), reads, notes);
            }
            case Plan.Aggregate a ->
                    noteOverFrames(a, a.child(), splittable(a.keys(), a.aggs()), "", reads, notes);
            case Plan.SampleBy s -> noteOperator(s, s.child(), splittable(s.keys(), s.aggs()), "", reads, notes);
            case Plan.LatestOn l -> noteOperator(l, l.child(), true, "", reads, notes);
            case Plan.Distinct d -> noteOperator(d, d.child(), true, "", reads, notes);
            case Plan.Sort s when LateReadCursor.applies(s, reads) -> {
                notes.put(s, "parallel over frames, read late: the columns the keys and the filter do not need are"
                        + " read for the kept rows only");
                noteQuery(s.child(), reads, notes);
            }
            case Plan.Sort s -> noteOperator(s, s.child(), true, "", reads, notes);
            case Plan.Limit l -> noteLimit(l, reads, notes);
            case Plan.SetOp s -> {
                noteOperator(s, s.left(), true, ", right read first", reads, notes);
                noteQuery(s.right(), reads, notes);
            }
            case Plan.Join j -> {
                noteOverFrames(j, j.left(), splittable(j), pairing(j), reads, notes);
                noteQuery(j.right(), reads, notes);
            }
            case Plan.AsOfJoin j -> {
                notes.put(j, (perFrame(true, j.left())
                        ? "parallel over frames, right read first; a serial timestamp merge when the right has"
                                + " more than 65,536 rows or no room"
                        : "serial timestamp merge")
                        + (!AsOfRight.applies(j) ? "" : j.toleranceMicros() >= 0
                                ? "; right read from the tolerance before the first left row on"
                                : !AsOfRight.looksBack(j) ? ""
                                        : "; right read from each key's last row before the first left row on, where"
                                                + " the newest rows before it hold them all"));
                noteQuery(j.left(), reads, notes);
                noteQuery(j.right(), reads, notes);
            }
            case Plan.JsonEach e -> {
                notes.put(e, "serial");
                noteQuery(e.child(), reads, notes);
            }
            case Plan.Shared s -> {
                noteOverFrames(s, s.child(), true, "", reads, notes);
                notes.put(s, "run once, its rows kept for its other uses while they have room");
            }
            case Plan.Window w -> noteOperator(w, w.child(), Functions.splittable(w.calls()), "", reads, notes);
            case Plan.ViewScan v -> {
                noteQuery(v.stored(), reads, notes);
                noteQuery(v.query(), reads, notes);
            }
            case Plan.Explain _, Plan.Change _ -> {
                // a statement, never below a query
            }
        }
    }

    private static String pairing(final Plan.Join join) {
        if (SpanJoinCursor.spanOf(join) != null) {
            return ", by key and time span, a much smaller left read first, then the right's rows in its spans; any"
                    + " other right read whole first";
        }
        return (join.on() == null ? "" : JoinCursor.byHash(join) ? ", by hash" : ", every pair tested")
                + ", build side right: read whole first, the left streams";
    }

    /** Notes the plans of a statement expression's IN subqueries, each a statement of its own. */
    private static void noteSubqueries(final Bound b, final Store store, final Map<Plan, String> notes) {
        for (final Bound.Subquery s : Bound.Subquery.of(b)) {
            noteStatement(s.plan(), store, notes);
        }
    }

    /** Notes the plans of a filter's IN subqueries, whose scans are in {@code reads} ({@link ColumnUse}). */
    private static void noteSubqueries(
            final Bound predicate,
            final Map<Plan.Scan, boolean[]> reads,
            final Map<Plan, String> notes
    ) {
        for (final Bound.Subquery s : Bound.Subquery.of(predicate)) {
            noteQuery(s.plan(), reads, notes);
        }
    }

    private static void noteOperator(
            final Plan operator,
            final Plan child,
            final boolean splittable,
            final String more,
            final Map<Plan.Scan, boolean[]> reads,
            final Map<Plan, String> notes
    ) {
        notes.put(operator, (perFrame(splittable, child) ? "parallel over frames" : "serial") + more);
        noteQuery(child, reads, notes);
    }

    /** Notes a limit and, when the query's thread reads its page alone, the steps below it as serial. */
    private static void noteLimit(
            final Plan.Limit limit,
            final Map<Plan.Scan, boolean[]> reads,
            final Map<Plan, String> notes
    ) {
        final boolean fromEnd = readsFromEnd(limit, reads);
        final boolean paged = limit.lo() >= -Page.CAPACITY;
        final String more = !fromEnd ? "" : paged ? ", read from the end"
                : ", read from the end unless over 1/" + TAIL_SHARE + " of the scan";
        noteOperator(limit, limit.child(), true, more, reads, notes);
        if (!FrameSource.isSegment(limit.child()) || !LimitCursor.stopsWithinAPage(limit.child(),
                fromEnd ? 0 : limit.lo(), fromEnd ? -limit.lo() : limit.hi())) {
            return;
        }
        notes.put(limit, "serial, as a page holds its rows" + more);
        Plan below = limit.child();
        while (below instanceof final Plan.Project p) {
            notes.put(p, "serial");
            below = p.child();
        }
        notes.put(below, columnsRead((Plan.Scan) below, reads) + ", serial");
    }

    /** As {@link #noteOperator}, for an operator that also works on the frames of a join below it. */
    private static void noteOverFrames(
            final Plan operator,
            final Plan child,
            final boolean splittable,
            final String more,
            final Map<Plan.Scan, boolean[]> reads,
            final Map<Plan, String> notes
    ) {
        noteOperator(operator, child, splittable, more, reads, notes);
        if (!splittable || !isFramed(child)) {
            return;
        }
        notes.put(operator, "parallel over frames" + more);
        Plan below = child;
        while (below instanceof Plan.Filter || below instanceof Plan.Project) {
            notes.put(below, "per frame on the pool");
            below = below instanceof final Plan.Filter f ? f.child() : ((Plan.Project) below).child();
        }
    }

    private static String columnsRead(final Plan.Scan scan, final Map<Plan.Scan, boolean[]> reads) {
        return "reads " + names(scan.fields(), reads.get(scan));
    }

    /** The names of {@code fields} where {@code pick} is true, all of them when it is null: {@code [ts, v]}. */
    private static String names(final List<Field> fields, final boolean[] pick) {
        final StringBuilder sink = new StringBuilder().append('[');
        for (int i = 0; i < fields.size(); i++) {
            if (pick == null || pick[i]) {
                sink.append(sink.length() > 1 ? ", " : "").append(fields.get(i).name());
            }
        }
        return sink.append(']').toString();
    }

    /** The columns {@code scan}'s pre-filter terms select on, read from the partition for the selection only. */
    private static boolean[] termColumns(final Plan.Scan scan) {
        final boolean[] columns = new boolean[scan.fields().size()];
        for (final Plan.ScanTerm term : scan.terms()) {
            columns[term.column()] = true;
        }
        return columns;
    }

    /** True when {@code plan} changes the store rather than returning rows. */
    public static boolean changesStore(final Plan plan) {
        return plan instanceof Plan.Change;
    }

    /**
     * The cursor {@code build} makes over {@code child}; when building fails, {@code child} is closed before the
     * failure propagates, so a table reader opened below never outlives a query that could not be planned to the end.
     */
    static Cursor over(final Cursor child, final Function<Cursor, Cursor> build) {
        try {
            return build.apply(child);
        } catch (final RuntimeException | Error e) {
            try {
                child.close();
            } catch (final RuntimeException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    /** {@code filter} over {@code child}, its predicate compiled for this cursor alone. */
    static Cursor filter(final Plan.Filter filter, final Cursor child, final long nowMicros) {
        return new FilterCursor(child, Functions.compile(filter.predicate(), nowMicros));
    }

    /** {@code project} over {@code child}, its expressions compiled for this cursor alone. */
    static Cursor project(final Plan.Project project, final Cursor child, final long nowMicros) {
        return new ProjectCursor(child, compileAll(project.exprs(), nowMicros), project.fields());
    }

    private static List<VectorFn> compileAll(final List<Bound> exprs, final long nowMicros) {
        final List<VectorFn> out = new ArrayList<>(exprs.size());
        for (final Bound e : exprs) {
            out.add(Functions.compile(e, nowMicros));
        }
        return out;
    }

    /** One VARCHAR row per line: the rows of an {@code EXPLAIN}. */
    private static final class LinesCursor implements Cursor {

        private final List<Field> fields;
        private final String[] lines;
        private int next;

        LinesCursor(final List<Field> fields, final String[] lines) {
            this.fields = fields;
            this.lines = lines;
        }

        @Override
        public List<Field> fields() {
            return fields;
        }

        @Override
        public Page next() {
            if (next >= lines.length) {
                return null;
            }
            final Page out = Page.allocate(fields);
            while (next < lines.length && !out.isFull()) {
                out.columns[0].setText(out.size++, lines[next++]);
            }
            return out;
        }

        @Override
        public void close() {
            next = lines.length;
        }
    }
}
