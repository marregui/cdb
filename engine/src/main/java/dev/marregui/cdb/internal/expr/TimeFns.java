package dev.marregui.cdb.internal.expr;

import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Civil;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The TIMESTAMP functions, with QuestDB's units and results. {@code dateadd} and {@code datediff} take {@code y M w d h
 * m s T u} (T milliseconds, u microseconds); month steps clamp the day to the month's end; {@code datediff} is the
 * absolute difference, truncated. {@code timestamp_floor} takes an optional stride and {@code M y w d h m s T U},
 * aligned to the epoch; {@code date_trunc} takes the unit's name. For TIMESTAMP_NS only, all three also take
 * {@code n} (nanoseconds) and {@code date_trunc} takes {@code nanosecond}. A NULL operand gives NULL; a {@code dateadd}
 * out of its type's range is an error. Units are constants.
 */
final class TimeFns {

    /** The units {@code dateadd} takes, one character each. */
    static final String DATEADD_UNITS = "yMwdhmsTu";

    // no two instants are more months apart: 2^64 microseconds at 30.436875 days a month
    private static final long MAX_MONTHS = 7_014_648L;

    private TimeFns() {
    }

    /**
     * {@code dateadd}. Out of range it fails or, with {@code wraps}, answers as it did before it failed: a TIMESTAMP
     * comes round and a TIMESTAMP_NS is NULL.
     */
    static VectorFn dateAdd(
            final List<Bound> args,
            final boolean wraps,
            final CdbType type,
            final long nowMicros
    ) {
        final boolean nanos = type == CdbType.TIMESTAMP_NS;
        final char unit = unit(Functions.constantText(args.get(0), "dateadd"),
                nanos ? DATEADD_UNITS + "n" : DATEADD_UNITS, "dateadd");
        final VectorFn amounts = Cast.arg(args.get(1), CdbType.LONG, nowMicros);
        final VectorFn timestamps = Cast.arg(args.get(2), type, nowMicros);
        final Vector out = Vector.of(type, Page.CAPACITY);
        return page -> {
            final Vector amount = amounts.eval(page);
            final Vector times = timestamps.eval(page);
            long left = 0L;
            for (int i = 0, n = page.size; i < n; i++) {
                final long time = times.getLong(i);
                final long count = amount.getLong(i);
                if (count == Vector.NULL_LONG || time == Vector.NULL_LONG) {
                    out.setLong(i, Vector.NULL_LONG);
                } else {
                    final long shifted = nanos ? addNanos(unit, count, time)
                            : wraps ? addWrapping(unit, count, time) : addMicros(unit, count, time);
                    out.setLong(i, shifted);
                    // negative for NULL alone
                    left |= shifted & -shifted;
                }
            }
            if (left < 0L && !wraps) {
                throw outOfRange(amount, times, out);
            }
            return out;
        };
    }

