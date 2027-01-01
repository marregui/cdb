package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.expr.InSet;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;

/** Runs the subqueries of one plan before its cursors are built; used by one thread, for one plan. */
final class Subqueries {

    private final QueryContext ctx;
    private final long nowMicros;
    // what each shared query became, so that its uses stay one node and its subqueries run once
    private final Map<Plan.Shared, Plan> shared = new IdentityHashMap<>();
    private final Store store;

    Subqueries(final Store store, final long nowMicros, final QueryContext ctx) {
        this.store = store;
        this.nowMicros = nowMicros;
        this.ctx = ctx;
    }

    /**
     * {@code plan} with the IN subquery of each of its filters run and replaced by the set of its values
     * ({@link InSet}), which every frame's compiled filter shares; {@code plan} itself when it has none. A subquery
     * runs in the query's context, and runs its own subqueries first; past {@link Executor#IN_SUBQUERY_MAX_ROWS} rows
     * it fails. A scalar subquery over a row's JSON, in any expression, is given the context ({@link EachRows}).
     */
    Plan run(final Plan plan) {
        return switch (plan) {
            case Plan.Scan _, Plan.Source _, Plan.FileScan _, Plan.Explain _, Plan.Change _ -> plan;
            case Plan.ViewScan(final String view, final Plan.Scan stored, final Plan query, final int timestamp,
                               final List<ViewInput> inputs) -> {
                final Plan q = run(query);
                yield q == query ? plan : new Plan.ViewScan(view, stored, q, timestamp, inputs);
            }
            case Plan.Filter(final Plan child, final Bound predicate) -> {
                final Plan c = run(child);
                final Bound p = run(predicate);
                yield c == child && p == predicate ? plan : new Plan.Filter(c, p);
            }
            case Plan.Project(final Plan child, final List<Bound> exprs, final List<Field> fields) -> {
                final Plan c = run(child);
                final List<Bound> e = run(exprs);
                yield c == child && e == exprs ? plan : new Plan.Project(c, e, fields);
            }
            case Plan.Aggregate(final Plan child, final List<Bound> keys, final List<Bound.Agg> aggs,
                                final List<Field> fields) -> {
                final Plan c = run(child);
                final List<Bound> k = run(keys);
                final List<Bound.Agg> a = run(aggs);
                yield c == child && k == keys && a == aggs ? plan : new Plan.Aggregate(c, k, a, fields);
            }
            case Plan.SampleBy(final Plan child, final int timestampColumn, final long count, final String unit,
                               final List<Bound> keys, final List<Bound.Agg> aggs, final List<String> fill,
                               final List<Field> fields, final long latest) -> {
                final Plan c = run(child);
                final List<Bound> k = run(keys);
                final List<Bound.Agg> a = run(aggs);
                yield c == child && k == keys && a == aggs ? plan
                        : new Plan.SampleBy(c, timestampColumn, count, unit, k, a, fill, fields, latest);
            }
            case Plan.LatestOn(final Plan child, final int timestampColumn, final int[] partitionColumns,
                               final boolean newestFirst) -> {
                final Plan c = run(child);
                yield c == child ? plan : new Plan.LatestOn(c, timestampColumn, partitionColumns, newestFirst);
            }
            case Plan.Distinct(final Plan child) -> {
                final Plan c = run(child);
                yield c == child ? plan : new Plan.Distinct(c);
            }
            case Plan.Sort(final Plan child, final List<Plan.SortKey> keys, final long limit) -> {
                final Plan c = run(child);
                yield c == child ? plan : new Plan.Sort(c, keys, limit);
            }
            case Plan.Limit(final Plan child, final long lo, final long hi) -> {
                final Plan c = run(child);
                yield c == child ? plan : new Plan.Limit(c, lo, hi);
            }
            case Plan.SetOp(final String op, final Plan left, final Plan right) -> {
                final Plan l = run(left);
                final Plan r = run(right);
                yield l == left && r == right ? plan : new Plan.SetOp(op, l, r);
            }
            case Plan.Join(final Plan left, final Plan right, final String kind, final Bound on,
                           final int rightTimestamp, final List<Field> fields) -> {
                final Plan l = run(left);
                final Plan r = run(right);
                final Bound o = on == null ? null : run(on);
                yield l == left && r == right && o == on ? plan : new Plan.Join(l, r, kind, o, rightTimestamp, fields);
            }
            case Plan.AsOfJoin(final Plan left, final Plan right, final int leftTimestamp, final int rightTimestamp,
                               final List<Plan.AsOfKey> keys, final long toleranceMicros, final List<Field> fields) -> {
                final Plan l = run(left);
                final Plan r = run(right);
                yield l == left && r == right ? plan
                        : new Plan.AsOfJoin(l, r, leftTimestamp, rightTimestamp, keys, toleranceMicros, fields);
            }
            case Plan.JsonEach(final Plan child, final Bound array, final boolean outer, final List<Field> fields) -> {
                final Plan c = run(child);
                final Bound a = run(array);
                yield c == child && a == array ? plan : new Plan.JsonEach(c, a, outer, fields);
            }
            case final Plan.Shared use -> {
                final Plan seen = shared.get(use);
                if (seen != null) {
                    yield seen;
                }
                final Plan c = run(use.child());
                final Plan ran = c == use.child() ? use : new Plan.Shared(use.name(), c);
                shared.put(use, ran);
                yield ran;
            }
            case Plan.Window(final Plan child, final List<Bound.WindowCall> calls, final List<Field> fields) -> {
                final Plan c = run(child);
                final List<Bound.WindowCall> w = run(calls);
                yield c == child && w == calls ? plan : new Plan.Window(c, w, fields);
            }
        };
    }

