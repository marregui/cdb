package dev.marregui.cdb.internal.exec;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;

import static org.assertj.core.api.Assertions.assertThat;

/// [ViewSpans] maps changes of an input to the buckets of the view and back. Expected instants come from `java.time`;
/// spans are compared by their ends, since [TimeSpans] holds arrays.
class ViewSpansTest {

    private static final long HOUR_MICROS = 3_600_000_000L;
    private static final long MIN = Long.MIN_VALUE;
    private static final long MAX = Long.MAX_VALUE;

    /// A change that starts or ends inside a bucket touches all of it, and one on its last microsecond only that one.
    @Test
    void touchedCoversWholeBuckets() {
        final ViewInput hours = exact(1, "h");
        assertSpans(ViewSpans.touched(hours, TimeSpans.of(HOUR_MICROS + 5, HOUR_MICROS + 7)),
                HOUR_MICROS, 2 * HOUR_MICROS - 1);
        assertSpans(ViewSpans.touched(hours, TimeSpans.of(HOUR_MICROS, HOUR_MICROS)), HOUR_MICROS, 2 * HOUR_MICROS - 1);
        assertSpans(ViewSpans.touched(hours, TimeSpans.of(HOUR_MICROS - 1, HOUR_MICROS - 1)), 0, HOUR_MICROS - 1);
        assertSpans(ViewSpans.touched(hours, TimeSpans.of(HOUR_MICROS - 1, HOUR_MICROS)), 0, 2 * HOUR_MICROS - 1);
        assertSpans(ViewSpans.touched(hours, TimeSpans.of(-1, -1)), -HOUR_MICROS, -1);
    }

    /// Changes apart in the input that meet in one bucket, or in neighbours, touch one span; others stay apart.
    @Test
    void touchedJoinsSpansThatMeet() {
        final ViewInput hours = exact(1, "h");
        assertSpans(ViewSpans.touched(hours, spans(5, 6, 10, 11, HOUR_MICROS + 1, HOUR_MICROS + 2)),
                0, 2 * HOUR_MICROS - 1);
        assertSpans(ViewSpans.touched(hours, spans(5, 6, 2 * HOUR_MICROS, 2 * HOUR_MICROS)),
                0, HOUR_MICROS - 1, 2 * HOUR_MICROS, 3 * HOUR_MICROS - 1);
        assertSpans(ViewSpans.touched(hours, TimeSpans.NONE));
    }

    /// Months and years end on the last microsecond of their last day, whatever their length.
    @Test
    void calendarBucketsHaveTheirOwnLength() {
        final long leapDay = micros("2024-02-29T10:00:00Z");
        final TimeSpans change = TimeSpans.of(leapDay, leapDay);
        assertSpans(ViewSpans.touched(exact(1, "M"), change),
                micros("2024-02-01T00:00:00Z"), micros("2024-03-01T00:00:00Z") - 1);
        assertSpans(ViewSpans.touched(exact(3, "M"), change),
                micros("2024-01-01T00:00:00Z"), micros("2024-04-01T00:00:00Z") - 1);
        assertSpans(ViewSpans.touched(exact(1, "y"), change),
                micros("2024-01-01T00:00:00Z"), micros("2025-01-01T00:00:00Z") - 1);
        assertSpans(ViewSpans.touched(exact(1, "d"), change),
                micros("2024-02-29T00:00:00Z"), micros("2024-03-01T00:00:00Z") - 1);
    }

    /// Weeks run from Monday to Sunday.
    @Test
    void weeksStartOnMonday() {
        final long thursday = micros("2024-02-29T10:00:00Z");
        assertSpans(ViewSpans.touched(exact(1, "w"), TimeSpans.of(thursday, thursday)),
                micros("2024-02-26T00:00:00Z"), micros("2024-03-04T00:00:00Z") - 1);
        assertSpans(ViewSpans.touched(exact(1, "w"), TimeSpans.ALL), MIN, MAX);
    }

    /// A change of the right side of a join with a tolerance touches the rows up to that much later, not before.
    @Test
    void toleranceReachesForward() {
        final ViewInput right = new ViewInput("t", ViewMapping.BOUNDED, 0, "", 0, 50);
        assertSpans(ViewSpans.touched(right, TimeSpans.of(100, 110)), 100, 160);
        assertSpans(ViewSpans.needed(right, 100, 110), 50, 110);
        assertSpans(ViewSpans.covered(right, TimeSpans.of(100, 200)), 100, 150);
        assertSpans(ViewSpans.covered(right, TimeSpans.of(100, 149)));
        final ViewInput bucketed = new ViewInput("t", ViewMapping.BOUNDED, 1, "h", 0, 50);
        assertSpans(ViewSpans.touched(bucketed, TimeSpans.of(HOUR_MICROS - 50, HOUR_MICROS - 50)),
                0, 2 * HOUR_MICROS - 1);
        assertSpans(ViewSpans.touched(bucketed, TimeSpans.of(HOUR_MICROS - 51, HOUR_MICROS - 51)), 0, HOUR_MICROS - 1);
    }

