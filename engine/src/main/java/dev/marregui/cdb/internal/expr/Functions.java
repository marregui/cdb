package dev.marregui.cdb.internal.expr;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The scalar functions and operators compiled for the operators; each produces the type its {@code Bound} carries,
 * which {@link dev.marregui.cdb.internal.expr.Signatures} decided. NULL in gives NULL out unless the function says
 * otherwise ({@code coalesce}, {@code is_null}, {@code distinct_from}, {@code not_distinct_from}, and {@code concat},
 * which reads NULL as empty). Conditions are PostgreSQL's, three-valued: false decides {@code and} and true
 * {@code or}, whatever the other operand is; a bound the value is beyond decides {@code between}, and a value found
 * {@code in} ({@link Comparison}, {@link InSet}).
 * Arguments of any type are accepted and converted as {@code CAST} would; a function evaluates a whole page into a
 * vector it reuses on every call.
 */
public final class Functions {

    // Operators and syntax compiled by the switch whose evaluation is safe for any row.
    private static final Set<String> CANNOT_FAIL = Set.of("neg", "+", "-", "*", "/", "%", "and", "or", "not",
            "is_null", "is_not_null", "case", "cast", "timestamp");
    // of these, a LONG or a timestamp out of its range is an error
    private static final Set<String> RANGED = Set.of("+", "-", "*", "dateadd");

    private Functions() {
    }

    /** {@code expr} compiled; {@code nowMicros} is {@code now()} for the statement. */
    public static VectorFn compile(final Bound expr, final long nowMicros) {
        return switch (expr) {
            case Bound.Column c -> page -> page.columns[c.index()];
            case Bound.Constant k -> constant(k);
            case Bound.Call c -> call(c, nowMicros);
            case Bound.Agg a -> throw new CdbException("cannot compile an aggregate as a scalar [function="
                    + a.function() + "]", -1);
            case Bound.WindowCall w -> throw new CdbException("cannot compile a window call as a scalar [function="
                    + w.function() + "]", -1);
        };
    }

    /**
     * True when {@code expr}'s value at a row depends only on that row and the statement ({@code now()} is the
     * statement's), so the rows may be computed in any split and order with the same result. Every scalar function
     * {@link #compile} knows is, but {@code rnd_symbol}, {@code rnd_double}, {@code rnd_uuid4} and
     * {@code timestamp_sequence}; an aggregate or a window call reads other rows. A function that reads other rows, or
     * is not deterministic (a random value, a row number, state kept across pages), returns false here.
     */
    public static boolean rowLocal(final Bound expr) {
        return switch (expr) {
            case Bound.Column _, Bound.Constant _ -> true;
            case Bound.Call c -> rowLocal(c.function()) && rowLocal(c.args());
            case Bound.Agg _, Bound.WindowCall _ -> false;
        };
    }

    /**
     * True when an operator may evaluate {@code expr} once per frame, on several threads: no {@code rnd_symbol},
     * {@code rnd_double}, {@code rnd_uuid4} or {@code timestamp_sequence} anywhere in it, an aggregate's or window
     * call's arguments and partition keys included. Unlike {@link #rowLocal(Bound)}, an aggregate or a window call
     * itself is splittable, because its operator merges the frames' partial answers.
     */
    public static boolean splittable(final Bound expr) {
        return switch (expr) {
            case Bound.Column _, Bound.Constant _ -> true;
            case Bound.Call c -> rowLocal(c.function()) && splittable(c.args());
            case Bound.Agg a -> splittable(a.args());
            case Bound.WindowCall w -> splittable(w.args()) && splittable(w.partitionBy());
        };
    }

    /** True when every one of {@code exprs} is {@link #splittable(Bound)}. */
    public static boolean splittable(final List<? extends Bound> exprs) {
        for (final Bound e : exprs) {
            if (!splittable(e)) {
                return false;
            }
        }
        return true;
    }

