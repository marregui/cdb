package dev.marregui.cdb.internal.planner;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;

/**
 * Finds the queries of a WITH that one plan holds more than once, by identity, and puts each under a
 * {@link Plan.Shared}. A query stays as it is when it only scans, filters and projects, as reading a table again costs
 * no more than keeping its rows, and when it holds a generator ({@code rnd_double()}, {@code timestamp_sequence}): rows
 * that found no room are computed again, which must give the same ones. The plans of IN subqueries are not looked into:
 * each is a query of its own, whose binder shares within it.
 */
final class Sharing {

    // the plan of each query of a WITH, and its name
    private final Map<Plan, String> names;
    // what each query used more than once became
    private final Map<Plan, Plan> rewritten = new IdentityHashMap<>();
    // how many nodes read each query, one inside another query counted once however often that one is read
    private final Map<Plan, Integer> uses = new IdentityHashMap<>();

    /** {@code names} is keyed by identity and stays the caller's. */
    Sharing(final Map<Plan, String> names) {
        this.names = names;
    }

    /** {@code root} with its shared queries; {@code root} itself when it has none. */
    Plan of(final Plan root) {
        count(root);
        return uses.values().stream().anyMatch(n -> n > 1) ? rewrite(root) : root;
    }

    private Plan count(final Plan plan) {
        if (!names.containsKey(plan) || uses.merge(plan, 1, Integer::sum) == 1) {
            children(plan, this::count);
        }
        return plan;
    }

    private Plan rewrite(final Plan plan) {
        if (uses.getOrDefault(plan, 0) < 2) {
            return children(plan, this::rewrite);
        }
        Plan out = rewritten.get(plan);
        if (out == null) {
            final Plan inner = children(plan, this::rewrite);
            out = isWorth(plan) && repeats(plan) ? new Plan.Shared(names.get(plan), inner) : inner;
            rewritten.put(plan, out);
        }
        return out;
    }

    /** {@code plan} with {@code to} of each child; {@code plan} itself when every child stays the same. */
    private static Plan children(final Plan plan, final UnaryOperator<Plan> to) {
        return switch (plan) {
            case Plan.Scan _, Plan.Source _, Plan.FileScan _, Plan.Explain _, Plan.Change _ -> plan;
            case final Plan.ViewScan v -> {
                final Plan q = to.apply(v.query());
                yield q == v.query() ? v : new Plan.ViewScan(v.view(), v.stored(), q, v.timestamp(), v.inputs());
            }
            case final Plan.Filter f -> {
                final Plan c = to.apply(f.child());
                yield c == f.child() ? f : new Plan.Filter(c, f.predicate());
            }
            case final Plan.Project p -> {
                final Plan c = to.apply(p.child());
                yield c == p.child() ? p : new Plan.Project(c, p.exprs(), p.fields());
            }
            case final Plan.Aggregate a -> {
                final Plan c = to.apply(a.child());
                yield c == a.child() ? a : new Plan.Aggregate(c, a.keys(), a.aggs(), a.fields());
            }
            case final Plan.SampleBy s -> {
                final Plan c = to.apply(s.child());
                yield c == s.child() ? s : new Plan.SampleBy(c, s.timestampColumn(), s.count(), s.unit(), s.keys(),
                        s.aggs(), s.fill(), s.fields());
            }
            case final Plan.LatestOn l -> {
                final Plan c = to.apply(l.child());
                yield c == l.child() ? l
                        : new Plan.LatestOn(c, l.timestampColumn(), l.partitionColumns(), l.newestFirst());
            }
            case final Plan.Distinct d -> {
                final Plan c = to.apply(d.child());
                yield c == d.child() ? d : new Plan.Distinct(c);
            }
            case final Plan.Sort s -> {
                final Plan c = to.apply(s.child());
                yield c == s.child() ? s : new Plan.Sort(c, s.keys(), s.limit());
            }
            case final Plan.Limit l -> {
                final Plan c = to.apply(l.child());
                yield c == l.child() ? l : new Plan.Limit(c, l.lo(), l.hi());
            }
            case final Plan.SetOp s -> {
                final Plan l = to.apply(s.left());
                final Plan r = to.apply(s.right());
                yield l == s.left() && r == s.right() ? s : new Plan.SetOp(s.op(), l, r);
            }
            case final Plan.Join j -> {
                final Plan l = to.apply(j.left());
                final Plan r = to.apply(j.right());
                yield l == j.left() && r == j.right() ? j : new Plan.Join(l, r, j.kind(), j.on(), j.fields());
            }
            case final Plan.AsOfJoin j -> {
                final Plan l = to.apply(j.left());
                final Plan r = to.apply(j.right());
                yield l == j.left() && r == j.right() ? j : new Plan.AsOfJoin(l, r, j.leftTimestamp(),
                        j.rightTimestamp(), j.keys(), j.toleranceMicros(), j.fields());
            }
            case final Plan.JsonEach e -> {
                final Plan c = to.apply(e.child());
                yield c == e.child() ? e : new Plan.JsonEach(c, e.array(), e.outer(), e.fields());
            }
            case final Plan.Shared s -> {
                final Plan c = to.apply(s.child());
                yield c == s.child() ? s : new Plan.Shared(s.name(), c);
            }
            case final Plan.Window w -> {
                final Plan c = to.apply(w.child());
                yield c == w.child() ? w : new Plan.Window(c, w.calls(), w.fields());
            }
        };
    }

