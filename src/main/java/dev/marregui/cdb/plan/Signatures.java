package dev.marregui.cdb.plan;

import java.util.List;
import java.util.Set;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.exec.expr.ScalarFunctions;

/**
 * The result types of scalar functions, operators and aggregates. For example, {@code count} and {@code sum} of
 * LONG return LONG, {@code avg} returns DOUBLE and {@code dateadd} returns TIMESTAMP.
 *
 * <p>{@link #windowType} handles calls with {@code OVER}. For a LONG {@code x}, {@code sum(x) OVER ()} returns
 * DOUBLE and the plain aggregate {@code sum(x)} returns LONG.
 */
public final class Signatures {

    private static final Set<String> AGGREGATES = Set.of(
            "count", "count_distinct", "count_if", "sum", "avg", "min", "max", "first", "last",
            "approx_percentile", "approx_median", "percentile_disc", "percentile_cont",
            "stddev", "stddev_samp", "stddev_pop", "variance", "var_samp", "var_pop", "json_array_agg",
            "json_object_agg"
    );
    private static final Set<String> COMPARISONS = Set.of("=", "!=", "<", "<=", ">", ">=");
    private static final Set<String> WINDOW_ONLY = Set.of("lag", "lead", "row_number", "first_value", "last_value");

    private Signatures() {
    }

    /** True when {@code function} is an aggregate. */
    public static boolean isAggregate(final String function) {
        return AGGREGATES.contains(function);
    }

    /**
     * The type of {@code function} over arguments of {@code args}; a {@link dev.marregui.cdb.CdbException} for
     * an unknown function or arguments it does not take.
     */
    public static CdbType returnType(final String function, final List<CdbType> args) {
        final CdbType scalar = ScalarFunctions.returnType(function, args);
        if (scalar != null) {
            return scalar;
        }
        return switch (function) {
            case "+", "-" -> additive(function, args);
            case "*", "/", "%" -> numeric(function, args, 2);
            case "neg" -> negation(function, args);
            case "=", "!=", "<", "<=", ">", ">=" -> comparison(function, args);
            case "and", "or" -> logical(function, args, 2);
            case "not" -> logical(function, args, 1);
            case "in", "not_in" -> in(function, args);
            case "between" -> between(function, args);
            case "is_null", "is_not_null" -> unary(function, args, CdbType.BOOLEAN);
            case "like", "ilike" -> like(function, args);
            case "case" -> caseOf(function, args);
            case "count", "count_distinct" -> CdbType.LONG;
            case "sum" -> numeric(function, args, 1);
            case "avg", "approx_median", "stddev", "stddev_samp", "stddev_pop", "variance", "var_samp", "var_pop"
                    -> numericTo(function, args, CdbType.DOUBLE);
            case "min", "max" -> minMax(function, args);
            case "first", "last" -> unary(function, args, null);
            case "approx_percentile" -> approxPercentile(function, args);
            case "percentile_disc" -> percentileDisc(function, args);
            case "percentile_cont" -> percentileCont(function, args);
            case "json_array_agg" -> unary(function, args, CdbType.JSON);
            case "json_object_agg" -> jsonObjectAgg(function, args);
            case "->>" -> json(function, args, CdbType.VARCHAR);
            case "->" -> json(function, args, CdbType.JSON);
            case "lag", "lead" -> windowValue(function, args);
            case "first_value", "last_value" -> unary(function, args, null);
            case "row_number" -> arity(function, args, 0, CdbType.LONG);
            default -> throw new CdbException(
                    "cannot type unknown function [function=" + function + ", args=" + args + ']', -1);
        };
    }

    /**
     * The common type of two values of a set operation's column or a CASE's branches, as QuestDB widens them (LONG and
     * DOUBLE to DOUBLE, SYMBOL and VARCHAR to VARCHAR, TIMESTAMP and TIMESTAMP_NS to TIMESTAMP_NS); null when they have
     * none.
     */
    public static CdbType unify(final CdbType a, final CdbType b) {
        if (a == b) {
            return a;
        }
        if (a.isTimestamp() && b.isTimestamp()) {
            return CdbType.TIMESTAMP_NS;
        }
        if (isNumeric(a) && isNumeric(b)) {
            return CdbType.DOUBLE;
        }
        if (a.isText() && b.isText()) {
            return CdbType.VARCHAR;
        }
        return null;
    }

    public static boolean isNumeric(final CdbType t) {
        return t == CdbType.LONG || t == CdbType.DOUBLE;
    }