    /// A reach the other way: a change touches the rows up to that much earlier, not later. With a bucket, it touches
    /// that of the earliest row it reaches, and a bucket needs the rows up to that much after its end.
    @Test
    void aReachBeforeGoesBackward() {
        final ViewInput in = new ViewInput("t", ViewMapping.BOUNDED, 0, "", 30, 0);
        assertSpans(ViewSpans.touched(in, TimeSpans.of(100, 110)), 70, 110);
        assertSpans(ViewSpans.needed(in, 100, 110), 100, 140);
        assertSpans(ViewSpans.covered(in, TimeSpans.of(100, 200)), 130, 200);
        assertSpans(ViewSpans.covered(in, TimeSpans.of(100, 129)));
        final ViewInput bucketed = new ViewInput("t", ViewMapping.BOUNDED, 1, "h", 50, 0);
        assertSpans(ViewSpans.touched(bucketed, TimeSpans.of(HOUR_MICROS + 49, HOUR_MICROS + 49)),
                0, 2 * HOUR_MICROS - 1);
        assertSpans(ViewSpans.touched(bucketed, TimeSpans.of(HOUR_MICROS + 50, HOUR_MICROS + 50)),
                HOUR_MICROS, 2 * HOUR_MICROS - 1);
        assertSpans(ViewSpans.needed(bucketed, HOUR_MICROS, HOUR_MICROS), HOUR_MICROS, 2 * HOUR_MICROS + 49);
        assertSpans(ViewSpans.covered(bucketed, TimeSpans.of(HOUR_MICROS, 2 * HOUR_MICROS - 1)),
                HOUR_MICROS + 50, 2 * HOUR_MICROS - 1);
    }

