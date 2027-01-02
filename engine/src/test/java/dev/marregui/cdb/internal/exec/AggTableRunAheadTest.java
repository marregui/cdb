package dev.marregui.cdb.internal.exec;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;

import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static org.assertj.core.api.Assertions.assertThat;

/// [AggTable#mergeFrames] lets the workers run several frames each past a slow one while the partial tables are
/// small, and one each while they are large, so that few large ones wait in memory.
@Timeout(60)
class AggTableRunAheadTest {

    private static final int THREADS = 3;
    private static final int FRAMES = 200;
    // the frame the merge waits for while the others run on, where frames before it matter
    private static final int SLOW = 50;
    // how long the slow frame waits for more frames to start: long against a worker's next claim (micros)
    private static final long SLOW_MILLIS = 300L;
    // 16 bytes a group at least, so above the 128 KiB of a small partial
    private static final int MANY_GROUPS = 16 * Page.CAPACITY;

    /// With one group a frame, the three workers get twelve frames and one more past the slow one. That is the first
    /// frame, which the merge awaits whoever runs it: a later one the merging thread may run before its turn, while it
    /// awaits an earlier one, and the frames others may start are counted from that.
    @Test
    void smallPartialsLetTheWorkersRunOn() {
        assertThat(ranPastTheSlowFrame(0, 1, 1)).isEqualTo(4 * THREADS + 1);
    }

    /// With thousands of groups a frame, they stop after one frame each and one more.
    @Test
    void largePartialsHoldTheWorkers() {
        assertThat(ranPastTheSlowFrame(SLOW, MANY_GROUPS, MANY_GROUPS)).isBetween(0, THREADS + 1);
    }

    /// Small frames first, then large ones from the slow one on: no more large partials wait than one a worker and one
    /// more, as the worker that makes the first large one holds the others.
    @Test
    void theFirstLargePartialHoldsTheWorkers() {
        assertThat(ranPastTheSlowFrame(SLOW, 1, MANY_GROUPS)).isBetween(0, THREADS + 1);
    }

    // how far past the slow frame others had started when it ended, each frame before it of `before` groups, and it and
    // the later ones of `groups`
    private static int ranPastTheSlowFrame(final int slow, final int before, final int groups) {
        final AtomicInteger highest = new AtomicInteger(-1);
        final AtomicInteger seen = new AtomicInteger(-1);
        try (final QueryPool pool = QueryPool.of(THREADS)) {
            final AggTable total = table();
            total.mergeFrames(new Frames(new QueryContext(null, pool)), frame -> {
                highest.accumulateAndGet(frame, Math::max);
                if (frame == slow) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(SLOW_MILLIS));
                    seen.set(highest.get() - slow);
                }
                return filled(frame < slow ? before : groups);
            });
            assertThat(total.groups()).isEqualTo(groups);
        }
        return seen.get();
    }

    private static AggTable table() {
        return new AggTable(List.of(CdbType.LONG),
                List.of(new Bound.Agg("count", List.of(), false, CdbType.LONG)), 0L);
    }

    private static AggTable filled(final int groups) {
        final AggTable table = table();
        for (int from = 0; from < groups; from += Page.CAPACITY) {
            final Page page = Page.allocate(List.of(field("k", CdbType.LONG)));
            page.size = Math.min(Page.CAPACITY, groups - from);
            for (int i = 0; i < page.size; i++) {
                page.columns[0].setLong(i, from + i);
            }
            table.add(page, page.columns);
        }
        return table;
    }

    /// Two hundred frames whose rows the test makes itself.
    private record Frames(QueryContext context) implements FrameInput {

        @Override
        public int frames() {
            return FRAMES;
        }

        @Override
        public Cursor open(final int frame) {
            throw new AssertionError("the test makes the partials");
        }
    }
}
