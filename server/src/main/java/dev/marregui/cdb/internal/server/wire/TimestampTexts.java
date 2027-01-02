package dev.marregui.cdb.internal.server.wire;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.Timestamps;

/**
 * The timestamp texts of clients, as PostgreSQL's drivers and JSON lines send them: a date, an optional time with up
 * to nine fraction digits, and an optional zone ({@code Z}, {@code +HH}, {@code +HHMM}, {@code +HH:MM},
 * {@code +HH:MM:SS}), blanks around them left out. No zone is UTC.
 */
public final class TimestampTexts {

    private static final Pattern FORM = Pattern.compile(
            "(\\d{4})-(\\d{2})-(\\d{2})(?:[ T](\\d{2}):(\\d{2})(?::(\\d{2})(?:\\.(\\d{1,9}))?)?)?"
                    + "\\s*(Z|[+-]\\d{2}(?::?\\d{2}(?::?\\d{2})?)?)?");
    private static final long MICROS_PER_SECOND = 1_000_000L;

    private TimestampTexts() {
    }

    /** The instant {@code text} says; a text of another form, or of no instant, is refused. */
    public static Instant parse(final String text) {
        final Matcher m = FORM.matcher(text.strip());
        if (!m.matches()) {
            throw new CdbException("invalid timestamp parameter [value=" + text + ']', -1);
        }
        try {
            return instant(m);
        } catch (final DateTimeException e) {
            throw new CdbException("invalid timestamp parameter [value=" + text + ", error=" + e.getMessage() + ']',
                    -1);
        }
    }

    /** Nanoseconds since the epoch of {@code text}, which {@link #parse} reads; refused past their range. */
    public static long parseNanos(final String text) {
        final long nanos = parse(text).nanosOrNull();
        if (nanos == Long.MIN_VALUE) {
            throw new CdbException("timestamp out of nanosecond range [value=" + text + ']', -1);
        }
        return nanos;
    }

    /**
     * The digits of {@code text}'s fraction of a second, empty where it has none; null where {@code text} has another
     * form than a timestamp's. The instant may still be one {@link #parse} refuses.
     */
    static String fractionOrNull(final String text) {
        final Matcher m = FORM.matcher(text.strip());
        if (!m.matches()) {
            return null;
        }
        final String fraction = m.group(7);
        return fraction == null ? "" : fraction;
    }

    /** The day of {@code text}, a date and a zone without a time, as Java's drivers send a date; else null. */
    static String zonedDayOrNull(final String text) {
        final Matcher m = FORM.matcher(text.strip());
        return m.matches() && m.group(4) == null && m.group(8) != null ? text.strip().substring(0, 10) : null;
    }

    private static Instant instant(final Matcher m) {
        final LocalDate date = LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                Integer.parseInt(m.group(3)));
        final LocalTime time = m.group(4) == null ? LocalTime.MIDNIGHT : LocalTime.of(Integer.parseInt(m.group(4)),
                Integer.parseInt(m.group(5)), m.group(6) == null ? 0 : Integer.parseInt(m.group(6)),
                m.group(7) == null ? 0 : Integer.parseInt((m.group(7) + "00000000").substring(0, 9)));
        final ZoneOffset zone = m.group(8) == null ? ZoneOffset.UTC : offset(m.group(8));
        final long seconds = LocalDateTime.of(date, time).toEpochSecond(zone);
        final long micros = seconds * MICROS_PER_SECOND + Math.floorDiv(time.getNano(), Timestamps.NANOS_PER_MICRO);
        final long nanos = Timestamps.nanosOrNull(micros, Math.floorMod(time.getNano(), Timestamps.NANOS_PER_MICRO));
        return new Instant(micros, nanos);
    }

    private static ZoneOffset offset(final String zone) {
        if (zone.equals("Z")) {
            return ZoneOffset.UTC;
        }
        final String digits = zone.substring(1).replace(":", "");
        final int hours = Integer.parseInt(digits.substring(0, 2));
        final int minutes = digits.length() >= 4 ? Integer.parseInt(digits.substring(2, 4)) : 0;
        final int seconds = digits.length() >= 6 ? Integer.parseInt(digits.substring(4, 6)) : 0;
        final int sign = zone.charAt(0) == '-' ? -1 : 1;
        return ZoneOffset.ofHoursMinutesSeconds(sign * hours, sign * minutes, sign * seconds);
    }

    /** An instant in both units, since the epoch; {@code nanosOrNull} is the NULL of a long past their range. */
    public record Instant(long micros, long nanosOrNull) {
    }
}
