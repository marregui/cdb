package dev.marregui.cdb.internal.exec;

import java.util.List;
import java.util.function.UnaryOperator;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;

/// Test helper: the conditions of a query's joins under other names, and spelled out so that a NULL or ends in the
/// wrong order are decided by terms of their own: what a join by key must answer, whatever `=` and `between` make of
/// them when every pair is tested.
final class JoinTerms {

    private JoinTerms() {
    }

    /// `plan` with each `=` of its joins' conditions a `not_distinct_from`.
    static Plan nullMatching(final Plan plan) {
        return map(plan, JoinTerms::nullMatching, UnaryOperator.identity());
    }

    /// `plan` with the conditions of its joins and filters spelled out. A join on one equality stays as it is: it finds
    /// its pairs by hash, has a rule for NULL of its own, and would take minutes to test every pair.
    static Plan spelledOut(final Plan plan) {
        return map(plan, on -> isEquality(on) ? on : spelledOut(on), JoinTerms::spelledOut);
    }

    /// `condition` with each `=` a `not_distinct_from`.
    static Bound nullMatching(final Bound condition) {
        if (!(condition instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _))) {
            return condition;
        }
        return switch (function) {
            case "and", "or" -> call(function, args.stream().map(JoinTerms::nullMatching).toList());
            case "=" -> call("not_distinct_from", args);
            default -> condition;
        };
    }

    /// `condition` over the same rows, its equalities false for a NULL or true for two by their name, and its
    /// `between`s as two comparisons.
    static Bound spelledOut(final Bound condition) {
        if (!(condition instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _))) {
            return condition;
        }
        return switch (function) {
            case "and", "or" -> call(function, args.stream().map(JoinTerms::spelledOut).toList());
            case "=" -> equal(args);
            case "not_distinct_from" -> call("or", List.of(equal(args), call("and",
                    List.of(call("is_null", args.subList(0, 1)), call("is_null", args.subList(1, 2))))));
            case "between" -> within(args.get(0), args.get(1), args.get(2));
            case "between_symmetric" -> call("or", List.of(within(args.get(0), args.get(1), args.get(2)),
                    within(args.get(0), args.get(2), args.get(1))));
            default -> condition;
        };
    }

    private static boolean isEquality(final Bound condition) {
        return condition instanceof Bound.Call(final String function, final List<Bound> _, final CdbType _)
                && ("=".equals(function) || "not_distinct_from".equals(function));
    }

    private static Bound equal(final List<Bound> args) {
        return Bound.and(List.of(call("=", args), call("is_not_null", args.subList(0, 1)),
                call("is_not_null", args.subList(1, 2))));
    }

    private static Bound within(final Bound value, final Bound low, final Bound high) {
        return Bound.and(List.of(call(">=", List.of(value, low)), call("<=", List.of(value, high)),
                call("is_not_null", List.of(value))));
    }

    private static Bound call(final String function, final List<Bound> args) {
        return new Bound.Call(function, args, CdbType.BOOLEAN);
    }

    private static Plan map(final Plan plan, final UnaryOperator<Bound> on, final UnaryOperator<Bound> where) {
        return switch (plan) {
            case Plan.Scan _ -> plan;
            case Plan.Join(final Plan left, final Plan right, final String kind, final Bound condition,
                    final int rightTimestamp, final var fields) -> new Plan.Join(map(left, on, where),
                            map(right, on, where), kind, condition == null ? null : on.apply(condition),
                            rightTimestamp, fields);
            case Plan.Filter f -> new Plan.Filter(map(f.child(), on, where), where.apply(f.predicate()));
            case Plan.Project p -> new Plan.Project(map(p.child(), on, where), p.exprs(), p.fields());
            case Plan.Aggregate a -> new Plan.Aggregate(map(a.child(), on, where), a.keys(), a.aggs(), a.fields());
            case Plan.Sort s -> new Plan.Sort(map(s.child(), on, where), s.keys(), s.limit());
            case Plan.Limit l -> new Plan.Limit(map(l.child(), on, where), l.lo(), l.hi());
            default -> throw new IllegalArgumentException("no plan of joined tables [plan=" + plan + ']');
        };
    }
}