    /// One input with no bounded reach is enough for a view to be stored whole or not at all.
    @Test
    void oneFullInputStoresTheViewWhole() {
        final ViewInput full = new ViewInput("u", ViewMapping.FULL, 0, "", 0, 0);
        final RefreshPolicy onRead = new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0);
        assertThat(ViewSpans.isStoredWhole(new ViewDef("", onRead, List.of(exact(1, "h"), full)))).isTrue();
        assertThat(ViewSpans.isStoredWhole(new ViewDef("", onRead, List.of(exact(1, "h"))))).isFalse();
    }

    /// Output that is not whole buckets needs the input of whole ones, and covers only the buckets it holds whole.
    @Test
    void coveredHoldsOnlyWholeBuckets() {
        final ViewInput hours = exact(1, "h");
        assertSpans(ViewSpans.needed(hours, HOUR_MICROS + 1, 2 * HOUR_MICROS), HOUR_MICROS, 3 * HOUR_MICROS - 1);
        assertSpans(ViewSpans.covered(hours, TimeSpans.of(HOUR_MICROS, 3 * HOUR_MICROS - 1)),
                HOUR_MICROS, 3 * HOUR_MICROS - 1);
        assertSpans(ViewSpans.covered(hours, TimeSpans.of(1, 3 * HOUR_MICROS - 2)), HOUR_MICROS, 2 * HOUR_MICROS - 1);
        assertSpans(ViewSpans.covered(hours, TimeSpans.of(1, HOUR_MICROS)));
    }

    /// Nanosecond buckets that start or end inside a microsecond take that microsecond in.
    @Test
    void nanosecondBucketsRoundOutward() {
        final ViewInput nanos = exact(1_500, "n");
        assertSpans(ViewSpans.touched(nanos, TimeSpans.of(0, 0)), 0, 1);
        assertSpans(ViewSpans.touched(nanos, TimeSpans.of(2, 2)), 1, 2);
        assertSpans(ViewSpans.touched(nanos, TimeSpans.of(1, 1)), 0, 2);
        assertSpans(ViewSpans.covered(nanos, TimeSpans.of(0, 2)), 0, 2);
        assertSpans(ViewSpans.touched(exact(1, "n"), TimeSpans.of(7, 7)), 7, 7);
        assertSpans(ViewSpans.touched(nanos, TimeSpans.ALL), MIN, MAX);
    }

    /// The ends of time stay the ends of time: nothing overflows, and all of the output covers all of the input.
    @Test
    void theEndsOfTimeHold() {
        for (final ViewInput in : List.of(exact(1, "h"), exact(1, "M"), exact(7, "y"), exact(2, "w"), exact(9, "n"),
                new ViewInput("t", ViewMapping.BOUNDED, 0, "", 0, 50))) {
            assertSpans(ViewSpans.touched(in, TimeSpans.ALL), MIN, MAX);
            assertSpans(ViewSpans.needed(in, MIN, MAX), MIN, MAX);
            assertSpans(ViewSpans.covered(in, TimeSpans.ALL), MIN, MAX);
        }
        final TimeSpans last = ViewSpans.touched(exact(1, "d"), TimeSpans.of(MAX, MAX));
        assertSpans(last, AggBuckets.floor(MAX, 1, "d"), MAX);
    }

    /// A change of an input with no bounded reach touches everything, and only a whole computation covers it.
    @Test
    void fullMappingIsAllOrNothing() {
        final ViewInput full = new ViewInput("t", ViewMapping.FULL, 0, "", 0, 0);
        assertSpans(ViewSpans.touched(full, TimeSpans.of(5, 5)), MIN, MAX);
        assertSpans(ViewSpans.touched(full, TimeSpans.NONE));
        assertSpans(ViewSpans.needed(full, 5, 5), MIN, MAX);
        assertSpans(ViewSpans.covered(full, TimeSpans.of(0, MAX)));
        assertSpans(ViewSpans.covered(full, TimeSpans.ALL), MIN, MAX);
    }

    /// For random changes: what they touch needs at least their own rows, and once computed covers them.
    @Test
    void touchedOutputReadsAndCoversItsChange() {
        final long seed = Long.getLong("cdb.exec.seed", System.nanoTime());
        System.out.println("ViewSpansTest seed [cdb.exec.seed=" + seed + ']');
        final SplittableRandom random = new SplittableRandom(seed);
        final String[] units = {"U", "T", "s", "m", "h", "d", "M", "y", "w"};
        for (int i = 0; i < 2_000; i++) {
            final long after = random.nextLong(3 * HOUR_MICROS);
            final ViewInput in = new ViewInput("t", ViewMapping.BOUNDED, 1 + random.nextLong(20),
                    units[random.nextInt(units.length)], 0, after);
            final long from = random.nextLong(-100_000 * HOUR_MICROS, 500_000 * HOUR_MICROS);
            final long to = from + random.nextLong(2_000 * HOUR_MICROS);
            final TimeSpans touched = ViewSpans.touched(in, TimeSpans.of(from, to));
            final TimeSpans covered = ViewSpans.covered(in, touched);
            final TimeSpans needed =
                    ViewSpans.needed(in, touched.fromMicros()[0], touched.toMicros()[0]);
            assertThat(covered.fromMicros()[0]).as("%s from %d", in, from).isLessThanOrEqualTo(from);
            assertThat(covered.toMicros()[0]).as("%s to %d", in, to).isGreaterThanOrEqualTo(to);
            assertThat(needed.fromMicros()[0]).as("%s from %d", in, from).isLessThanOrEqualTo(from);
            assertThat(needed.toMicros()[0]).as("%s to %d", in, to).isGreaterThanOrEqualTo(to);
        }
    }

    /// What is dirty is the view's own spans and those its inputs touch, without the buckets whose rows are gone.
    @Test
    void dirtyLeavesOutWhatLostItsRows() {
        final ViewDef def = new ViewDef("", new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0),
                List.of(exact(1, "h"), new ViewInput("u", ViewMapping.EXACT, 1, "h", 0, 0)));
        final Views.Dirty state = new Views.Dirty(1, TimeSpans.of(0, HOUR_MICROS - 1),
                Map.of("t", TimeSpans.of(4 * HOUR_MICROS + 1, 6 * HOUR_MICROS + 1),
                        "u", TimeSpans.of(9 * HOUR_MICROS, 9 * HOUR_MICROS)),
                Map.of("t", TimeSpans.of(5 * HOUR_MICROS, 5 * HOUR_MICROS + 1)));
        assertSpans(ViewSpans.dirty(def, state),
                0, HOUR_MICROS - 1, 4 * HOUR_MICROS, 5 * HOUR_MICROS - 1, 6 * HOUR_MICROS,
                7 * HOUR_MICROS - 1, 9 * HOUR_MICROS, 10 * HOUR_MICROS - 1);
    }

    /// Lost rows of an input with no bounded reach freeze nothing: the view would never be computed again.
    @Test
    void lostRowsOfAFullInputFreezeNothing() {
        final ViewDef def = new ViewDef("", new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0),
                List.of(new ViewInput("t", ViewMapping.FULL, 0, "", 0, 0)));
        final Views.Dirty state = new Views.Dirty(1, TimeSpans.NONE, Map.of("t", TimeSpans.of(9, 9)),
                Map.of("t", TimeSpans.of(5, 5)));
        assertSpans(ViewSpans.dirty(def, state), MIN, MAX);
    }

    private static void assertSpans(final TimeSpans actual, final long... fromTo) {
        final TimeSpans expected = spans(fromTo);
        assertThat(actual.fromMicros()).isEqualTo(expected.fromMicros());
        assertThat(actual.toMicros()).isEqualTo(expected.toMicros());
    }

    private static ViewInput exact(final long count, final String unit) {
        return new ViewInput("t", ViewMapping.EXACT, count, unit, 0, 0);
    }

    private static long micros(final String instant) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, Instant.parse(instant));
    }

    private static TimeSpans spans(final long... fromTo) {
        final long[] from = new long[fromTo.length / 2];
        final long[] to = new long[from.length];
        for (int i = 0; i < from.length; i++) {
            from[i] = fromTo[2 * i];
            to[i] = fromTo[2 * i + 1];
        }
        return new TimeSpans(from, to);
    }
}
