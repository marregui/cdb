package dev.marregui.cdb.internal.server.ingest;

/** The unit of a line's timestamp, named by {@code /write}'s {@code precision} parameter; nanoseconds by default. */
public enum Precision {
    NANOS,
    MICROS,
    MILLIS,
    SECONDS;

    /** The precision {@code parameter} names ({@code n}, {@code u}, {@code ms}, {@code s}), nanoseconds when null. */
    public static Precision of(final String parameter) {
        if (parameter == null) {
            return NANOS;
        }
        return switch (parameter) {
            case "n" -> NANOS;
            case "u" -> MICROS;
            case "ms" -> MILLIS;
            case "s" -> SECONDS;
            default -> throw new IllegalArgumentException("unsupported precision [precision=" + parameter + ']');
        };
    }

    /**
     * {@code value} in nanoseconds, or NULL ({@code Long.MIN_VALUE}) where it overflows: a range check, not a caught
     * exception, because a value out of the nanosecond range is a normal row for a microsecond table.
     */
    long toNanosOrNull(final long value) {
        return switch (this) {
            case NANOS -> value;
            case MICROS -> scaledOrNull(value, 1_000L);
            case MILLIS -> scaledOrNull(value, 1_000_000L);
            case SECONDS -> scaledOrNull(value, 1_000_000_000L);
        };
    }

    /** {@code value} in microseconds; nanoseconds round down. Throws {@link ArithmeticException} on overflow. */
    long toMicros(final long value) {
        return switch (this) {
            case NANOS -> Math.floorDiv(value, 1_000L);
            case MICROS -> value;
            case MILLIS -> Math.multiplyExact(value, 1_000L);
            case SECONDS -> Math.multiplyExact(value, 1_000_000L);
        };
    }

    /** As {@link #toMicros}, NULL ({@code Long.MIN_VALUE}) where it overflows, checked without an exception. */
    long toMicrosOrNull(final long value) {
        return switch (this) {
            case NANOS -> Math.floorDiv(value, 1_000L);
            case MICROS -> value;
            case MILLIS -> scaledOrNull(value, 1_000L);
            case SECONDS -> scaledOrNull(value, 1_000_000L);
        };
    }

    // the bounds are the values Math.multiplyExact accepts for this factor, so the result matches it without a throw
    private static long scaledOrNull(final long value, final long factor) {
        return value > Long.MAX_VALUE / factor || value < Long.MIN_VALUE / factor ? Long.MIN_VALUE : value * factor;
    }
}
