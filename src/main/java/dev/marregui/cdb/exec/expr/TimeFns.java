package dev.marregui.cdb.exec.expr;

import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.exec.Page;
import dev.marregui.cdb.exec.Vector;
import dev.marregui.cdb.plan.Bound;

/**
 * The TIMESTAMP functions, with QuestDB's units and results. {@code dateadd} and {@code datediff} take {@code y M w d h
 * m s T u} (T milliseconds, u microseconds); month steps clamp the day to the month's end; {@code datediff} is the
 * absolute difference, truncated. {@code timestamp_floor} takes an optional stride and {@code M y w d h m s T U},
 * aligned to the epoch; {@code date_trunc} takes the unit's name. A NULL operand gives NULL. Units are constants.
 */
final class TimeFns {

    /** The units {@code dateadd} takes, one character each. */
    static final String DATEADD_UNITS = "yMwdhmsTu";

    private TimeFns() {
    }

    static VectorFn dateAdd(final List<Bound> args, final CdbType type, final long nowMicros) {
        final char unit = unit(Functions.constantText(args.get(0), "dateadd"), DATEADD_UNITS, "dateadd");
        final VectorFn amounts = Cast.arg(args.get(1), CdbType.LONG, nowMicros);
        final VectorFn timestamps = Cast.arg(args.get(2), CdbType.TIMESTAMP, nowMicros);
        final Vector out = Vector.of(CdbType.TIMESTAMP, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector amount = amounts.eval(page);
            final Vector micros = timestamps.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                if (amount.getLong(i) == Vector.NULL_LONG || micros.getLong(i) == Vector.NULL_LONG) {
                    out.setLong(i, Vector.NULL_LONG);
                } else {
                    out.setLong(i, switch (unit) {
                        case 'y' -> Civil.addMonths(micros.getLong(i), amount.getLong(i) * 12);
                        case 'M' -> Civil.addMonths(micros.getLong(i), amount.getLong(i));
                        default -> micros.getLong(i) + amount.getLong(i) * fixedMicros(unit);
                    });
                }
            }
            return out;
        }, CdbType.TIMESTAMP, type);
    }

    static VectorFn dateDiff(final List<Bound> args, final CdbType type, final long nowMicros) {
        final char unit = unit(Functions.constantText(args.get(0), "datediff"), "yMwdhmsTu", "datediff");
        final VectorFn left = Cast.arg(args.get(1), CdbType.TIMESTAMP, nowMicros);
        final VectorFn right = Cast.arg(args.get(2), CdbType.TIMESTAMP, nowMicros);
        final Vector out = Vector.of(CdbType.LONG, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector a = left.eval(page);
            final Vector b = right.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                if (a.getLong(i) == Vector.NULL_LONG || b.getLong(i) == Vector.NULL_LONG) {
                    out.setLong(i, Vector.NULL_LONG);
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
        final char unit = unit(spec.isEmpty() ? spec : spec.substring(spec.length() - 1), "MywdhmsTU", "timestamp_floor");
        return floor(Cast.arg(args.get(1), CdbType.TIMESTAMP, nowMicros), unit, stride, type);
    }

    static VectorFn dateTrunc(final List<Bound> args, final CdbType type, final long nowMicros) {
        final String name = Functions.constantText(args.get(0), "date_trunc");
        final VectorFn timestamps = Cast.arg(args.get(1), CdbType.TIMESTAMP, nowMicros);
        return switch (name) {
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
        final Vector out = Vector.of(CdbType.TIMESTAMP, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector micros = timestamps.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                final long t = micros.getLong(i);
                if (t == Vector.NULL_LONG) {
                    out.setLong(i, Vector.NULL_LONG);
                } else {
                    out.setLong(i, switch (unit) {
                        case 'M' -> Civil.floorMonths(t, stride);
                        case 'y' -> Civil.floorYears(t, stride);
                        case 'w' -> Civil.floorWeeks(t, stride);
                        default -> Civil.floorFixed(t, stride * fixedMicros(unit));
                    });
                }
            }
            return out;
        }, CdbType.TIMESTAMP, type);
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
}
