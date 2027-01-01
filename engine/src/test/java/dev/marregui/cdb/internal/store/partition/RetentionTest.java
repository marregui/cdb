package dev.marregui.cdb.internal.store.partition;

import java.time.LocalDate;
import java.util.Random;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.store.schema.PartitionBy;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static org.assertj.core.api.Assertions.assertThat;

/// [Retention] floors timestamps to their partition's start, UTC, and expires a partition once it ends a TTL or more
/// before the newest row or now, whichever is earlier. Seed in the output; replay with `-Dcdb.store.seed=<seed>`.
class RetentionTest {

    /// Each partitioning floors to its start: the hour, the day, the ISO week's Monday, the month's first, January 1st;
    /// before the epoch too.
    @Test
    void floorsToThePartitionStart() {
        final long t = micros("2026-11-14T13:45:10Z");
        assertThat(Retention.floor(t, PartitionBy.HOUR)).isEqualTo(micros("2026-11-14T13:00:00Z"));
        assertThat(Retention.floor(t, PartitionBy.DAY)).isEqualTo(micros("2026-11-14T00:00:00Z"));
        assertThat(Retention.floor(t, PartitionBy.WEEK)).isEqualTo(micros("2026-11-09T00:00:00Z"));
        assertThat(Retention.floor(t, PartitionBy.MONTH)).isEqualTo(micros("2026-11-01T00:00:00Z"));
        assertThat(Retention.floor(t, PartitionBy.YEAR)).isEqualTo(micros("2026-01-01T00:00:00Z"));
        assertThat(Retention.floor(t, PartitionBy.NONE)).isEqualTo(Long.MIN_VALUE);
        final long before = micros("1969-12-31T23:59:59Z");
        assertThat(Retention.floor(before, PartitionBy.DAY)).isEqualTo(micros("1969-12-31T00:00:00Z"));
        assertThat(Retention.floor(before, PartitionBy.WEEK)).isEqualTo(micros("1969-12-29T00:00:00Z"));
        assertThat(Retention.floor(micros("2024-02-29T23:00:00Z"), PartitionBy.MONTH))
                .isEqualTo(micros("2024-02-01T00:00:00Z"));
    }

    /// A sub-microsecond instant immediately before midnight stays in the previous partition at the retention seam.
    @Test
    void floorsNegativeNanosecondsBeforeApplyingTtl() {
        final long dayStartMicros = -Retention.DAY_MICROS;
        final long newestMicros = Timestamps.microsFloor(Retention.DAY_MICROS * Timestamps.NANOS_PER_MICRO - 1);
        assertThat(Retention.floor(Timestamps.microsFloor(-1), PartitionBy.DAY)).isEqualTo(dayStartMicros);
        assertThat(Retention.expired(dayStartMicros, PartitionBy.DAY, Retention.DAY_MICROS, newestMicros)).isFalse();
        assertThat(Retention.expired(dayStartMicros, PartitionBy.DAY, Retention.DAY_MICROS, newestMicros + 1))
                .isTrue();
    }

    /// The next partition's start crosses month and year ends, a week's too.
    @Test
    void nextCrossesMonthAndYearEnds() {
        assertThat(Retention.next(micros("2026-12-01T00:00:00Z"), PartitionBy.MONTH))
                .isEqualTo(micros("2027-01-01T00:00:00Z"));
        assertThat(Retention.next(micros("2024-02-01T00:00:00Z"), PartitionBy.MONTH))
                .isEqualTo(micros("2024-03-01T00:00:00Z"));
        assertThat(Retention.next(micros("2026-12-28T00:00:00Z"), PartitionBy.WEEK))
                .isEqualTo(micros("2027-01-04T00:00:00Z"));
        assertThat(Retention.next(micros("2026-01-01T00:00:00Z"), PartitionBy.YEAR))
                .isEqualTo(micros("2027-01-01T00:00:00Z"));
    }

