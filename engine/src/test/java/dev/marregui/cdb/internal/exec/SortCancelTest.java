package dev.marregui.cdb.internal.exec;

import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A sort and a window answer a cancel in the work that follows the read of their input: the cancel is given at a
/// known step of that work, so no test measures time.
class SortCancelTest {

    private static final int ROWS = 200_000;
    private static final List<Field> FIELDS = List.of(field("x", CdbType.LONG), field("k", CdbType.LONG));
    private static final List<Plan.SortKey> BY_X = List.of(new Plan.SortKey(0, false));
    private static final Bound X = new Bound.Column(0, CdbType.LONG);
    private static final Bound K = new Bound.Column(1, CdbType.LONG);
    private static final long SEED = Long.getLong("cdb.exec.seed", System.nanoTime());

    /// A sort of row numbers stops within a few pages' worth of comparisons of the cancel, wherever it comes: in the
    /// short runs, in the merges, in the last merge; rows already in order included, which merge nothing.
    /// Seed in the output; replay with `-Dcdb.exec.seed=<seed>`.
    @Test
    void aSortOfRowNumbersStopsSoonAfterTheCancel() {
        System.out.println("aSortOfRowNumbersStopsSoonAfterTheCancel seed=" + SEED);
        final long[] shuffled = new Random(SEED).longs(ROWS).toArray();
        final long[] inOrder = new long[ROWS];
        for (final long[] keys : new long[][] {shuffled, inOrder}) {
            final AtomicInteger all = new AtomicInteger();
            AggSort.sorted(ROWS, (a, b) -> {
                all.incrementAndGet();
                return Long.compare(keys[a], keys[b]);
            });
            for (int tenth = 0; tenth < 10; tenth++) {
                final int cancelAt = (int) ((long) all.get() * tenth / 10) + 1;
                final CdbCancel cancel = new CdbCancel();
                final AtomicInteger compared = new AtomicInteger();
                assertThatThrownBy(() -> AggSort.sorted(ROWS, (a, b) -> {
                    if (compared.incrementAndGet() == cancelAt) {
                        cancel.cancel();
                    }
                    return Long.compare(keys[a], keys[b]);
                }, context(cancel))).as("cancel at comparison %d", cancelAt).isInstanceOf(CdbException.class);
                // a run of under two pages has at most 11 levels of merges of a comparison a row
                assertThat(compared.get() - cancelAt).as("comparisons after the cancel")
                        .isLessThan(12 * 2 * Page.CAPACITY);
            }
        }
    }

    /// An `ORDER BY` whose cancel comes with the end of its input fails instead of sorting the rows, whole or with a
    /// limit under and over the row count; without a cancel it answers.
    @Test
    void anOrderByCancelledAtTheEndOfItsInputFails() {
        for (final long limit : new long[] {-1, ROWS / 2, ROWS * 2L}) {
            final CdbCancel cancel = new CdbCancel();
            try (final Cursor cursor = new SortCursor(new CancelsAtEnd(rows(), cancel), BY_X, limit,
                    context(cancel))) {
                assertThatThrownBy(cursor::next).as("limit=%d", limit).isInstanceOf(CdbException.class);
            }
            try (final Cursor cursor = new SortCursor(rows(), BY_X, limit, context(new CdbCancel()))) {
                assertThat(cursor.next().size).as("limit=%d", limit).isEqualTo(Page.CAPACITY);
            }
        }
    }

    /// Every kind of window call, sorted, partitioned, both or neither, fails when the cancel comes with the end of
    /// its input; without a cancel it answers.
    @Test
    void aWindowCancelledAtTheEndOfItsInputFails() {
        for (final List<Bound> partitionBy : List.of(List.<Bound>of(), List.of(K))) {
            for (final List<Plan.SortKey> orderBy : List.of(List.<Plan.SortKey>of(), BY_X)) {
                for (final String function : new String[] {"row_number", "lag", "sum"}) {
                    final List<Bound> args = "row_number".equals(function) ? List.of() : List.of(X);
                    final Bound.WindowCall call = new Bound.WindowCall(function, args, partitionBy, orderBy,
                            CdbType.LONG);
                    final Plan.Window spec = new Plan.Window(null, List.of(call),
                            List.of(FIELDS.get(0), FIELDS.get(1), field("w", CdbType.LONG)));
                    final CdbCancel cancel = new CdbCancel();
                    try (final Cursor cursor = new WindowCursor(new CancelsAtEnd(rows(), cancel), spec, 0,
                            context(cancel))) {
                        assertThatThrownBy(cursor::next).as("%s", call).isInstanceOf(CdbException.class);
                    }
                    try (final Cursor cursor = new WindowCursor(rows(), spec, 0, context(new CdbCancel()))) {
                        assertThat(cursor.next().size).as("%s", call).isEqualTo(Page.CAPACITY);
                    }
                }
            }
        }
    }

    /// `LATEST ON` and `SAMPLE BY` sort what they grouped: a cancel that comes with the end of their input fails them
    /// before that sort; without a cancel they answer.
    @Test
    void groupedRowsCancelledBeforeTheirSortFail() {
        final List<Field> fields = List.of(field("ts", CdbType.TIMESTAMP), field("k", CdbType.LONG));
        final Plan.LatestOn latest = new Plan.LatestOn(null, 0, new int[] {1}, false);
        final Plan.SampleBy sample = new Plan.SampleBy(null, 0, 1, "s", List.of(),
                List.of(new Bound.Agg("count", List.of(), false, CdbType.LONG)), List.of(),
                List.of(fields.getFirst(), field("n", CdbType.LONG)));
        for (final boolean isLatest : new boolean[] {true, false}) {
            for (final boolean isCancelled : new boolean[] {true, false}) {
                final CdbCancel cancel = new CdbCancel();
                // a timestamp a second apart and a key of its own each, the latest first
                final Cursor rows = RowsFakes.cursor(fields, ROWS, Page.CAPACITY,
                        r -> new Object[] {(ROWS - r) * 1_000_000L, (long) r});
                final Cursor input = isCancelled ? new CancelsAtEnd(rows, cancel) : rows;
                try (final Cursor cursor = isLatest ? new LatestOnCursor(input, latest, context(cancel))
                        : new SampleByCursor(input, sample, 0L, context(cancel))) {
                    if (isCancelled) {
                        assertThatThrownBy(cursor::next).as("latest=%s", isLatest).isInstanceOf(CdbException.class);
                    } else {
                        assertThat(cursor.next().size).as("latest=%s", isLatest).isEqualTo(Page.CAPACITY);
                    }
                }
            }
        }
    }

    // x counts down, so the order is not the input's; k has 1,000 values
    private static RowsFakes.ListCursor rows() {
        return RowsFakes.cursor(FIELDS, ROWS, Page.CAPACITY,
                r -> new Object[] {(long) (ROWS - r), (long) (r % 1_000)});
    }

    private static QueryContext context(final CdbCancel cancel) {
        return new QueryContext(cancel, QueryPool.shared());
    }

    /// The rows of `input`, the cancel given as its end is read.
    private record CancelsAtEnd(Cursor input, CdbCancel cancel) implements Cursor {

        @Override
        public List<Field> fields() {
            return input.fields();
        }

        @Override
        public Page next() {
            final Page page = input.next();
            if (page == null) {
                cancel.cancel();
            }
            return page;
        }

        @Override
        public void close() {
            input.close();
        }
    }
}