    public static CdbException mismatch(final String function, final List<CdbType> args) {
        return new CdbException("cannot apply function to argument types [function=" + function + ", args=" + args
                + ']', -1);
    }

    /** True when {@code function} is a comparison, {@code = != < <= > >=}. */
    static boolean isComparison(final String function) {
        return COMPARISONS.contains(function);
    }

    /** True when {@code function} is valid only with {@code OVER}. */
    static boolean isWindowOnly(final String function) {
        return WINDOW_ONLY.contains(function);
    }

    /**
     * The type of {@code function} called with {@code OVER}: {@code sum} and {@code avg} DOUBLE, {@code count} and
     * {@code row_number} LONG, {@code min}, {@code max}, {@code lag}, {@code lead}, {@code first_value} and
     * {@code last_value} their argument's type.
     */
    static CdbType windowType(final String function, final List<CdbType> args) {
        return switch (function) {
            case "sum", "avg" -> numericTo(function, args, CdbType.DOUBLE);
            case "count", "row_number" -> CdbType.LONG;
            case "min", "max", "first", "last" -> unary(function, args, null);
            case "lag", "lead" -> windowValue(function, args);
            case "first_value", "last_value" -> unary(function, args, null);
            default -> throw new CdbException("cannot type unknown window function [function=" + function + ']', -1);
        };
    }

    /** TIMESTAMP - TIMESTAMP is LONG, TIMESTAMP ± LONG is TIMESTAMP, as in QuestDB. */
    private static CdbType additive(final String function, final List<CdbType> args) {
        expect(function, args, 2);
        final CdbType l = args.getFirst();
        final CdbType r = args.getLast();
        if (l.isTimestamp() && r.isTimestamp() && "-".equals(function)) {
            return CdbType.LONG;
        }
        if (l.isTimestamp() && r == CdbType.LONG) {
            return l;
        }
        if (l == CdbType.LONG && r.isTimestamp() && "+".equals(function)) {
            return r;
        }
        return numeric(function, args, 2);
    }

    private static CdbType numeric(final String function, final List<CdbType> args, final int arity) {
        expect(function, args, arity);
        boolean dbl = false;
        for (final CdbType t : args) {
            if (!isNumeric(t)) {
                throw mismatch(function, args);
            }
            dbl |= t == CdbType.DOUBLE;
        }
        return dbl ? CdbType.DOUBLE : CdbType.LONG;
    }

    private static CdbType numericTo(final String function, final List<CdbType> args, final CdbType out) {
        numeric(function, args, 1);
        return out;
    }

    private static CdbType negation(final String function, final List<CdbType> args) {
        expect(function, args, 1);
        return numeric(function, args, 1);
    }

    private static CdbType comparison(final String function, final List<CdbType> args) {
        expect(function, args, 2);
        if (!comparable(args.getFirst(), args.getLast())) {
            throw mismatch(function, args);
        }
        return CdbType.BOOLEAN;
    }

    private static CdbType logical(final String function, final List<CdbType> args, final int arity) {
        expect(function, args, arity);
        for (final CdbType t : args) {
            if (t != CdbType.BOOLEAN) {
                throw mismatch(function, args);
            }
        }
        return CdbType.BOOLEAN;
    }

    private static CdbType in(final String function, final List<CdbType> args) {
        if (args.size() < 2) {
            throw mismatch(function, args);
        }
        for (int i = 1; i < args.size(); i++) {
            if (!comparable(args.getFirst(), args.get(i))) {
                throw mismatch(function, args);
            }
        }
        return CdbType.BOOLEAN;
    }

    private static CdbType between(final String function, final List<CdbType> args) {
        expect(function, args, 3);
        if (!comparable(args.get(0), args.get(1)) || !comparable(args.get(0), args.get(2))) {
            throw mismatch(function, args);
        }
        return CdbType.BOOLEAN;
    }

    private static CdbType like(final String function, final List<CdbType> args) {
        expect(function, args, 2);
        if (!args.getFirst().isText() || !args.getLast().isText()) {
            throw mismatch(function, args);
        }
        return CdbType.BOOLEAN;
    }