    /// Over random days of the whole microsecond range, half of them within 4,000 years of the year 0, a month starts
    /// and ends as `java.time` says, and a year too, but for the years -1 and 0, which are one partition. A start
    /// before the range wraps, as the product does here.
    @Test
    void startsAndEndsAsTheCalendarSaysOverTheWholeRange() {
        final long seed = Long.getLong("cdb.store.seed", System.nanoTime());
        System.out.println("startsAndEndsAsTheCalendarSaysOverTheWholeRange seed=" + seed);
        final Random random = new Random(seed);
        final long firstDay = Math.floorDiv(Long.MIN_VALUE, Retention.DAY_MICROS);
        final long yearZero = LocalDate.of(0, 1, 1).toEpochDay();
        for (int i = 0; i < 200_000; i++) {
            final long day = i % 2 == 0 ? random.nextLong(firstDay + 1L, -firstDay - 1L)
                    : yearZero + random.nextLong(-1_460_000L, 1_460_000L);
            final long micros = day * Retention.DAY_MICROS + random.nextLong(Retention.DAY_MICROS);
            final LocalDate month = LocalDate.ofEpochDay(day).withDayOfMonth(1);
            final LocalDate year = month.withDayOfYear(1);
            final int years = year.getYear();
            assertStartAndEnd(micros, PartitionBy.MONTH, month, month.plusMonths(1L));
            assertStartAndEnd(micros, PartitionBy.YEAR, years == 0 ? year.minusYears(1L) : year,
                    year.plusYears(years == -1 ? 2L : 1L));
        }
    }

    /// The start an earlier release gave a month or a year before the year 0, as its folders' names show too; any
    /// other partition's start is the one it has now.
    @Test
    void anEarlierReleaseStartedTheYearsBeforeZeroElsewhere() {
        assertEarlierStart(PartitionBy.YEAR, LocalDate.of(-5, 3, 10), LocalDate.of(-4, 1, 1));
        assertEarlierStart(PartitionBy.YEAR, LocalDate.of(-1, 3, 10), LocalDate.of(0, 1, 1));
        assertEarlierStart(PartitionBy.YEAR, LocalDate.of(0, 3, 10), LocalDate.of(0, 1, 1));
        assertEarlierStart(PartitionBy.YEAR, LocalDate.of(1, 3, 10), LocalDate.of(1, 1, 1));
        assertEarlierStart(PartitionBy.MONTH, LocalDate.of(-5, 3, 10), LocalDate.of(-13, 10, 17));
        assertEarlierStart(PartitionBy.MONTH, LocalDate.of(-1, 1, 10), LocalDate.of(-9, 8, 17));
        assertEarlierStart(PartitionBy.MONTH, LocalDate.of(-1, 12, 10), LocalDate.of(-8, 7, 18));
        assertEarlierStart(PartitionBy.MONTH, LocalDate.of(0, 1, 10), LocalDate.of(0, 1, 1));
        assertEarlierStart(PartitionBy.DAY, LocalDate.of(-5, 3, 10), LocalDate.of(-5, 3, 10));
        assertThat(Retention.earlierStart(Long.MIN_VALUE, PartitionBy.NONE)).isEqualTo(Long.MIN_VALUE);
    }

    /// The partition of an unpartitioned table has no end.
    @Test
    void theWholeTablesPartitionNeverEnds() {
        assertThat(Retention.next(Long.MIN_VALUE, PartitionBy.NONE)).isEqualTo(Long.MAX_VALUE);
    }

    /// A TTL in months counts through the year 0: from the end of the year -3's December to a day of the year 2.
    @Test
    void aMonthTtlCountsThroughTheYearZero() {
        final long decemberMicros = LocalDate.of(-3, 12, 1).toEpochDay() * Retention.DAY_MICROS;
        final long newestMicros = LocalDate.of(2, 1, 1).toEpochDay() * Retention.DAY_MICROS;
        assertThat(Retention.expired(decemberMicros, PartitionBy.MONTH, -48L, newestMicros)).isTrue();
        assertThat(Retention.expired(decemberMicros, PartitionBy.MONTH, -48L, newestMicros - 1L)).isFalse();
    }

