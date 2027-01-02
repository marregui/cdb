package dev.marregui.cdb.internal.planner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The {@code [from, to)} a filter allows on the designated timestamp, read from its top-level AND terms that compare
 * the timestamp column with a value known at plan time: a constant, {@code now()}, {@code dateadd} of those, a
 * timestamp plus or minus a constant. Other terms leave the range as it is. The range never loses a row the filter
 * keeps, but it may hold rows the filter drops, so a term stays in the filter unless {@link #held} says the range
 * alone decides it. A table scan drops the held terms from its filter, and nothing may widen its range afterwards.
 * Terms that allow several stretches of time give the scan {@link #spans} inside its range.
 */
final class Pruning {

    private Pruning() {
    }

    /** {@code range} narrowed by {@code predicate} on column {@code ts}. */
    static void narrow(
            final long[] range,
            final Bound predicate,
            final int ts,
            final CdbType type,
            final long nowMicros
    ) {
        if (!(predicate instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _))) {
            return;
        }
        if ("and".equals(function)) {
            for (final Bound a : args) {
                narrow(range, a, ts, type, nowMicros);
            }
            return;
        }
        if (isBetween(function)) {
            final Long lo = longValue(type, args.get(1), nowMicros);
            final Long hi = longValue(type, args.get(2), nowMicros);
            if (isColumn(args.getFirst(), ts) && lo != null && hi != null) {
                if (lo > hi && "between".equals(function)) {
                    // only SYMMETRIC swaps reversed bounds: without it no row is between them
                    empty(range);
                    return;
                }
                lower(range, Math.min(lo, hi));
                upper(range, after(Math.max(lo, hi)));
            }
            return;
        }
        if (!Signatures.isComparison(function) || "!=".equals(function)) {
            return;
        }
        final boolean onLeft = isColumn(args.getFirst(), ts);
        if (onLeft || isColumn(args.getLast(), ts)) {
            final Long value = longValue(type, onLeft ? args.getLast() : args.getFirst(), nowMicros);
            if (value != null) {
                bound(range, onLeft ? function : flip(function), value);
            }
        }
    }

    /**
     * {@code range} narrowed by {@code where} through {@link #narrow}, true when every top-level AND term is one it
     * narrows by exactly: a bound on column {@code ts} by a value known at plan time. A bound out of its type's range
     * is an error, as {@code where} then names no stretch of time.
     */
    static boolean exact(
            final Bound where,
            final int ts,
            final CdbType type,
            final long nowMicros,
            final long[] range
    ) {
        if (!(where instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _))) {
            return false;
        }
        if ("and".equals(function)) {
            for (final Bound a : args) {
                if (!exact(a, ts, type, nowMicros, range)) {
                    return false;
                }
            }
            return true;
        }
        if (isBetween(function)) {
            if (!isColumn(args.getFirst(), ts) || valueOf(type, args.get(1), nowMicros) == null
                    || valueOf(type, args.get(2), nowMicros) == null) {
                return false;
            }
        } else if (Signatures.isComparison(function) && !"!=".equals(function)) {
            final Long right = valueOf(type, args.getLast(), nowMicros);
            final Long left = valueOf(type, args.getFirst(), nowMicros);
            final boolean columnLeft = isColumn(args.getFirst(), ts) && right != null;
            if (!columnLeft && !(isColumn(args.getLast(), ts) && left != null)) {
                return false;
            }
            final String op = columnLeft ? function : flip(function);
            if (type == CdbType.TIMESTAMP_NS && "<".equals(op)
                    && (columnLeft ? right : left) == Long.MAX_VALUE) {
                // MAX is the open end of a range. MAX - 1 has the same microsecond floor as the finite MAX.
                range[1] = Math.min(range[1], Long.MAX_VALUE - 1);
                return true;
            }
            if (">".equals(op) && (columnLeft ? right : left) == Long.MAX_VALUE) {
                // nothing is later than the last instant; the open upper bound includes the last instant
                range[0] = Long.MAX_VALUE;
                return true;
            }
        } else {
            return false;
        }
        narrow(range, where, ts, type, nowMicros);
        return true;
    }

    /**
     * True when a range {@link #narrow} narrowed by {@code term} holds no row that {@code term} drops: a bound on
     * column {@code ts} by constants of its type {@code type}. False from the last instant but one on, as a range that
     * should end there ends at {@link Long#MAX_VALUE}, its open end, and holds the last instant too.
     */
    static boolean held(final Bound term, final int ts, final CdbType type) {
        if (!(term instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _))) {
            return false;
        }
        if (isBetween(function)) {
            return isColumn(args.getFirst(), ts) && beforeOpenEnd(args.get(1), type)
                    && beforeOpenEnd(args.get(2), type);
        }
        if (!Signatures.isComparison(function) || "!=".equals(function)) {
            return false;
        }
        return isColumn(args.getFirst(), ts) ? beforeOpenEnd(args.getLast(), type)
                : isColumn(args.getLast(), ts) && beforeOpenEnd(args.getFirst(), type);
    }

    private static boolean beforeOpenEnd(final Bound value, final CdbType column) {
        return value instanceof Bound.Constant(final Long v, final CdbType type) && type == column
                && v != Long.MIN_VALUE && v < Long.MAX_VALUE - 1;
    }

    /**
     * The ranges of column {@code ts} where {@code where} holds, when it is made only of {@link #exact} terms, lists of
     * known values and intervals, joined by AND and OR; null for any other condition.
     */
    static Plan.TimeRanges ranges(final Bound where, final int ts, final CdbType type, final long nowMicros) {
        final List<long[]> found = union(where, ts, type, nowMicros);
        return found == null ? null : timeRanges(found, type);
    }

    /**
     * Narrows {@code range}, a scan's {@code [from, to)}, to what those of {@code terms}, its filter's AND terms, that
     * are an OR or an IN list on column {@code ts} leave of it. Returns the parts they leave when there are several and
     * no more than {@link Plan.TimeRanges#MOST}, else null: the range alone then holds them. No part loses a row the
     * filter keeps.
     */
    static Plan.TimeRanges spans(
            final long[] range,
            final List<Bound> terms,
            final int ts,
            final CdbType type,
            final long nowMicros
    ) {
        List<long[]> parts = new ArrayList<>();
        addRange(parts, range[0], range[1] == Long.MAX_VALUE ? range[1] : range[1] - 1);
        boolean narrowed = false;
        for (final Bound term : terms) {
            final List<long[]> one = isList(term, ts) ? union(term, ts, type, nowMicros) : null;
            if (one != null) {
                parts = intersection(parts, one);
                narrowed = true;
            }
        }
        if (!narrowed) {
            return null;
        }
        if (parts.isEmpty()) {
            empty(range);
            return null;
        }
        range[0] = parts.getFirst()[0];
        range[1] = after(parts.getLast()[1]);
        return parts.size() == 1 || parts.size() > Plan.TimeRanges.MOST ? null : timeRanges(parts, type);
    }

    private static boolean isList(final Bound term, final int ts) {
        return term instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _)
                && ("or".equals(function) || "in".equals(function) && isColumn(args.getFirst(), ts));
    }

    private static Plan.TimeRanges timeRanges(final List<long[]> found, final CdbType type) {
        final long[] from = new long[found.size()];
        final long[] to = new long[found.size()];
        for (int i = 0; i < from.length; i++) {
            from[i] = found.get(i)[0];
            to[i] = found.get(i)[1];
        }
        return new Plan.TimeRanges(from, to, type == CdbType.TIMESTAMP_NS);
    }

    // the ranges, both ends in them, none empty, in order and with a gap between any two, so that there are never more
    // of them than where has terms and values; null when where has a term that is no range
    private static List<long[]> union(final Bound where, final int ts, final CdbType type, final long nowMicros) {
        final List<long[]> out = new ArrayList<>();
        if (where instanceof Bound.Constant(final Object value, final CdbType _) && Boolean.FALSE.equals(value)) {
            // IN with intervals that hold no instant
            return out;
        }
        if (!(where instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _))) {
            return null;
        }
        if ("or".equals(function)) {
            for (final Bound a : args) {
                final List<long[]> one = union(a, ts, type, nowMicros);
                if (one == null) {
                    return null;
                }
                out.addAll(one);
            }
            return merged(out);
        }
        if ("and".equals(function)) {
            List<long[]> both = List.of(new long[] {Long.MIN_VALUE, Long.MAX_VALUE});
            for (final Bound a : args) {
                final List<long[]> one = union(a, ts, type, nowMicros);
                if (one == null) {
                    return null;
                }
                both = intersection(both, one);
            }
            return both;
        }
        if ("in".equals(function) && isColumn(args.getFirst(), ts)) {
            for (final Bound a : args.subList(1, args.size())) {
                final Long value = longValue(type, a, nowMicros);
                if (value == null) {
                    return null;
                }
                addRange(out, value, value);
            }
            return merged(out);
        }
        if (!exact(where, ts, type, nowMicros, new long[] {Long.MIN_VALUE, Long.MAX_VALUE})) {
            return null;
        }
        if (isBetween(function)) {
            final long one = longValue(type, args.get(1), nowMicros);
            final long other = longValue(type, args.get(2), nowMicros);
            if ("between".equals(function)) {
                addRange(out, one, other);
            } else {
                addRange(out, Math.min(one, other), Math.max(one, other));
            }
            return out;
        }
        final boolean onLeft = isColumn(args.getFirst(), ts);
        final long value = longValue(type, onLeft ? args.getLast() : args.getFirst(), nowMicros);
        switch (onLeft ? function : flip(function)) {
            case ">" -> {
                if (value < Long.MAX_VALUE) {
                    addRange(out, value + 1, Long.MAX_VALUE);
                }
            }
            case ">=" -> addRange(out, value, Long.MAX_VALUE);
            // above MIN_VALUE, which is NULL and no value
            case "<" -> addRange(out, Long.MIN_VALUE, value - 1);
            case "<=" -> addRange(out, Long.MIN_VALUE, value);
            default -> addRange(out, value, value);
        }
        return out;
    }

    // where both lists hold, each in order with gaps: a gap of either is one of the result, so it has them too
    private static List<long[]> intersection(final List<long[]> one, final List<long[]> other) {
        final List<long[]> out = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < one.size() && j < other.size()) {
            final long[] left = one.get(i);
            final long[] right = other.get(j);
            addRange(out, Math.max(left[0], right[0]), Math.min(left[1], right[1]));
            if (left[1] < right[1]) {
                i++;
            } else {
                j++;
            }
        }
        return out;
    }

    // ranges in any order as the fewest that hold the same instants, in order; sorts the list it is given
    private static List<long[]> merged(final List<long[]> ranges) {
        ranges.sort(Comparator.comparingLong(range -> range[0]));
        final List<long[]> out = new ArrayList<>();
        for (final long[] range : ranges) {
            final long[] last = out.isEmpty() ? null : out.getLast();
            if (last != null && (last[1] == Long.MAX_VALUE || range[0] <= last[1] + 1)) {
                last[1] = Math.max(last[1], range[1]);
            } else {
                out.add(range);
            }
        }
        return out;
    }

    private static void addRange(final List<long[]> out, final long from, final long to) {
        if (from <= to) {
            out.add(new long[] {from, to});
        }
    }

    private static void bound(final long[] range, final String op, final long value) {
        switch (op) {
            case ">" -> lower(range, after(value));
            case ">=" -> lower(range, value);
            case "<" -> upper(range, value);
            case "<=" -> upper(range, after(value));
            case "=" -> {
                lower(range, value);
                upper(range, after(value));
            }
            default -> {
            }
        }
    }

    /** The exclusive upper bound just past {@code value}; {@link Long#MAX_VALUE}, the open end, stays. */
    private static long after(final long value) {
        return value == Long.MAX_VALUE ? value : value + 1;
    }

    // any empty range but one at Long.MAX_VALUE, the open end, which holds the last instant
    private static void empty(final long[] range) {
        range[0] = 0;
        range[1] = 0;
    }

    static String flip(final String op) {
        return switch (op) {
            case ">" -> "<";
            case ">=" -> "<=";
            case "<" -> ">";
            case "<=" -> ">=";
            default -> op;
        };
    }

    private static void lower(final long[] range, final long value) {
        range[0] = Math.max(range[0], value);
    }

    private static void upper(final long[] range, final long value) {
        range[1] = Math.min(range[1], value);
    }

    /** Whether {@code function} is {@code BETWEEN}, which reversed bounds make empty, or its SYMMETRIC form. */
    static boolean isBetween(final String function) {
        return "between".equals(function) || "between_symmetric".equals(function);
    }

    static boolean isColumn(final Bound b, final int ts) {
        return b instanceof Bound.Column(final int index, final CdbType _) && index == ts;
    }

    /**
     * A comparison constant in the column's storage unit, or null if the raw column cannot be compared, or the constant
     * is out of its type's range: whether that value is asked for is known when the filter meets a row.
     */
    static Long longValue(final CdbType column, final Bound b, final long nowMicros) {
        try {
            return valueOf(column, b, nowMicros);
        } catch (final CdbException e) {
            if (!e.isOutOfRange()) {
                throw e;
            }
            return null;
        }
    }

    // longValue's constant; one out of its type's range is an error
    private static Long valueOf(final CdbType column, final Bound b, final long nowMicros) {
        if (column == CdbType.TIMESTAMP && b.type() == CdbType.TIMESTAMP_NS) {
            return null;
        }
        final Long value = fold(b, nowMicros);
        if (value == null || value == Long.MIN_VALUE) {
            return null;
        }
        return column == CdbType.TIMESTAMP_NS && b.type() == CdbType.TIMESTAMP
                ? Long.valueOf(Timestamps.nanosSaturated(value)) : value;
    }

    private static Long fold(final Bound b, final long nowMicros) {
        return switch (b) {
            case Bound.Constant(final Object value, final CdbType type)
                    when value instanceof final Long l && (type.isTimestamp() || type == CdbType.LONG) -> l;
            case Bound.Call(final String function, final List<Bound> args, final CdbType type) ->
                    foldCall(function, args, type, nowMicros);
            case Bound.Constant _, Bound.Column _, Bound.Agg _, Bound.WindowCall _ -> null;
        };
    }

    private static Long foldCall(
            final String function,
            final List<Bound> args,
            final CdbType type,
            final long nowMicros
    ) {
        if (type != CdbType.LONG && !type.isTimestamp()) {
            return null;
        }
        if ("now".equals(function)) {
            return nowMicros;
        }
        if ("cast".equals(function)
                && (type == CdbType.TIMESTAMP_NS || args.getFirst().type() == CdbType.TIMESTAMP_NS)) {
            final Bound input = args.getFirst();
            final Long value = fold(input, nowMicros);
            if (value == null || value == Long.MIN_VALUE) {
                return null;
            }
            if (type == CdbType.TIMESTAMP_NS && input.type() == CdbType.TIMESTAMP) {
                return Timestamps.nanosOrNull(value, 0);
            }
            if (type == CdbType.TIMESTAMP) {
                return Timestamps.microsFloor(value);
            }
            return value;
        }
        if (("dateadd".equals(function) || "wrapping_dateadd".equals(function))
                && args.getFirst() instanceof Bound.Constant(final String unit, final CdbType _)
                && args.get(1) instanceof Bound.Constant(final Long amount, final CdbType _)) {
            final Long base = fold(args.get(2), nowMicros);
            if (base == null || base == Long.MIN_VALUE || amount == Long.MIN_VALUE) {
                return null;
            }
            if (type == CdbType.TIMESTAMP) {
                return Times.dateadd(unit, amount, base, -1);
            }
            return evaluated(function, List.of(args.getFirst(), args.get(1), new Bound.Constant(base, type)), type,
                    nowMicros);
        }
        final boolean adds = "+".equals(function) || "wrapping_add".equals(function);
        if ((adds || "-".equals(function) || "wrapping_sub".equals(function)) && type.isTimestamp()
                && args.getFirst().type() == type
                && args.getLast() instanceof Bound.Constant(final Long n, final CdbType operandType)
                && operandType == CdbType.LONG) {
            final Long base = fold(args.getFirst(), nowMicros);
            if (base == null || base == Long.MIN_VALUE || n == Long.MIN_VALUE) {
                return null;
            }
            // the operator that fails out of range for a wrapping one too, which then gives no bound
            return evaluated(adds ? "+" : "-", List.of(new Bound.Constant(base, type), args.getLast()), type,
                    nowMicros);
        }
        return null;
    }

    private static long evaluated(
            final String function,
            final List<Bound> constants,
            final CdbType type,
            final long nowMicros
    ) {
        return Functions.compile(new Bound.Call(function, constants, type), nowMicros)
                .eval(new Page(new Vector[0], 1)).getLong(0);
    }
}
