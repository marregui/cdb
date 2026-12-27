package dev.marregui.cdb.internal.agg;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `sum` of LONGs answers the exact total or fails: a total past the range of a LONG, or equal to the value that stands
/// for NULL, is an error, and a total that fits is answered whatever its partial sums were. Seed in the output; replay
/// with `-Dcdb.agg.seed=<seed>`.
class LongSumTest {

    private static final long SEED = Long.getLong("cdb.agg.seed", System.nanoTime());
    private static final BigInteger MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static final String REFUSED = "cannot sum past the range of a LONG";

    @TempDir
    private Path root;

    /// Random values, many near both ends of the range, over a few groups, cut into frames that each arrive a row, a
    /// page or a run at a time and are merged: every group answers what BigInteger does, or fails where that does not
    /// fit.
    @Test
    void matchesBigIntegerForAnyFrames() {
        System.out.println("matchesBigIntegerForAnyFrames seed=" + SEED);
        final Random random = new Random(SEED);
        int refused = 0;
        int answered = 0;
        for (int trial = 0; trial < 3_000; trial++) {
            final int groups = 1 + random.nextInt(3);
            final BigInteger[] want = new BigInteger[groups];
            final Accumulator total = new LongSumAccumulator();
            total.ensure(groups);
            final int frames = 1 + random.nextInt(4);
            for (int f = 0; f < frames; f++) {
                final Accumulator frame = new LongSumAccumulator();
                frame.ensure(groups);
                feed(frame, random, want);
                for (int g = 0; g < groups; g++) {
                    total.merge(g, frame, g);
                }
            }
            for (int g = 0; g < groups; g++) {
                final int group = g;
                final Vector out = Vector.of(CdbType.LONG, 1);
                if (want[g] != null && want[g].abs().compareTo(MAX) > 0) {
                    assertThatThrownBy(() -> total.write(group, out, 0)).as("sum %s", want[g])
                            .isInstanceOf(CdbException.class).hasMessageStartingWith(REFUSED);
                    refused++;
                } else {
                    total.write(g, out, 0);
                    assertThat(out.getLong(0)).isEqualTo(want[g] == null ? Vector.NULL_LONG : want[g].longValueExact());
                    answered++;
                }
            }
        }
        assertThat(refused).isGreaterThan(300);
        assertThat(answered).isGreaterThan(300);
    }

    /// Every form of `sum` a query can take fails past the range, and says what to write instead: ungrouped, by group,
    /// over a time bucket, over a window, element by element. `sum(x::double)` answers.
    @Test
    void everyFormOfTheQueryFails() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, g LONG, v LONG) TIMESTAMP(ts) PARTITION BY HOUR");
            cdb.run("INSERT INTO t SELECT CAST(x * 3600000000 AS TIMESTAMP), x % 2, 9223372036854775807"
                    + " FROM long_sequence(4)");
            for (final String sql : List.of("SELECT sum(v) FROM t", "SELECT g, sum(v) FROM t GROUP BY g",
                    "SELECT ts, sum(v) FROM t SAMPLE BY 1d", "SELECT sum(v) OVER (ORDER BY ts) FROM t",
                    "SELECT sum(v) OVER (PARTITION BY g) FROM t",
                    "SELECT array_elem_sum(ARRAY[v, 1]) FROM t")) {
                assertThatThrownBy(() -> cdb.run(sql)).as(sql).isInstanceOf(CdbException.class)
                        .hasMessageContaining(REFUSED).hasMessageContaining("[use=sum(x::double)]");
            }
            assertThat(cdb.run("SELECT sum(v::double) FROM t").getDouble(0, 0)).isEqualTo(4 * 0x1p63);
        }
    }

    /// A total that fits is answered though its first rows leave the range, over partitions read as their own frames.
    @Test
    void aPartialSumPastTheRangeIsNoError() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY HOUR");
            cdb.run("INSERT INTO t SELECT CAST(x * 3600000000 AS TIMESTAMP),"
                    + " CASE WHEN x <= 2 THEN 9223372036854775807 ELSE -9223372036854775807 END FROM long_sequence(4)");
            assertThat(cdb.run("SELECT sum(v) FROM t").getLong(0, 0)).isZero();
            assertThat(cdb.run("SELECT sum(v) FROM t WHERE v > 0 AND ts < '1970-01-01T02:00:00Z'").getLong(0, 0))
                    .isEqualTo(Long.MAX_VALUE);
        }
    }

    // up to 40 rows, added in one of the three ways, and to `want`, whose element stays null while no value came
    private static void feed(final Accumulator frame, final Random random, final BigInteger[] want) {
        final int size = random.nextInt(40);
        final Vector value = Vector.of(CdbType.LONG, 40);
        final int[] groups = new int[size];
        final int way = random.nextInt(3);
        final int single = random.nextInt(want.length);
        for (int i = 0; i < size; i++) {
            groups[i] = way == 2 ? single : random.nextInt(want.length);
            final long v = switch (random.nextInt(8)) {
                case 0 -> Vector.NULL_LONG;
                case 1 -> Long.MAX_VALUE;
                case 2 -> -Long.MAX_VALUE;
                case 3 -> random.nextLong();
                case 4 -> -1L;
                default -> random.nextInt(100);
            };
            value.setLong(i, v);
            if (v != Vector.NULL_LONG) {
                final BigInteger before = want[groups[i]] == null ? BigInteger.ZERO : want[groups[i]];
                want[groups[i]] = before.add(BigInteger.valueOf(v));
            }
        }
        switch (way) {
            case 0 -> {
                for (int i = 0; i < size; i++) {
                    frame.add(groups[i], value, i);
                }
            }
            case 1 -> frame.addAll(groups, value, size);
            default -> frame.addRange(single, value, 0, size);
        }
    }
}
