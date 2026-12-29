package dev.marregui.cdb.internal.exec;

import java.util.Arrays;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.Civil;

/**
 * The time arithmetic between a materialised view and its inputs, on the buckets of {@link AggBuckets}, so a view's
 * buckets are those its query's {@code SAMPLE BY} makes. Weeks, which only {@code timestamp_floor} and
 * {@code date_trunc} make, start on Monday as those do. A bucket cut by the first or the last time there is ends there.
 */
final class ViewSpans {

    private static final String NANOS = "n";
    private static final String WEEKS = "w";

    private ViewSpans() {
    }

    /** The changes of {@code in} that are fully reflected once {@code output} of the view is computed again. */
    static TimeSpans covered(final ViewInput in, final TimeSpans output) {
        final int n = output.fromMicros().length;
        if (in.mapping() == ViewMapping.FULL) {
            final boolean all = n == 1 && output.fromMicros()[0] == Long.MIN_VALUE
                    && output.toMicros()[0] == Long.MAX_VALUE;
            return all ? TimeSpans.ALL : TimeSpans.NONE;
        }
        final long[] from = new long[n];
        final long[] to = new long[n];
        int size = 0;
        for (int i = 0; i < n; i++) {
            final long start = output.fromMicros()[i];
            final long end = output.toMicros()[i];
            final long firstEnd = bucketEnd(in, start);
            final boolean whole = bucketStart(in, start) == start;
            if (!whole && firstEnd == Long.MAX_VALUE) {
                continue;
            }
            // a bucket cut by an end of the output is not computed whole: its changes stay
            final long lo = whole ? start : firstEnd + 1;
            final long hi = bucketEnd(in, end) == end ? end : minus(bucketStart(in, end), 1);
            // with no time before lo or after hi, nothing there reaches out of the output
            final long first = lo == Long.MIN_VALUE ? lo : plus(lo, in.beforeMicros());
            final long last = hi == Long.MAX_VALUE ? hi : minus(hi, in.afterMicros());
            if (first <= last) {
                from[size] = first;
                to[size++] = last;
            }
        }
        return spans(from, to, size);
    }

    /**
     * The output to compute again: the view's own and what its inputs' changes touch, less what lost its rows. An input
     * mapped to the whole output freezes none of it: there is no part of the output that its lost rows alone made.
     */
    static TimeSpans dirty(final ViewDef def, final Views.Dirty state) {
        TimeSpans dirty = state.own();
        TimeSpans frozen = TimeSpans.NONE;
        for (final ViewInput in : def.inputs()) {
            dirty = dirty.union(touched(in, state.input().getOrDefault(in.table(), TimeSpans.NONE)));
            if (in.mapping() != ViewMapping.FULL) {
                frozen = frozen.union(touched(in, state.removed().getOrDefault(in.table(), TimeSpans.NONE)));
            }
        }
        return dirty.minus(frozen);
    }

    /** Whether no part of the view's output is computed from a part of an input: it is stored whole, or not at all. */
    static boolean isStoredWhole(final ViewDef def) {
        for (final ViewInput in : def.inputs()) {
            if (in.mapping() == ViewMapping.FULL) {
                return true;
            }
        }
        return false;
    }

    /** The rows of {@code in} that the output from {@code fromMicros} to {@code toMicros}, both included, reads. */
    static TimeSpans needed(final ViewInput in, final long fromMicros, final long toMicros) {
        if (in.mapping() == ViewMapping.FULL) {
            return TimeSpans.ALL;
        }
        return TimeSpans.of(minus(bucketStart(in, fromMicros), in.afterMicros()),
                plus(bucketEnd(in, toMicros), in.beforeMicros()));
    }

    /** The output that a change of {@code input} of {@code in} can change, in whole buckets. */
    static TimeSpans touched(final ViewInput in, final TimeSpans input) {
        if (input.isEmpty()) {
            return TimeSpans.NONE;
        }
        if (in.mapping() == ViewMapping.FULL) {
            return TimeSpans.ALL;
        }
        final int n = input.fromMicros().length;
        final long[] from = new long[n];
        final long[] to = new long[n];
        int size = 0;
        for (int i = 0; i < n; i++) {
            final long first = bucketStart(in, minus(input.fromMicros()[i], in.beforeMicros()));
            final long last = bucketEnd(in, plus(input.toMicros()[i], in.afterMicros()));
            // spans apart in the input can meet in one bucket or in neighbours: they become one
            if (size > 0 && first <= plus(to[size - 1], 1)) {
                to[size - 1] = Math.max(to[size - 1], last);
            } else {
                from[size] = first;
                to[size++] = last;
            }
        }
        return spans(from, to, size);
    }

    /**
     * The last microsecond with a time of the bucket holding {@code micros}. The end of time when that bucket cannot be
     * calculated, as at the edges of time or for a unit there is not, which release 1.16.0 took: too much is
     * computed again there, never too little.
     */
    private static long bucketEnd(final ViewInput in, final long micros) {
        final long count = in.bucketCount();
        final String unit = in.bucketUnit();
        if (count == 0) {
            return micros;
        }
        if (unit == null) {
            return Long.MAX_VALUE;
        }
        try {
            return switch (unit) {
                case NANOS -> {
                    final long lastNanos = Timestamps.nanosSaturated(plus(micros, 1)) - 1;
                    final long next = AggBuckets.nextNanos(lastNanos, AggBuckets.fixedStride(count, unit), count, unit);
                    // a time after the last nanosecond timestamp is a bucket of its own
                    yield Math.max(micros, Timestamps.microsFloor(next - 1));
                }
                case WEEKS -> Math.addExact(Civil.floorWeeks(micros, weekStride(count)), weekStride(count)) - 1;
                default -> AggBuckets.next(AggBuckets.floor(micros, count, unit), count, unit) - 1;
            };
        } catch (final ArithmeticException | CdbException _) {
            return Long.MAX_VALUE;
        }
    }

    /** The microsecond the bucket holding {@code micros} starts in, or the first time there is if it starts before. */
    private static long bucketStart(final ViewInput in, final long micros) {
        final long count = in.bucketCount();
        final String unit = in.bucketUnit();
        if (count == 0) {
            return micros;
        }
        if (unit == null) {
            return Long.MIN_VALUE;
        }
        try {
            return switch (unit) {
                case NANOS -> {
                    final long stride = AggBuckets.fixedStride(count, unit);
                    // a time before the first nanosecond timestamp is a bucket of its own
                    yield Math.min(micros,
                            Timestamps.microsFloor(Timestamps.floorNanos(Timestamps.nanosSaturated(micros), stride)));
                }
                case WEEKS -> Civil.floorWeeks(micros, weekStride(count));
                default -> AggBuckets.floor(micros, count, unit);
            };
        } catch (final ArithmeticException | CdbException _) {
            return Long.MIN_VALUE;
        }
    }

    private static long minus(final long micros, final long lengthMicros) {
        return micros < Long.MIN_VALUE + lengthMicros ? Long.MIN_VALUE : micros - lengthMicros;
    }

    private static long plus(final long micros, final long lengthMicros) {
        return micros > Long.MAX_VALUE - lengthMicros ? Long.MAX_VALUE : micros + lengthMicros;
    }

    private static TimeSpans spans(final long[] fromMicros, final long[] toMicros, final int size) {
        return size == 0 ? TimeSpans.NONE
                : new TimeSpans(Arrays.copyOf(fromMicros, size), Arrays.copyOf(toMicros, size));
    }

    private static long weekStride(final long count) {
        return Math.multiplyExact(count, Civil.WEEK_MICROS);
    }
}
