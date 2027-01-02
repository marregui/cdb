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
 * zero gives NULL (NaN for DOUBLE). The operands meet in DOUBLE when either is DOUBLE or the result is; otherwise in
 * longs, TIMESTAMP and LONG alike. As in PostgreSQL, a LONG or a timestamp out of its range is an error
 * ({@link OutOfRange}), {@link Long#MIN_VALUE}, which reads as NULL, included; {@code round(x)} takes a tie to the even
 * neighbour, and a tie written in the statement away from zero. {@code round(x, scale)} of a value too large for
 * QuestDB's arithmetic is right here, saturated or a digit off there.
 */
final class Arithmetic {

    static final int ADD = 0;
    static final int SUB = 1;
    static final int MUL = 2;
    static final int DIV = 3;
    static final int MOD = 4;
    /**
     * Added to an operator, its LONG and TIMESTAMP results wrap and its TIMESTAMP_NS sums and differences are NULL
     * where they leave the range: what the operators gave before they failed there, which a stored view may still read.
     */
    static final int WRAPS = 8;

    // 2^53: from here on a double no longer holds every whole number, so the digits read off a value scaled past it are
    // noise, and the value is rounded in decimal instead
    private static final double EXACT_RANGE = 0x1p53;
    // added to a long in the range of an int, it leaves the high half zero, and to no other
    private static final long INT_RANGE = 1L << 31;
    // QuestDB's Numbers.roundHalfUp tolerance, kept so that 1.005 rounds to 1.01 as it does there
    private static final double TOLERANCE = 1E-15;
    // 2^52: every double from here on is a whole number
    private static final double WHOLE = 0x1p52;
    private static final String SYMBOLS = "+-*/%";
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
        final boolean mixedDifference = (op & ~WRAPS) == SUB && left.type().isTimestamp() && right.type().isTimestamp()
                && left.type() != right.type();
        final boolean leftMicros = left.type() == CdbType.TIMESTAMP;
        final VectorFn a = Cast.arg(left, mixedDifference ? left.type() : operands, nowMicros);
        final VectorFn b = Cast.arg(right, mixedDifference ? right.type() : operands, nowMicros);
        final Vector out = Vector.of(natural, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector x = a.eval(page);
            final Vector y = b.eval(page);
            final int n = page.size;
            final long over = mixedDifference ? subtractMixed(x, y, out, n, leftMicros) : switch (op & ~WRAPS) {
                case ADD -> add(x, y, out, n);
                case SUB -> subtract(x, y, out, n);
                case MUL -> multiply(x, y, out, n);
                default -> divide(op & ~WRAPS, x, y, out, n);
            };
            if (over < 0L) {
                leaveRange(op, x, y, out, n, mixedDifference, operands == CdbType.TIMESTAMP_NS);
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
     * {@code round(x)}: a tie goes to the even neighbour, or away from zero when {@code x} is a number the statement
     * writes, which PostgreSQL holds as a decimal; {@code round(x, scale)}: half away from zero, as QuestDB's.
     */
    static VectorFn round(final List<Bound> args, final CdbType type, final long nowMicros) {
        final Bound value = args.getFirst();
        final VectorFn a = args.size() == 1 && isWrittenDouble(value) ? wholes(value, nowMicros)
                : Cast.arg(value, CdbType.DOUBLE, nowMicros);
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

    /**
     * LONG and TIMESTAMP arithmetic: NULL for a NULL operand or a zero divisor; an error out of range, unless
     * {@code op} {@link #WRAPS}.
     */
    static long longOp(final int op, final long a, final long b) {
        if (a == Vector.NULL_LONG || b == Vector.NULL_LONG) {
            return Vector.NULL_LONG;
        }
        final int operator = op & ~WRAPS;
        final long result = switch (operator) {
            case ADD -> a + b;
            case SUB -> a - b;
            case MUL -> a * b;
            default -> quotient(operator, a, b);
        };
        if (operator == op && overflow(op, a, b, result) < 0L) {
            throw OutOfRange.of(CdbType.LONG, symbol(op), a, b);
        }
        return result;
    }

    static double doubleOp(final int op, final double a, final double b) {
        return switch (op & ~WRAPS) {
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
        return Math.rint(value);
    }

    /**
     * True when {@code arg} is a number the statement writes without the type DOUBLE: a constant, or an expression of
     * constants alone. The planner puts a cast from DOUBLE to DOUBLE around one that has the type.
     */
    static boolean isWrittenDouble(final Bound arg) {
        return arg.type() == CdbType.DOUBLE && isWritten(arg) && !Functions.canLeaveRange(arg);
    }

    /** The whole number nearest to {@code arg}, which {@link #isWrittenDouble}, a tie away from zero. */
    static VectorFn wholes(final Bound arg, final long nowMicros) {
        final VectorFn written = Functions.compile(arg, nowMicros);
        final Vector out = Vector.of(CdbType.DOUBLE, Page.CAPACITY);
        return page -> {
            final Vector values = written.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                out.setDouble(i, awayFromZero(values.getDouble(i)));
            }
            return out;
        };
    }

    /** {@code round(x)} as it was before it took a tie to the even neighbour: up. For a stored view made then. */
    static VectorFn roundHalfUp(final Bound arg, final CdbType type, final long nowMicros) {
        final VectorFn a = Cast.arg(arg, CdbType.DOUBLE, nowMicros);
        final Vector out = Vector.of(CdbType.DOUBLE, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector values = a.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                final double value = values.getDouble(i);
                // from 2^52 on a double has no fraction to round, and from 2^63 on Math.round saturates
                out.setDouble(i, Double.isInfinite(value) ? Double.NaN
                        : Math.abs(value) < WHOLE ? Math.round(value) : value);
            }
            return out;
        }, CdbType.DOUBLE, type);
    }

    /** QuestDB's {@code Numbers.roundHalfUp}: NaN for a NULL value or scale, or a scale outside (-18, 16). */
    static double roundHalfUp(final double value, final long scale) {
        if (Double.isNaN(value) || Double.isInfinite(value) || scale == Vector.NULL_LONG
                || !(scale < MAX_POWER - 2 && scale > -MAX_POWER)) {
            return Double.NaN;
        }
        final double magnitude = Math.abs(value);
        final double rounded = scale > 0 ? roundPositive(magnitude, (int) scale)
                : roundNegative(magnitude, (int) -scale);
        return Math.copySign(rounded, value);
    }

    /*
     * The loops below give the bits of every row's overflow in one long, negative when a row's result left the range,
     * and NULL for a NULL operand; those of +, - and * do not branch on a row's values. A page is first computed
     * with a check of its operands alone: two in [-2^62, 2^62), where x ^ x << 1 is not negative, have a sum and a
     * difference in range, and two in [-2^31, 2^31) a product. NULL is in neither, so a page with one, or with a wider
     * operand, is computed again with each row's own check. x & -x is negative for MIN_VALUE, the NULL, alone.
     */

    private static long add(final Vector x, final Vector y, final Vector out, final int n) {
        long wide = 0L;
        for (int i = 0; i < n; i++) {
            final long a = x.getLong(i);
            final long b = y.getLong(i);
            final long sum = a + b;
            out.setLong(i, sum);
            // the sum of -2^62 and itself is the NULL
            wide |= a ^ a << 1 | b ^ b << 1 | sum & -sum;
        }
        return wide >= 0L ? 0L : addWide(x, y, out, n);
    }

    private static long addWide(final Vector x, final Vector y, final Vector out, final int n) {
        long over = 0L;
        for (int i = 0; i < n; i++) {
            final long a = x.getLong(i);
            final long b = y.getLong(i);
            final long sum = a + b;
            final long isNull = (a & -a | b & -b) >> 63;
            out.setLong(i, sum & ~isNull | isNull << 63);
            over |= overflow(ADD, a, b, sum) & ~isNull;
        }
        return over;
    }

    private static long subtract(final Vector x, final Vector y, final Vector out, final int n) {
        long wide = 0L;
        for (int i = 0; i < n; i++) {
            final long a = x.getLong(i);
            final long b = y.getLong(i);
            out.setLong(i, a - b);
            wide |= a ^ a << 1 | b ^ b << 1;
        }
        return wide >= 0L ? 0L : subtractWide(x, y, out, n);
    }

    private static long subtractWide(final Vector x, final Vector y, final Vector out, final int n) {
        long over = 0L;
        for (int i = 0; i < n; i++) {
            final long a = x.getLong(i);
            final long b = y.getLong(i);
            final long difference = a - b;
            final long isNull = (a & -a | b & -b) >> 63;
            out.setLong(i, difference & ~isNull | isNull << 63);
            over |= overflow(SUB, a, b, difference) & ~isNull;
        }
        return over;
    }

    private static long multiply(final Vector x, final Vector y, final Vector out, final int n) {
        long wide = 0L;
        for (int i = 0; i < n; i++) {
            final long a = x.getLong(i);
            final long b = y.getLong(i);
            out.setLong(i, a * b);
            wide |= a + INT_RANGE | b + INT_RANGE;
        }
        return wide >>> Integer.SIZE == 0L ? 0L : multiplyWide(x, y, out, n);
    }

    private static long multiplyWide(final Vector x, final Vector y, final Vector out, final int n) {
        long over = 0L;
        for (int i = 0; i < n; i++) {
            final long a = x.getLong(i);
            final long b = y.getLong(i);
            final long product = a * b;
            final long isNull = (a & -a | b & -b) >> 63;
            out.setLong(i, product & ~isNull | isNull << 63);
            over |= overflow(MUL, a, b, product) & ~isNull;
        }
        return over;
    }

    // a quotient or a remainder of two longs that are not NULL is in range
    private static long divide(final int op, final Vector x, final Vector y, final Vector out, final int n) {
        for (int i = 0; i < n; i++) {
            final long a = x.getLong(i);
            final long b = y.getLong(i);
            out.setLong(i, a == Vector.NULL_LONG || b == Vector.NULL_LONG ? Vector.NULL_LONG : quotient(op, a, b));
        }
        return 0L;
    }

    private static long subtractMixed(
            final Vector x,
            final Vector y,
            final Vector out,
            final int n,
            final boolean leftMicros
    ) {
        long over = 0L;
        for (int i = 0; i < n; i++) {
            final long a = x.getLong(i);
            final long b = y.getLong(i);
            final long difference = leftMicros ? subtractNanosFromMicros(a, b) : -subtractNanosFromMicros(b, a);
            out.setLong(i, difference);
            over |= difference & -difference & ~((a & -a | b & -b) >> 63);
        }
        return over;
    }

    /**
     * What a page does of which a row's result left the range: it fails for the first such row, or under
     * {@link #WRAPS} keeps the wrapped results, a TIMESTAMP_NS sum or difference as NULL.
     */
    private static void leaveRange(
            final int op,
            final Vector x,
            final Vector y,
            final Vector out,
            final int n,
            final boolean mixedDifference,
            final boolean nanos
    ) {
        final int operator = op & ~WRAPS;
        for (int i = 0; i < n; i++) {
            final long a = x.getLong(i);
            final long b = y.getLong(i);
            final long result = out.getLong(i);
            final boolean left = a != Vector.NULL_LONG && b != Vector.NULL_LONG
                    && (mixedDifference ? result == Vector.NULL_LONG : overflow(operator, a, b, result) < 0L);
            if (left && operator == op) {
                throw OutOfRange.of(out.type, symbol(op), a, b);
            }
            if (left && nanos && operator != MUL) {
                out.setLong(i, Vector.NULL_LONG);
            }
        }
    }

    // negative when the result of two operands that are not NULL left the range, or is the one value that reads as NULL
    private static long overflow(final int op, final long a, final long b, final long result) {
        return switch (op) {
            case ADD -> (a ^ result) & (b ^ result) | result & -result;
            case SUB -> (a ^ b) & (a ^ result) | result & -result;
            case MUL -> {
                // the high half of a product in range is its sign
                final long high = Math.multiplyHigh(a, b) ^ result >> 63;
                yield high | -high | result & -result;
            }
            default -> 0L;
        };
    }

    private static double awayFromZero(final double value) {
        final double magnitude = Math.abs(value);
        // neither NaN nor a value without a fraction
        if (!(magnitude < WHOLE)) {
            return value;
        }
        final double floor = Math.floor(magnitude);
        final double whole = magnitude - floor >= 0.5 ? floor + 1.0 : floor;
        // a decimal has no -0
        return value < 0.0 ? 0.0 - whole : whole;
    }

    private static long quotient(final int op, final long a, final long b) {
        return switch (op) {
            case DIV -> b == 0 ? Vector.NULL_LONG : a / b;
            case MOD -> b == 0 ? Vector.NULL_LONG : a % b;
            default -> throw new IllegalArgumentException("unknown arithmetic operator [op=" + op + "]");
        };
    }

    private static String symbol(final int op) {
        return SYMBOLS.substring(op, op + 1);
    }

    private static boolean isTyped(final Bound.Call call) {
        return "cast".equals(call.function()) && call.args().getFirst().type() == call.type();
    }

    private static boolean isWritten(final Bound b) {
        return b instanceof Bound.Constant(final Object value, final CdbType _) && !(value instanceof Bound.Subquery)
                || b instanceof final Bound.Call call && !isTyped(call) && Functions.neverFails(call)
                        && Functions.rowLocal(call) && call.args().stream().allMatch(Arithmetic::isWritten);
    }

    // Subtract in the coarser unit first so an out-of-range instant can still yield a representable duration.
    private static long subtractNanosFromMicros(final long micros, final long nanos) {
        if (micros == Vector.NULL_LONG || nanos == Vector.NULL_LONG) {
            return Vector.NULL_LONG;
        }
        final long wholeMicros = Timestamps.microsFloor(nanos);
        final long deltaMicros = micros - wholeMicros;
        if (((micros ^ wholeMicros) & (micros ^ deltaMicros)) < 0) {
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
