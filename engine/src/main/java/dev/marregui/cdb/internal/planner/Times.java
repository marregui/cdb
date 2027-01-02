package dev.marregui.cdb.internal.planner;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.Timestamps;

/**
 * Timestamp text as QuestDB reads it in a comparison or an interval ({@code '2026-11'}, {@code '2026-11-14'},
 * {@code '2026-11-14T10:00:00.000000Z'}, a space for the {@code T}), and {@code dateadd} on constants; UTC,
 * microseconds.
 */
final class Times {

    private static final long MICROS_PER_SECOND = 1_000_000L;
    // what a fraction of n digits covers, by n: QuestDB's parseInterval reads '.123' as its whole millisecond
    private static final long[] FRACTION_MICROS = {MICROS_PER_SECOND, 100_000L, 10_000L, 1_000L, 100L, 10L, 1L};
    private static final long[] FRACTION_NANOS = {1_000_000_000L, 100_000_000L, 10_000_000L, 1_000_000L, 100_000L,
            10_000L, 1_000L, 100L, 10L, 1L};
    // Lengths of the zone suffixes ISO clients and pgjdbc write: ±HH:mm, ±HHmm and ±HH.
    private static final int OFFSET_COLON = 6;
    private static final int OFFSET_COMPACT = 5;
    private static final int OFFSET_HOURS = 3;

    private Times() {
    }

    /** The instant {@code text} names, its first microsecond. */
    static long parse(final String text, final int pos) {
        return interval(text, pos)[0];
    }

    /**
     * {@code [from, to)} the text covers at its precision: {@code '2026-11'} the month, {@code '2026-11-14T10'} the
     * hour, a timestamp the second, or the unit of its fraction's last digit ({@code .123} the millisecond). A time
     * may end in {@code Z} or an offset {@code ±HH:mm}, {@code ±HHmm} or {@code ±HH}. The bounds then move to UTC.
     */
    static long[] interval(final String text, final int pos) {
        return interval(text, pos, false, NanoBound.INTERVAL);
    }

    /** The first nanosecond {@code text} names; refuses an instant outside the range or more than 9 fraction digits. */
    static long parseNanos(final String text, final int pos) {
        return interval(text, pos, true, NanoBound.EXACT)[0];
    }

    /**
     * As {@link #parseNanos}, but an instant outside the range saturates to {@code Long.MIN_VALUE + 1} or
     * {@code Long.MAX_VALUE}.
     */
    static long comparisonNanos(final String text, final int pos) {
        return interval(text, pos, true, NanoBound.SATURATE)[0];
    }

    /**
     * Inclusive nanosecond interval clipped to the representable range. Text wholly before the range gives reversed
     * bounds; text starting past it gives a lower bound of {@code Long.MIN_VALUE}. Callers treat either as empty.
     */
    static long[] intervalNanos(final String text, final int pos) {
        return interval(text, pos, true, NanoBound.INTERVAL);
    }

    private static long[] interval(final String text, final int pos, final boolean nanos, final NanoBound mode) {
        final int zone = zoneAt(text);
        final long offsetMicros = zone < 0 ? 0 : offsetMicros(text, zone, pos);
        final String s = zone >= 0 ? text.substring(0, zone)
                : text.endsWith("Z") ? text.substring(0, text.length() - 1) : text;
        final int[] f = new int[6];
        final int[] widths = {4, 2, 2, 2, 2, 2};
        final char[] separators = {'-', '-', 'T', ':', ':', '.'};
        int at = 0;
        int fields = 0;
        // nanoseconds when nanos, else microseconds: the precision below picks 9 or 6 digits
        long fractionInUnit = 0;
        int fractionDigits = 0;
        final int precision = nanos ? 9 : 6;
        while (fields < 6 && at < s.length()) {
            if (fields > 0) {
                final char c = s.charAt(at);
                final boolean ok = c == separators[fields - 1] || fields == 3 && c == ' ';
                if (!ok) {
                    throw unparsable(text, pos);
                }
                at++;
            }
            final int end = at + widths[fields];
            if (end > s.length()) {
                throw unparsable(text, pos);
            }
            f[fields++] = digits(s, at, end, text, pos);
            at = end;
        }
        if (fields == 6 && at < s.length()) {
            if (s.charAt(at) != '.') {
                throw unparsable(text, pos);
            }
            at++;
            final int start = at;
            while (at < s.length() && fractionDigits < precision) {
                fractionInUnit = fractionInUnit * 10 + digit(s.charAt(at), text, pos);
                at++;
                fractionDigits++;
            }
            if (at == start) {
                throw unparsable(text, pos);
            }
            if (nanos && at < s.length()) {
                throw unparsable(text, pos);
            }
            while (at < s.length()) {
                digit(s.charAt(at), text, pos);
                at++;
            }
            for (int i = fractionDigits; i < precision; i++) {
                fractionInUnit *= 10;
            }
        }
        if (fields == 0) {
            throw unparsable(text, pos);
        }
        final ZonedDateTime from;
        try {
            // a field the text leaves out is the first month or day; one it gives as 00 is refused, never raised to 1
            from = ZonedDateTime.of(f[0], fields >= 2 ? f[1] : 1, fields >= 3 ? f[2] : 1, f[3], f[4], f[5], 0,
                    ZoneOffset.UTC);
        } catch (final DateTimeException _) {
            throw unparsable(text, pos);
        }
        final ZonedDateTime to = switch (fields) {
            case 1 -> from.plusYears(1);
            case 2 -> from.plusMonths(1);
            case 3 -> from.plusDays(1);
            case 4 -> from.plusHours(1);
            case 5 -> from.plusMinutes(1);
            default -> from;
        };
        final long fromMicros = micros(from) - offsetMicros;
        final long toMicros = micros(to) - offsetMicros;
        if (!nanos) {
            final long loMicros = fromMicros + fractionInUnit;
            final long hiMicros = fields == 6 ? loMicros + FRACTION_MICROS[fractionDigits] : toMicros;
            return new long[] {loMicros, hiMicros};
        }
        final long lower = nanosBound(fromMicros, fractionInUnit, mode, true, text, pos);
        final long upper = fields == 6
                ? nanosBound(fromMicros, fractionInUnit + FRACTION_NANOS[fractionDigits] - 1, NanoBound.INTERVAL,
                        false, text, pos)
                : nanosBound(toMicros, -1, NanoBound.INTERVAL, false, text, pos);
        return new long[] {lower, upper};
    }

