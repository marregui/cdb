package dev.marregui.cdb.internal.planner;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.vector.Field;

/**
 * The terms of a scan, read from its filter's top-level AND terms that compare a scan column with a value known at plan
 * time, in the domain the filter's comparison uses: a LONG or TIMESTAMP column with a LONG or TIMESTAMP value
 * ({@link Pruning#longValue}), a DOUBLE column with a DOUBLE or LONG constant, a UUID column with a UUID constant
 * ({@code =} only), a text column with a text constant whose UTF-8 bytes decode back to it ({@code =} and {@code !=}
 * only, and not a JSON column met by a JSON value, which compares by value); {@code BETWEEN} as two terms, its bounds
 * swapped when reversed for {@code SYMMETRIC} only. For a table scan {@link #comparison} adds two shapes: a LONG column
 * ordered against a DOUBLE constant below 2^53 in magnitude, as a LONG term with the whole number next to it, and a
 * SYMBOL's {@code IN} of one such text, as its equality.
 *
 * <p>A term never drops a row the filter keeps. Only a text term, the {@code IN} of one text included, also drops every
 * row the filter drops ({@link #exact}), so a table scan's filter can leave it out. Every other term is a prefilter and
 * its condition stays in the filter, which drops the NULLs a number's or timestamp's term lets through: a running
 * operator's bounds use the same loops and need those rows ({@code PartitionReader#refineLong}).
 *
 * <p>Left out: a NULL or NaN value, a zero for a DOUBLE column (a scan may compare doubles by {@link Double#compare},
 * which orders -0.0 below 0.0 where the filter finds them equal), OR, NOT, functions of a column, and the designated
 * timestamp's bounds, which the scan's time range takes ({@link Pruning#held} tells when their filter can go).
 */
final class ScanTerms {

    /** 2^53: below it in magnitude every whole number is a double, so no other LONG rounds onto one. */
    private static final double WHOLE_LIMIT = 0x1p53;

    private ScanTerms() {
    }

    /** The terms {@code predicate} gives over {@code fields}; {@code ts} is the designated timestamp's index or -1. */
    static List<Plan.ScanTerm> of(
            final Bound predicate,
            final List<Field> fields,
            final int ts,
            final long nowMicros
    ) {
        final List<Plan.ScanTerm> terms = new ArrayList<>();
        collect(predicate, fields, ts, nowMicros, terms);
        return List.copyOf(terms);
    }

