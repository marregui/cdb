package dev.marregui.cdb;

/** Unit conversions for timestamps with {@link Long#MIN_VALUE} reserved for NULL. */
public final class Timestamps {

    public static final long NANOS_PER_MICRO = 1_000L;
    private static final long MIN_NANOS = Long.MIN_VALUE + 1;
    private static final long MIN_MICROS = Math.floorDiv(MIN_NANOS, NANOS_PER_MICRO);
    private static final long MAX_MICROS = Math.floorDiv(Long.MAX_VALUE, NANOS_PER_MICRO);
    /** The first whole microsecond a TIMESTAMP_NS value holds, as refusal messages report the range. */
    public static final long NANOS_RANGE_MIN_MICROS = MIN_MICROS + 1L;
    /** The last whole microsecond a TIMESTAMP_NS value holds. */
    public static final long NANOS_RANGE_MAX_MICROS = MAX_MICROS;

    private Timestamps() {
    }

    public static long microsFloor(final long nanos) {
        return nanos == Long.MIN_VALUE ? Long.MIN_VALUE : Math.floorDiv(nanos, NANOS_PER_MICRO);
    }

    /** Adds a nanosecond offset, with overflow and NULL operands both producing NULL. */
    public static long addNanosOrNull(final long nanos, final long offsetNanos) {
        final long sum = nanos + offsetNanos;
        return nanos == Long.MIN_VALUE || offsetNanos == Long.MIN_VALUE || ((nanos ^ sum) & (offsetNanos ^ sum)) < 0
                ? Long.MIN_VALUE : sum;
    }

    /** Subtracts two values in nanoseconds, with overflow and NULL operands both producing NULL. */
    public static long subtractNanosOrNull(final long nanos, final long otherNanos) {
        final long difference = nanos - otherNanos;
        return nanos == Long.MIN_VALUE || otherNanos == Long.MIN_VALUE
                || ((nanos ^ otherNanos) & (nanos ^ difference)) < 0 ? Long.MIN_VALUE : difference;
    }

    /** Floors a non-NULL timestamp to its stride, clipping the first bucket at the smallest timestamp. */
    public static long floorNanos(final long nanos, final long strideNanos) {
        final long remainder = Math.floorMod(nanos, strideNanos);
        return nanos < MIN_NANOS + remainder ? MIN_NANOS : nanos - remainder;
    }

    /** Converts a timestamp, preserving NULL and rejecting instants outside the nanosecond range. */
    public static long nanosExact(final long micros) {
        if (micros == Long.MIN_VALUE) {
            return Long.MIN_VALUE;
        }
        final long nanos = nanosOrNull(micros, 0);
        if (nanos == Long.MIN_VALUE) {
            throw CdbException.timeOutOfRange("cannot convert timestamp out of nanosecond range [micros=" + micros
                    + ", min=" + NANOS_RANGE_MIN_MICROS + ", max=" + NANOS_RANGE_MAX_MICROS + ']', -1);
        }
        return nanos;
    }

    /** Converts a floor and its fractional nanoseconds, returning NULL outside the representable range. */
    public static long nanosOrNull(final long micros, final long subMicroNanos) {
        if (micros < MIN_MICROS || micros > MAX_MICROS) {
            return Long.MIN_VALUE;
        }
        if (micros == MIN_MICROS) {
            final long offset = subMicroNanos - Math.floorMod(MIN_NANOS, NANOS_PER_MICRO);
            return offset < 0 ? Long.MIN_VALUE : MIN_NANOS + offset;
        }
        if (micros == MAX_MICROS && subMicroNanos > Math.floorMod(Long.MAX_VALUE, NANOS_PER_MICRO)) {
            return Long.MIN_VALUE;
        }
        return micros * NANOS_PER_MICRO + subMicroNanos;
    }

    /** Preserves NULL and clamps finite out-of-range instants to the nearest non-NULL value. */
    public static long nanosSaturated(final long micros) {
        if (micros == Long.MIN_VALUE) {
            return Long.MIN_VALUE;
        }
        if (micros <= MIN_MICROS) {
            return MIN_NANOS;
        }
        return micros > MAX_MICROS ? Long.MAX_VALUE : micros * NANOS_PER_MICRO;
    }
}
