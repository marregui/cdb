package dev.marregui.cdb.internal.exec;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.vector.Field;

import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static org.assertj.core.api.Assertions.assertThat;

/// A `SAMPLE BY` marked as needing its newest buckets alone reads every frame where the newest frames would not answer
/// it, and gives every bucket then; and its buckets at the ends of the range of a timestamp.
class SampleByLatestEdgeTest {

    private static final Field TS = field("ts", CdbType.TIMESTAMP);
    private static final Field X = field("x", CdbType.LONG);
    private static final Field D = field("d", CdbType.DOUBLE);
    private static final Plan.Scan SCAN = scan(false);
    private static final Bound.Agg COUNT = new Bound.Agg("count", List.of(), false, CdbType.LONG);
    private static final Plan.SampleBy COUNTS = counts(SCAN, 10, List.of(), COUNT, List.of());
    private static final List<PartitionReader> PARTS = List.of(RowsFakes.partition(0, 60),
            RowsFakes.partition(60, 30), RowsFakes.partition(90, 30));

    /// The newest bucket alone is given where the newest frames answer.
    @Test
    void theNewestBucketIsReadAlone() {
        assertThat(sampled(COUNTS, 1, PARTS)).containsExactly(List.of(110L, 10L));
    }

    /// With a fill, a key, a limit no array holds, one frame, rows newest first, a filter or an aggregate that can
    /// fail, or an oldest bucket before every timestamp, every bucket is given, as without the mark.
    @Test
    void everyBucketIsGivenWhereTheNewestFramesDoNotAnswer() {
        final Bound x = new Bound.Column(1, CdbType.LONG);
        final Bound mayFail = new Bound.Call("cast", List.of(new Bound.Column(0, CdbType.TIMESTAMP)),
                CdbType.TIMESTAMP_NS);
        final Plan filtered = new Plan.Filter(SCAN,
                new Bound.Call("=", List.of(mayFail, mayFail), CdbType.BOOLEAN));
        everyBucket(counts(filtered, 10, List.of(), COUNT, List.of()), 1, PARTS);
        everyBucket(counts(SCAN, 10, List.of(), COUNT, List.of("null")), 1, PARTS);
        everyBucket(counts(SCAN, 10, List.of(x), COUNT, List.of()), 1, PARTS);
        everyBucket(COUNTS, Integer.MAX_VALUE, PARTS);
        everyBucket(COUNTS, 1, List.of(RowsFakes.partition(0, 2)));
        everyBucket(counts(scan(true), 10, List.of(), COUNT, List.of()), 1, PARTS);
        everyBucket(counts(SCAN, 10, List.of(), new Bound.Agg("max", List.of(mayFail), false, CdbType.TIMESTAMP_NS),
                List.of()), 1, PARTS);
        everyBucket(counts(SCAN, 2, List.of(), COUNT, List.of()), 1,
                List.of(instants(Long.MIN_VALUE + 1, Long.MIN_VALUE + 3), RowsFakes.partition(0, 30)));
    }

    /// The last bucket there is ends past the range of a timestamp: its rows are in it, and together.
    @Test
    void theLastBucketHoldsItsRows() {
        final long start = Long.MAX_VALUE / 10 * 10;
        assertThat(sampled(COUNTS, 0, List.of(instants(start - 1, start, start + 1, Long.MAX_VALUE))))
                .containsExactly(List.of(start - 10, 1L), List.of(start, 3L));
    }

    private static void everyBucket(final Plan.SampleBy spec, final long latest, final List<PartitionReader> parts) {
        final List<List<Object>> all = sampled(spec, 0, parts);
        assertThat(all).isNotEmpty();
        assertThat(sampled(spec, latest, parts)).isEqualTo(all);
    }

    private static List<List<Object>> sampled(
            final Plan.SampleBy spec,
            final long latest,
            final List<PartitionReader> parts
    ) {
        final Plan.SampleBy marked = new Plan.SampleBy(spec.child(), 0, spec.count(), spec.unit(), spec.keys(),
                spec.aggs(), spec.fill(), spec.fields(), latest);
        final RowsFakes.FakeReader reader = new RowsFakes.FakeReader(RowsFakes.table(), parts);
        final QueryContext ctx = new QueryContext(null, QueryPool.of(0));
        return drain(SampleByCursor.parallel(FrameSource.of(spec.child(), reader, 3, ctx), marked, 0)).rows();
    }

    private static Plan.Scan scan(final boolean newestFirst) {
        return new Plan.Scan("t", new int[] {0, 1, 2}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), newestFirst,
                List.of(TS, X, D));
    }

    private static Plan.SampleBy counts(
            final Plan child,
            final int micros,
            final List<Bound> keys,
            final Bound.Agg agg,
            final List<String> fill
    ) {
        final Field value = field("n", agg.type());
        return new Plan.SampleBy(child, 0, micros, "U", keys, List.of(agg), fill,
                keys.isEmpty() ? List.of(TS, value) : List.of(TS, X, value));
    }

    private static PartitionReader instants(final long... ts) {
        return new RowsFakes.FakePartition(ts[0], ts[ts.length - 1], ts.length,
                new Object[] {ts, new long[ts.length], Arrays.stream(ts).asDoubleStream().toArray()});
    }
}
