package dev.marregui.cdb.exec.expr;

import java.util.List;
import java.util.Set;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.exec.Page;
import dev.marregui.cdb.exec.Vector;
import dev.marregui.cdb.plan.Bound;

/**
 * The scalar functions and operators compiled for the operators; each produces the type its {@code Bound} carries,
 * which {@link dev.marregui.cdb.plan.Signatures} decided. NULL in gives NULL out unless the function says
 * otherwise ({@code coalesce}, {@code is_null}, {@code length}, {@code like}, {@code between}, the comparisons, and
 * {@code concat}, which reads NULL as empty). BOOLEAN has no NULL, so {@code and} and {@code or} are
 * two-valued.
 * Arguments of any type are accepted and converted as {@code CAST} would; a function evaluates a whole page into a
 * vector it reuses on every call.
 */
public final class Functions {

    /** The functions whose value at a row is not the row's own: random values and row counters. */
    private static final Set<String> NOT_ROW_LOCAL = Set.of("rnd_symbol", "rnd_double", "timestamp_sequence");
    /** The functions {@link #compile} compiles to an evaluation with no failing path, whatever the row holds. */
    private static final Set<String> CANNOT_FAIL = Set.of("now", "neg", "+", "-", "*", "/", "%", "abs", "round", "and",
            "or", "not", "is_null", "is_not_null", "case", "coalesce", "cast", "timestamp", "||", "concat", "replace",
            "length", "upper", "lower", "hour", "json_type", "json_array_length");

    private Functions() {
    }

    /** {@code expr} compiled; {@code nowMicros} is {@code now()} for the statement. */
    public static VectorFn compile(final Bound expr, final long nowMicros) {
        return switch (expr) {
            case Bound.Column c -> page -> page.columns[c.index()];
            case Bound.Constant k -> constant(k);
            case Bound.Call c -> call(c, nowMicros);
            case Bound.Agg a -> throw new CdbException("cannot compile an aggregate as a scalar [function=" + a.function() + "]", -1);
            case Bound.WindowCall w -> throw new CdbException("cannot compile a window call as a scalar [function=" + w.function() + "]", -1);
        };
    }

    /**
     * True when {@code expr}'s value at a row depends only on that row and the statement ({@code now()} is the
     * statement's), so the rows may be computed in any split and order with the same result. Every scalar function
     * {@link #compile} knows is, but {@code rnd_symbol}, {@code rnd_double} and {@code timestamp_sequence}; an
     * aggregate or a window call reads other rows. A function that reads other rows, or is not deterministic (a random
     * value, a row number, state kept across pages), returns false here.
     */
    public static boolean rowLocal(final Bound expr) {
        return switch (expr) {
            case Bound.Column _, Bound.Constant _ -> true;
            case Bound.Call c -> !NOT_ROW_LOCAL.contains(c.function()) && rowLocal(c.args());
            case Bound.Agg _, Bound.WindowCall _ -> false;
        };
    }

