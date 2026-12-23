package dev.marregui.cdb.internal.planner;

import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The {@code [from, to)} a filter allows on the designated timestamp, read from its top-level AND terms that compare
 * the timestamp column with a value known at plan time: a constant, {@code now()}, {@code dateadd} of those, a
 * timestamp plus or minus a constant. Other terms leave the range as it is; the filter itself still runs.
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
        if ("between".equals(function)) {
            final Long lo = longValue(type, args.get(1), nowMicros);
            final Long hi = longValue(type, args.get(2), nowMicros);
            if (isColumn(args.getFirst(), ts) && lo != null && hi != null) {
                // BETWEEN swaps reversed bounds, so the range is from the smaller to the larger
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

    static boolean isColumn(final Bound b, final int ts) {
        return b instanceof Bound.Column(final int index, final CdbType _) && index == ts;
    }

    /** A comparison constant in the column's storage unit, or null if the raw column cannot be compared. */
    static Long longValue(final CdbType column, final Bound b, final long nowMicros) {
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
        if ("now".equals(function) && args.isEmpty()) {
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
            if (type == CdbType.TIMESTAMP && input.type() == CdbType.TIMESTAMP_NS) {
                return Timestamps.microsFloor(value);
            }
            return value;
        }
        if ("dateadd".equals(function) && type.isTimestamp() && args.size() == 3
                && args.getFirst() instanceof Bound.Constant(final String unit, final CdbType _)
                && args.get(1) instanceof Bound.Constant(final Long amount, final CdbType _)) {
            final Long base = fold(args.get(2), nowMicros);
            if (base == null || base == Long.MIN_VALUE || amount == Long.MIN_VALUE) {
                return null;
            }
            if (type == CdbType.TIMESTAMP) {
                return Times.dateadd(unit, amount, base, -1);
            }
            final List<Bound> constants = List.of(args.getFirst(), args.get(1), new Bound.Constant(base, type));
            return Functions.compile(new Bound.Call(function, constants, type), nowMicros)
                    .eval(new Page(new Vector[0], 1)).getLong(0);
        }
        if (("+".equals(function) || "-".equals(function)) && args.size() == 2
                && type.isTimestamp() && args.getFirst().type() == type
                && args.getLast() instanceof Bound.Constant(final Long n, final CdbType operandType)
                && operandType == CdbType.LONG) {
            final Long base = fold(args.getFirst(), nowMicros);
            if (base != null && type == CdbType.TIMESTAMP_NS) {
                return "+".equals(function) ? Timestamps.addNanosOrNull(base, n)
                        : Timestamps.subtractNanosOrNull(base, n);
            }
            return base == null || base == Long.MIN_VALUE || n == Long.MIN_VALUE
                    ? null : "+".equals(function) ? base + n : base - n;
        }
        return null;
    }
}
