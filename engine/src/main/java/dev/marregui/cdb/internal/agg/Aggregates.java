package dev.marregui.cdb.internal.agg;

import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The aggregate functions of the corpus ({@code count}, {@code sum}, {@code avg}, {@code min}, {@code max},
 * {@code first}, {@code last}, {@code count_distinct}, {@code approx_percentile}, {@code percentile_disc},
 * {@code percentile_cont}, {@code approx_median}, {@code variance}, {@code stddev},
 * {@code json_array_agg}, {@code json_object_agg}, {@code array_elem_sum}, …) as
 * accumulators the grouping operators use. Each produces the type chosen by
 * {@link dev.marregui.cdb.internal.expr.Signatures}.
 */
public final class Aggregates {

    // HdrHistogram's default precision, used when approx_percentile or approx_median omits the argument
    private static final int DEFAULT_PRECISION = 1;
    // HdrHistogram takes 0 to 5 significant digits
    private static final int MAX_PRECISION = 5;

    private Aggregates() {
    }

    /**
     * The accumulator of {@code agg}. Only its first argument is a value read per row: the operator evaluates it and
     * passes it to {@link Accumulator#add}; the others (a percentile, a precision) are constants read here.
     * {@code count(*)} has no argument, and {@code count(DISTINCT x)} is {@code count_distinct(x)}.
     */
    public static Accumulator create(final Bound.Agg agg) {
        final String function = agg.function();
        final List<Bound> args = agg.args();
        if (agg.distinct() && !"count".equals(function)) {
            throw new CdbException("cannot run DISTINCT in this aggregate [function=" + function + ']', -1);
        }
        if (args.isEmpty()) {
            if ("count".equals(function)) {
                return new CountAccumulator(true);
            }
            throw new CdbException("cannot run an aggregate without its argument [function=" + function + ']', -1);
        }
        final CdbType in = args.getFirst().type();
        return switch (function) {
            case "count" -> agg.distinct() ? countDistinct(in) : new CountAccumulator(false);
            case "count_distinct" -> countDistinct(in);
            case "sum" -> switch (in) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> new LongSumAccumulator();
                case DOUBLE -> new DoubleSumAccumulator();
                default -> throw unsupported(function, in);
            };
            case "avg" -> switch (in) {
                case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE -> new AvgAccumulator();
                default -> throw unsupported(function, in);
            };
            case "stddev", "stddev_samp", "stddev_pop", "variance", "var_samp", "var_pop" -> switch (in) {
                case LONG, DOUBLE -> new VarianceAccumulator(in == CdbType.LONG,
                        !"stddev_pop".equals(function) && !"var_pop".equals(function), function.startsWith("stddev"));
                default -> throw unsupported(function, in);
            };
            case "min", "max" -> minMax(function, in);
            case "first", "last" -> new FirstLastAccumulator(in, "last".equals(function));
            case "array_elem_sum", "array_elem_avg", "array_elem_min", "array_elem_max" -> byElement(function, in);
            case "json_array_agg" -> new JsonAccumulator(false);
            case "json_object_agg" -> new JsonAccumulator(true);
            case "approx_percentile" -> percentile(function, in, fraction(function, args, 1),
                    precision(function, args, 2), true);
            case "approx_median" -> percentile(function, in, 0.5, precision(function, args, 1), true);
            case "percentile_disc" -> percentile(function, in, fraction(function, args, 1), DEFAULT_PRECISION, false);
            case "percentile_cont" -> switch (in) {
                case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE ->
                        new ContinuousPercentileAccumulator(fraction(function, args, 1));
                default -> throw unsupported(function, in);
            };
            default -> throw new CdbException("cannot run unknown aggregate [function=" + function + ']', -1);
        };
    }

    /**
     * True when {@code agg} is created, adds any row and writes its value without failing, its argument aside. That
     * holds for these, none DISTINCT and with one argument at most: a {@code count} typed as a number or a TIMESTAMP;
     * a {@code sum} of DOUBLEs or an {@code avg} of a number or a TIMESTAMP, typed as one ({@link #writeLong} and
     * {@link #writeDouble} refuse any other type); a {@code min} or {@code max} of anything but a BOOLEAN, a BINARY
     * value or an array, and a {@code first} or {@code last}, typed as its argument, or as text of a text argument, as
     * {@code Signatures} types them. Every other aggregate may fail: on its constants, its distinct values, its type
     * or, a {@code sum} of LONGs, its total.
     */
    public static boolean cannotFail(final Bound.Agg agg) {
        final List<Bound> args = agg.args();
        if (agg.distinct() || args.size() > 1) {
            return false;
        }
        final CdbType in = args.isEmpty() ? null : args.getFirst().type();
        final boolean numberOut = switch (agg.type()) {
            case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE -> true;
            case BOOLEAN, SYMBOL, VARCHAR, JSON, UUID, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> false;
        };
        return switch (agg.function()) {
            case "count" -> numberOut;
            case "sum" -> numberOut && in == CdbType.DOUBLE;
            case "avg" -> numberOut && in != null
                    && (in == CdbType.LONG || in.isTimestamp() || in == CdbType.DOUBLE);
            case "min", "max" -> in != null && in != CdbType.BOOLEAN && Vector.isKeyType(in) && keeps(in, agg.type());
            case "first", "last" -> in != null && keeps(in, agg.type());
            default -> false;
        };
    }

    /**
     * True when {@code agg}, which {@link #cannotFail} refuses, can fail on its total alone, its argument aside: a
     * {@code sum} of LONGs or timestamps, not DISTINCT, typed as a number or a TIMESTAMP. Over the same rows it fails
     * or answers alike.
     */
    public static boolean failsOnlyOnItsTotal(final Bound.Agg agg) {
        if (agg.distinct() || agg.args().size() != 1 || !"sum".equals(agg.function())) {
            return false;
        }
        final CdbType in = agg.args().getFirst().type();
        return (in == CdbType.LONG || in.isTimestamp())
                && (agg.type() == CdbType.LONG || agg.type().isTimestamp() || agg.type() == CdbType.DOUBLE);
    }

    /** Writes {@code value}, LONG's NULL for NULL, to {@code out[row]}, converted to the vector's type. */
    static void writeLong(final long value, final Vector out, final int row) {
        switch (out.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> out.setLong(row, value);
            case DOUBLE -> out.setDouble(row, value == Vector.NULL_LONG ? Double.NaN : value);
            default -> throw new CdbException("cannot write a number as text [type=" + out.type + ']', -1);
        }
    }

    /** Writes {@code value}, NaN for NULL, to {@code out[row]}, converted to the vector's type. */
    static void writeDouble(final double value, final Vector out, final int row) {
        switch (out.type) {
            case DOUBLE -> out.setDouble(row, value);
            case LONG, TIMESTAMP, TIMESTAMP_NS ->
                    out.setLong(row, Double.isNaN(value) ? Vector.NULL_LONG : (long) value);
            default -> throw new CdbException("cannot write a number as text [type=" + out.type + ']', -1);
        }
    }

    // a min, max, first or last of an in value writes it to a vector of out without a conversion that can fail
    private static boolean keeps(final CdbType in, final CdbType out) {
        return in == out || in.isText() && out.isText();
    }

    private static Accumulator byElement(final String function, final CdbType in) {
        if (!in.isArray()) {
            throw unsupported(function, in);
        }
        final boolean doubles = in == CdbType.DOUBLE_ARRAY;
        return new ArrayElementAccumulator(in, switch (function) {
            case "array_elem_sum" -> doubles ? DoubleSumAccumulator::new : LongSumAccumulator::new;
            case "array_elem_avg" -> AvgAccumulator::new;
            default -> {
                final boolean max = "array_elem_max".equals(function);
                yield doubles ? () -> new DoubleMinMaxAccumulator(max) : () -> new LongMinMaxAccumulator(max);
            }
        });
    }

    private static Accumulator countDistinct(final CdbType in) {
        if (!Vector.isKeyType(in)) {
            throw unsupported("count_distinct", in);
        }
        return in.isText() ? new TextCountDistinctAccumulator() : new LongCountDistinctAccumulator(in == CdbType.UUID);
    }

    private static double fraction(final String function, final List<Bound> args, final int index) {
        if (args.size() <= index) {
            throw new CdbException("cannot run a percentile without its fraction [function=" + function + ']', -1);
        }
        final double p = constant(function, args.get(index));
        if (!(p >= 0.0 && p <= 1.0)) {
            throw new CdbException("cannot take a percentile outside [0, 1] [function=" + function + ", percentile="
                    + p + ']', -1);
        }
        return p;
    }

    private static double constant(final String function, final Bound arg) {
        if (arg instanceof Bound.Constant(Object value, CdbType _) && value instanceof Number n) {
            return n.doubleValue();
        }
        throw new CdbException("cannot take a non-constant aggregate argument [function=" + function + ']', -1);
    }

    private static Accumulator minMax(final String function, final CdbType in) {
        final boolean max = "max".equals(function);
        return switch (in) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> new LongMinMaxAccumulator(max);
            case DOUBLE -> new DoubleMinMaxAccumulator(max);
            case SYMBOL, VARCHAR, JSON -> new TextMinMaxAccumulator(max);
            case UUID -> new UuidMinMaxAccumulator(max);
            case BOOLEAN, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw unsupported(function, in);
        };
    }

    private static Accumulator percentile(
            final String function,
            final CdbType in,
            final double fraction,
            final int precision,
            final boolean approximate
    ) {
        return switch (in) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> new LongPercentileAccumulator(fraction, approximate ? precision : -1);
            case DOUBLE -> new DoublePercentileAccumulator(fraction);
            default -> throw unsupported(function, in);
        };
    }

    private static int precision(final String function, final List<Bound> args, final int index) {
        if (args.size() <= index) {
            return DEFAULT_PRECISION;
        }
        final double precision = constant(function, args.get(index));
        if (precision != Math.rint(precision) || precision < 0 || precision > MAX_PRECISION) {
            throw new CdbException("cannot take a precision outside 0 to 5 [function=" + function + ", precision="
                    + precision + ']', -1);
        }
        return (int) precision;
    }

    private static CdbException unsupported(final String function, final CdbType in) {
        return new CdbException("cannot run aggregate on this type [function=" + function + ", type=" + in + ']', -1);
    }
}
