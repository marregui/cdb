package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.vector.Field;

import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Descending SAMPLE BY with a small limit can leave older frames unread, keeping full buckets and their results.
class SampleByLatestCursorTest {

    @TempDir
    private Path root;

    /// A limit the scan cannot meet reads at most a quarter of the rows and of the frames again before the full pass.
    /// The newest frames hold most rows in the first case, where the rows run out first, and the fewest in the second,
    /// where the frames do.
    @Test
    void boundsTheRowsReadAgainWhenTheLimitIsNotMet() {
        final List<PartitionReader> largeNewest = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            largeNewest.add(RowsFakes.partition(i, 1));
        }
        largeNewest.add(RowsFakes.partition(40, 12));
        final List<PartitionReader> smallNewest = new ArrayList<>();
        smallNewest.add(RowsFakes.partition(-60, 120));
        for (int i = 60; i < 64; i++) {
            smallNewest.add(RowsFakes.partition(i, 1));
        }
        // 44 frames each: suffixes of 1 and 2 frames, 3 + 6 rows, then all 52; of 1, 2 and 4, 1 + 2 + 4, then all 124
        assertThat(rowsReadPastTheLimit(largeNewest, 52)).isEqualTo(3 + 6 + 52);
        assertThat(rowsReadPastTheLimit(smallNewest, 124)).isEqualTo(1 + 2 + 4 + 124);
    }

    /// Two newest frames are empty after a filter. The older requested bucket spans three frames and two partitions.
    /// Cancelling values in that bucket distinguish forward and backward floating-point merges.
    @Test
    void growsTheSuffixAndKeepsFrameOrder() {
        final AtomicInteger oldReads = new AtomicInteger();
        final List<PartitionReader> parts = List.of(
                watched(RowsFakes.partition(-150, 165), oldReads),
                RowsFakes.partition(15, 3),
                partition(new long[] {20, 21, 30, 60, 61, 62, 63, 64, 65},
                        new double[] {0, 0, 0, 1e17, 0, 0, -1e17, 0, 0}),
                partition(new long[] {66, 67, 68, 80, 81, 82, 100, 101, 102, 120, 121, 122},
                        new double[] {1, Double.NaN, 0, 2, 3, 4, 0, 0, 0, 0, 0, 0}));
        try (final QueryPool pool = QueryPool.of(2)) {
            final QueryContext ctx = new QueryContext(null, pool);
            final List<List<Object>> latest = fakeSample(parts, 2, ctx);
            assertThat(oldReads.get()).isZero();
            final List<List<Object>> full = fakeSample(parts, 0, ctx);
            assertThat(oldReads.get()).isPositive();
            assertThat(latest).isEqualTo(full.subList(full.size() - 2, full.size()));
            assertThat(latest).containsExactly(List.of(60L, 9L, 1.0), List.of(80L, 3L, 9.0));
        }
    }

    /// A LONG sum in a discarded bucket still fails. OFFSET, HAVING, keys, FILL and other orders keep full sampling.
    @Test
    void keepsErrorsAndOtherQueryShapes() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            run(store, """
                    INSERT INTO t VALUES ('1970-01-01T00:00:00Z', 9223372036854775807),
                    ('1970-01-01T00:00:01Z', 1), ('1970-01-02T01:00:00Z', 2), ('1970-01-02T02:00:00Z', 3)
                    """);
            addOlderDays(store);
            final Plan overflow = plan(store, "SELECT ts, sum(x) FROM t SAMPLE BY 1h ORDER BY ts DESC LIMIT 1");
            assertThatThrownBy(() -> drain(Executor.open(overflow, store, 0))).isInstanceOf(CdbException.class)
                    .hasMessageContaining("cannot sum past the range of a LONG");
            final String unkeyed = "SELECT ts, count(*) FROM t SAMPLE BY 1h";
            for (final String sql : List.of(
                    unkeyed + " ORDER BY ts DESC LIMIT 0, 1",
                    unkeyed + " ORDER BY ts DESC LIMIT -1",
                    unkeyed + " ORDER BY ts LIMIT 1",
                    unkeyed + " ORDER BY 2 DESC LIMIT 1",
                    unkeyed + " HAVING count(*) > 1 ORDER BY ts DESC LIMIT 1",
                    unkeyed + " FILL(NULL) ORDER BY ts DESC LIMIT 1",
                    "SELECT ts, x, count(*) FROM t SAMPLE BY 1h ORDER BY ts DESC LIMIT 1")) {
                assertThat(Executor.explain(plan(store, sql), store, 0)).as(sql).doesNotContain("latest=");
            }
        }
    }

    /// Bounds and bucket order use the nanosecond column's unit, including several buckets in one microsecond.
    @Test
    void keepsNanosecondBucketStartsAndTheInclusiveCutoff() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE t (ts TIMESTAMP_NS, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            run(store, """
                    INSERT INTO t VALUES ('1970-01-02T00:00:00.000000001Z', 1),
                    ('1970-01-03T00:00:00.000000001Z', 2), ('1970-01-03T00:00:00.000000099Z', 3),
                    ('1970-01-03T00:00:00.000000100Z', 4), ('1970-01-03T00:00:00.000000200Z', 5),
                    ('1970-01-03T00:00:00.000000201Z', 6)
                    """);
            addOlderDays(store);
            final Plan query = plan(store, """
                    SELECT ts, max(x) FROM t WHERE ts <= '1970-01-03T00:00:00.000000200Z'
                    SAMPLE BY 100n ORDER BY ts DESC LIMIT 2
                    """);
            assertThat(drain(Executor.open(query, store, 0)).rows()).containsExactly(
                    List.of(172_800_000_000_200L, 5L), List.of(172_800_000_000_100L, 4L));
        }
    }

    /// At the bottom of the microsecond range the fixed-stride floor can wrap. Keep that bucket's existing result.
    @Test
    void keepsTheFullPathWhenTheOldestBucketCanWrap() {
        final List<PartitionReader> parts = List.of(
                partition(new long[] {Long.MIN_VALUE + 1}, new double[] {1}),
                RowsFakes.partition(30, 12));
        try (final QueryPool pool = QueryPool.of(0)) {
            final QueryContext ctx = new QueryContext(null, pool);
            final List<List<Object>> plain = fakeSample(parts, 0, ctx);
            assertThat(plain.getLast()).isEqualTo(List.of(Long.MAX_VALUE - 1, 1L, 1.0));
            assertThat(fakeSample(parts, 1, ctx)).isEqualTo(plain);
        }
    }

    /// SQL orders by a hidden bucket or a selected one, preserving bounds and deciding after filtering which
    /// buckets exist. An oversized limit or a filter matching no rows still answers.
    @Test
    void sortsPopulatedBucketsAfterFiltering() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            run(store, """
                    INSERT INTO t VALUES ('1970-01-01T10:00:00Z', 10), ('1970-01-01T23:59:59Z', 20),
                    ('1970-01-02T00:00:00Z', 30), ('1970-01-02T00:59:59Z', 40), ('1970-01-02T06:00:00Z', 50),
                    ('1970-01-03T22:00:00Z', 60), ('1970-01-04T22:00:00Z', 70)
                    """);
            addOlderDays(store);
            final String bounded = " FROM t WHERE ts < '1970-01-04T22:00:00Z' AND x < 60 SAMPLE BY 5h";
            final Plan hidden = plan(store, "SELECT count(*) n, max(x) m" + bounded + " ORDER BY ts DESC LIMIT 2");
            assertThat(Executor.explain(hidden, store, 0)).contains("latest=2");
            assertThat(drain(Executor.open(hidden, store, 0)).rows()).containsExactly(
                    List.of(1L, 50L), List.of(3L, 40L));
            final Plan selected = plan(store, "SELECT ts bucket, count(*) n" + bounded
                    + " ORDER BY bucket DESC LIMIT 20");
            assertThat(drain(Executor.open(selected, store, 0)).rows()).extracting(List::getLast)
                    .containsExactly(1L, 3L, 1L);
            final Plan empty = plan(store, "SELECT ts, count(*) FROM t WHERE x < 0 SAMPLE BY 5h"
                    + " ORDER BY ts DESC LIMIT 2");
            assertThat(drain(Executor.open(empty, store, 0)).rows()).isEmpty();
        }
    }

    /** Adds a row on each of the 60 days before 1970, so that the newest partitions are a small part of the scan. */
    private static void addOlderDays(final Store store) {
        final List<String> rows = new ArrayList<>();
        for (int i = 60; i > 0; i--) {
            rows.add("('" + LocalDate.EPOCH.minusDays(i) + "T00:00:00Z', 100)");
        }
        run(store, "INSERT INTO t VALUES " + String.join(", ", rows));
    }

    private static List<List<Object>> fakeSample(
            final List<PartitionReader> parts,
            final long limit,
            final QueryContext ctx
    ) {
        final List<Field> in = List.of(field("ts", CdbType.TIMESTAMP), field("d", CdbType.DOUBLE));
        final Plan scan = new Plan.Scan("t", new int[] {0, 2}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false, in);
        final Bound timestamp = new Bound.Column(0, CdbType.TIMESTAMP);
        final Bound cutoff = new Bound.Constant(100L, CdbType.TIMESTAMP);
        final Plan filtered = new Plan.Filter(scan, new Bound.Call("<", List.of(timestamp, cutoff), CdbType.BOOLEAN));
        final List<Bound.Agg> aggs = List.of(new Bound.Agg("count", List.of(), false, CdbType.LONG),
                new Bound.Agg("sum", List.of(new Bound.Column(1, CdbType.DOUBLE)), false, CdbType.DOUBLE));
        final List<Field> out = List.of(in.getFirst(), field("n", CdbType.LONG), field("total", CdbType.DOUBLE));
        final Plan.SampleBy sample = new Plan.SampleBy(filtered, 0, 10, "U", List.of(), aggs, List.of(), out, limit);
        final RowsFakes.FakeReader reader = new RowsFakes.FakeReader(RowsFakes.table(), parts);
        return drain(SampleByCursor.parallel(FrameSource.of(filtered, reader, 3, ctx), sample, 0)).rows();
    }

    private static PartitionReader partition(final long[] ts, final double[] d) {
        return new RowsFakes.FakePartition(ts[0], ts[ts.length - 1], ts.length, new Object[] {ts, null, d});
    }

    private static Plan plan(final Store store, final String sql) {
        return Planner.plan(Parser.parse(sql), store::def, 0);
    }

    /** The timestamps read for a limit above the number of buckets, whose answer is the full path's. */
    private static int rowsReadPastTheLimit(final List<PartitionReader> parts, final int scanRows) {
        final AtomicInteger reads = new AtomicInteger();
        final List<PartitionReader> counted = parts.stream().map(p -> watched(p, reads)).toList();
        try (final QueryPool pool = QueryPool.of(2)) {
            final QueryContext ctx = new QueryContext(null, pool);
            final List<List<Object>> full = fakeSample(counted, 0, ctx);
            assertThat(reads.getAndSet(0)).isEqualTo(scanRows);
            assertThat(fakeSample(counted, 100, ctx)).isEqualTo(full);
            return reads.get();
        }
    }

    private static void run(final Store store, final String sql) {
        Executor.execute((Plan.Change) plan(store, sql), store, 0);
    }

    /** {@code source}, adding the rows of each timestamp read to {@code reads}. */
    private static PartitionReader watched(final PartitionReader source, final AtomicInteger reads) {
        return new PartitionReader() {
            @Override
            public void booleans(final int column, final long from, final int n, final boolean[] dst) {
                source.booleans(column, from, n, dst);
            }

            @Override
            public void doubles(final int column, final long from, final int n, final double[] dst) {
                source.doubles(column, from, n, dst);
            }

            @Override
            public void longs(final int column, final long from, final int n, final long[] dst) {
                reads.addAndGet(n);
                source.longs(column, from, n, dst);
            }

            @Override
            public long lowerBound() {
                return source.lowerBound();
            }

            @Override
            public long maxTimestamp() {
                return source.maxTimestamp();
            }

            @Override
            public long minTimestamp() {
                return source.minTimestamp();
            }

            @Override
            public long rowCount() {
                return source.rowCount();
            }

            @Override
            public void texts(final int column, final long from, final int n, final String[] dst) {
                source.texts(column, from, n, dst);
            }
        };
    }
}
