package dev.marregui.cdb.internal.planner;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.plan.Bound;

/**
 * The rule of the releases up to 1.16, for the query of a view one of them made, so a row computed now is the one that
 * release stored. A BOOLEAN was never NULL then: false stands wherever one would be, from the place it arises on. A
 * comparison took NULL as equal to NULL and different from any value, BETWEEN took its bounds either way round, LIKE
 * matched nothing by an empty pattern, {@code ||} left a NULL out, the length of NULL was -1, a LONG came round past
 * its range and so did a time, a cast to one dropped the fraction, {@code round} took a tie up, and NULL sorted before
 * every value, a DOUBLE's after. The rule writes each such expression in the terms of today, and leaves the plain one
 * where no operand can be NULL, so the engine has one meaning for each operator.
 *
 * <p>{@link Binder} and {@link Rel} pass each expression through the static methods as they plan it, and these change
 * it only while {@link #RULE} has a value. {@link ViewPlanner} gives it one to plan the query of such a view, and when
 * a new view is made, to learn whether the rule would change its query. An instance belongs to one planning thread.
 */
final class NullAsFalse {

    static final ScopedValue<NullAsFalse> RULE = ScopedValue.newInstance();
    private static final Bound EMPTY = new Bound.Constant("", CdbType.VARCHAR);
    // and, or and not give NULL only for a BOOLEAN that is NULL, which the rule has replaced; is_null and the two of
    // DISTINCT FROM never do; the others the rule has left only where no operand can be NULL. in_query stays as it is,
    // as no view can have a subquery in an IN
    private static final Set<String> NEVER_NULL = Set.of("and", "or", "not", "in", "not_in", "in_query", "between",
            "between_symmetric", "distinct_from", "is_null", "is_not_null", "like", "ilike", "not_distinct_from");
    private static final Bound NO = new Bound.Constant(false, CdbType.BOOLEAN);

    private boolean applied;
    // by identity: each expression whose one change is the false for its NULL, and what it was
    private final Map<Bound, Bound> falseForNull = new IdentityHashMap<>();
    // by identity: two relations can have equal columns of which one holds NULL
    private final Set<Bound> present = Collections.newSetFromMap(new IdentityHashMap<>());

    /** {@code b}, a column of an input that may hold NULL in it. */
    static Bound column(final Bound b) {
        return RULE.isBound() && b.type() == CdbType.BOOLEAN ? RULE.get().replaced(b) : b;
    }

    /** {@code b}, an expression over an input without NULL in a BOOLEAN; a constant stays, for a cast to read. */
    static Bound computed(final Bound b) {
        if (!RULE.isBound() || !(b instanceof final Bound.Call call)) {
            return b;
        }
        final NullAsFalse rule = RULE.get();
        final Bound written = rule.written(call);
        if (isOrFalse(written) && ((Bound.Call) written).args().getFirst() == b) {
            rule.falseForNull.put(written, b);
        } else {
            rule.applied |= written != b;
        }
        return written.type() == CdbType.BOOLEAN && rule.mayBeNull(written) ? rule.replaced(written) : written;
    }

    /**
     * {@code b}, the condition of a WHERE, a HAVING or an ON on its way into a plan. A NULL drops a row there as false
     * does, so the false this rule put for NULL goes: a comparison stays one that can prune a scan, and one with no
     * other change is no difference between this rule and today's.
     */
    static Bound condition(final Bound b) {
        return RULE.isBound() ? RULE.get().bare(b) : b;
    }

    /** {@code b}, or false when it is the constant NULL of type BOOLEAN: a value from here on. */
    static Bound constant(final Bound b) {
        return RULE.isBound() && b instanceof Bound.Constant(final Object value, final CdbType type)
                && type == CdbType.BOOLEAN && value == null ? RULE.get().replaced(b) : b;
    }

    /** True when this rule is in use and {@code b}, which it has written, is never NULL. */
    static boolean isPresent(final Bound b) {
        return RULE.isBound() && !RULE.get().mayBeNull(b);
    }

    /**
     * True when this rule is in use and the sort key {@code b}, null for one of which nothing is known, puts its NULLs
     * where the earlier releases did: the largest value of a DOUBLE and the smallest of any other type.
     */
    static boolean sortsNull(final Bound b) {
        if (!RULE.isBound()) {
            return false;
        }
        final NullAsFalse rule = RULE.get();
        rule.applied |= b == null || rule.mayBeNull(b);
        return true;
    }