    /// A partition expires when its end is at or before the newest row minus the TTL; a TTL of 0 never expires.
    @Test
    void expiresAPartitionWhoseEndIsATtlBeforeTheNewest() {
        final long day = micros("2026-11-01T00:00:00Z");
        final long ttl = Retention.DAY_MICROS;
        assertThat(Retention.expired(day, PartitionBy.DAY, ttl, micros("2026-11-03T00:00:00Z"))).isTrue();
        assertThat(Retention.expired(day, PartitionBy.DAY, ttl, micros("2026-11-03T00:00:00Z") - 1L)).isFalse();
        assertThat(Retention.expired(day, PartitionBy.DAY, 0L, Long.MAX_VALUE)).isFalse();
        assertThat(Retention.expired(Long.MIN_VALUE, PartitionBy.NONE, ttl, Long.MAX_VALUE)).isFalse();
    }

    /// A negative TTL is a count of calendar months from the partition's end, counted as `datediff('M')` counts them,
    /// and never expires a partition that ends after the reference.
    @Test
    void aMonthTtlCountsCalendarMonths() {
        final long jan1 = micros("2026-01-01T00:00:00Z");
        assertThat(Retention.expired(jan1, PartitionBy.DAY, -1L, micros("2026-02-01T12:00:00Z"))).isFalse();
        assertThat(Retention.expired(jan1, PartitionBy.DAY, -1L, micros("2026-02-02T00:00:00Z"))).isTrue();
        final long jan31 = micros("2026-01-31T00:00:00Z");
        assertThat(Retention.expired(jan31, PartitionBy.DAY, -1L, micros("2026-02-28T23:59:59Z"))).isFalse();
        assertThat(Retention.expired(jan31, PartitionBy.DAY, -1L, micros("2026-03-01T00:00:00Z"))).isTrue();
        assertThat(Retention.expired(micros("2026-03-01T00:00:00Z"), PartitionBy.DAY, -1L,
                micros("2026-02-01T00:00:00Z"))).isFalse();
        final long january = micros("2025-01-01T00:00:00Z");
        assertThat(Retention.expired(january, PartitionBy.MONTH, -12L, micros("2026-01-31T23:00:00Z"))).isFalse();
        assertThat(Retention.expired(january, PartitionBy.MONTH, -12L, micros("2026-02-01T00:00:00Z"))).isTrue();
    }

    /// The reference is the newest row, or now when that row lies ahead of now.
    @Test
    void theReferenceIsNeverAfterNow() {
        final long before = System.currentTimeMillis() * 1_000L;
        assertThat(Retention.referenceMicros(0L)).isZero();
        // the clock reads microseconds, so the bound after is the end of the millisecond it reads
        assertThat(Retention.referenceMicros(Long.MAX_VALUE))
                .isBetween(before, (System.currentTimeMillis() + 1L) * 1_000L);
    }

    private static void assertEarlierStart(final PartitionBy unit, final LocalDate day, final LocalDate start) {
        final long lowerBoundMicros = Retention.floor(day.toEpochDay() * Retention.DAY_MICROS, unit);
        assertThat(Retention.earlierStart(lowerBoundMicros, unit)).as("start [unit=" + unit + ", day=" + day + ']')
                .isEqualTo(start.toEpochDay() * Retention.DAY_MICROS);
    }

    private static void assertStartAndEnd(final long micros, final PartitionBy unit, final LocalDate start,
            final LocalDate end) {
        final long floorMicros = Retention.floor(micros, unit);
        assertThat(floorMicros).as("start [unit=" + unit + ", micros=" + micros + ']')
                .isEqualTo(start.toEpochDay() * Retention.DAY_MICROS);
        // a start that wrapped is another partition's: its end says nothing
        if (floorMicros <= micros) {
            assertThat(Retention.next(floorMicros, unit)).as("end [unit=" + unit + ", start=" + floorMicros + ']')
                    .isEqualTo(end.toEpochDay() * Retention.DAY_MICROS);
        }
    }
}
