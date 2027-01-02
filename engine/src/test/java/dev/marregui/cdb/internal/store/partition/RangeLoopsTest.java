package dev.marregui.cdb.internal.store.partition;

import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/// The fast loops of a filter keep the rows that a plain loop over one value at a time keeps, in its order, of a whole
/// range of rows and of those that an earlier filter left.
class RangeLoopsTest {

    private static final double[] EDGES = {Double.NEGATIVE_INFINITY, -Double.MAX_VALUE, -1.0, -Double.MIN_VALUE, -0.0,
            0.0, Double.MIN_VALUE, 1.0, Double.MAX_VALUE, Double.POSITIVE_INFINITY};
    private static final int ROWS = 1_500;

    /// Random values, few and many kept, with NULL or NaN of any payload, kept or dropped, and without, extremes and
    /// both zeros among them, for random ranges, inside and outside, and random rows of the block. The seed is printed
    /// and is replayed through `cdb.range.loops`.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsWhatAPlainLoopKeeps(final boolean doubles) {
        final long seed = Long.getLong("cdb.range.loops", System.nanoTime());
        System.out.println("RangeLoopsTest doubles=" + doubles + " seed=" + seed);
        final Random random = new Random(seed);
        for (int round = 0; round < 3_000; round++) {
            final int spread = 1 << random.nextInt(12);
            final int nullShare = random.nextInt(3) * random.nextInt(40);
            final int edgeShare = random.nextInt(3) * random.nextInt(20);
            final long[] bits = new long[ROWS];
            for (int i = 0; i < ROWS; i++) {
                bits[i] = random.nextInt(100) < nullShare ? nullBits(random, doubles)
                        : value(random, doubles, spread, random.nextInt(100) < edgeShare);
            }
            final long one = key(value(random, doubles, spread, random.nextInt(8) == 0), doubles);
            final long other = switch (random.nextInt(5)) {
                case 0 -> one;
                case 1 -> Long.MAX_VALUE;
                case 2 -> Long.MIN_VALUE;
                default -> key(value(random, doubles, spread, false), doubles);
            };
            final boolean swapped = random.nextInt(20) == 0;
            final long lo = swapped ? Math.max(one, other) : Math.min(one, other);
            final long hi = swapped ? Math.min(one, other) : Math.max(one, other);
            final int row = random.nextInt(ROWS);
            final int end = row + random.nextInt(ROWS - row + 1);
            check(bits, doubles, lo, hi, random.nextInt(4) == 0, random.nextBoolean(), row, end,
                    "seed " + seed + ", round " + round);
        }
    }

    /// Each bound beside a value of the block, one off and equal, for the types' extremes and both zeros.
    @Test
    void boundsAtTheEdges() {
        final long[] longs = {Long.MIN_VALUE, Long.MIN_VALUE + 1L, -1L, 0L, 1L, Long.MAX_VALUE - 1L, Long.MAX_VALUE};
        final long[] doubles = new long[EDGES.length + 1];
        for (int i = 0; i < EDGES.length; i++) {
            doubles[i] = Double.doubleToRawLongBits(EDGES[i]);
        }
        doubles[EDGES.length] = Double.doubleToRawLongBits(Double.NaN);
        for (final boolean isDouble : new boolean[] {false, true}) {
            final long[] few = isDouble ? doubles : longs;
            for (final long first : few) {
                // one value in a group of its own, so that a group keeps few rows
                for (final long second : few) {
                    final long[] bits = new long[256];
                    Arrays.fill(bits, first);
                    for (int i = 0; i < bits.length; i += 32) {
                        bits[i] = second;
                    }
                    for (final long low : few) {
                        for (final long high : few) {
                            for (int kind = 0; kind < 4; kind++) {
                                check(bits, isDouble, key(low, isDouble), key(high, isDouble), kind > 1, kind % 2 == 0,
                                        0, bits.length, "values " + first + ' ' + second + ", " + low + ' ' + high);
                            }
                        }
                    }
                }
            }
        }
    }

    // compares keep with the plain definition, over a block whose bounds are those of the rows and of none beside them
    private static void check(final long[] bits, final boolean doubles, final long lo, final long hi,
            final boolean outside, final boolean nulls, final int row, final int end, final String what) {
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        boolean hasNull = false;
        final int[] expected = new int[end - row];
        int count = 0;
        for (int i = 0; i < bits.length; i++) {
            final boolean isNull = doubles ? Double.isNaN(Double.longBitsToDouble(bits[i])) : bits[i] == Long.MIN_VALUE;
            final long key = key(bits[i], doubles);
            if (isNull) {
                hasNull = true;
            } else {
                min = Math.min(min, key);
                max = Math.max(max, key);
            }
            if (i >= row && i < end && (isNull ? nulls : (key >= lo && key <= hi) != outside)) {
                expected[count++] = i + 7;
            }
        }
        final int[] sel = new int[end - row + 2];
        Arrays.fill(sel, -1);

        final int kept = RangeLoops.keep(MemorySegment.ofArray(bits), new ZoneMap.Zone(min, max, hasNull), doubles, -7L,
                row, end, lo, hi, outside, nulls, sel, 2);

        assertThat(Arrays.copyOfRange(sel, 2, kept)).as("%s, [%d, %d], outside %b, NULL %b", what, lo, hi,
                outside, nulls)
                .isEqualTo(Arrays.copyOf(expected, count));
        assertThat(Arrays.copyOf(sel, 2)).containsOnly(-1);

        // two rows of three, after one offset already kept
        final int[] some = new int[end - row + 1];
        int offered = 1;
        final int[] left = new int[count];
        int leftCount = 0;
        for (int i = row; i < end; i++) {
            if (i % 3 != 0) {
                some[offered++] = i + 7;
            }
        }
        for (int i = 0; i < count; i++) {
            if ((expected[i] - 7) % 3 != 0) {
                left[leftCount++] = expected[i];
            }
        }
        final int stayed = RangeLoops.keepOf(MemorySegment.ofArray(bits), new ZoneMap.Zone(min, max, hasNull), doubles,
                -7L, some, 1, offered, lo, hi, outside, nulls, 1);
        assertThat(Arrays.copyOfRange(some, 1, stayed)).as("survivors of %s, [%d, %d], outside %b, NULL %b", what, lo,
                hi, outside, nulls).isEqualTo(Arrays.copyOf(left, leftCount));
        assertThat(some[0]).isZero();
    }

    private static long key(final long bits, final boolean doubles) {
        return doubles ? ZoneMap.doubleKey(bits) : bits;
    }

    private static long nullBits(final Random random, final boolean doubles) {
        return doubles ? 0x7FF0_0000_0000_0001L | random.nextLong() & 0x800F_FFFF_FFFF_FFFFL : Long.MIN_VALUE;
    }

    private static long value(final Random random, final boolean doubles, final int spread, final boolean edge) {
        if (doubles) {
            return Double.doubleToRawLongBits(edge ? EDGES[random.nextInt(EDGES.length)]
                    : (random.nextInt(2 * spread) - spread) / 8.0);
        }
        if (edge) {
            return random.nextBoolean() ? Long.MAX_VALUE - random.nextInt(2) : Long.MIN_VALUE + 1L + random.nextInt(2);
        }
        return random.nextInt(2 * spread) - spread;
    }
}