    /** Arguments {@code cond1, value1, …[, else]}: the values' common type. */
    private static CdbType caseOf(final String function, final List<CdbType> args) {
        if (args.size() < 2) {
            throw mismatch(function, args);
        }
        CdbType out = null;
        for (int i = 0; i < args.size(); i++) {
            final boolean condition = i % 2 == 0 && i + 1 < args.size();
            if (condition) {
                if (args.get(i) != CdbType.BOOLEAN) {
                    throw mismatch(function, args);
                }
                continue;
            }
            out = out == null ? args.get(i) : unify(out, args.get(i));
            if (out == null) {
                throw mismatch(function, args);
            }
        }
        return out;
    }

    /** QuestDB's {@code min} and {@code max} of text are STRING, of SYMBOL too. */
    private static CdbType minMax(final String function, final List<CdbType> args) {
        expect(function, args, 1);
        final CdbType t = args.getFirst();
        if (t == CdbType.BOOLEAN) {
            throw mismatch(function, args);
        }
        return t.isText() ? CdbType.VARCHAR : t;
    }

    private static CdbType approxPercentile(final String function, final List<CdbType> args) {
        if (args.size() < 2 || args.size() > 3) {
            throw mismatch(function, args);
        }
        numeric(function, args, args.size());
        return CdbType.DOUBLE;
    }

    /** The corpus writes {@code percentile_disc(x, p)}: the type of {@code x}. */
    private static CdbType percentileDisc(final String function, final List<CdbType> args) {
        numeric(function, args, 2);
        return args.getFirst();
    }

    /** QuestDB's {@code percentile_cont(x, p)} is DOUBLE over a LONG, DOUBLE or TIMESTAMP {@code x}. */
    private static CdbType percentileCont(final String function, final List<CdbType> args) {
        expect(function, args, 2);
        if (!isNumeric(args.getFirst()) && !args.getFirst().isTimestamp() || !isNumeric(args.getLast())) {
            throw mismatch(function, args);
        }
        return CdbType.DOUBLE;
    }

    /** A JSON field operator accepts a member's name or an element's LONG index. */
    private static CdbType json(final String function, final List<CdbType> args, final CdbType out) {
        expect(function, args, 2);
        final CdbType key = args.get(1);
        if (!args.getFirst().isText() || !key.isText() && key != CdbType.LONG) {
            throw mismatch(function, args);
        }
        return out;
    }

    /** A member's name, a text as {@code json_object} takes it, and its value. */
    private static CdbType jsonObjectAgg(final String function, final List<CdbType> args) {
        expect(function, args, 2);
        if (!args.getFirst().isText() || args.getFirst() == CdbType.JSON) {
            throw mismatch(function, args);
        }
        return CdbType.JSON;
    }

    /** {@code lag(x[, offset[, default]])} and {@code lead}: the type of {@code x}. */
    private static CdbType windowValue(final String function, final List<CdbType> args) {
        if (args.isEmpty() || args.size() > 3 || args.size() >= 2 && args.get(1) != CdbType.LONG) {
            throw mismatch(function, args);
        }
        return args.getFirst();
    }

    /** {@code out} null: the argument's own type. */
    private static CdbType unary(final String function, final List<CdbType> args, final CdbType out) {
        expect(function, args, 1);
        return out == null ? args.getFirst() : out;
    }

    private static CdbType arity(final String function, final List<CdbType> args, final int arity, final CdbType out) {
        expect(function, args, arity);
        return out;
    }

    /**
     * Equal types, two numbers, two texts, a TIMESTAMP and a text, which is read as a TIMESTAMP, or a TIMESTAMP and a
     * LONG, read as microseconds: QuestDB's overload table casts either to the other implicitly. A TIMESTAMP_NS
     * compares with either timestamp type, a LONG read as nanoseconds, or a SYMBOL or VARCHAR read as a TIMESTAMP_NS;
     * never with a BOOLEAN, a DOUBLE or JSON.
     */
    private static boolean comparable(final CdbType a, final CdbType b) {
        if (a == CdbType.TIMESTAMP_NS || b == CdbType.TIMESTAMP_NS) {
            final CdbType other = a == CdbType.TIMESTAMP_NS ? b : a;
            return other.isTimestamp() || other == CdbType.LONG || other == CdbType.SYMBOL || other == CdbType.VARCHAR;
        }
        return a == b || isNumeric(a) && isNumeric(b) || a.isText() && b.isText()
                || a == CdbType.TIMESTAMP && (b.isText() || b == CdbType.LONG)
                || b == CdbType.TIMESTAMP && (a.isText() || a == CdbType.LONG);
    }

    private static void expect(final String function, final List<CdbType> args, final int arity) {
        if (args.size() != arity) {
            throw mismatch(function, args);
        }
    }
}
