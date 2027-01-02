package dev.marregui.cdb.internal.agg;

import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Aggregate;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The accumulators of the {@link Aggregate}s, which the grouping operators use, and what can make one fail. Each
 * produces the type {@link dev.marregui.cdb.internal.expr.Signatures} chose.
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
        final Aggregate aggregate = Aggregate.of(function);
        if (aggregate == null) {
            throw new CdbException("cannot run unknown aggregate [function=" + function + ']', -1);
        }
        if (agg.distinct() && aggregate != Aggregate.COUNT) {
            throw new CdbException("cannot run DISTINCT in this aggregate [function=" + function + ']', -1);
        }
        if (args.isEmpty()) {
            if (aggregate == Aggregate.COUNT) {
                return new CountAccumulator(true);
            }
            throw new CdbException("cannot run an aggregate without its argument [function=" + function + ']', -1);
        }
        final CdbType in = args.getFirst().type();
        return switch (aggregate) {
            case COUNT -> agg.distinct() ? countDistinct(in) : new CountAccumulator(false);
            case COUNT_DISTINCT -> countDistinct(in);
            case SUM -> switch (in) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> new LongSumAccumulator();
                case DOUBLE -> new DoubleSumAccumulator();
                default -> throw unsupported(function, in);
            };
            case AVG -> switch (in) {
                case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE -> new AvgAccumulator();
                default -> throw unsupported(function, in);
            };
            case STDDEV, STDDEV_SAMP, STDDEV_POP, VARIANCE, VAR_SAMP, VAR_POP -> switch (in) {
                case LONG, DOUBLE -> new VarianceAccumulator(in == CdbType.LONG,
                        aggregate != Aggregate.STDDEV_POP && aggregate != Aggregate.VAR_POP,
                        function.startsWith("stddev"));
                default -> throw unsupported(function, in);
            };
            case MIN, MAX -> minMax(aggregate, in);
            case FIRST, LAST -> new FirstLastAccumulator(in, aggregate == Aggregate.LAST);
            case ARRAY_ELEM_SUM, ARRAY_ELEM_AVG, ARRAY_ELEM_MIN, ARRAY_ELEM_MAX -> byElement(aggregate, in);
            case JSON_ARRAY_AGG -> new JsonAccumulator(false);
            case JSON_OBJECT_AGG -> new JsonAccumulator(true);
            case APPROX_PERCENTILE -> percentile(function, in, fraction(function, args, 1),
                    precision(function, args, 2), true);
            case APPROX_MEDIAN -> percentile(function, in, 0.5, precision(function, args, 1), true);
            case PERCENTILE_DISC -> percentile(function, in, fraction(function, args, 1), DEFAULT_PRECISION, false);
            case PERCENTILE_CONT -> switch (in) {
                case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE ->
                        new ContinuousPercentileAccumulator(fraction(function, args, 1));
                default -> throw unsupported(function, in);
            };
        };
    }

    /**
     * True when {@code agg} is created, adds any row and writes its value without failing, its argument aside. No
     * DISTINCT aggregate and none with a second argument is one.
     */
    public static boolean cannotFail(final Bound.Agg agg) {
        return failure(agg) == Aggregate.Failure.NEVER;
    }

    /**
     * True when {@code agg}, which {@link #cannotFail} refuses, can fail on its total alone, its argument aside: a
     * {@code sum} of LONGs or timestamps. Over the same rows it fails or answers alike.
     */
    public static boolean failsOnlyOnItsTotal(final Bound.Agg agg) {
        return failure(agg) == Aggregate.Failure.ON_TOTAL;
    }

    /**
     * Per column of {@code columns}, whether {@code aggs} read it, and take from it, in a long range of one group,
     * {@link Vector#sum} alone where that is finite; null when there is none.
     */
    public static boolean[] summedOnly(final List<Bound.Agg> aggs, final int columns) {
        final boolean[] summed = new boolean[columns];
        final boolean[] others = new boolean[columns];
        boolean any = false;
        for (final Bound.Agg agg : aggs) {
            final Aggregate aggregate = Aggregate.of(agg.function());
            if ((aggregate == Aggregate.SUM || aggregate == Aggregate.AVG) && agg.args().size() == 1
                    && agg.args().getFirst() instanceof final Bound.Column column && column.type() == CdbType.DOUBLE) {
                summed[column.index()] = true;
            } else {
                ColumnUse.mark(agg, others);
            }
        }
        for (int c = 0; c < columns; c++) {
            summed[c] &= !others[c];
            any |= summed[c];
        }
        return any ? summed : null;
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

    private static Accumulator byElement(final Aggregate aggregate, final CdbType in) {
        if (!in.isArray()) {
            throw unsupported(aggregate.sqlName(), in);
        }
        final boolean doubles = in == CdbType.DOUBLE_ARRAY;
        return new ArrayElementAccumulator(in, switch (aggregate) {
            case ARRAY_ELEM_SUM -> doubles ? DoubleSumAccumulator::new : LongSumAccumulator::new;
            case ARRAY_ELEM_AVG -> AvgAccumulator::new;
            default -> {
                final boolean max = aggregate == Aggregate.ARRAY_ELEM_MAX;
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

    private static Aggregate.Failure failure(final Bound.Agg agg) {
        final Aggregate aggregate = Aggregate.of(agg.function());
        final List<Bound> args = agg.args();
        return aggregate == null || agg.distinct() || args.size() > 1 ? Aggregate.Failure.ANY
                : aggregate.failure(args.isEmpty() ? null : args.getFirst().type(), agg.type());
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

    private static Accumulator minMax(final Aggregate aggregate, final CdbType in) {
        final boolean max = aggregate == Aggregate.MAX;
        return switch (in) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> new LongMinMaxAccumulator(max);
            case DOUBLE -> new DoubleMinMaxAccumulator(max);
            case SYMBOL, VARCHAR, JSON -> new TextMinMaxAccumulator(max);
            case UUID -> new UuidMinMaxAccumulator(max);
            case BOOLEAN, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw unsupported(aggregate.sqlName(), in);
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