    private static long nanosBound(
            final long micros,
            final long fractionNanos,
            final NanoBound mode,
            final boolean lower,
            final String text,
            final int pos
    ) {
        final long floorMicros = micros + Math.floorDiv(fractionNanos, Timestamps.NANOS_PER_MICRO);
        final long value = Timestamps.nanosOrNull(floorMicros,
                Math.floorMod(fractionNanos, Timestamps.NANOS_PER_MICRO));
        if (value != Long.MIN_VALUE) {
            return value;
        }
        if (mode == NanoBound.EXACT) {
            throw CdbException.timeOutOfRange("cannot parse timestamp out of nanosecond range [value=" + text + ", min="
                    + Timestamps.NANOS_RANGE_MIN_MICROS + ", max=" + Timestamps.NANOS_RANGE_MAX_MICROS + ']', pos);
        }
        if (mode == NanoBound.SATURATE) {
            return floorMicros < 0 ? Long.MIN_VALUE + 1 : Long.MAX_VALUE;
        }
        if (floorMicros < 0) {
            return lower ? Long.MIN_VALUE + 1 : Long.MIN_VALUE;
        }
        // An upper-range start beyond the last timestamp is represented by an empty interval by the caller.
        return lower ? Long.MIN_VALUE : Long.MAX_VALUE;
    }

    private enum NanoBound {
        EXACT,
        SATURATE,
        INTERVAL
    }

    // where the offset after a time of day (a 'T' or ' ' at 10) starts, else -1
    private static int zoneAt(final String text) {
        if (text.length() <= 10 || text.charAt(10) != 'T' && text.charAt(10) != ' ') {
            return -1;
        }
        final int colon = text.length() - OFFSET_COLON;
        if (signedAt(text, colon) && text.charAt(colon + 3) == ':') {
            return colon;
        }
        final int compact = text.length() - OFFSET_COMPACT;
        if (signedAt(text, compact)) {
            return compact;
        }
        final int hours = text.length() - OFFSET_HOURS;
        return signedAt(text, hours) ? hours : -1;
    }

    private static boolean signedAt(final String text, final int at) {
        return at > 10 && (text.charAt(at) == '+' || text.charAt(at) == '-');
    }

    // micros east of UTC of the complete zone suffix starting at at
    private static long offsetMicros(final String text, final int at, final int pos) {
        final int hours = digits(text, at + 1, at + 3, text, pos);
        final int width = text.length() - at;
        final int minutes = width == OFFSET_HOURS ? 0
                : digits(text, at + (width == OFFSET_COLON ? 4 : 3), text.length(), text, pos);
        if (hours > 23 || minutes > 59) {
            throw unparsable(text, pos);
        }
        final long micros = (hours * 60L + minutes) * 60L * MICROS_PER_SECOND;
        return text.charAt(at) == '-' ? -micros : micros;
    }

