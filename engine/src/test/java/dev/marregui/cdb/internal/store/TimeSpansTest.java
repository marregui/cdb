package dev.marregui.cdb.internal.store;

import java.util.Arrays;
import java.util.BitSet;
import java.util.Random;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The set operations of time spans: what is sorted and apart stays so, both ends are included, and joining the nearest
/// spans to keep a bound loses no time.
class TimeSpansTest {

    private static final long SEED = Long.getLong("cdb.spans.seed", System.nanoTime());
    // times 0 to 63: enough for spans to touch, overlap and nest often
    private static final int TIMES = 64;
    private static final int ROUNDS = 5_000;

    /// Spans are a value: those of the same times are equal and hash alike, however they were made; one microsecond
    /// more at either end makes others.
    @Test
    void equalsOneOfTheSameTimes() {
        final TimeSpans spans = new TimeSpans(new long[] {1L, 5L}, new long[] {2L, 9L});
        final TimeSpans first = TimeSpans.of(1L, 2L);

        assertThat(first.union(TimeSpans.of(5L, 9L))).isEqualTo(spans).hasSameHashCodeAs(spans);
        assertThat(first.union(TimeSpans.of(4L, 9L))).isNotEqualTo(spans);
        assertThat(first.union(TimeSpans.of(5L, 10L))).isNotEqualTo(spans);
    }

    /// The first and the last time there is are neither lost nor wrapped around.
    @Test
    void holdsTheEndsOfTime() {
        final TimeSpans middle = TimeSpans.of(-5L, 5L);
        final TimeSpans outside = TimeSpans.ALL.minus(middle);

        assertThat(outside).isEqualTo(new TimeSpans(new long[] {Long.MIN_VALUE, 6L},
                new long[] {-6L, Long.MAX_VALUE}));
        assertThat(outside.union(middle)).isEqualTo(TimeSpans.ALL);
        assertThat(TimeSpans.ALL.minus(TimeSpans.ALL)).isEqualTo(TimeSpans.NONE);
        assertThat(TimeSpans.ALL.union(TimeSpans.of(1L, 2L))).isEqualTo(TimeSpans.ALL);
    }

    /// Spans that touch become one, as no time lies between them; a gap of one microsecond keeps them apart.
    @Test
    void joinsSpansThatTouch() {
        assertThat(TimeSpans.of(1L, 4L).union(TimeSpans.of(5L, 9L))).isEqualTo(TimeSpans.of(1L, 9L));
        assertThat(TimeSpans.of(1L, 4L).union(TimeSpans.of(6L, 9L)))
                .isEqualTo(new TimeSpans(new long[] {1L, 6L}, new long[] {4L, 9L}));
    }

    /// Past the bound the nearest spans are joined first, among equally near ones the earliest, and none is joined that
    /// need not be.
    @Test
    void joinsTheNearestFirst() {
        final TimeSpans spans = new TimeSpans(new long[] {0L, 10L, 13L, 30L, 33L}, new long[] {1L, 11L, 14L, 31L, 34L});

        assertThat(spans.coalesced(5)).isSameAs(spans);
        assertThat(spans.coalesced(4)).isEqualTo(new TimeSpans(new long[] {0L, 10L, 30L, 33L},
                new long[] {1L, 14L, 31L, 34L}));
        assertThat(spans.coalesced(3)).isEqualTo(new TimeSpans(new long[] {0L, 10L, 30L}, new long[] {1L, 14L, 34L}));
        assertThat(spans.coalesced(1)).isEqualTo(TimeSpans.of(0L, 34L));
        assertThatThrownBy(() -> spans.coalesced(0)).isInstanceOf(IllegalArgumentException.class);
    }

    /// Only spans that hold no time are empty: one instant, both ends the same, is time.
    @Test
    void oneInstantIsNotEmpty() {
        assertThat(TimeSpans.NONE.isEmpty()).isTrue();
        assertThat(TimeSpans.of(0L, 0L).isEmpty()).isFalse();
    }

    /// Every operation answers what the same operation on a set of single times does.
    @Test
    void operationsMatchThoseOnSingleTimes() {
        System.out.println("TimeSpansTest seed=" + SEED);
        final Random random = new Random(SEED);
        for (int round = 0; round < ROUNDS; round++) {
            final TimeSpans a = random(random);
            final TimeSpans b = random(random);
            final BitSet union = times(a);
            union.or(times(b));
            final BitSet both = times(a);
            both.and(times(b));
            final BitSet left = times(a);
            left.andNot(times(b));
            final String of = " of " + a + " and " + b + " [seed=" + SEED + ']';

            assertThat(a.union(b)).as("union" + of).isEqualTo(spans(union));
            assertThat(a.intersect(b)).as("intersection" + of).isEqualTo(spans(both));
            assertThat(a.minus(b)).as("difference" + of).isEqualTo(spans(left));
        }
    }

    /// A gap wider than a signed number holds is still the widest, so it is joined last.
    @Test
    void ordersGapsWiderThanHalfOfTime() {
        final TimeSpans spans = new TimeSpans(new long[] {Long.MIN_VALUE, Long.MAX_VALUE - 9L, Long.MAX_VALUE},
                new long[] {Long.MIN_VALUE + 1L, Long.MAX_VALUE - 8L, Long.MAX_VALUE});

        assertThat(spans.coalesced(2)).isEqualTo(new TimeSpans(new long[] {Long.MIN_VALUE, Long.MAX_VALUE - 9L},
                new long[] {Long.MIN_VALUE + 1L, Long.MAX_VALUE}));
    }

    private static TimeSpans random(final Random random) {
        final BitSet times = new BitSet(TIMES);
        for (int i = random.nextInt(6); i > 0; i--) {
            final int from = random.nextInt(TIMES);
            times.set(from, Math.min(TIMES, from + 1 + random.nextInt(12)));
        }
        return spans(times);
    }

    private static TimeSpans spans(final BitSet times) {
        final long[] from = new long[TIMES];
        final long[] to = new long[TIMES];
        int n = 0;
        for (int start = times.nextSetBit(0); start >= 0; start = times.nextSetBit((int) to[n - 1] + 1)) {
            from[n] = start;
            to[n++] = times.nextClearBit(start) - 1L;
        }
        return new TimeSpans(Arrays.copyOf(from, n), Arrays.copyOf(to, n));
    }

    private static BitSet times(final TimeSpans spans) {
        final BitSet times = new BitSet(TIMES);
        for (int i = 0; i < spans.fromMicros().length; i++) {
            times.set((int) spans.fromMicros()[i], (int) spans.toMicros()[i] + 1);
        }
        return times;
    }
}
