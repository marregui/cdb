package dev.marregui.cdb.internal.store.partition;

import java.time.Instant;

import dev.marregui.cdb.internal.store.schema.PartitionBy;

/** Which partitions a table's TTL drops. */
public final class Retention {

    public static final long HOUR_MICROS = 3_600_000_000L;
    public static final long DAY_MICROS = 24L * HOUR_MICROS;
    static final long WEEK_MICROS = 7L * DAY_MICROS;

    // 1970-01-01 is a Thursday, three days after a Monday
    private static final long EPOCH_DAYS_AFTER_MONDAY = 3L;
    // the civil-date conversion counts days from 0000-03-01, 719,468 days before the epoch, in 400-year eras of
    // 146,097 days
    private static final long DAYS_TO_EPOCH = 719_468L;
    private static final long DAYS_PER_ERA = 146_097L;
    private static final int MONTHS_PER_YEAR = 12;

    private Retention() {
    }

    /**
     * True when the partition starting at {@code lowerBound} ends at least the TTL before {@code referenceMicros}, as
     * QuestDB's {@code isOlderThanTtl} drops it: a positive {@code ttlMicrosOrMonths} is a span in microseconds, a
     * negative one a count of whole calendar months, counted as {@code datediff('M')} counts them; never for 0, nor for
     * a partition that ends after the reference.
     */
    public static boolean expired(final long lowerBound, final PartitionBy partitionBy, final long ttlMicrosOrMonths,
            final long referenceMicros) {
        if (ttlMicrosOrMonths == 0L || partitionBy == PartitionBy.NONE) {
            return false;
        }
        final long ceilingMicros = next(lowerBound, partitionBy);
        if (ttlMicrosOrMonths > 0L) {
            return ceilingMicros <= referenceMicros - ttlMicrosOrMonths;
        }
        // QuestDB's month count is symmetric and its loop stops at the first partition kept; cdb tests every
        // partition, so one ending after the reference must not count its distance the other way
        return ceilingMicros <= referenceMicros && monthsBetween(ceilingMicros, referenceMicros) >= -ttlMicrosOrMonths;
    }

    /**
     * The instant a TTL counts back from when the newest row is at {@code newestMicros}: that row, or now when it lies
     * in the future, as QuestDB 9.2.3 and later count ({@code cairo.ttl.use.wall.clock}), so one row stamped ahead
     * does not expire the history before it.
     */
    public static long referenceMicros(final long newestMicros) {
        final Instant now = Instant.now();
        return Math.min(newestMicros, now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000);
    }

    /**
     * The start of the partition holding {@code micros} under {@code partitionBy}, UTC; Long.MIN_VALUE for NONE. Under
     * YEAR the years -1 and 0 are one partition, which starts with the year -1: releases before this one wrote both
     * years' rows into one partition, and such a partition's rows must not overlap another's.
     */
    public static long floor(final long micros, final PartitionBy partitionBy) {
        return switch (partitionBy) {
            case NONE -> Long.MIN_VALUE;
            case HOUR -> Math.floorDiv(micros, HOUR_MICROS) * HOUR_MICROS;
            case DAY -> Math.floorDiv(micros, DAY_MICROS) * DAY_MICROS;
            case WEEK -> {
                final long days = Math.floorDiv(micros, DAY_MICROS);
                yield (days - Math.floorMod(days + EPOCH_DAYS_AFTER_MONDAY, 7L)) * DAY_MICROS;
            }
            case MONTH -> epochDay(month(Math.floorDiv(micros, DAY_MICROS))) * DAY_MICROS;
            case YEAR -> {
                final long year = Math.floorDiv(month(Math.floorDiv(micros, DAY_MICROS)), MONTHS_PER_YEAR);
                yield epochDay((year == 0L ? -1L : year) * MONTHS_PER_YEAR) * DAY_MICROS;
            }
        };
    }