    private static void collect(
            final Bound predicate,
            final List<Field> fields,
            final int ts,
            final long nowMicros,
            final List<Plan.ScanTerm> out
    ) {
        if (!(predicate instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _))) {
            return;
        }
        if ("and".equals(function)) {
            for (final Bound a : args) {
                collect(a, fields, ts, nowMicros, out);
            }
            return;
        }
        if (Pruning.isBetween(function)) {
            if (args.getFirst() instanceof Bound.Column(final int column, final CdbType _) && column != ts) {
                between(column, fields.get(column).type(), args, "between_symmetric".equals(function), nowMicros,
                        out);
            }
            return;
        }
        if (!Signatures.isComparison(function)) {
            return;
        }
        if (args.getFirst() instanceof Bound.Column(final int column, final CdbType _)) {
            compare(column, function, args.getLast(), fields, ts, nowMicros, out);
        } else if (args.getLast() instanceof Bound.Column(final int column, final CdbType _)) {
            compare(column, Pruning.flip(function), args.getFirst(), fields, ts, nowMicros, out);
        }
    }

    /**
     * The comparison {@link #of} reads a table scan's term from, for the AND term {@code term}: a SYMBOL's {@code IN}
     * of one text as its equality, the same condition; a LONG column ordered against a DOUBLE constant as the
     * comparison with the whole number next to it, which holds for every LONG the term holds for, though a NULL is
     * still the filter's to drop; any other term as it is.
     */
    static Bound comparison(final Bound term, final List<Field> fields) {
        if (!(term instanceof Bound.Call(final String function, final List<Bound> args, final CdbType type))
                || args.size() != 2) {
            return term;
        }
        final Bound first = args.getFirst();
        final Bound last = args.getLast();
        if ("in".equals(function)) {
            return isOf(first, CdbType.SYMBOL, fields) && last.type() != CdbType.JSON
                    && exactText(CdbType.SYMBOL, last) != null ? new Bound.Call("=", args, type) : term;
        }
        if (isOf(first, CdbType.LONG, fields)) {
            final Bound whole = whole(function, last);
            return whole == null ? term : new Bound.Call(function, List.of(first, whole), type);
        }
        if (isOf(last, CdbType.LONG, fields)) {
            final Bound whole = whole(Pruning.flip(function), first);
            return whole == null ? term : new Bound.Call(function, List.of(whole, last), type);
        }
        return term;
    }

    private static boolean isOf(final Bound b, final CdbType type, final List<Field> fields) {
        return b instanceof Bound.Column(final int index, final CdbType _) && fields.get(index).type() == type;
    }

    // the LONG that stands for a DOUBLE constant to the right of an ordering; null for another operator or value
    private static Bound whole(final String function, final Bound value) {
        if (!(value instanceof Bound.Constant(final Double v, final CdbType _)) || !(Math.abs(v) < WHOLE_LIMIT)) {
            return null;
        }
        return switch (function) {
            case ">", "<=" -> new Bound.Constant((long) Math.floor(v), CdbType.LONG);
            case "<", ">=" -> new Bound.Constant((long) Math.ceil(v), CdbType.LONG);
            default -> null;
        };
    }

    /**
     * The terms of {@code conjuncts} that bound a SYMBOL or VARCHAR column by a text constant, for a scan that tests
     * them against the smallest and largest value of a part. ASCII constants only: the parts order text by its UTF-8
     * bytes, the filter by UTF-16 units, and against ASCII the two agree.
     */
    static List<Plan.ScanTerm> textRanges(final List<Bound> conjuncts, final List<Field> fields) {
        final List<Plan.ScanTerm> terms = new ArrayList<>();
        for (final Bound conjunct : conjuncts) {
            if (conjunct instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _)
                    && Signatures.isComparison(function) && !"=".equals(function) && !"!=".equals(function)) {
                if (args.getFirst() instanceof Bound.Column(final int column, final CdbType _)) {
                    textRange(column, function, args.getLast(), fields, terms);
                } else if (args.getLast() instanceof Bound.Column(final int column, final CdbType _)) {
                    textRange(column, Pruning.flip(function), args.getFirst(), fields, terms);
                }
            }
        }
        return terms;
    }

    private static void textRange(
            final int column,
            final String function,
            final Bound value,
            final List<Field> fields,
            final List<Plan.ScanTerm> out
    ) {
        final CdbType type = fields.get(column).type();
        if ((type == CdbType.SYMBOL || type == CdbType.VARCHAR)
                && value instanceof Bound.Constant(final String text, final CdbType constant)
                && (constant == CdbType.SYMBOL || constant == CdbType.VARCHAR)
                && text.chars().allMatch(c -> c < 0x80)) {
            out.add(new Plan.ScanTerm(column, op(function), Long.MIN_VALUE, Double.NaN, text));
        }
    }

    private static void compare(
            final int column,
            final String function,
            final Bound value,
            final List<Field> fields,
            final int ts,
            final long nowMicros,
            final List<Plan.ScanTerm> out
    ) {
        final Compare op = op(function);
        if (column == ts && op != Compare.NE) {
            return;
        }
        switch (fields.get(column).type()) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                final Long v = Pruning.longValue(fields.get(column).type(), value, nowMicros);
                if (v != null) {
                    out.add(new Plan.ScanTerm(column, op, v, Double.NaN, null));
                }
            }
            case DOUBLE -> {
                final double v = doubleValue(value);
                if (!Double.isNaN(v)) {
                    out.add(new Plan.ScanTerm(column, op, Long.MIN_VALUE, v, null));
                }
            }
            case SYMBOL, VARCHAR, JSON -> {
                final String text = exactText(fields.get(column).type(), value);
                if ((op == Compare.EQ || op == Compare.NE) && text != null) {
                    out.add(new Plan.ScanTerm(column, op, Long.MIN_VALUE, Double.NaN, text));
                }
            }
            case UUID -> {
                if (op == Compare.EQ && value instanceof Bound.Constant(final UUID uuid, final CdbType _)) {
                    out.add(new Plan.ScanTerm(column, op, uuid.getMostSignificantBits(), Double.NaN, null,
                            uuid.getLeastSignificantBits()));
                }
            }
            case BOOLEAN, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> {
            }
        }
    }

    /**
     * Whether {@code term}, one of those an AND joins, is a SYMBOL or VARCHAR column compared by {@code =} or
     * {@code !=} with a text constant {@link #exactText} accepts: the scan's term then keeps exactly the rows the
     * filter keeps, none of them NULL (the text kernels are exact, {@code PartitionReader#refineText}), and the filter
     * can go.
     */
    static boolean exact(final Bound term, final List<Field> fields) {
        if (!(term instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _))) {
            return false;
        }
        if (!"=".equals(function) && !"!=".equals(function)) {
            return false;
        }
        final Bound column = args.getFirst() instanceof Bound.Column ? args.getFirst() : args.getLast();
        final Bound value = column == args.getFirst() ? args.getLast() : args.getFirst();
        return column instanceof Bound.Column(final int index, final CdbType _)
                && fields.get(index).type().isText() && exactText(fields.get(index).type(), value) != null;
    }

    /**
     * {@code value}'s text when it is a non-NULL text constant whose UTF-8 bytes decode back to it, else null: the scan
     * compares bytes, the filter Strings, and a lone surrogate encodes as {@code ?}, which a stored {@code ?} would
     * then equal. Null too for a JSON constant meeting a JSON column: the two compare by value, not by bytes.
     */
    private static String exactText(final CdbType column, final Bound value) {
        return value instanceof Bound.Constant(final String text, final CdbType type) && type.isText()
                && !(column == CdbType.JSON && type == CdbType.JSON)
                && text.equals(new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)) ? text : null;
    }

    private static void between(
            final int column,
            final CdbType type,
            final List<Bound> args,
            final boolean symmetric,
            final long nowMicros,
            final List<Plan.ScanTerm> out
    ) {
        final Bound low = args.get(1);
        final Bound high = args.get(2);
        switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                final CdbType domain = type == CdbType.LONG
                        && (low.type() == CdbType.TIMESTAMP_NS || high.type() == CdbType.TIMESTAMP_NS)
                        ? CdbType.TIMESTAMP_NS : type;
                final Long a = Pruning.longValue(domain, low, nowMicros);
                final Long b = Pruning.longValue(domain, high, nowMicros);
                if (a != null && b != null) {
                    final boolean swap = symmetric && a > b;
                    out.add(new Plan.ScanTerm(column, Compare.GE, swap ? b : a, Double.NaN, null));
                    out.add(new Plan.ScanTerm(column, Compare.LE, swap ? a : b, Double.NaN, null));
                }
            }
            case DOUBLE -> {
                final double a = doubleValue(low);
                final double b = doubleValue(high);
                if (!Double.isNaN(a) && !Double.isNaN(b)) {
                    final boolean swap = symmetric && a > b;
                    out.add(new Plan.ScanTerm(column, Compare.GE, Long.MIN_VALUE, swap ? b : a, null));
                    out.add(new Plan.ScanTerm(column, Compare.LE, Long.MIN_VALUE, swap ? a : b, null));
                }
            }
            case BOOLEAN, SYMBOL, VARCHAR, JSON, UUID, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> {
            }
        }
    }

    /**
     * The value of a DOUBLE comparison, as the filter reads a LONG constant there; NaN when it is not a constant, is
     * NULL, or is a zero.
     */
    private static double doubleValue(final Bound value) {
        final double v = switch (value) {
            case Bound.Constant(final Double d, final CdbType type) when type == CdbType.DOUBLE -> d;
            case Bound.Constant(final Long l, final CdbType type) when type == CdbType.LONG && l != Long.MIN_VALUE ->
                    l;
            case Bound.Constant _, Bound.Column _, Bound.Call _, Bound.Agg _, Bound.WindowCall _ -> Double.NaN;
        };
        return v == 0.0 ? Double.NaN : v;
    }

    private static Compare op(final String function) {
        return switch (function) {
            case "=" -> Compare.EQ;
            case "!=" -> Compare.NE;
            case "<" -> Compare.LT;
            case "<=" -> Compare.LE;
            case ">" -> Compare.GT;
            case ">=" -> Compare.GE;
            default -> throw new IllegalArgumentException("refuse non-comparison [function=" + function + ']');
        };
    }
}