    /**
     * True when neither a constant {@code call} takes nor a row can make it fail where its arguments do not: a
     * function whose evaluation has no failing path (arithmetic gives NULL or NaN for a zero divisor; a conversion
     * gives NULL for a value it cannot read), a LIKE or ILIKE whose pattern is a row's or a constant that compiles, a
     * {@code dateadd} of a constant unit it takes, a cast, {@code case} or {@code coalesce} whose values convert to its
     * type. LONG and TIMESTAMP arithmetic counts as such, although it fails out of range: with it, a condition still
     * moves below a join or a scan drops rows early, so an overflow may be raised for a row that another condition of
     * the statement would have dropped in the join or below it, as in PostgreSQL. Arithmetic over arrays fails on two
     * of different lengths. A call typed JSON is not, as text that is no JSON fails there; nor is a comparison,
     * {@code distinct_from} and {@code not_distinct_from} among them, a {@code between}, {@code between_symmetric} or
     * {@code in}, whose operands meet through a conversion that can fail unless they are of one kind, which the caller
     * decides from their types.
     */
    public static boolean cannotFail(final Bound.Call call) {
        final List<Bound> args = call.args();
        return call.type() != CdbType.JSON && switch (call.function()) {
            case "like", "ilike" -> args.size() == 2
                    && (!(args.get(1) instanceof Bound.Constant(final Object value, final CdbType _)) || value == null
                            || Like.compiles(value.toString()));
            case "dateadd", "wrapping_dateadd" -> args.size() == 3
                    && call.type() != CdbType.TIMESTAMP_NS
                    && args.getFirst() instanceof Bound.Constant(final Object value, final CdbType _)
                    && value instanceof final String unit && TimeFns.isUnit(unit, TimeFns.DATEADD_UNITS);
            // two arrays of different lengths
            case "+", "-", "*", "/", "wrapping_add", "wrapping_sub", "wrapping_mul" -> !call.type().isArray();
            // bytes joined past the longest array
            case "||", "concat" -> call.type() != CdbType.BINARY;
            // a case's conditions are BOOLEAN, which converts
            case "cast", "case", "coalesce", "truncating_cast" -> converts(args, call.type());
            default -> {
                final ScalarFunctions.Definition definition = ScalarFunctions.get(call.function());
                yield definition == null ? CANNOT_FAIL.contains(call.function()) : definition.cannotFail();
            }
        };
    }

    /** True when a LONG or a timestamp that {@code expr} computes can leave its range, which fails the row. */
    public static boolean canLeaveRange(final Bound expr) {
        return expr instanceof Bound.Call(final String function, final List<Bound> args, final CdbType type)
                && (RANGED.contains(function) && !type.isArray() && type != CdbType.DOUBLE
                        || args.stream().anyMatch(Functions::canLeaveRange));
    }

    /** True when {@code expr}, which reads no column, has no value: it fails whatever the row. */
    public static boolean failsAlone(final Bound expr) {
        try {
            compile(expr, 0L).eval(new Page(new Vector[0], 1));
            return false;
        } catch (final CdbException _) {
            return true;
        }
    }

    /**
     * True when {@code expr} reads only the row and neither its compilation nor any row can make it fail: a column, a
     * constant, or a call over such that {@link #cannotFail} accepts. The operands of a comparison, a {@code between},
     * {@code between_symmetric} or {@code in} must meet without a conversion that can fail: of one type, both texts,
     * both numbers, as a text read as a TIMESTAMP fails when it is none.
     */
    public static boolean neverFails(final Bound expr) {
        return switch (expr) {
            case Bound.Column _ -> true;
            case Bound.Constant(final Object value, final CdbType _) -> !(value instanceof Bound.Subquery);
            case Bound.Call call -> neverFails(call.args()) && switch (call.function()) {
                case "=", "!=", "<", "<=", ">", ">=", "distinct_from", "not_distinct_from" ->
                        call.args().size() == 2 && meet(call.args());
                case "between", "between_symmetric" -> call.args().size() == 3 && meet(call.args());
                case "in", "not_in" -> constants(call.args()) && meet(call.args());
                default -> cannotFail(call);
            };
            case Bound.Agg _, Bound.WindowCall _ -> false;
        };
    }

    /** True when every one of {@code exprs} is {@link #neverFails(Bound)}. */
    public static boolean neverFails(final List<Bound> exprs) {
        for (final Bound e : exprs) {
            if (!neverFails(e)) {
                return false;
            }
        }
        return true;
    }

    /** Appends value {@code row} of {@code input} as JSON: text quoted, NULL and an infinity as {@code null}. */
    public static void appendJson(final StringBuilder json, final Vector input, final int row) {
        JsonFns.appendValue(json, input, row);
    }