    /**
     * True when an operator may evaluate {@code expr} once per frame, on several threads: no {@code rnd_symbol},
     * {@code rnd_double} or {@code timestamp_sequence} anywhere in it, an aggregate's or window call's arguments and
     * partition keys included. Unlike {@link #rowLocal(Bound)}, an aggregate or a window call itself is splittable,
     * because its operator merges the frames' partial answers.
     */
    public static boolean splittable(final Bound expr) {
        return switch (expr) {
            case Bound.Column _, Bound.Constant _ -> true;
            case Bound.Call c -> !NOT_ROW_LOCAL.contains(c.function()) && splittable(c.args());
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
     * function whose evaluation has no failing path (arithmetic gives NULL or NaN for a zero divisor and wraps, a
     * conversion gives NULL for a value it cannot read), a LIKE or ILIKE whose pattern is a row's or a constant that
     * compiles, a {@code dateadd} of a constant unit it takes. A call typed JSON is not, as text that is no JSON fails
     * there; nor is a comparison, a {@code between} or an {@code in}, whose operands meet through a conversion that can
     * fail unless they are of one kind, which the caller decides from their types.
     */
    public static boolean cannotFail(final Bound.Call call) {
        final List<Bound> args = call.args();
        return call.type() != CdbType.JSON && switch (call.function()) {
            case "like", "ilike" -> args.size() == 2
                    && (!(args.get(1) instanceof Bound.Constant(final Object value, final CdbType _)) || value == null
                            || Like.compiles(value.toString()));
            case "dateadd" -> args.size() == 3
                    && args.getFirst() instanceof Bound.Constant(final Object value, final CdbType _)
                    && value instanceof final String unit && TimeFns.isUnit(unit, TimeFns.DATEADD_UNITS);
            default -> CANNOT_FAIL.contains(call.function());
        };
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

    private static VectorFn call(final Bound.Call call, final long nowMicros) {
        final String f = call.function();
        final List<Bound> a = call.args();
        final CdbType t = call.type();
        return switch (f) {
            case "+" -> Arithmetic.binary(Arithmetic.ADD, arity(call, 2, 2), t, nowMicros);
            case "-" -> Arithmetic.binary(Arithmetic.SUB, arity(call, 2, 2), t, nowMicros);
            case "*" -> Arithmetic.binary(Arithmetic.MUL, arity(call, 2, 2), t, nowMicros);
            case "/" -> Arithmetic.binary(Arithmetic.DIV, arity(call, 2, 2), t, nowMicros);
            case "%" -> Arithmetic.binary(Arithmetic.MOD, arity(call, 2, 2), t, nowMicros);
            case "neg" -> Arithmetic.negate(arity(call, 1, 1).getFirst(), t, nowMicros);
            case "abs" -> Arithmetic.abs(arity(call, 1, 1).getFirst(), t, nowMicros);
            case "round" -> Arithmetic.round(arity(call, 1, 2), t, nowMicros);
            case "=" -> Comparison.compare(Comparison.EQ, arity(call, 2, 2), t, nowMicros);
            case "!=" -> Comparison.compare(Comparison.NE, arity(call, 2, 2), t, nowMicros);
            case "<" -> Comparison.compare(Comparison.LT, arity(call, 2, 2), t, nowMicros);
            case "<=" -> Comparison.compare(Comparison.LE, arity(call, 2, 2), t, nowMicros);
            case ">" -> Comparison.compare(Comparison.GT, arity(call, 2, 2), t, nowMicros);
            case ">=" -> Comparison.compare(Comparison.GE, arity(call, 2, 2), t, nowMicros);
            case "in" -> Comparison.in(arity(call, 2, Integer.MAX_VALUE), false, t, nowMicros);
            case "not_in" -> Comparison.in(arity(call, 2, Integer.MAX_VALUE), true, t, nowMicros);
            case "in_query" -> inQuery(arity(call, 2, 2), nowMicros);
            case "between" -> Comparison.between(arity(call, 3, 3), t, nowMicros);
            case "and" -> Logic.connective(true, arity(call, 2, 2), t, nowMicros);
            case "or" -> Logic.connective(false, arity(call, 2, 2), t, nowMicros);
            case "not" -> Logic.not(arity(call, 1, 1).getFirst(), t, nowMicros);
            case "is_null" -> Logic.isNull(arity(call, 1, 1).getFirst(), false, t, nowMicros);
            case "is_not_null" -> Logic.isNull(arity(call, 1, 1).getFirst(), true, t, nowMicros);
            case "case" -> Logic.choose(arity(call, 2, Integer.MAX_VALUE), t, nowMicros);
            case "coalesce" -> Logic.coalesce(arity(call, 1, Integer.MAX_VALUE), t, nowMicros);
            case "like" -> Like.compile(arity(call, 2, 2), false, t, nowMicros);
            case "ilike" -> Like.compile(arity(call, 2, 2), true, t, nowMicros);
            case "cast", "timestamp" ->
                    Cast.exact(compile(arity(call, 1, 1).getFirst(), nowMicros), a.getFirst().type(), t);
            case "||", "concat" -> TextFns.concat(arity(call, 1, Integer.MAX_VALUE), t, nowMicros);
            case "substring" -> TextFns.substring(arity(call, 3, 3), t, nowMicros);
            case "replace" -> TextFns.replace(arity(call, 3, 3), t, nowMicros);
            case "length" -> TextFns.length(arity(call, 1, 1).getFirst(), t, nowMicros);
            case "upper" -> TextFns.changeCase(arity(call, 1, 1).getFirst(), true, t, nowMicros);
            case "lower" -> TextFns.changeCase(arity(call, 1, 1).getFirst(), false, t, nowMicros);
            case "to_str" -> TextFns.toStr(arity(call, 2, 2), t, nowMicros);
            case "json_extract", "json_extract_json" -> JsonFns.extract(arity(call, 2, 2), f, t, nowMicros);
            case "json_type", "json_array_length" -> JsonFns.inspect(arity(call, 1, 1).getFirst(), t, nowMicros);
            case "json_array", "json_object" -> JsonFns.construct(a, "json_object".equals(f), nowMicros);
            case "json_exists" -> JsonFns.exists(arity(call, 2, 2), t, nowMicros);
            case "json_any", "json_all" -> JsonFns.quantify(arity(call, 2, 2), f.equals("json_all"), nowMicros);
            case "->" -> JsonFns.field(arity(call, 2, 2), false, t, nowMicros);
            case "->>" -> JsonFns.field(arity(call, 2, 2), true, t, nowMicros);
            case "now" -> TimeFns.now(t, nowMicros);
            case "dateadd" -> TimeFns.dateAdd(arity(call, 3, 3), t, nowMicros);
            case "datediff" -> TimeFns.dateDiff(arity(call, 3, 3), t, nowMicros);
            case "timestamp_floor" -> TimeFns.timestampFloor(arity(call, 2, 2), t, nowMicros);
            case "date_trunc" -> TimeFns.dateTrunc(arity(call, 2, 2), t, nowMicros);
            case "hour" -> TimeFns.hour(arity(call, 1, 1).getFirst(), t, nowMicros);
            case "rnd_symbol" -> GeneratorFns.rndSymbol(arity(call, 1, Integer.MAX_VALUE), t);
            case "rnd_double" -> {
                arity(call, 0, 0);
                yield GeneratorFns.rndDouble(t);
            }
            case "timestamp_sequence" -> GeneratorFns.timestampSequence(arity(call, 2, 2), t, nowMicros);
            default -> throw new CdbException("unknown function [function=" + f + "]", -1);
        };
    }

    /** {@code in_query} over the set its subquery gave; its executor runs the subquery before compiling the call. */
    private static VectorFn inQuery(final List<Bound> args, final long nowMicros) {
        if (args.getLast() instanceof Bound.Constant(final InSet set, final CdbType _)) {
            return set.membership(args.getFirst(), nowMicros);
        }
        throw new CdbException("cannot evaluate an IN subquery that has not run", -1);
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
            return page -> v;
        }
        switch (k.type()) {
            case LONG, TIMESTAMP -> v.setLong(0, (Long) value);
            case DOUBLE -> v.setDouble(0, (Double) value);
            case BOOLEAN -> v.setBoolean(0, (Boolean) value);
            case SYMBOL, VARCHAR, JSON -> v.setText(0, (String) value);
        }
        // a copy within one vector shares the text's bytes: a text constant is encoded once, not once per row
        for (int i = 1; i < Page.CAPACITY; i++) {
            v.copy(v, 0, i);
        }
        return page -> v;
    }
}