    /**
     * True when this rule is in use, for a caller whose own way of reading a query has changed: it then reads it as
     * it did, which is a difference from today's rule.
     */
    static boolean keeps() {
        if (RULE.isBound()) {
            RULE.get().applied = true;
        }
        return RULE.isBound();
    }

    /** {@code b}, a column that holds no NULL: an expression over this very object can stay plain. */
    static Bound present(final Bound b) {
        if (RULE.isBound()) {
            RULE.get().present.add(b);
        }
        return b;
    }

    /** True when a value of a row is in {@code b}. */
    static boolean readsColumn(final Bound b) {
        return b instanceof Bound.Column || b instanceof final Bound.Call call
                && call.args().stream().anyMatch(NullAsFalse::readsColumn);
    }

    /** {@code b}, a DOUBLE constant without its fraction: so the default of {@code lag} became a LONG. */
    static Bound whole(final Bound b) {
        return b instanceof Bound.Constant(final Double value, final CdbType type)
                ? new Bound.Constant(value < 0 ? Math.ceil(value) : Math.floor(value), type) : b;
    }

    /** True when the rule changed an expression: without it the query can answer otherwise. */
    boolean applied() {
        return applied || !falseForNull.isEmpty();
    }

    private static Bound.Call bool(final String function, final Bound... args) {
        return new Bound.Call(function, List.of(args), CdbType.BOOLEAN);
    }

    // a text is read as a BOOLEAN, a LONG or a DOUBLE, and a DOUBLE made a LONG or a time, as they were
    private static Bound cast(final Bound.Call call) {
        final CdbType from = call.args().getFirst().type();
        final boolean text = from != null && from.isText();
        final boolean changed = switch (call.type()) {
            case LONG -> text || from == CdbType.DOUBLE;
            case TIMESTAMP, TIMESTAMP_NS -> from == CdbType.DOUBLE;
            case BOOLEAN, DOUBLE -> text;
            case LONG_ARRAY -> from == CdbType.DOUBLE_ARRAY;
            default -> false;
        };
        return changed ? renamed(call, "truncating_cast") : call;
    }

