package dev.marregui.cdb.internal.expr;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Arithmetic, {@code abs}, {@code round}, {@code floor} and {@code ceil}, with QuestDB's results: a NULL operand gives
 * NULL; LONG division is integer division truncated toward zero and {@code %} takes the dividend's sign; dividing by
 * zero gives NULL (NaN for DOUBLE); a LONG result that lands on {@link Long#MIN_VALUE} reads as NULL, so
 * {@code MAX + 1} is NULL. The operands meet in DOUBLE when either is DOUBLE or the result is; otherwise in longs,
 * TIMESTAMP and LONG alike. One result differs: {@code round} of a value too large for QuestDB's arithmetic is right
 * here, saturated or a digit off there.
 */
final class Arithmetic {

    static final int ADD = 0;
    static final int SUB = 1;
    static final int MUL = 2;
    static final int DIV = 3;
    static final int MOD = 4;

    // 2^53: from here on a double no longer holds every whole number, so the digits read off a value scaled past it are
    // noise, and the value is rounded in decimal instead
    private static final double EXACT_RANGE = 0x1p53;
    // QuestDB's Numbers.roundHalfUp tolerance, kept so that 1.005 rounds to 1.01 as it does there
    private static final double TOLERANCE = 1E-15;
    // 2^52: every double from here on is a whole number
    private static final double WHOLE = 0x1p52;
    // the scales roundHalfUp accepts: scale + 2 < 18 and scale > -18
    private static final int MAX_POWER = 18;
    private static final double[] POW10 = new double[MAX_POWER];
    private static final double[] POW10_NEG = new double[MAX_POWER];

    static {
        for (int i = 0; i < MAX_POWER; i++) {
            POW10[i] = Double.parseDouble("1e" + i);
            POW10_NEG[i] = Double.parseDouble("1e-" + i);
        }
    }

    private Arithmetic() {
    }

    static VectorFn binary(final int op, final List<Bound> args, final CdbType type, final long nowMicros) {
        if (type.isArray()) {
            return ArrayFns.binary(op, args, type, nowMicros);
        }
        final Bound left = args.get(0);
        final Bound right = args.get(1);
        if (type == CdbType.DOUBLE || left.type() == CdbType.DOUBLE || right.type() == CdbType.DOUBLE) {
            final VectorFn a = Cast.arg(left, CdbType.DOUBLE, nowMicros);
            final VectorFn b = Cast.arg(right, CdbType.DOUBLE, nowMicros);
            final Vector out = Vector.of(CdbType.DOUBLE, Page.CAPACITY);
            return Cast.exact(page -> {
                final Vector x = a.eval(page);
                final Vector y = b.eval(page);
                for (int i = 0, n = page.size; i < n; i++) {
                    out.setDouble(i, doubleOp(op, x.getDouble(i), y.getDouble(i)));
                }
                return out;
            }, CdbType.DOUBLE, type);
        }
        final CdbType natural = Cast.isLongs(type) ? type : CdbType.LONG;
        final CdbType operands = left.type() == CdbType.TIMESTAMP_NS || right.type() == CdbType.TIMESTAMP_NS
                ? CdbType.TIMESTAMP_NS : CdbType.LONG;
        final boolean mixedDifference = op == SUB && left.type().isTimestamp() && right.type().isTimestamp()
                && left.type() != right.type();
        final boolean leftMicros = left.type() == CdbType.TIMESTAMP;
        final VectorFn a = Cast.arg(left, mixedDifference ? left.type() : operands, nowMicros);
        final VectorFn b = Cast.arg(right, mixedDifference ? right.type() : operands, nowMicros);
        final Vector out = Vector.of(natural, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector x = a.eval(page);
            final Vector y = b.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                final long aValue = x.getLong(i);
                final long bValue = y.getLong(i);
                // TIMESTAMP_NS + and - give NULL on overflow, where longOp wraps (ADR 0020)
                if (mixedDifference) {
                    out.setLong(i, leftMicros ? subtractNanosFromMicros(aValue, bValue)
                            : -subtractNanosFromMicros(bValue, aValue));
                } else if (operands == CdbType.TIMESTAMP_NS && op == ADD) {
                    out.setLong(i, Timestamps.addNanosOrNull(aValue, bValue));
                } else if (operands == CdbType.TIMESTAMP_NS && op == SUB) {
                    out.setLong(i, Timestamps.subtractNanosOrNull(aValue, bValue));
                } else {
                    out.setLong(i, longOp(op, aValue, bValue));
                }
            }
            return out;
        }, natural, type);
    }

    /**
     * {@code floor(x)}, or {@code ceil(x)} when {@code up}: a DOUBLE for every argument, as in QuestDB, so a LONG past
     * 2^53 is the nearest DOUBLE.
     */
    static VectorFn floorOrCeil(final Bound arg, final boolean up, final CdbType type, final long nowMicros) {
        final VectorFn a = Cast.arg(arg, CdbType.DOUBLE, nowMicros);
        final Vector out = Vector.of(CdbType.DOUBLE, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector in = a.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                final double value = in.getDouble(i);
                out.setDouble(i, up ? Math.ceil(value) : Math.floor(value));
            }
            return out;
        }, CdbType.DOUBLE, type);
    }

    static VectorFn negate(final Bound arg, final CdbType type, final long nowMicros) {
        final CdbType natural = arg.type() == CdbType.DOUBLE ? CdbType.DOUBLE : Cast.isLongs(type) ? type
                : CdbType.LONG;
        final VectorFn a = Cast.arg(arg, natural, nowMicros);
        final Vector out = Vector.of(natural, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector in = a.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                if (natural == CdbType.DOUBLE) {
                    out.setDouble(i, -in.getDouble(i));
                } else {
                    // -MIN_VALUE is MIN_VALUE: NULL stays NULL
                    out.setLong(i, -in.getLong(i));
                }
            }
            return out;
        }, natural, type);
    }

    static VectorFn abs(final Bound arg, final CdbType type, final long nowMicros) {
        final CdbType natural = arg.type() == CdbType.DOUBLE ? CdbType.DOUBLE : CdbType.LONG;
        final VectorFn a = Cast.arg(arg, natural, nowMicros);
        final Vector out = Vector.of(natural, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector in = a.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                if (natural == CdbType.DOUBLE) {
                    out.setDouble(i, Math.abs(in.getDouble(i)));
                } else {
                    // Math.abs(MIN_VALUE) is MIN_VALUE: NULL stays NULL
                    out.setLong(i, Math.abs(in.getLong(i)));
                }
            }
            return out;
        }, natural, type);
    }

    /**
     * {@code round(x)}: half up as {@link Math#round(double)}; {@code round(x, scale)}: half away from zero, as
     * QuestDB's.
     */
    static VectorFn round(final List<Bound> args, final CdbType type, final long nowMicros) {
        final VectorFn a = Cast.arg(args.get(0), CdbType.DOUBLE, nowMicros);
        final VectorFn s = args.size() > 1 ? Cast.arg(args.get(1), CdbType.LONG, nowMicros) : null;
        final Vector out = Vector.of(CdbType.DOUBLE, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector x = a.eval(page);
            final Vector scale = s == null ? null : s.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                out.setDouble(i, scale == null ? round(x.getDouble(i)) : roundHalfUp(x.getDouble(i), scale.getLong(i)));
            }
            return out;
        }, CdbType.DOUBLE, type);
    }

    /** LONG and TIMESTAMP arithmetic: NULL for a NULL operand or a zero divisor; overflow wraps. */
    static long longOp(final int op, final long a, final long b) {
        if (a == Vector.NULL_LONG || b == Vector.NULL_LONG) {
            return Vector.NULL_LONG;
        }
        return switch (op) {
            case ADD -> a + b;
            case SUB -> a - b;
            case MUL -> a * b;
            case DIV -> b == 0 ? Vector.NULL_LONG : a / b;
            case MOD -> b == 0 ? Vector.NULL_LONG : a % b;
            default -> throw new IllegalArgumentException("unknown arithmetic operator [op=" + op + "]");
        };
    }

    static double doubleOp(final int op, final double a, final double b) {
        return switch (op) {
            case ADD -> a + b;
            case SUB -> a - b;
            case MUL -> a * b;
            case DIV -> b == 0 ? Double.NaN : a / b;
            case MOD -> b == 0 ? Double.NaN : a % b;
            default -> throw new IllegalArgumentException("unknown arithmetic operator [op=" + op + "]");
        };
    }

    static double round(final double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return Double.NaN;
        }
        // from 2^52 on a double has no fraction to round, and from 2^63 on Math.round saturates
        return Math.abs(value) >= WHOLE ? value : Math.round(value);
    }

    /** QuestDB's {@code Numbers.roundHalfUp}: NaN for a NULL value or scale, or a scale outside (-18, 16). */
    static double roundHalfUp(final double value, final long scale) {
        if (Double.isNaN(value) || Double.isInfinite(value) || scale == Vector.NULL_LONG
                || !(scale + 2 < MAX_POWER && scale > -MAX_POWER)) {
            return Double.NaN;
        }
        final double magnitude = Math.abs(value);
        final double rounded = scale > 0 ? roundPositive(magnitude, (int) scale)
                : roundNegative(magnitude, (int) -scale);
        return Math.copySign(rounded, value);
    }

    // Subtract in the coarser unit first so an out-of-range instant can still yield a representable duration.
    private static long subtractNanosFromMicros(final long micros, final long nanos) {
        if (micros == Vector.NULL_LONG || nanos == Vector.NULL_LONG) {
            return Vector.NULL_LONG;
        }
        final long wholeMicros = Timestamps.microsFloor(nanos);
        final long deltaMicros = micros - wholeMicros;
        if (((micros ^ wholeMicros) & (micros ^ deltaMicros)) < 0 || deltaMicros == Vector.NULL_LONG) {
            return Vector.NULL_LONG;
        }
        final long remainderNanos = Math.floorMod(nanos, Timestamps.NANOS_PER_MICRO);
        return remainderNanos == 0 ? Timestamps.nanosOrNull(deltaMicros, 0)
                : Timestamps.nanosOrNull(deltaMicros - 1, Timestamps.NANOS_PER_MICRO - remainderNanos);
    }

    private static double roundPositive(final double value, final int scale) {
        final double scaled = (value + TOLERANCE) * POW10[scale + 2];
        if (scaled >= EXACT_RANGE) {
            return roundDecimal(value, scale);
        }
        final long digits = (long) scaled;
        if (digits % 100 < 50) {
            return (long) ((value + TOLERANCE) * POW10[scale]) / POW10[scale];
        }
        return (long) (value * POW10[scale] + 1 - TOLERANCE) / POW10[scale];
    }

    // the decimal a double prints as, rounded half up: 45035996273704.98 to 2 decimals is itself
    private static double roundDecimal(final double value, final int scale) {
        return BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).doubleValue();
    }

    private static double roundNegative(final double value, final int scale) {
        final double scaled = value * POW10_NEG[scale] * 100 + TOLERANCE;
        if (scaled >= EXACT_RANGE) {
            return roundDecimal(value, -scale);
        }
        final long digits = (long) scaled;
        if (digits % 100 < 50) {
            return (double) (long) ((value + TOLERANCE) * POW10_NEG[scale]) * POW10[scale];
        }
        return (double) (long) (value * POW10_NEG[scale] + 1 - TOLERANCE) * POW10[scale];
    }
}
