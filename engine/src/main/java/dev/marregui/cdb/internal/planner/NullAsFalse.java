package dev.marregui.cdb.internal.planner;

import java.util.List;
import java.util.Set;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.plan.Bound;

/**
 * The rule of the releases in which a BOOLEAN was never NULL, for the query of a view one of them made: false stands
 * wherever a BOOLEAN would be NULL, from the place it arises on, so a row computed now is the one that release stored.
 * {@link Binder} and {@link Rel} pass each expression through the static methods as they plan it, and these change it
 * only while {@link #RULE} has a value. {@link ViewPlanner} gives it one to plan the query of such a view, and when a
 * new view is made, to learn whether the rule would change its query. An instance belongs to one planning thread.
 */
final class NullAsFalse {

    static final ScopedValue<NullAsFalse> RULE = ScopedValue.newInstance();
    // and, or and not give NULL only for a BOOLEAN that is NULL, which the rule has replaced; the others never do
    private static final Set<String> NEVER_NULL = Set.of("and", "or", "not", "in", "not_in", "in_query", "between",
            "is_null", "is_not_null", "like", "ilike");

    private boolean applied;

    /** {@code b}, an expression over an input without NULL in a BOOLEAN; a constant stays, for a cast to read. */
    static Bound computed(final Bound b) {
        return RULE.isBound() && b instanceof Bound.Call && mayBeNull(b) ? RULE.get().replaced(b) : b;
    }

    /** {@code b}, or false when it is the constant NULL of type BOOLEAN: a value from here on. */
    static Bound constant(final Bound b) {
        return RULE.isBound() && b instanceof Bound.Constant && mayBeNull(b) ? RULE.get().replaced(b) : b;
    }

    /** {@code b}, a column of an input that may hold NULL in it. */
    static Bound column(final Bound b) {
        return RULE.isBound() && b.type() == CdbType.BOOLEAN ? RULE.get().replaced(b) : b;
    }

    /** True when the rule changed an expression: without it the query can answer otherwise. */
    boolean applied() {
        return applied;
    }

    // condition and value in turn, then the value of ELSE, without which a row that meets no condition is NULL
    private static boolean caseMayBeNull(final List<Bound> args) {
        boolean may = args.size() % 2 == 0 || mayBeNull(args.getLast());
        for (int i = 1; i < args.size(); i += 2) {
            may |= mayBeNull(args.get(i));
        }
        return may;
    }

    private static boolean mayBeNull(final Bound b) {
        if (b.type() != CdbType.BOOLEAN) {
            return false;
        }
        return switch (b) {
            case Bound.Constant(final Object value, final CdbType _) -> value == null;
            case Bound.Call(final String function, final List<Bound> args, final CdbType _) -> switch (function) {
                case "coalesce" -> args.stream().allMatch(NullAsFalse::mayBeNull);
                case "case" -> caseMayBeNull(args);
                default -> !Signatures.isComparison(function) && !NEVER_NULL.contains(function);
            };
            case Bound.Column _, Bound.Agg _, Bound.WindowCall _ -> false;
        };
    }

    private Bound replaced(final Bound b) {
        applied = true;
        final Bound no = new Bound.Constant(false, CdbType.BOOLEAN);
        return b instanceof Bound.Constant ? no : new Bound.Call("coalesce", List.of(b, no), CdbType.BOOLEAN);
    }
}
