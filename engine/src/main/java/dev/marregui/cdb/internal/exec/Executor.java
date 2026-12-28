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
import dev.marregui.cdb.internal.expr.InSet;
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
     * the cursor is returned, and its scalar subqueries are given {@code ctx}.
     */
    public static Cursor open(final Plan plan, final Store store, final long nowMicros, final QueryContext ctx) {
        final Plan ran = runSubqueries(plan, store, nowMicros, ctx);
        return build(ran, store, nowMicros, ColumnUse.analyse(ran), ctx);
    }

    /**
     * {@link #open(Plan, Store, long, QueryContext)} for a caller that reads every row and takes a text by its
     * {@code symbolKey}: a VARCHAR column that comes straight from a file may be carried as keys of the file's
     * dictionaries, another one in each block of rows. A SYMBOL column that is only a VARCHAR one renamed so may come
     * as VARCHAR, and the other way round: {@link Cursor#fields} says which.
     */
    static Cursor openWhole(final Plan plan, final Store store, final long nowMicros, final QueryContext ctx) {
        final Plan ran = runSubqueries(uncast(plan), store, nowMicros, ctx);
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
        return build(ran, store, nowMicros, use, ctx);
    }

    /**
     * {@code plan} with the IN subquery of each of its filters run and replaced by the set of its values
     * ({@link InSet}), which every frame's compiled filter shares; {@code plan} itself when it has none. A subquery
     * runs in {@code ctx}, and runs its own subqueries first; past {@link #IN_SUBQUERY_MAX_ROWS} rows it fails. A
     * scalar subquery over a row's JSON, in any expression, is given {@code ctx} ({@link EachRows}).
     */
    private static Plan runSubqueries(
            final Plan plan,
            final Store store,
            final long nowMicros,
            final QueryContext ctx
    ) {
        return switch (plan) {
            case Plan.Scan _, Plan.Source _, Plan.FileScan _, Plan.Explain _, Plan.Change _ -> plan;
            case Plan.Filter(final Plan child, final Bound predicate) -> {
                final Plan c = runSubqueries(child, store, nowMicros, ctx);
                final Bound p = runSubqueries(predicate, store, nowMicros, ctx);
                yield c == child && p == predicate ? plan : new Plan.Filter(c, p);
            }
            case Plan.Project(final Plan child, final List<Bound> exprs, final List<Field> fields) -> {
                final Plan c = runSubqueries(child, store, nowMicros, ctx);
                final List<Bound> e = runSubqueries(exprs, store, nowMicros, ctx);
                yield c == child && e == exprs ? plan : new Plan.Project(c, e, fields);
            }
            case Plan.Aggregate(final Plan child, final List<Bound> keys, final List<Bound.Agg> aggs,
                                final List<Field> fields) -> {
                final Plan c = runSubqueries(child, store, nowMicros, ctx);
                final List<Bound> k = runSubqueries(keys, store, nowMicros, ctx);
                final List<Bound.Agg> a = runSubqueries(aggs, store, nowMicros, ctx);
                yield c == child && k == keys && a == aggs ? plan : new Plan.Aggregate(c, k, a, fields);
            }
            case Plan.SampleBy(final Plan child, final int timestampColumn, final long count, final String unit,
                               final List<Bound> keys, final List<Bound.Agg> aggs, final List<String> fill,
                               final List<Field> fields) -> {
                final Plan c = runSubqueries(child, store, nowMicros, ctx);
                final List<Bound> k = runSubqueries(keys, store, nowMicros, ctx);
                final List<Bound.Agg> a = runSubqueries(aggs, store, nowMicros, ctx);
                yield c == child && k == keys && a == aggs ? plan
                        : new Plan.SampleBy(c, timestampColumn, count, unit, k, a, fill, fields);
            }
            case Plan.LatestOn(final Plan child, final int timestampColumn, final int[] partitionColumns,
                               final boolean newestFirst) -> {
                final Plan c = runSubqueries(child, store, nowMicros, ctx);
                yield c == child ? plan : new Plan.LatestOn(c, timestampColumn, partitionColumns, newestFirst);
            }
            case Plan.Distinct(final Plan child) -> {
                final Plan c = runSubqueries(child, store, nowMicros, ctx);
                yield c == child ? plan : new Plan.Distinct(c);
            }
            case Plan.Sort(final Plan child, final List<Plan.SortKey> keys, final long limit) -> {
                final Plan c = runSubqueries(child, store, nowMicros, ctx);
                yield c == child ? plan : new Plan.Sort(c, keys, limit);
            }
            case Plan.Limit(final Plan child, final long lo, final long hi) -> {
                final Plan c = runSubqueries(child, store, nowMicros, ctx);
                yield c == child ? plan : new Plan.Limit(c, lo, hi);
            }
            case Plan.SetOp(final String op, final Plan left, final Plan right) -> {
                final Plan l = runSubqueries(left, store, nowMicros, ctx);
                final Plan r = runSubqueries(right, store, nowMicros, ctx);
                yield l == left && r == right ? plan : new Plan.SetOp(op, l, r);
            }
            case Plan.Join(final Plan left, final Plan right, final String kind, final Bound on,
                           final List<Field> fields) -> {
                final Plan l = runSubqueries(left, store, nowMicros, ctx);
                final Plan r = runSubqueries(right, store, nowMicros, ctx);
                final Bound o = on == null ? null : runSubqueries(on, store, nowMicros, ctx);
                yield l == left && r == right && o == on ? plan : new Plan.Join(l, r, kind, o, fields);
            }
            case Plan.AsOfJoin(final Plan left, final Plan right, final int leftTimestamp, final int rightTimestamp,
                               final List<Plan.AsOfKey> keys, final long toleranceMicros, final List<Field> fields) -> {
                final Plan l = runSubqueries(left, store, nowMicros, ctx);
                final Plan r = runSubqueries(right, store, nowMicros, ctx);
                yield l == left && r == right ? plan
                        : new Plan.AsOfJoin(l, r, leftTimestamp, rightTimestamp, keys, toleranceMicros, fields);
            }
            case Plan.JsonEach(final Plan child, final Bound array, final boolean outer, final List<Field> fields) -> {
                final Plan c = runSubqueries(child, store, nowMicros, ctx);
                final Bound a = runSubqueries(array, store, nowMicros, ctx);
                yield c == child && a == array ? plan : new Plan.JsonEach(c, a, outer, fields);
            }
            case Plan.Window(final Plan child, final List<Bound.WindowCall> calls, final List<Field> fields) -> {
                final Plan c = runSubqueries(child, store, nowMicros, ctx);
                final List<Bound.WindowCall> w = runSubqueries(calls, store, nowMicros, ctx);
                yield c == child && w == calls ? plan : new Plan.Window(c, w, fields);
            }
        };
    }

    /**
     * {@code b} with each {@code in_query} call's subquery run into its set and each {@code each_query} call's given
     * {@code ctx}; {@code b} itself when it has neither.
     */
    private static Bound runSubqueries(final Bound b, final Store store, final long nowMicros, final QueryContext ctx) {
        return switch (b) {
            case Bound.Column _ -> b;
            case Bound.Constant(final Object value, final CdbType type) -> value instanceof Bound.EachQuery(
                    final Plan rows, final List<Bound.Agg> aggs, final Bound result
            ) ? new Bound.Constant(new EachRows(new Bound.EachQuery(runSubqueries(rows, store, nowMicros, ctx),
                    runSubqueries(aggs, store, nowMicros, ctx), runSubqueries(result, store, nowMicros, ctx)), ctx),
                    type) : b;
            case Bound.Call call -> runSubqueries(call, store, nowMicros, ctx);
            case Bound.Agg(final String function, final List<Bound> args, final boolean distinct,
                           final CdbType type) -> {
                final List<Bound> ran = runSubqueries(args, store, nowMicros, ctx);
                yield ran == args ? b : new Bound.Agg(function, ran, distinct, type);
            }
            case Bound.WindowCall(final String function, final List<Bound> args, final List<Bound> partitionBy,
                                  final List<Plan.SortKey> orderBy, final CdbType type) -> {
                final List<Bound> a = runSubqueries(args, store, nowMicros, ctx);
                final List<Bound> p = runSubqueries(partitionBy, store, nowMicros, ctx);
                yield a == args && p == partitionBy ? b : new Bound.WindowCall(function, a, p, orderBy, type);
            }
        };
    }

    private static Bound runSubqueries(
            final Bound.Call call,
            final Store store,
            final long nowMicros,
            final QueryContext ctx
    ) {
        final String function = call.function();
        final List<Bound> args = call.args();
        final CdbType type = call.type();
        if ("in_query".equals(function)
                && args.getLast() instanceof Bound.Constant(final Bound.Subquery query, final CdbType valueType)) {
            // the operand may hold an IN subquery of its own
            final Bound operand = runSubqueries(args.getFirst(), store, nowMicros, ctx);
            final InSet set;
            try (final Cursor rows = open(query.plan(), store, nowMicros, ctx)) {
                set = InSet.read(rows, operand.type(), nowMicros, IN_SUBQUERY_MAX_ROWS, query.pos());
            }
            return new Bound.Call(function, List.of(operand, new Bound.Constant(set, valueType)), type);
        }
        final List<Bound> ran = runSubqueries(args, store, nowMicros, ctx);
        return ran == args ? call : new Bound.Call(function, ran, type);
    }

    /** {@code bs} with each one's subqueries run; {@code bs} itself when none had any. */
    private static <B extends Bound> List<B> runSubqueries(
            final List<B> bs,
            final Store store,
            final long nowMicros,
            final QueryContext ctx
    ) {
        List<B> out = null;
        for (int i = 0; i < bs.size(); i++) {
            @SuppressWarnings("unchecked") // runSubqueries(Bound) returns the kind of Bound it is given
            final B ran = (B) runSubqueries((Bound) bs.get(i), store, nowMicros, ctx);
            if (ran != bs.get(i) && out == null) {
                out = new ArrayList<>(bs);
            }
            if (out != null) {
                out.set(i, ran);
            }
        }
        return out == null ? bs : List.copyOf(out);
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
            final QueryContext ctx
    ) {
        final Map<Plan.Scan, boolean[]> reads = use.scans();
        return switch (plan) {
            case Plan.Scan s -> exchange(s, store, nowMicros, reads, ctx);
            case Plan.Filter f when FrameSource.isSegment(f) -> exchange(f, store, nowMicros, reads, ctx);
            case Plan.Project p when FrameSource.isSegment(p) -> exchange(p, store, nowMicros, reads, ctx);
            case Plan.Source s -> Catalog.open(s, store, ctx);
            case Plan.FileScan s -> new FileCursor(s, use.fileScans().get(s), ctx);
            case Plan.Filter f -> over(build(f.child(), store, nowMicros, use, ctx),
                    c -> stage(f, c, rows -> filter(f, rows, nowMicros)));
            case Plan.Project p -> over(build(p.child(), store, nowMicros, use, ctx),
                    c -> stage(p, c, rows -> project(p, rows, nowMicros)));
            case Plan.Aggregate a -> over(build(a.child(), store, nowMicros, use, ctx),
                    c -> overFrames(splittable(a.keys(), a.aggs()), a.child())
                            ? GroupByCursor.parallel((FramedCursor) c, a, nowMicros)
                            : new GroupByCursor(c, a, nowMicros));
            case Plan.SampleBy s -> parallel(s.child(), splittable(s.keys(), s.aggs()), store, nowMicros, use, ctx,
                    src -> SampleByCursor.parallel(src, s, nowMicros),
                    c -> new SampleByCursor(c, s, nowMicros, ctx));
            case Plan.LatestOn l -> parallel(l.child(), true, store, nowMicros, use, ctx,
                    src -> LatestOnCursor.newestFirst(src, l),
                    c -> new LatestOnCursor(c, l, ctx));
            case Plan.Distinct d -> parallel(d.child(), true, store, nowMicros, use, ctx,
                    DistinctCursor::parallel,
                    DistinctCursor::new);
            case Plan.Sort s when LateReadCursor.applies(s, reads) ->
                    LateReadCursor.open(s, store, nowMicros, reads, ctx);
            case Plan.Sort s -> parallel(s.child(), true, store, nowMicros, use, ctx,
                    src -> SortCursor.parallel(src, s.keys(), s.limit()),
                    c -> new SortCursor(c, s.keys(), s.limit(), ctx));
            case Plan.Limit l -> parallel(l.child(), true, store, nowMicros, use, ctx,
                    src -> LimitCursor.parallel(src, l.lo(), l.hi()),
                    c -> new LimitCursor(c, l.lo(), l.hi()));
            case Plan.SetOp s -> over(build(s.right(), store, nowMicros, use, ctx),
                    r -> parallel(s.left(), true, store, nowMicros, use, ctx,
                            src -> SetOpCursor.parallel(s.op(), src, r),
                            l -> new SetOpCursor(s.op(), l, r)));
            case Plan.Join j -> over(build(j.right(), store, nowMicros, use, ctx),
                    r -> over(build(j.left(), store, nowMicros, use, ctx),
                            l -> overFrames(splittable(j), j.left())
                                    ? JoinCursor.parallel((FramedCursor) l, r, j.kind(), j.on(), nowMicros, j.fields())
                                    : JoinCursor.open(l, r, j.kind(), j.on(), nowMicros, j.fields(), ctx)));
            case Plan.AsOfJoin j -> over(build(j.right(), store, nowMicros, use, ctx),
                    r -> parallel(j.left(), true, store, nowMicros, use, ctx,
                            src -> new AsOfFramesCursor(src, r, j, use.asOfOutput(j)),
                            l -> new AsOfJoinCursor(l, r, j, use.asOfOutput(j), ctx)));
            case Plan.JsonEach e -> over(build(e.child(), store, nowMicros, use, ctx),
                    c -> new JsonEachCursor(c, e, nowMicros, ctx));
            case Plan.Window w -> parallel(w.child(), Functions.splittable(w.calls()), store, nowMicros, use, ctx,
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
            case Plan.Explain(final Plan inner, final List<Field> fields) ->
                    new LinesCursor(fields, explain(inner, store, nowMicros).split("\n"));
        };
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
            final QueryContext ctx,
            final Function<FrameSource, Cursor> perFrame,
            final Function<Cursor, Cursor> serial
    ) {
        if (perFrame(splittable, child)) {
            final FrameSource source = FrameSource.of(child, store, nowMicros, use.scans(), ctx);
            try {
                return perFrame.apply(source);
            } catch (final RuntimeException | Error e) {
                try {
                    source.close();
                } catch (final RuntimeException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
                throw e;
            }
        }
        return over(build(child, store, nowMicros, use, ctx), serial);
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
            case Plan.Scan _, Plan.Source _, Plan.FileScan _, Plan.Aggregate _, Plan.SampleBy _, Plan.LatestOn _,
                 Plan.Distinct _, Plan.Sort _, Plan.Limit _, Plan.SetOp _, Plan.JsonEach _, Plan.Window _,
                 Plan.Explain _, Plan.Change _ -> false;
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
        final Plan.Change ran = runSubqueries(plan, store, nowMicros, ctx);
        ctx.check();
        return switch (ran) {
            case Plan.CreateTable c -> {
                store.create(c.def(), c.ifNotExists());
                yield 0;
            }
            case Plan.Update u -> UpdateRunner.run(u, store, nowMicros);
            case Plan.Insert i -> InsertRunner.run(i, store, nowMicros, ctx);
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
        };
    }

    /**
     * {@code change} with the IN subqueries of an {@code UPDATE}'s or {@code DELETE}'s expressions run and their scalar
     * subqueries given {@code ctx}.
     */
    private static Plan.Change runSubqueries(
            final Plan.Change change,
            final Store store,
            final long nowMicros,
            final QueryContext ctx
    ) {
        return switch (change) {
            case Plan.Update(final String table, final int[] columns, final List<Bound> values, final Bound where) ->
                    new Plan.Update(table, columns, runSubqueries(values, store, nowMicros, ctx),
                            where == null ? null : runSubqueries(where, store, nowMicros, ctx));
            case Plan.Delete(final String table, final Bound where) ->
                    where == null ? change : new Plan.Delete(table, runSubqueries(where, store, nowMicros, ctx));
            case Plan.CreateTable _, Plan.Insert _, Plan.AddColumns _, Plan.SetTtl _, Plan.SetCompression _,
                 Plan.SetJsonSchema _,
                 Plan.DropTable _,
                 Plan.Truncate _, Plan.DropPartitions _, Plan.DropColumn _, Plan.RenameColumn _, Plan.Backup _ ->
                    change;
        };
    }

    /**
     * {@code plan}'s text ({@link PlanText}) with the executor's choices as {@code -- } notes on each node's line: the
     * columns each scan reads ({@link ColumnUse}), whether each operator runs per frame on the query's pool or serially
     * on the calling thread, a sort read late ({@link LateReadCursor#applies}), a join's build side and
     * whether it finds its pairs by hash. Nothing is opened or run, a change included; every choice is made from the
     * plan alone, so {@code store} and {@code nowMicros} are not read.
     */
    public static String explain(final Plan plan, final Store store, final long nowMicros) {
        final Map<Plan, String> notes = new IdentityHashMap<>();
        noteStatement(plan, notes);
        return PlanText.of(plan, notes::get);
    }

    /** Notes a statement: a query, or the queries an {@code INSERT} reads, each with its own column use. */
    private static void noteStatement(final Plan plan, final Map<Plan, String> notes) {
        switch (plan) {
            case Plan.Explain(final Plan inner, final List<Field> _) -> noteStatement(inner, notes);
            case Plan.Insert(final String _, final int[] _, final Plan.TimeRanges _, final List<Plan> sources) -> {
                for (final Plan source : sources) {
                    noteStatement(source, notes);
                }
            }
            case Plan.Update(final String _, final int[] _, final List<Bound> values, final Bound where) -> {
                for (final Bound v : values) {
                    noteSubqueries(v, notes);
                }
                if (where != null) {
                    noteSubqueries(where, notes);
                }
            }
            case Plan.Delete(final String _, final Bound where) -> {
                if (where != null) {
                    noteSubqueries(where, notes);
                }
            }
            case Plan.Change _ -> {
                // its runner reads the table itself
            }
            case Plan.Scan _, Plan.Source _, Plan.FileScan _, Plan.Filter _, Plan.Project _, Plan.Aggregate _,
                 Plan.SampleBy _, Plan.LatestOn _, Plan.Distinct _, Plan.Sort _, Plan.Limit _, Plan.SetOp _,
                 Plan.Join _, Plan.AsOfJoin _, Plan.JsonEach _, Plan.Window _ -> {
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
            case Plan.Scan s -> notes.put(s, "reads " + names(s.fields(), reads.get(s))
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
            case Plan.Limit l -> noteOperator(l, l.child(), true, "", reads, notes);
            case Plan.SetOp s -> {
                noteOperator(s, s.left(), true, ", right read first", reads, notes);
                noteQuery(s.right(), reads, notes);
            }
            case Plan.Join j -> {
                noteOverFrames(j, j.left(), splittable(j),
                        (j.on() == null ? "" : JoinCursor.byHash(j) ? ", by hash" : ", every pair tested")
                                + ", build side right: read whole first, the left streams", reads, notes);
                noteQuery(j.right(), reads, notes);
            }
            case Plan.AsOfJoin j -> {
                notes.put(j, perFrame(true, j.left())
                        ? "parallel over frames, right read first; a serial timestamp merge when the right has"
                                + " more than 65,536 rows or no room"
                        : "serial timestamp merge");
                noteQuery(j.left(), reads, notes);
                noteQuery(j.right(), reads, notes);
            }
            case Plan.JsonEach e -> {
                notes.put(e, "serial");
                noteQuery(e.child(), reads, notes);
            }
            case Plan.Window w -> noteOperator(w, w.child(), Functions.splittable(w.calls()), "", reads, notes);
            case Plan.Explain _, Plan.Change _ -> {
                // a statement, never below a query
            }
        }
    }

    /** Notes the plans of a statement expression's IN subqueries, each a statement of its own. */
    private static void noteSubqueries(final Bound b, final Map<Plan, String> notes) {
        for (final Bound.Subquery s : Bound.Subquery.of(b)) {
            noteStatement(s.plan(), notes);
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
        while (!(below instanceof Plan.Join || below instanceof Plan.AsOfJoin)) {
            notes.put(below, "per frame on the pool");
            below = below instanceof final Plan.Filter f ? f.child() : ((Plan.Project) below).child();
        }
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