    /** True when every one of {@code exprs} is {@link #rowLocal(Bound)}. */
    public static boolean rowLocal(final List<Bound> exprs) {
        for (final Bound e : exprs) {
            if (!rowLocal(e)) {
                return false;
            }
        }
        return true;
    }

    /** The text of a constant argument (a unit, a pattern, a format); an error when it is not a non-NULL constant. */
    static String constantText(final Bound arg, final String function) {
        if (arg instanceof Bound.Constant(Object value, CdbType _) && value != null) {
            return value.toString();
        }
        throw new CdbException("argument must be a constant [function=" + function + "]", -1);
    }

    /** True when each of {@code args} from the second on is a constant. */
    private static boolean constants(final List<Bound> args) {
        for (int i = 1; i < args.size(); i++) {
            if (!(args.get(i) instanceof Bound.Constant)) {
                return false;
            }
        }
        return true;
    }

    /**
     * True when every value of {@code args} converts to {@code type}: not a TIMESTAMP to TIMESTAMP_NS, which can be out
     * of range, nor bytes to another type, as no text may hold their digits.
     */
    private static boolean converts(final List<Bound> args, final CdbType type) {
        for (final Bound arg : args) {
            final CdbType from = arg.type();
            if (from != type && (from == CdbType.BINARY
                    || from == CdbType.TIMESTAMP && type == CdbType.TIMESTAMP_NS)) {
                return false;
            }
        }
        return true;
    }

    /** True when the first of {@code args} compares with each other one without a conversion that can fail. */
    private static boolean meet(final List<Bound> args) {
        final CdbType x = args.getFirst().type();
        for (int i = 1; i < args.size(); i++) {
            final CdbType y = args.get(i).type();
            if (x != y && !(x.isText() && y.isText()) && !(Signatures.isNumeric(x) && Signatures.isNumeric(y))) {
                return false;
            }
        }
        return true;
    }

    private static VectorFn call(final Bound.Call call, final long nowMicros) {
        final String f = call.function();
        final ScalarFunctions.Definition definition = ScalarFunctions.get(f);
        if (definition != null) {
            arity(call, definition.min(), definition.max());
            return definition.compiler().compile(call, nowMicros);
        }
        final CdbType t = call.type();
        return switch (f) {
            case "+" -> Arithmetic.binary(Arithmetic.ADD, arity(call, 2, 2), t, nowMicros);
            case "-" -> Arithmetic.binary(Arithmetic.SUB, arity(call, 2, 2), t, nowMicros);
            case "*" -> Arithmetic.binary(Arithmetic.MUL, arity(call, 2, 2), t, nowMicros);
            case "/" -> Arithmetic.binary(Arithmetic.DIV, arity(call, 2, 2), t, nowMicros);
            case "%" -> Arithmetic.binary(Arithmetic.MOD, arity(call, 2, 2), t, nowMicros);
            case "neg" -> Arithmetic.negate(arity(call, 1, 1).getFirst(), t, nowMicros);
            case "=" -> Comparison.compare(Comparison.EQ, arity(call, 2, 2), t, nowMicros);
            case "!=" -> Comparison.compare(Comparison.NE, arity(call, 2, 2), t, nowMicros);
            case "<" -> Comparison.compare(Comparison.LT, arity(call, 2, 2), t, nowMicros);
            case "<=" -> Comparison.compare(Comparison.LE, arity(call, 2, 2), t, nowMicros);
            case ">" -> Comparison.compare(Comparison.GT, arity(call, 2, 2), t, nowMicros);
            case ">=" -> Comparison.compare(Comparison.GE, arity(call, 2, 2), t, nowMicros);
            case "distinct_from" -> Comparison.compare(Comparison.DISTINCT, arity(call, 2, 2), t, nowMicros);
            case "not_distinct_from" -> Comparison.compare(Comparison.NOT_DISTINCT, arity(call, 2, 2), t, nowMicros);
            case "in" -> Comparison.in(arity(call, 2, Integer.MAX_VALUE), false, t, nowMicros);
            case "not_in" -> Comparison.in(arity(call, 2, Integer.MAX_VALUE), true, t, nowMicros);
            case "in_query" -> inQuery(arity(call, 2, 2), nowMicros);
            case "each_query" -> eachQuery(arity(call, 1, Integer.MAX_VALUE), t, nowMicros);
            case "between" -> Comparison.between(arity(call, 3, 3), false, t, nowMicros);
            case "between_symmetric" -> Comparison.between(arity(call, 3, 3), true, t, nowMicros);
            case "and" -> Logic.connective(true, arity(call, 2, 2), t, nowMicros);
            case "or" -> Logic.connective(false, arity(call, 2, 2), t, nowMicros);
            case "not" -> Logic.not(arity(call, 1, 1).getFirst(), t, nowMicros);
            case "is_null" -> Logic.isNull(arity(call, 1, 1).getFirst(), false, t, nowMicros);
            case "is_not_null" -> Logic.isNull(arity(call, 1, 1).getFirst(), true, t, nowMicros);
            case "case" -> Logic.choose(arity(call, 2, Integer.MAX_VALUE), t, nowMicros);
            case "like" -> Like.compile(arity(call, 2, 2), false, t, nowMicros);
            case "ilike" -> Like.compile(arity(call, 2, 2), true, t, nowMicros);
            case "cast", "timestamp" ->
                    Cast.cast(arity(call, 1, 1).getFirst(), t, nowMicros);
            case "json_any", "json_all" -> JsonFns.quantify(arity(call, 2, Integer.MAX_VALUE), f.equals("json_all"),
                    nowMicros);
            case "json_filter" -> JsonFns.filter(arity(call, 2, Integer.MAX_VALUE), nowMicros);
            case "json_member" -> JsonFns.member(arity(call, 2, 2), nowMicros);
            case "->" -> JsonFns.field(arity(call, 2, 2), false, t, nowMicros);
            case "->>" -> JsonFns.field(arity(call, 2, 2), true, t, nowMicros);
            default -> throw new CdbException("unknown function [function=" + f + "]", -1);
        };
    }