    /**
     * {@code b} with each {@code in_query} call's subquery run into its set and each {@code each_query} call's given
     * {@code ctx}; {@code b} itself when it has neither.
     */
    private Bound run(final Bound b) {
        return switch (b) {
            case Bound.Column _ -> b;
            case Bound.Constant(final Object value, final CdbType type) -> value instanceof Bound.EachQuery(
                    final Plan rows, final List<Bound.Agg> aggs, final Bound result
            ) ? new Bound.Constant(new EachRows(new Bound.EachQuery(run(rows),
                    run(aggs), run(result)), ctx),
                    type) : b;
            case Bound.Call call -> run(call);
            case Bound.Agg(final String function, final List<Bound> args, final boolean distinct,
                           final CdbType type) -> {
                final List<Bound> ran = run(args);
                yield ran == args ? b : new Bound.Agg(function, ran, distinct, type);
            }
            case Bound.WindowCall(final String function, final List<Bound> args, final List<Bound> partitionBy,
                                  final List<Plan.SortKey> orderBy, final CdbType type) -> {
                final List<Bound> a = run(args);
                final List<Bound> p = run(partitionBy);
                yield a == args && p == partitionBy ? b : new Bound.WindowCall(function, a, p, orderBy, type);
            }
        };
    }

    private Bound run(final Bound.Call call) {
        final String function = call.function();
        final List<Bound> args = call.args();
        final CdbType type = call.type();
        if ("in_query".equals(function)
                && args.getLast() instanceof Bound.Constant(final Bound.Subquery query, final CdbType valueType)) {
            // the operand may hold an IN subquery of its own
            final Bound operand = run(args.getFirst());
            final InSet set;
            try (final Cursor rows = Executor.open(query.plan(), store, nowMicros, ctx)) {
                set = InSet.read(rows, operand.type(), nowMicros, Executor.IN_SUBQUERY_MAX_ROWS, query.pos());
            }
            return new Bound.Call(function, List.of(operand, new Bound.Constant(set, valueType)), type);
        }
        final List<Bound> ran = run(args);
        return ran == args ? call : new Bound.Call(function, ran, type);
    }

    /** {@code bs} with each one's subqueries run; {@code bs} itself when none had any. */
    private <B extends Bound> List<B> run(final List<B> bs) {
        List<B> out = null;
        for (int i = 0; i < bs.size(); i++) {
            @SuppressWarnings("unchecked") // run(Bound) returns the kind of Bound it is given
            final B ran = (B) run((Bound) bs.get(i));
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
     * {@code change} with the IN subqueries of an {@code UPDATE}'s or {@code DELETE}'s expressions run and their scalar
     * subqueries given {@code ctx}.
     */
    Plan.Change run(final Plan.Change change) {
        return switch (change) {
            case Plan.Update(final String table, final int[] columns, final List<Bound> values, final Bound where) ->
                    new Plan.Update(table, columns, run(values),
                            where == null ? null : run(where));
            case Plan.Delete(final String table, final Bound where) ->
                    where == null ? change : new Plan.Delete(table, run(where));
            case Plan.CreateTable _, Plan.Insert _, Plan.AddColumns _, Plan.SetTtl _, Plan.SetCompression _,
                 Plan.SetJsonSchema _,
                 Plan.DropTable _,
                 Plan.Truncate _, Plan.DropPartitions _, Plan.DropColumn _, Plan.RenameColumn _, Plan.Backup _,
                 Plan.CreateView _, Plan.DropView _, Plan.SetRefresh _, Plan.RefreshView _ ->
                    change;
        };
    }
}