    static VectorFn dateDiff(final List<Bound> args, final CdbType type, final long nowMicros) {
        final CdbType domain = Cast.common(args.get(1).type(), args.get(2).type());
        final boolean nanos = domain == CdbType.TIMESTAMP_NS;
        final char unit = unit(Functions.constantText(args.get(0), "datediff"),
                nanos ? DATEADD_UNITS + "n" : DATEADD_UNITS, "datediff");
        final VectorFn left = Cast.arg(args.get(1), domain, nowMicros);
        final VectorFn right = Cast.arg(args.get(2), domain, nowMicros);
        final Vector out = Vector.of(CdbType.LONG, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector a = left.eval(page);
            final Vector b = right.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                if (a.getLong(i) == Vector.NULL_LONG || b.getLong(i) == Vector.NULL_LONG) {
                    out.setLong(i, Vector.NULL_LONG);
                } else if (nanos) {
                    out.setLong(i, diffNanos(unit, a.getLong(i), b.getLong(i)));
                } else {
                    out.setLong(i, switch (unit) {
                        case 'y' -> Civil.monthsBetween(a.getLong(i), b.getLong(i)) / 12;
                        case 'M' -> Civil.monthsBetween(a.getLong(i), b.getLong(i));
                        default -> Math.abs(a.getLong(i) - b.getLong(i)) / fixedMicros(unit);
                    });
                }
            }
            return out;
        }, CdbType.LONG, type);
    }

    static VectorFn timestampFloor(final List<Bound> args, final CdbType type, final long nowMicros) {
        final String spec = Functions.constantText(args.get(0), "timestamp_floor");
        final long stride = stride(spec);
        final String units = type == CdbType.TIMESTAMP_NS ? "MywdhmsTUn" : "MywdhmsTU";
        final char unit = unit(spec.substring(spec.length() - 1), units, "timestamp_floor");
        return floor(Cast.arg(args.get(1), type, nowMicros), unit, stride, type);
    }

    static VectorFn dateTrunc(final List<Bound> args, final CdbType type, final long nowMicros) {
        final String name = Functions.constantText(args.get(0), "date_trunc");
        final VectorFn timestamps = Cast.arg(args.get(1), type, nowMicros);
        return switch (name) {
            case "nanosecond" -> {
                if (type != CdbType.TIMESTAMP_NS) {
                    throw new CdbException("unknown date_trunc unit [unit=" + name + "]", -1);
                }
                yield timestamps;
            }
            case "microsecond" -> floor(timestamps, 'U', 1, type);
            case "millisecond" -> floor(timestamps, 'T', 1, type);
            case "second" -> floor(timestamps, 's', 1, type);
            case "minute" -> floor(timestamps, 'm', 1, type);
            case "hour" -> floor(timestamps, 'h', 1, type);
            case "day" -> floor(timestamps, 'd', 1, type);
            case "week" -> floor(timestamps, 'w', 1, type);
            case "month" -> floor(timestamps, 'M', 1, type);
            case "quarter" -> floor(timestamps, 'M', 3, type);
            case "year" -> floor(timestamps, 'y', 1, type);
            default -> throw new CdbException("unknown date_trunc unit [unit=" + name + "]", -1);
        };
    }

    static VectorFn hour(final Bound arg, final CdbType type, final long nowMicros) {
        final VectorFn timestamps = Cast.arg(arg, CdbType.TIMESTAMP, nowMicros);
        final Vector out = Vector.of(CdbType.LONG, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector micros = timestamps.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                out.setLong(i, micros.getLong(i) == Vector.NULL_LONG
                        ? Vector.NULL_LONG
                        : Math.floorMod(micros.getLong(i), Civil.DAY_MICROS) / Civil.HOUR_MICROS);
            }
            return out;
        }, CdbType.LONG, type);
    }

    static VectorFn now(final CdbType type, final long nowMicros) {
        final Vector out = Vector.of(CdbType.TIMESTAMP, Page.CAPACITY);
        for (int i = 0; i < Page.CAPACITY; i++) {
            out.setLong(i, nowMicros);
        }
        return Cast.exact(_ -> out, CdbType.TIMESTAMP, type);
    }

    private static VectorFn floor(final VectorFn timestamps, final char unit, final long stride, final CdbType type) {
        final boolean nanos = type == CdbType.TIMESTAMP_NS;
        final Vector out = Vector.of(type, Page.CAPACITY);
        final long width;
        try {
            width = Math.multiplyExact(stride, fixedMicros(unit));
        } catch (final ArithmeticException e) {
            throw floorOverflow(stride, unit, e);
        }
        return page -> {
            final Vector times = timestamps.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                final long time = times.getLong(i);
                if (time == Vector.NULL_LONG) {
                    out.setLong(i, Vector.NULL_LONG);
                } else if (unit == 'n') {
                    out.setLong(i, Timestamps.floorNanos(time, stride));
                } else {
                    final long micros = nanos ? Timestamps.microsFloor(time) : time;
                    final long floorMicros;
                    try {
                        floorMicros = switch (unit) {
                            case 'M' -> Civil.floorMonths(micros, stride);
                            case 'y' -> Civil.floorYears(micros, stride);
                            case 'w' -> Civil.floorWeeks(micros, width);
                            default -> Civil.floorFixed(micros, width);
                        };
                    } catch (final ArithmeticException e) {
                        throw floorOverflow(stride, unit, e);
                    }
                    out.setLong(i, nanos ? Timestamps.nanosSaturated(floorMicros) : floorMicros);
                }
            }
            return out;
        };
    }

    private static CdbException floorOverflow(final long stride, final char unit, final ArithmeticException cause) {
        final CdbException failure = CdbException.timeOutOfRange(
                "cannot calculate timestamp_floor [stride=" + stride + unit + ']', -1);
        failure.initCause(cause);
        return failure;
    }

    /** A TIMESTAMP shifted by {@code amount} units; NULL when the result leaves the microsecond range. */
    private static long addMicros(final char unit, final long amount, final long micros) {
        try {
            if (unit != 'y' && unit != 'M') {
                return Math.addExact(micros, Math.multiplyExact(amount, fixedMicros(unit)));
            }
            final long months = unit == 'y' ? Math.multiplyExact(amount, 12) : amount;
            if (months < -MAX_MONTHS || months > MAX_MONTHS) {
                return Vector.NULL_LONG;
            }
            final long shifted = Civil.addMonths(micros, months);
            // a shift of at most the whole range that wrapped went the other way
            return months < 0 ? shifted > micros ? Vector.NULL_LONG : shifted
                    : shifted < micros ? Vector.NULL_LONG : shifted;
        } catch (final ArithmeticException _) {
            return Vector.NULL_LONG;
        }
    }

    /** A TIMESTAMP_NS shifted by {@code amount} units; NULL when the result leaves the nanosecond range. */
    private static long addNanos(final char unit, final long amount, final long nanos) {
        try {
            if (unit == 'n') {
                return Math.addExact(nanos, amount);
            }
            final long micros = Timestamps.microsFloor(nanos);
            final long shiftedMicros;
            if (unit == 'y' || unit == 'M') {
                final long months = unit == 'y' ? Math.multiplyExact(amount, 12) : amount;
                // The whole nanosecond range spans under 600 years; a larger shift cannot land in it.
                if (months < -7_200 || months > 7_200) {
                    return Vector.NULL_LONG;
                }
                shiftedMicros = Civil.addMonths(micros, months);
            } else {
                shiftedMicros = Math.addExact(micros, Math.multiplyExact(amount, fixedMicros(unit)));
            }
            return Timestamps.nanosOrNull(shiftedMicros, Math.floorMod(nanos, Timestamps.NANOS_PER_MICRO));
        } catch (final ArithmeticException _) {
            return Vector.NULL_LONG;
        }
    }

    // a TIMESTAMP shifted by amount units, which comes round past the range as LONG arithmetic did
    private static long addWrapping(final char unit, final long amount, final long micros) {
        return switch (unit) {
            case 'y' -> Civil.addMonths(micros, amount * 12);
            case 'M' -> Civil.addMonths(micros, amount);
            default -> micros + amount * fixedMicros(unit);
        };
    }

    private static long diffNanos(final char unit, final long leftNanos, final long rightNanos) {
        if (unit == 'M' || unit == 'y') {
            final long months = Civil.monthsBetween(Timestamps.microsFloor(leftNanos),
                    Timestamps.microsFloor(rightNanos));
            return unit == 'M' ? months : months / 12;
        }
        final long diffNanos = Math.max(leftNanos, rightNanos) - Math.min(leftNanos, rightNanos);
        if (unit == 'n') {
            return diffNanos < 0 ? Vector.NULL_LONG : diffNanos;
        }
        return Long.divideUnsigned(diffNanos, fixedMicros(unit) * Timestamps.NANOS_PER_MICRO);
    }

    private static long fixedMicros(final char unit) {
        return switch (unit) {
            case 'w' -> Civil.WEEK_MICROS;
            case 'd' -> Civil.DAY_MICROS;
            case 'h' -> Civil.HOUR_MICROS;
            case 'm' -> Civil.MINUTE_MICROS;
            case 's' -> Civil.SECOND_MICROS;
            case 'T' -> Civil.MILLI_MICROS;
            default -> 1;
        };
    }

    /** The stride before the unit letter of a {@code timestamp_floor} unit: {@code 15m} is 15, {@code m} is 1. */
    private static long stride(final String spec) {
        if (spec.length() == 1) {
            return 1;
        }
        long stride = 0;
        for (int i = 0; i < spec.length() - 1; i++) {
            final char c = spec.charAt(i);
            if (c < '0' || c > '9' || stride > Integer.MAX_VALUE) {
                throw new CdbException("invalid timestamp_floor unit [unit=" + spec + "]", -1);
            }
            stride = stride * 10 + c - '0';
        }
        if (stride == 0) {
            throw new CdbException("timestamp_floor stride must be positive [unit=" + spec + "]", -1);
        }
        return stride;
    }

    /** True when {@code unit} is one of the one-character units in {@code allowed}: a function taking them reads it. */
    static boolean isUnit(final String unit, final String allowed) {
        return unit.length() == 1 && allowed.indexOf(unit.charAt(0)) >= 0;
    }

    private static char unit(final String unit, final String allowed, final String function) {
        if (!isUnit(unit, allowed)) {
            throw new CdbException("unknown time unit [function=" + function + ", unit=" + unit + "]", -1);
        }
        return unit.charAt(0);
    }

    // the error of the first row whose shift gave NULL for operands that are not
    private static CdbException outOfRange(final Vector amount, final Vector times, final Vector out) {
        int i = 0;
        while (out.getLong(i) != Vector.NULL_LONG || amount.getLong(i) == Vector.NULL_LONG
                || times.getLong(i) == Vector.NULL_LONG) {
            i++;
        }
        return OutOfRange.of(out.type, "dateadd", times.getLong(i), amount.getLong(i));
    }
}