    /** True when running {@code plan} costs more than a scan of what it reads. */
    private static boolean isWorth(final Plan plan) {
        return switch (plan) {
            case Plan.Scan _, Plan.Source _, Plan.Explain _, Plan.Change _ -> false;
            case Plan.Filter f -> isWorth(f.child());
            case Plan.Project p -> isWorth(p.child());
            case Plan.ViewScan v -> isWorth(v.query());
            // a UNION ALL passes its sides' rows on
            case Plan.SetOp s when "union all".equals(s.op()) -> isWorth(s.left()) || isWorth(s.right());
            case Plan.FileScan _, Plan.Aggregate _, Plan.SampleBy _, Plan.LatestOn _, Plan.Distinct _, Plan.Sort _,
                 Plan.Limit _, Plan.SetOp _, Plan.Join _, Plan.AsOfJoin _, Plan.JsonEach _, Plan.Shared _,
                 Plan.Window _ -> true;
        };
    }

    /** True when {@code plan} gives the same rows each time it runs over the same tables. */
    private static boolean repeats(final Plan plan) {
        return switch (plan) {
            case Plan.Scan _, Plan.Source _, Plan.FileScan _ -> true;
            case Plan.ViewScan v -> repeats(v.query());
            case Plan.Filter f -> repeats(f.predicate()) && repeats(f.child());
            case Plan.Project p -> repeats(p.exprs()) && repeats(p.child());
            case Plan.Aggregate a -> repeats(a.keys()) && repeats(a.aggs()) && repeats(a.child());
            case Plan.SampleBy s -> repeats(s.keys()) && repeats(s.aggs()) && repeats(s.child());
            case Plan.LatestOn l -> repeats(l.child());
            case Plan.Distinct d -> repeats(d.child());
            case Plan.Sort s -> repeats(s.child());
            case Plan.Limit l -> repeats(l.child());
            case Plan.SetOp s -> repeats(s.left()) && repeats(s.right());
            case Plan.Join j -> (j.on() == null || repeats(j.on())) && repeats(j.left()) && repeats(j.right());
            case Plan.AsOfJoin j -> repeats(j.left()) && repeats(j.right());
            case Plan.JsonEach e -> repeats(e.array()) && repeats(e.child());
            case Plan.Shared s -> repeats(s.child());
            case Plan.Window w -> repeats(w.calls()) && repeats(w.child());
            case Plan.Explain _, Plan.Change _ -> false;
        };
    }

    private static boolean repeats(final List<? extends Bound> bounds) {
        for (final Bound b : bounds) {
            if (!repeats(b)) {
                return false;
            }
        }
        return true;
    }

    private static boolean repeats(final Bound b) {
        return Functions.splittable(b) && queriesRepeat(b);
    }

    /** True when each subquery {@code b} holds gives the same answer each time. */
    private static boolean queriesRepeat(final Bound b) {
        return switch (b) {
            case Bound.Column _ -> true;
            case Bound.Constant(final Bound.Subquery s, final CdbType _) -> repeats(s.plan());
            case Bound.Constant(final Bound.EachQuery q, final CdbType _) ->
                    repeats(q.rows()) && repeats(q.aggs()) && repeats(q.value());
            case Bound.Constant _ -> true;
            case Bound.Call c -> queriesRepeat(c.args());
            case Bound.Agg a -> queriesRepeat(a.args());
            case Bound.WindowCall w -> queriesRepeat(w.args()) && queriesRepeat(w.partitionBy());
        };
    }

    private static boolean queriesRepeat(final List<Bound> bounds) {
        for (final Bound b : bounds) {
            if (!queriesRepeat(b)) {
                return false;
            }
        }
        return true;
    }
}