    /**
     * The start that releases before 1.17.0 computed for the partition starting at {@code lowerBound}, and wrote into
     * the partition's Parquet file: {@code lowerBound} itself but for a month or a year before the year 0. They took
     * year and month from one number with a division that rounds towards zero, so a month of the year y became month
     * m - 100 of the year y + 1.
     */
    public static long earlierStart(final long lowerBound, final PartitionBy partitionBy) {
        if (partitionBy != PartitionBy.MONTH && partitionBy != PartitionBy.YEAR) {
            return lowerBound;
        }
        final long month = month(Math.floorDiv(lowerBound, DAY_MICROS));
        if (month >= 0L) {
            return lowerBound;
        }
        final long year = Math.floorDiv(month, MONTHS_PER_YEAR) + 1L;
        return DAY_MICROS * (partitionBy == PartitionBy.YEAR ? epochDay(year, 1)
                : epochDay(year, Math.floorMod(month, MONTHS_PER_YEAR) + 1 - 100));
    }

    /** The start of the partition after the one starting at {@code lowerBound}; {@link Long#MAX_VALUE} for NONE. */
    public static long next(final long lowerBound, final PartitionBy partitionBy) {
        return switch (partitionBy) {
            case NONE -> Long.MAX_VALUE;
            case HOUR -> lowerBound + HOUR_MICROS;
            case DAY -> lowerBound + DAY_MICROS;
            case WEEK -> lowerBound + WEEK_MICROS;
            case MONTH -> epochDay(month(Math.floorDiv(lowerBound, DAY_MICROS)) + 1L) * DAY_MICROS;
            case YEAR -> {
                final long year = Math.floorDiv(month(Math.floorDiv(lowerBound, DAY_MICROS)), MONTHS_PER_YEAR);
                yield epochDay((year == -1L ? 1L : year + 1L) * MONTHS_PER_YEAR) * DAY_MICROS;
            }
        };
    }

    // whole months from loMicros to hiMicros, loMicros <= hiMicros: the difference of their months, less one when
    // loMicros lies further into its month than hiMicros does into its own
    private static long monthsBetween(final long loMicros, final long hiMicros) {
        final long months = month(Math.floorDiv(hiMicros, DAY_MICROS)) - month(Math.floorDiv(loMicros, DAY_MICROS));
        final long loIntoMicros = loMicros - floor(loMicros, PartitionBy.MONTH);
        final long hiIntoMicros = hiMicros - floor(hiMicros, PartitionBy.MONTH);
        return loIntoMicros > hiIntoMicros ? months - 1L : months;
    }

    /** The month {@code epochDay} lies in, counted from January of the year 0; negative before it. */
    private static long month(final long epochDay) {
        final long z = epochDay + DAYS_TO_EPOCH;
        final long era = Math.floorDiv(z, DAYS_PER_ERA);
        final long dayOfEra = z - era * DAYS_PER_ERA;
        final long yearOfEra = (dayOfEra - dayOfEra / 1_460L + dayOfEra / 36_524L - dayOfEra / 146_096L) / 365L;
        final long dayOfYear = dayOfEra - (365L * yearOfEra + yearOfEra / 4L - yearOfEra / 100L);
        final long shiftedMonth = (5L * dayOfYear + 2L) / 153L;
        final long month = shiftedMonth < 10L ? shiftedMonth + 3L : shiftedMonth - 9L;
        final long year = yearOfEra + era * 400L + (month <= 2L ? 1L : 0L);
        return year * MONTHS_PER_YEAR + month - 1L;
    }

    /** The epoch day of the first day of {@code monthFromYear0}, counted as {@link #month} counts it. */
    private static long epochDay(final long monthFromYear0) {
        return epochDay(Math.floorDiv(monthFromYear0, MONTHS_PER_YEAR),
                Math.floorMod(monthFromYear0, MONTHS_PER_YEAR) + 1);
    }

    /** The epoch day of the first day of {@code month} of {@code year}. */
    private static long epochDay(final long year, final int month) {
        final long y = month <= 2 ? year - 1L : year;
        final long era = Math.floorDiv(y, 400L);
        final long yearOfEra = y - era * 400L;
        final long dayOfYear = (153L * (month > 2 ? month - 3 : month + 9) + 2L) / 5L;
        final long dayOfEra = yearOfEra * 365L + yearOfEra / 4L - yearOfEra / 100L + dayOfYear;
        return era * DAYS_PER_ERA + dayOfEra - DAYS_TO_EPOCH;
    }
}
