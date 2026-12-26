package dev.marregui.cdb.internal.planner;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/// The time ranges a WHERE of bounds joined by AND and OR allows: as few as hold its instants, the same ones the
/// product of its terms gives, and found in time that follows the number of terms. Seed in the output; replay with
/// `-Dcdb.ranges.seed=<seed>`.
class PruningRangesTest {

    private static final int EXPRESSIONS = 20_000;
    private static final String[] COMPARISONS = {"=", "<", "<=", ">", ">="};
    private static final Bound TS = new Bound.Column(0, CdbType.TIMESTAMP);

    /// Random nested expressions over few instants, the ends of time among them, answer the ranges that multiplying
    /// every range by every other answers, whichever side of a comparison the column is on.
    @Test
    void randomExpressionsMatchTheProductOfTheirTerms() {
        final long seed = Long.getLong("cdb.ranges.seed", System.nanoTime());
        System.out.println("PruningRangesTest seed [cdb.ranges.seed=" + seed + ']');
        final Random random = new Random(seed);
        for (int i = 0; i < EXPRESSIONS; i++) {
            final Bound where = expression(random, 4);
            final Plan.TimeRanges ranges = Pruning.ranges(where, 0, CdbType.TIMESTAMP, 0L);
            final List<long[]> expected = coalesced(product(where));
            assertThat(ranges.from()).as("%s", where).isEqualTo(expected.stream().mapToLong(r -> r[0]).toArray());
            assertThat(ranges.to()).as("%s", where).isEqualTo(expected.stream().mapToLong(r -> r[1]).toArray());
        }
    }

    /// A thousand AND terms, each of two bounds joined by OR, whose ranges overlap, are one range; as many whose
    /// ranges leave a gap each keep a thousand gaps. The bound on the wait is far above the milliseconds this takes;
    /// the product of so many terms would never end.
    @Test
    void aThousandPairsStayAsManyRanges() {
        final List<Bound> overlapping = new ArrayList<>();
        final List<Bound> apart = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            overlapping.add(call("or", compare(">", 10L + i), compare(">", 5_000L + i)));
            apart.add(call("or", compare("<", 10L * i), compare(">", 10L * i)));
        }
        final Plan.TimeRanges one = ranges(new Bound.Call("and", overlapping, CdbType.BOOLEAN));
        assertThat(one.from()).containsExactly(1_010L);
        assertThat(one.to()).containsExactly(Long.MAX_VALUE);
        final Plan.TimeRanges many = ranges(new Bound.Call("and", apart, CdbType.BOOLEAN));
        assertThat(many.from()).hasSize(1_001).startsWith(Long.MIN_VALUE, 1L, 11L);
        assertThat(many.to()).hasSize(1_001).startsWith(-1L, 9L, 19L).endsWith(Long.MAX_VALUE);
    }

    private static Plan.TimeRanges ranges(final Bound where) {
        return assertTimeoutPreemptively(Duration.ofSeconds(30),
                () -> Pruning.ranges(where, 0, CdbType.TIMESTAMP, 0L));
    }

    private static Bound expression(final Random random, final int depth) {
        final int kind = depth == 0 ? 2 + random.nextInt(4) : random.nextInt(6);
        if (kind < 2) {
            final List<Bound> args = new ArrayList<>();
            for (int i = 1 + random.nextInt(3); i >= 0; i--) {
                args.add(expression(random, depth - 1));
            }
            return new Bound.Call(kind == 0 ? "and" : "or", args, CdbType.BOOLEAN);
        }
        if (kind == 2) {
            final List<Bound> args = new ArrayList<>(List.of(TS));
            for (int i = random.nextInt(4); i >= 0; i--) {
                args.add(instant(random));
            }
            return new Bound.Call("in", args, CdbType.BOOLEAN);
        }
        if (kind == 3) {
            return call("between", TS, instant(random), instant(random));
        }
        final String op = COMPARISONS[random.nextInt(COMPARISONS.length)];
        return random.nextBoolean() ? call(op, TS, instant(random)) : call(op, instant(random), TS);
    }

    private static Bound instant(final Random random) {
        final long value = switch (random.nextInt(12)) {
            case 0 -> Long.MAX_VALUE;
            case 1 -> Long.MAX_VALUE - 1;
            case 2 -> Long.MIN_VALUE + 1;
            default -> random.nextInt(24);
        };
        return new Bound.Constant(value, CdbType.TIMESTAMP);
    }

    private static Bound compare(final String op, final long value) {
        return call(op, TS, new Bound.Constant(value, CdbType.TIMESTAMP));
    }

    private static Bound call(final String function, final Bound... args) {
        return new Bound.Call(function, List.of(args), CdbType.BOOLEAN);
    }

    /// The ranges of `where` in no order, an AND as every range of one side cut with every range of the other.
    private static List<long[]> product(final Bound where) {
        final Bound.Call call = (Bound.Call) where;
        final List<Bound> args = call.args();
        List<long[]> out = new ArrayList<>();
        switch (call.function()) {
            case "or" -> {
                for (final Bound a : args) {
                    out.addAll(product(a));
                }
            }
            case "and" -> {
                out.add(new long[] {Long.MIN_VALUE, Long.MAX_VALUE});
                for (final Bound a : args) {
                    final List<long[]> both = new ArrayList<>();
                    for (final long[] left : out) {
                        for (final long[] right : product(a)) {
                            add(both, Math.max(left[0], right[0]), Math.min(left[1], right[1]));
                        }
                    }
                    out = both;
                }
            }
            case "in" -> {
                for (final Bound a : args.subList(1, args.size())) {
                    add(out, value(a), value(a));
                }
            }
            default -> leaf(out, call);
        }
        return out;
    }

    private static void leaf(final List<long[]> out, final Bound.Call call) {
        final List<Bound> args = call.args();
        if ("between".equals(call.function())) {
            final long one = value(args.get(1));
            final long other = value(args.get(2));
            add(out, Math.min(one, other), Math.max(one, other));
            return;
        }
        final boolean onLeft = args.getFirst() instanceof Bound.Column;
        final long value = value(onLeft ? args.getLast() : args.getFirst());
        switch (onLeft ? call.function() : Pruning.flip(call.function())) {
            case ">" -> {
                if (value < Long.MAX_VALUE) {
                    add(out, value + 1, Long.MAX_VALUE);
                }
            }
            case ">=" -> add(out, value, Long.MAX_VALUE);
            case "<" -> add(out, Long.MIN_VALUE, value - 1);
            case "<=" -> add(out, Long.MIN_VALUE, value);
            default -> add(out, value, value);
        }
    }

    private static long value(final Bound constant) {
        return (Long) ((Bound.Constant) constant).value();
    }

    private static void add(final List<long[]> out, final long from, final long to) {
        if (from <= to) {
            out.add(new long[] {from, to});
        }
    }

    /// `found` in order, those that touch joined.
    private static List<long[]> coalesced(final List<long[]> found) {
        found.sort(Comparator.comparingLong(range -> range[0]));
        final List<long[]> out = new ArrayList<>();
        for (final long[] range : found) {
            if (!out.isEmpty() && (out.getLast()[1] == Long.MAX_VALUE || range[0] <= out.getLast()[1] + 1)) {
                out.getLast()[1] = Math.max(out.getLast()[1], range[1]);
            } else {
                out.add(range.clone());
            }
        }
        return out;
    }
}
