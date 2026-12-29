package dev.marregui.cdb.internal.store.schema;

import java.util.Arrays;

/**
 * Spans of time in microseconds, both ends included: sorted, and apart, so no two of them touch or overlap. The span
 * {@code i} is {@code fromMicros[i]} to {@code toMicros[i]}. The arrays are not copied and must not be written. Two are
 * equal when they hold the same times.
 */
public record TimeSpans(long[] fromMicros, long[] toMicros) {

    /** No time at all. */
    public static final TimeSpans NONE = new TimeSpans(new long[0], new long[0]);
    /** All of time, one span. */
    public static final TimeSpans ALL = of(Long.MIN_VALUE, Long.MAX_VALUE);

    /** The one span from {@code fromMicros} to {@code toMicros}, both included. */
    public static TimeSpans of(final long fromMicros, final long toMicros) {
        return new TimeSpans(new long[]{fromMicros}, new long[]{toMicros});
    }

    /** At most {@code max} spans that hold every time of these: the nearest are joined, with the gap between. */
    public TimeSpans coalesced(final int max) {
        if (max < 1) {
            throw new IllegalArgumentException("cannot join spans into none [max=" + max + ']');
        }
        final int n = fromMicros.length;
        if (n <= max) {
            return this;
        }
        // a gap can be wider than a signed long holds, so the sign bit is flipped to sort it as unsigned
        final long[] gaps = new long[n - 1];
        for (int i = 0; i < gaps.length; i++) {
            gaps[i] = fromMicros[i + 1] - toMicros[i] ^ Long.MIN_VALUE;
        }
        final long[] sorted = gaps.clone();
        Arrays.sort(sorted);
        final int joins = n - max;
        final long widest = sorted[joins - 1];
        int widestLeft = 0;
        for (int i = joins - 1; i >= 0 && sorted[i] == widest; i--) {
            widestLeft++;
        }
        final Builder out = new Builder(max);
        long from = fromMicros[0];
        for (int i = 0; i < gaps.length; i++) {
            if (gaps[i] < widest || gaps[i] == widest && widestLeft-- > 0) {
                continue;
            }
            out.add(from, toMicros[i]);
            from = fromMicros[i + 1];
        }
        out.add(from, toMicros[n - 1]);
        return out.build();
    }

    @Override
    public boolean equals(final Object o) {
        return o instanceof final TimeSpans other && Arrays.equals(fromMicros, other.fromMicros)
                && Arrays.equals(toMicros, other.toMicros);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(fromMicros) + Arrays.hashCode(toMicros);
    }

    /** The times in both. */
    public TimeSpans intersect(final TimeSpans o) {
        final Builder out = new Builder(Math.max(fromMicros.length, o.fromMicros.length));
        int i = 0;
        int j = 0;
        while (i < fromMicros.length && j < o.fromMicros.length) {
            final long from = Math.max(fromMicros[i], o.fromMicros[j]);
            final long to = Math.min(toMicros[i], o.toMicros[j]);
            if (from <= to) {
                out.add(from, to);
            }
            if (toMicros[i] < o.toMicros[j]) {
                i++;
            } else {
                j++;
            }
        }
        return out.build();
    }

    public boolean isEmpty() {
        return fromMicros.length == 0;
    }

    /** The times of these that are not in {@code o}. */
    public TimeSpans minus(final TimeSpans o) {
        if (isEmpty() || o.isEmpty()) {
            return this;
        }
        final Builder out = new Builder(fromMicros.length + o.fromMicros.length);
        int j = 0;
        for (int i = 0; i < fromMicros.length; i++) {
            long from = fromMicros[i];
            final long to = toMicros[i];
            boolean left = true;
            while (j < o.fromMicros.length && o.toMicros[j] < from) {
                j++;
            }
            // the last one reached may cut the next span too, so j stays on it
            for (int k = j; left && k < o.fromMicros.length && o.fromMicros[k] <= to; k++) {
                if (o.fromMicros[k] > from) {
                    out.add(from, o.fromMicros[k] - 1L);
                }
                // no time is left past the last one there is
                left = o.toMicros[k] < to;
                if (left) {
                    from = o.toMicros[k] + 1L;
                }
            }
            if (left) {
                out.add(from, to);
            }
        }
        return out.build();
    }

    @Override
    public String toString() {
        final StringBuilder sb = new StringBuilder("TimeSpans[");
        for (int i = 0; i < fromMicros.length; i++) {
            sb.append(i == 0 ? "" : ", ").append(fromMicros[i]).append("..").append(toMicros[i]);
        }
        return sb.append(']').toString();
    }

    /** The times in either. */
    public TimeSpans union(final TimeSpans o) {
        if (o.isEmpty()) {
            return this;
        }
        if (isEmpty()) {
            return o;
        }
        final Builder out = new Builder(fromMicros.length + o.fromMicros.length);
        int i = 0;
        int j = 0;
        while (i < fromMicros.length || j < o.fromMicros.length) {
            if (j == o.fromMicros.length || i < fromMicros.length && fromMicros[i] <= o.fromMicros[j]) {
                out.join(fromMicros[i], toMicros[i]);
                i++;
            } else {
                out.join(o.fromMicros[j], o.toMicros[j]);
                j++;
            }
        }
        return out.build();
    }

    // spans added in time order, in arrays that grow
    private static final class Builder {

        private long[] from;
        private int size;
        private long[] to;

        Builder(final int capacity) {
            from = new long[capacity];
            to = new long[capacity];
        }

        // a span after the last one, with a gap between
        void add(final long fromMicros, final long toMicros) {
            if (size == from.length) {
                from = Arrays.copyOf(from, size * 2 + 1);
                to = Arrays.copyOf(to, size * 2 + 1);
            }
            from[size] = fromMicros;
            to[size++] = toMicros;
        }

        TimeSpans build() {
            return size == 0 ? NONE : new TimeSpans(Arrays.copyOf(from, size), Arrays.copyOf(to, size));
        }

        // a span that starts no earlier than the last one: one with it when they overlap or touch
        void join(final long fromMicros, final long toMicros) {
            if (size > 0 && (to[size - 1] == Long.MAX_VALUE || fromMicros <= to[size - 1] + 1L)) {
                to[size - 1] = Math.max(to[size - 1], toMicros);
            } else {
                add(fromMicros, toMicros);
            }
        }
    }
}
