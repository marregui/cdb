package dev.marregui.cdb.internal.planner;

import java.time.Instant;
import java.util.List;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Timestamp literals as the kit writes them: Python's `isoformat()` ends a time in `+00:00`, and QuestDB reads that
/// offset (`select '2026-11-10T23:07:49.418259+00:00'::timestamp` gives `2026-11-10T23:07:49.418259Z`).
class TimesTest {

    /// Nine digits are retained even on the first and last representable nanoseconds.
    @Test
    void nanosecondBoundariesAndIntervals() {
        assertThat(Times.parseNanos("1677-09-21T00:12:43.145224193Z", 0)).isEqualTo(Long.MIN_VALUE + 1);
        assertThat(Times.parseNanos("2262-04-11T23:47:16.854775807Z", 0)).isEqualTo(Long.MAX_VALUE);
        assertThat(Times.intervalNanos("1969-12-31T23:59:59.999999Z", 0)).containsExactly(-1_000, -1);
        assertThat(Times.intervalNanos("1970-01-01T01:00:00.000000001+01:00", 0)).containsExactly(1, 1);
        assertThatThrownBy(() -> Times.parseNanos("1677-09-21T00:12:43.145224192Z", 0))
                .isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> Times.parseNanos("2262-04-11T23:47:16.854775808Z", 0))
                .isInstanceOf(CdbException.class);
    }

    /// `+00:00` is UTC, `+01:00` an hour ahead of it, `-02:30` behind; `Z` and no suffix stay UTC.
    @Test
    void anOffsetMovesTheInstantToUtc() {
        final long utc = micros("2026-11-10T23:07:49.418259Z");
        assertThat(Times.parse("2026-11-10T23:07:49.418259+00:00", 0)).isEqualTo(utc);
        assertThat(Times.parse("2026-11-11T00:07:49.418259+01:00", 0)).isEqualTo(utc);
        assertThat(Times.parse("2026-11-10T20:37:49.418259-02:30", 0)).isEqualTo(utc);
        assertThat(Times.parse("2026-11-10T23:07:49.418259Z", 0)).isEqualTo(utc);
        assertThat(Times.parse("2026-11-10T23:07:49.418259", 0)).isEqualTo(utc);
    }

    /// A date alone takes no offset (its dashes are no zone), and an offset out of range is refused.
    @Test
    void aDateHasNoZoneAndABadOffsetIsRefused() {
        assertThat(Times.interval("2026-11-10", 0)).containsExactly(micros("2026-11-10T00:00:00Z"),
                micros("2026-11-11T00:00:00Z"));
        assertThatThrownBy(() -> Times.parse("2026-11-10T23:07:49+24:00", 7)).isInstanceOf(CdbException.class);
    }

    /// A fraction covers its own precision, as QuestDB's `parseInterval` reads it: `.123` the millisecond, `.1234`
    /// 100 microseconds, six digits one microsecond, and no fraction the whole second.
    @Test
    void aFractionCoversItsPrecision() {
        final long lo = micros("2026-11-14T10:00:00.123Z");
        assertThat(Times.interval("2026-11-14T10:00:00.123Z", 0)).containsExactly(lo, lo + 1_000L);
        assertThat(Times.interval("2026-11-14T10:00:00.1Z", 0)).containsExactly(lo - 23_000L, lo + 77_000L);
        assertThat(Times.interval("2026-11-14T10:00:00.1234Z", 0)).containsExactly(lo + 400L, lo + 500L);
        assertThat(Times.interval("2026-11-14T10:00:00.123456Z", 0)).containsExactly(lo + 456L, lo + 457L);
        assertThat(Times.interval("2026-11-14T10:00:00Z", 0)).containsExactly(lo - 123_000L, lo + 877_000L);
    }

    private static long micros(final String instant) {
        final Instant i = Instant.parse(instant);
        return i.getEpochSecond() * 1_000_000L + i.getNano() / 1_000L;
    }

    /// HOUR, DAY and WEEK are kept in microseconds, MONTH and YEAR as a negative count of months; a negative amount,
    /// or one past a long, is refused as a user error.
    @Test
    void aTtlKeepsMonthsApartFromSpans() {
        assertThat(Times.ttlMicrosOrMonths("30 DAYS", 0)).isEqualTo(30L * 86_400_000_000L);
        assertThat(Times.ttlMicrosOrMonths("2w", 0)).isEqualTo(14L * 86_400_000_000L);
        assertThat(Times.ttlMicrosOrMonths("1 MONTH", 0)).isEqualTo(-1L);
        assertThat(Times.ttlMicrosOrMonths("2 YEARS", 0)).isEqualTo(-24L);
        assertThat(Times.ttlMicrosOrMonths("0 HOURS", 0)).isZero();
        assertThatThrownBy(() -> Times.ttlMicrosOrMonths("-1 DAY", 4)).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> Times.ttlMicrosOrMonths("99999999999999 YEARS", 4)).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> Times.ttlMicrosOrMonths("9999999999999999 HOURS", 4))
                .isInstanceOf(CdbException.class);
    }

    /// A step past the calendar's range, or past that of an instant, is a user error, not a JDK exception.
    @Test
    void aDateaddPastTheCalendarIsRefused() {
        assertThat(Times.dateadd("M", 1, micros("2026-01-31T10:00:00.5Z"), 0))
                .isEqualTo(micros("2026-02-28T10:00:00.5Z"));
        assertThatThrownBy(() -> Times.dateadd("y", 1_000_000_000L, 0L, 7)).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> Times.dateadd("M", Long.MAX_VALUE, 0L, 7)).isInstanceOf(CdbException.class);
        assertRefused(() -> Times.dateadd("y", 300_000L, 0L, 7), "cannot add out of range [unit=y, amount=300000]");
        assertRefused(() -> Times.dateadd("d", Long.MAX_VALUE, 0L, 7),
                "cannot add out of range [unit=d, amount=9223372036854775807]");
        assertRefused(() -> Times.dateadd("u", 1L, Long.MAX_VALUE, 7), "cannot add out of range [unit=u, amount=1]");
    }

    /// The units of a fixed length add their length; a name that is no unit is refused.
    @ParameterizedTest
    @CsvSource({"w,604800000000", "d,86400000000", "h,3600000000", "m,60000000", "s,1000000", "T,1000", "u,1"})
    void aFixedUnitAddsItsLength(final String unit, final long micros) {
        assertThat(Times.dateadd(unit, -3, 7L, 0)).isEqualTo(7L - 3 * micros);
        assertRefused(() -> Times.dateadd(unit + unit, 1, 0L, 7),
                "cannot add unknown unit [unit=" + unit + unit + ']');
    }

    /// An offset is read in each of its three forms.
    @Test
    void anOffsetMayLeaveOutItsColonAndMinutes() {
        final long utc = micros("2026-11-10T22:07:49Z");
        for (final String text : List.of("2026-11-10T23:07:49+01:00", "2026-11-10T23:07:49+0100",
                "2026-11-10 23:07:49+01", "2026-11-10T19:37:49-0230")) {
            assertThat(Times.parse(text, 0)).as(text).isEqualTo(utc);
        }
    }

    /// Text that breaks off, goes on or has another character where a digit, a separator or the fraction's point stands
    /// is refused with the text.
    @ParameterizedTest
    @ValueSource(strings = {"", " ", "2026-", "2026-01-01x10", "2026-01-01T1/", "2026-01-01T1a",
            "2026-1", "2026/01", "2026-01-01T10:00:00,5", "2026-01-01T10:00:00.",
            "2026-01-01T10:00:00.1x", "2026-01-01T10:00:00.1234567x", "2026-01-01T10:00:00+24:00",
            "2026-01-01T10:00:00+01:60", "2026-01-01T10:00:00+0x:00", "2026-01-01T10:00:00+01x00",
            "2026-00-01", "2026-02-30"})
    void textThatIsNoTimestampIsRefused(final String text) {
        assertRefused(() -> Times.parse(text, 7), "cannot parse timestamp [value=" + text + ']');
    }

    /// A tenth digit has no nanosecond to go to, so the text is refused where microseconds drop what they cannot hold.
    @Test
    void aTenthFractionDigitIsRefusedForNanoseconds() {
        final String text = "2026-01-01T10:00:00.1234567891Z";
        assertRefused(() -> Times.parseNanos(text, 7), "cannot parse timestamp [value=" + text + ']');
        assertThat(Times.parse(text, 7)).isEqualTo(micros("2026-01-01T10:00:00.123456Z"));
    }

    /// An instant outside the nanosecond range compares as the end of the range it is past, and covers no time in it.
    @Test
    void anInstantPastTheNanosecondRangeIsItsEnd() {
        assertThat(Times.comparisonNanos("1500-01-01", 0)).isEqualTo(Long.MIN_VALUE + 1);
        assertThat(Times.comparisonNanos("2500-01-01", 0)).isEqualTo(Long.MAX_VALUE);
        assertThat(Times.intervalNanos("1500-01-01", 0)).satisfies(past -> assertThat(past[1]).isLessThan(past[0]));
        assertThat(Times.intervalNanos("2500-01-01", 0)).startsWith(Long.MIN_VALUE);
        assertThat(Times.intervalNanos("2262", 0))
                .containsExactly(Times.parseNanos("2262-01-01", 0), Long.MAX_VALUE);
        assertThat(Times.intervalNanos("1677", 0))
                .containsExactly(Long.MIN_VALUE + 1, Times.parseNanos("1678-01-01", 0) - 1);
    }

    /// A TTL that is no amount and unit is refused with the part that could not be read.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            5 | cannot read TTL [ttl=5]
            1 2 DAYS | cannot read TTL [ttl=1 2 DAYS]
            x DAYS | cannot read TTL amount [ttl=x DAYS]
            1 FOOS | cannot read TTL unit [ttl=1 FOOS]
            3q | cannot read TTL unit [ttl=3q]
            2147483647 DAYS | cannot read TTL out of range [ttl=2147483647 DAYS, maxHoursOrMonths=2147483647]
            """)
    void aTtlThatCannotBeReadIsRefused(final String ttl, final String message) {
        assertRefused(() -> Times.ttlMicrosOrMonths(ttl, 7), message);
    }

    private static void assertRefused(final ThrowingCallable call, final String message) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.position()).isEqualTo(7))
                .hasMessage(message);
    }
}