    private static boolean isOrFalse(final Bound b) {
        return b instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _)
                && "coalesce".equals(function) && args.size() == 2 && NO.equals(args.getLast());
    }

    private static Bound orFalse(final Bound b) {
        return bool("coalesce", b, NO);
    }

    private static boolean ordered(final Bound low, final Bound high) {
        if (!(low instanceof Bound.Constant(final Object l, final CdbType lowType))
                || !(high instanceof Bound.Constant(final Object h, final CdbType highType)) || lowType != highType) {
            return false;
        }
        return l instanceof final Long a && h instanceof final Long b && a != Long.MIN_VALUE && a <= b
                || l instanceof final Double c && h instanceof final Double d && c <= d;
    }

    private static Bound renamed(final Bound.Call call, final String function) {
        return new Bound.Call(function, call.args(), call.type());
    }

    // a sum of LONGs, of their arrays or of times comes round past the range; one of DOUBLEs is as it was
    private static Bound wrapping(final Bound.Call call, final String function) {
        return call.type() == CdbType.LONG || call.type() == CdbType.LONG_ARRAY || call.type().isTimestamp()
                ? renamed(call, function) : call;
    }

    private Bound bare(final Bound b) {
        if (isOrFalse(b)) {
            falseForNull.remove(b);
            return bare(((Bound.Call) b).args().getFirst());
        }
        return b instanceof Bound.Call(final String function, final List<Bound> args, final CdbType type)
                && ("and".equals(function) || "or".equals(function))
                        ? new Bound.Call(function, args.stream().map(this::bare).toList(), type) : b;
    }

    private Bound between(final Bound.Call call) {
        final boolean ordered = ordered(call.args().get(1), call.args().get(2));
        final Bound either = ordered ? call : renamed(call, "between_symmetric");
        return call.args().stream().anyMatch(this::mayBeNull) ? orFalse(either) : either;
    }

    // condition and value in turn, then the value of ELSE, without which a row that meets no condition is NULL
    private boolean caseMayBeNull(final List<Bound> args) {
        boolean may = args.size() % 2 == 0 || mayBeNull(args.getLast());
        for (int i = 1; i < args.size(); i += 2) {
            may |= mayBeNull(args.get(i));
        }
        return may;
    }

    // one NULL is no answer for an order; for <= and >= two are
    private Bound comparison(final Bound.Call call) {
        final Bound a = call.args().getFirst();
        final Bound b = call.args().getLast();
        final boolean first = mayBeNull(a);
        final boolean second = mayBeNull(b);
        if (!first && !second) {
            return call;
        }
        final boolean both = first && second;
        return switch (call.function()) {
            case "=" -> both ? renamed(call, "not_distinct_from") : orFalse(call);
            case "!=" -> renamed(call, "distinct_from");
            case "<=", ">=" -> both ? bool("or", orFalse(call), bool("and", bool("is_null", a), bool("is_null", b)))
                    : orFalse(call);
            default -> orFalse(call);
        };
    }

    // the whole list in one test, whose values are compared as one type, then NULL among a list that holds one
    private Bound in(final Bound.Call call) {
        final Bound subject = call.args().getFirst();
        final List<Bound> nullable = call.args().stream().skip(1L).filter(this::mayBeNull).toList();
        final boolean may = mayBeNull(subject);
        if (!may && nullable.isEmpty()) {
            return call;
        }
        final Bound held = orFalse("in".equals(call.function()) ? call
                : bool("in", call.args().toArray(Bound[]::new)));
        Bound listed = null;
        for (final Bound value : may ? nullable : List.<Bound>of()) {
            final Bound one = bool("is_null", value);
            listed = listed == null ? one : bool("or", listed, one);
        }
        final Bound in = listed == null ? held : bool("or", held, bool("and", bool("is_null", subject), listed));
        return "in".equals(call.function()) ? in : bool("not", in);
    }

    private Bound like(final Bound.Call call) {
        final Bound pattern = call.args().getLast();
        if (pattern instanceof Bound.Constant(final Object text, final CdbType _)) {
            return "".equals(text) ? NO : call.args().stream().anyMatch(this::mayBeNull) ? orFalse(call) : call;
        }
        return bool("and", orFalse(call), bool("distinct_from", pattern, EMPTY));
    }

    private boolean mayBeNull(final Bound b) {
        final boolean other = b.type() != CdbType.BOOLEAN;
        return switch (b) {
            // the smallest LONG is the NULL of one
            case Bound.Constant(final Object value, final CdbType _) ->
                    value == null || value instanceof final Long l && l == Long.MIN_VALUE;
            case Bound.Call(final String function, final List<Bound> args, final CdbType _) -> switch (function) {
                case "coalesce" -> args.stream().allMatch(this::mayBeNull);
                case "case" -> caseMayBeNull(args);
                case "now" -> false;
                case "timestamp_floor", "date_trunc" -> args.stream().anyMatch(this::mayBeNull);
                default -> other || !Signatures.isComparison(function) && !NEVER_NULL.contains(function);
            };
            case Bound.Column _ -> other && !present.contains(b);
            case Bound.Agg _, Bound.WindowCall _ -> other;
        };
    }

    private Bound replaced(final Bound b) {
        if (b instanceof Bound.Constant) {
            applied = true;
            return NO;
        }
        final Bound written = orFalse(b);
        falseForNull.put(written, b);
        return written;
    }

    // call in the terms of today; the same object where it means what it did
    private Bound written(final Bound.Call call) {
        return switch (call.function()) {
            case "=", "!=", "<", "<=", ">", ">=" -> comparison(call);
            case "in", "not_in" -> in(call);
            case "between" -> between(call);
            case "like", "ilike" -> like(call);
            case "||" -> call.args().stream().anyMatch(this::mayBeNull) ? renamed(call, "concat") : call;
            case "length" -> mayBeNull(call.args().getFirst())
                    ? new Bound.Call("coalesce", List.of(call, new Bound.Constant(-1L, CdbType.LONG)), CdbType.LONG)
                    : call;
            case "+" -> wrapping(call, "wrapping_add");
            case "-" -> wrapping(call, "wrapping_sub");
            case "*" -> wrapping(call, "wrapping_mul");
            case "neg" -> wrapping(call, "wrapping_neg");
            case "array_sum", "array_cum_sum", "dot_product" -> wrapping(call, "wrapping_" + call.function());
            // one of constants that has a value stays as it is, for a scan to be pruned by
            case "dateadd" -> readsColumn(call) || Functions.failsAlone(call)
                    ? renamed(call, "wrapping_dateadd") : call;
            case "cast", "timestamp" -> cast(call);
            case "round" -> call.args().size() == 1 ? renamed(call, "round_half_up") : call;
            default -> call;
        };
    }
}