    /**
     * {@code dateadd(unit, amount, micros)}: units {@code y M w d h m s T u}, years and months on the calendar, as
     * QuestDB's {@code dateadd}; a result past the range is refused.
     */
    static long dateadd(final String unit, final long amount, final long micros, final int pos) {
        try {
            if (calendarUnit(unit)) {
                final ZonedDateTime at = "y".equals(unit) ? zoned(micros).plusYears(amount)
                        : zoned(micros).plusMonths(amount);
                return Math.addExact(Math.multiplyExact(at.toEpochSecond(), MICROS_PER_SECOND),
                        Math.floorMod(micros, MICROS_PER_SECOND));
            }
            return Math.addExact(micros, Math.multiplyExact(amount, switch (unit) {
                case "w" -> TimeUnit.DAYS.toMicros(7);
                case "d" -> TimeUnit.DAYS.toMicros(1);
                case "h" -> TimeUnit.HOURS.toMicros(1);
                case "m" -> TimeUnit.MINUTES.toMicros(1);
                case "s" -> MICROS_PER_SECOND;
                case "T" -> 1_000L;
                case "u" -> 1L;
                default -> throw new CdbException("cannot add unknown unit [unit=" + unit + ']', pos);
            }));
        } catch (final DateTimeException | ArithmeticException e) {
            final CdbException failure = CdbException.timeOutOfRange(
                    "cannot add out of range [unit=" + unit + ", amount=" + amount + ']', pos);
            failure.initCause(e);
            throw failure;
        }
    }

    /** True for the {@link #dateadd} units that move on the calendar, years and months. */
    static boolean calendarUnit(final String unit) {
        return "y".equals(unit) || "M".equals(unit);
    }

    /**
     * A {@code CREATE TABLE}'s {@code TTL n UNIT}, HOUR, DAY, WEEK, MONTH or YEAR, singular, plural or QuestDB's
     * one-letter form, as the store keeps it: HOUR, DAY and WEEK as microseconds, MONTH and YEAR as a negative count of
     * calendar months, as QuestDB's {@code ttlHoursOrMonths} keeps them apart. A negative amount, or one past
     * QuestDB's range ({@code Integer.MAX_VALUE} hours or months), is refused, as QuestDB refuses it.
     */
    static long ttlMicrosOrMonths(final String ttl, final int pos) {
        final String[] parts = ttl.trim().split("\\s+");
        final String amount;
        final String unit;
        if (parts.length == 2) {
            amount = parts[0];
            unit = parts[1];
        } else if (parts.length == 1 && parts[0].length() > 1) {
            amount = parts[0].substring(0, parts[0].length() - 1);
            unit = parts[0].substring(parts[0].length() - 1);
        } else {
            throw new CdbException("cannot read TTL [ttl=" + ttl + ']', pos);
        }
        final long n;
        try {
            n = Long.parseLong(amount);
        } catch (final NumberFormatException _) {
            throw new CdbException("cannot read TTL amount [ttl=" + ttl + ']', pos);
        }
        if (n < 0 || n > Integer.MAX_VALUE) {
            throw outOfRange(ttl, pos);
        }
        // hours when positive, months when negative, as QuestDB's toHoursOrMonths counts them
        final long hoursOrMonths = switch (unit.toUpperCase(Locale.ROOT)) {
            case "H", "HOUR", "HOURS" -> n;
            case "D", "DAY", "DAYS" -> n * TimeUnit.DAYS.toHours(1);
            case "W", "WEEK", "WEEKS" -> n * TimeUnit.DAYS.toHours(7);
            case "M", "MONTH", "MONTHS" -> -n;
            case "Y", "YEAR", "YEARS" -> -n * 12;
            default -> throw new CdbException("cannot read TTL unit [ttl=" + ttl + ']', pos);
        };
        if (Math.abs(hoursOrMonths) > Integer.MAX_VALUE) {
            throw outOfRange(ttl, pos);
        }
        return hoursOrMonths < 0 ? hoursOrMonths : TimeUnit.HOURS.toMicros(hoursOrMonths);
    }

    private static CdbException outOfRange(final String ttl, final int pos) {
        return new CdbException("cannot read TTL out of range [ttl=" + ttl + ", maxHoursOrMonths=" + Integer.MAX_VALUE
                + ']', pos);
    }

    private static ZonedDateTime zoned(final long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, MICROS_PER_SECOND)).atZone(ZoneOffset.UTC);
    }

    private static long micros(final ZonedDateTime t) {
        return t.toEpochSecond() * MICROS_PER_SECOND;
    }

    private static int digits(final String s, final int from, final int to, final String text, final int pos) {
        int v = 0;
        for (int i = from; i < to; i++) {
            v = v * 10 + digit(s.charAt(i), text, pos);
        }
        return v;
    }

    private static int digit(final char c, final String text, final int pos) {
        if (c < '0' || c > '9') {
            throw unparsable(text, pos);
        }
        return c - '0';
    }

    private static CdbException unparsable(final String text, final int pos) {
        return new CdbException("cannot parse timestamp [value=" + text + ']', pos);
    }
}