    private static boolean rowLocal(final String name) {
        final ScalarFunctions.Definition definition = ScalarFunctions.get(name);
        return definition == null || definition.rowLocal();
    }

    /** {@code in_query} over the set its subquery gave; its executor runs the subquery before compiling the call. */
    private static VectorFn inQuery(final List<Bound> args, final long nowMicros) {
        if (args.getLast() instanceof Bound.Constant(final InSet set, final CdbType _)) {
            return set.membership(args.getFirst(), nowMicros);
        }
        throw new CdbException("cannot evaluate an IN subquery that has not run", -1);
    }

    /** {@code each_query}, which its executor has given the query it runs in. */
    private static VectorFn eachQuery(final List<Bound> args, final CdbType type, final long nowMicros) {
        if (args.getFirst() instanceof Bound.Constant(final RowQuery rows, final CdbType _)) {
            return rows.compile(args.subList(1, args.size()), type, nowMicros);
        }
        throw new CdbException("cannot evaluate a scalar subquery outside a query", -1);
    }

    private static List<Bound> arity(final Bound.Call call, final int min, final int max) {
        final int n = call.args().size();
        if (n < min || n > max) {
            throw new CdbException("wrong number of arguments [function=" + call.function() + ", min=" + min
                    + ", max=" + max + ", actual=" + n + "]", -1);
        }
        return call.args();
    }

    private static VectorFn constant(final Bound.Constant k) {
        final Vector v = Vector.of(k.type(), Page.CAPACITY);
        final Object value = k.value();
        if (value == null) {
            for (int i = 0; i < Page.CAPACITY; i++) {
                v.setNull(i);
            }
            return _ -> v;
        }
        switch (k.type()) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> v.setLong(0, (Long) value);
            case DOUBLE -> v.setDouble(0, (Double) value);
            case BOOLEAN -> v.setBoolean(0, (Boolean) value);
            case SYMBOL, VARCHAR, JSON -> v.setText(0, (String) value);
            case UUID -> {
                final UUID uuid = (UUID) value;
                v.setUuid(0, uuid.getMostSignificantBits(), uuid.getLeastSignificantBits());
            }
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("write the constant of", k.type(), -1);
        }
        // a copy within one vector shares the text's bytes: a text constant is encoded once, not once per row
        for (int i = 1; i < Page.CAPACITY; i++) {
            v.copy(v, 0, i);
        }
        return _ -> v;
    }
}
