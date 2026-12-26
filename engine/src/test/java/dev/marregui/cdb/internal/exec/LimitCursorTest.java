package dev.marregui.cdb.internal.exec;

import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static dev.marregui.cdb.internal.exec.RowsFakes.SIZES;
import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.longs;
import static dev.marregui.cdb.internal.exec.RowsFakes.range;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [LimitCursor] keeps rows `[lo, hi)`, negative bounds from the end, as QuestDB's `LIMIT` does on
/// `long_sequence(10)` (values 1 to 10, here 0 to 9).
class LimitCursorTest {

    private static final long SEED = Long.getLong("cdb.exec.seed", System.nanoTime());

    /// Each row is a `LIMIT` QuestDB 9.x answered on `long_sequence(10)`: its bounds and its first and last value,
    /// less one, `-1, -1` for none. `LIMIT -n` is `(-n, 0)`; `LIMIT a, b` with `a > b` swaps them.
    @ParameterizedTest(name = "lo={0} hi={1}")
    @CsvSource({
        "0, 3, 0, 2",
        "-3, 0, 7, 9",
        "2, 4, 2, 3",
        "-4, -1, 6, 8",
        "3, -2, 3, 7",
        "4, 2, 2, 3",
        "0, 0, -1, -1",
        "-20, 0, 0, 9",
        "-2, -5, 5, 7",
        "3, -20, -1, -1",
        "8, 20, 8, 9",
        "0, -3, 0, 6",
        "-20, -8, 0, 1",
        "5, 0, 0, 4",
        "-3, -3, -1, -1",
    })
    void matchesQuestDb(final long lo, final long hi, final long first, final long last) {
        final List<Long> out = drain(new LimitCursor(longs(10, 3), lo, hi)).longs();
        assertThat(out).isEqualTo(first < 0 ? List.of() : range(first, last + 1));
    }

    /// `LIMIT -n, m` with `m > 0` is refused, as QuestDB refuses it, and the child is closed.
    @Test
    void refusesANegativeLowAndPositiveHigh() {
        final RowsFakes.ListCursor child = longs(10, 3);
        assertThatThrownBy(() -> new LimitCursor(child, -2, 3)).isInstanceOf(CdbException.class)
                .hasMessageContaining("[lo=-2, hi=3]");
        assertThat(child.closed()).isTrue();
    }

    /// Windows across page ends, from the start and from the end, come out whole and packed at every size.
    @Test
    void slicesAcrossPagesAtEverySize() {
        final long[][] bounds = {{0, 1025}, {1, 1024}, {1023, 2049}, {-1025, 0}, {-1, 0}, {0, -1}, {-2000, -1000}};
        for (final int n : SIZES) {
            for (final int pageSize : new int[] {Page.CAPACITY, 700}) {
                for (final long[] b : bounds) {
                    final long lo = b[0] < 0 ? Math.max(0, n + b[0]) : Math.min(n, b[0]);
                    final long hi = b[1] < 0 ? Math.max(0, n + b[1]) : b[1] == 0 ? n : Math.min(n, b[1]);
                    final RowsFakes.Drained out = drain(new LimitCursor(longs(n, pageSize), b[0], b[1]));
                    assertThat(out.longs()).as("n=%d page=%d lo=%d hi=%d", n, pageSize, b[0], b[1])
                            .isEqualTo(range(lo, Math.max(lo, hi)));
                    assertThat(out.packed()).as("n=%d page=%d lo=%d hi=%d", n, pageSize, b[0], b[1]).isTrue();
                }
            }
        }
    }

    /// Any bounds over any input cut into pages of any size answer what the same cut of a list answers, or are refused.
    /// Seed in the output; replay with `-Dcdb.exec.seed=<seed>`.
    @Test
    void matchesAListForRandomBounds() {
        System.out.println("matchesAListForRandomBounds seed=" + SEED);
        final Random random = new Random(SEED);
        for (int trial = 0; trial < 5_000; trial++) {
            final int n = random.nextInt(4) == 0 ? random.nextInt(5) : random.nextInt(4_000);
            final int pageSize = random.nextBoolean() ? 1 + random.nextInt(50) : 1 + random.nextInt(Page.CAPACITY);
            final long lo = bound(random, n);
            final long hi = bound(random, n);
            final String what = "n=%d page=%d lo=%d hi=%d".formatted(n, pageSize, lo, hi);
            final RowsFakes.ListCursor child = longs(n, pageSize);
            if (lo < 0 && hi > 0) {
                assertThatThrownBy(() -> new LimitCursor(child, lo, hi)).as(what).isInstanceOf(CdbException.class);
                continue;
            }
            final RowsFakes.Drained out = drain(new LimitCursor(child, lo, hi));
            assertThat(out.longs()).as(what).isEqualTo(cut(range(0, n), lo, hi));
            assertThat(out.packed()).as(what).isTrue();
        }
    }

    /// `LIMIT a, -b` hands a page out as soon as `b` rows follow it, and holds no more than those and a page.
    @Test
    void handsAPageOutOnceEnoughRowsFollow() {
        final RowsFakes.ListCursor child = longs(100 * Page.CAPACITY, Page.CAPACITY);
        QueryMemory.scoped(new QueryMemory.Budget(1L << 30), () -> {
            final LimitCursor cursor = new LimitCursor(child, 0, -1_500);
            final long pageBytes = (long) Long.BYTES * Page.CAPACITY;
            for (int p = 1; p <= 98; p++) {
                assertThat(cursor.next()).isNotNull();
                assertThat(child.pulled()).isEqualTo(p + 2);
                assertThat(QueryMemory.current().heldBytes()).isLessThan(4 * pageBytes);
            }
            assertThat(cursor.next().size).isEqualTo(2 * Page.CAPACITY - 1_500);
            assertThat(cursor.next()).isNull();
            assertThat(child.closed()).isTrue();
            cursor.close();
            assertThat(QueryMemory.current().heldBytes()).isZero();
            return null;
        });
    }

    /// With non-negative bounds the child is pulled only until the window is full, then closed.
    @Test
    void stopsPullingOnceSatisfied() {
        final RowsFakes.ListCursor child = longs(3000, Page.CAPACITY);
        final LimitCursor cursor = new LimitCursor(child, 0, 10);
        final Page first = cursor.next();
        assertThat(first.size).isEqualTo(10);
        assertThat(cursor.next()).isNull();
        assertThat(child.pulled()).isEqualTo(1);
        assertThat(child.closed()).isTrue();
        cursor.close();
    }

    /// A full input page wholly inside the window is handed on as it is.
    @Test
    void passesAWholePageThrough() {
        final RowsFakes.ListCursor child = longs(3000, Page.CAPACITY);
        final RowsFakes.Drained out = drain(new LimitCursor(child, 1024, 2048));
        assertThat(out.pages()).containsExactly(child.pages().get(1));
    }

    // about the input's size on either side, sometimes 0 or an end of the range
    private static long bound(final Random random, final int n) {
        return switch (random.nextInt(12)) {
            case 0 -> 0L;
            case 1 -> Long.MIN_VALUE;
            case 2 -> Long.MAX_VALUE;
            default -> random.nextInt(-n - 10, n + 10);
        };
    }

    // the rule as the class documents it, on a list
    private static List<Long> cut(final List<Long> rows, final long lo, final long hi) {
        final boolean swapped = lo > hi && (hi >= 0 || lo < 0);
        final long from = swapped ? hi : lo;
        final long to = swapped ? lo : hi;
        final int n = rows.size();
        final long first = from < 0 ? Math.max(0, n + from) : Math.min(n, from);
        final long end = to < 0 ? Math.max(0, n + to) : from < 0 ? n : Math.min(n, to);
        return first < end ? rows.subList((int) first, (int) end) : List.of();
    }
}
