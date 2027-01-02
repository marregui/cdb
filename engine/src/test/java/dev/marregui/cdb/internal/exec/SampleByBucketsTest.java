package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static org.assertj.core.api.Assertions.assertThat;

/// SAMPLE BY over frames finds where a long bucket ends by a search and reads no timestamp between: it answers as the
/// serial operator, which looks at every row's, for buckets of any length, and reads few timestamps where the buckets
/// are long. The values are whole numbers, so every sum is exact.
class SampleByBucketsTest {

    private static final int FRAME_ROWS = 20_000;
    private static final long SECOND_MICROS = 1_000_000L;
    private static final String[] UNITS = {"s", "m", "h", "d"};
    private static final int ROUNDS = 40;
    private static final Bound TS = new Bound.Column(0, CdbType.TIMESTAMP);
    private static final Bound X = new Bound.Column(1, CdbType.LONG);
    private static final Bound.Agg COUNT = new Bound.Agg("count", List.of(), false, CdbType.LONG);
    private static final Bound.Agg SUM = new Bound.Agg("sum", List.of(X), false, CdbType.LONG);

    /// Ten rows a second, so an hour holds 36,000: the sums are the serial ones, from fewer than one timestamp in
    /// ten, those of the pages in which a bucket ends.
    @ParameterizedTest
    @EnumSource(value = CdbType.class, names = {"TIMESTAMP", "TIMESTAMP_NS"})
    void longBucketsReadFewTimestamps(final CdbType type) {
        final long[] times = new long[100_000];
        for (int i = 0; i < times.length; i++) {
            times[i] = i * SECOND_MICROS / 10L * (type == CdbType.TIMESTAMP_NS ? 1_000L : 1L);
        }
        final long read = check(type, times, 1, "h", List.of(), List.of(COUNT, SUM));
        assertThat(read).isPositive().isLessThan(times.length / 10);
    }

    /// A sum of fractions is rounded page by page: it has the same bits whether the times are read, for an aggregate
    /// beside it, or not.
    @Test
    void aRoundedSumIsTheSameWithTheTimesReadOrNot() {
        final long[] times = new long[100_000];
        for (int i = 0; i < times.length; i++) {
            times[i] = i * SECOND_MICROS / 11L;
        }
        final Bound.Agg sum = new Bound.Agg("sum", List.of(new Bound.Call("/", List.of(X,
                new Bound.Constant(7.3, CdbType.DOUBLE)), CdbType.DOUBLE)), false, CdbType.DOUBLE);
        final Bound.Agg last = new Bound.Agg("last", List.of(TS), false, CdbType.TIMESTAMP);
        final List<List<Object>> with = overFrames(times, List.of(sum, last));
        final List<List<Object>> without = overFrames(times, List.of(sum));
        assertThat(without).hasSizeGreaterThan(2);
        for (int i = 0; i < without.size(); i++) {
            assertThat(without.get(i)).isEqualTo(with.get(i).subList(0, 2));
        }
    }

    /// The same rows in buckets of a minute, 600 rows: a search would cost more than it saves, so each timestamp is
    /// read once, and a few more at the start of each frame.
    @Test
    void shortBucketsReadEachTimestampOnce() {
        final long[] times = new long[100_000];
        for (int i = 0; i < times.length; i++) {
            times[i] = i * SECOND_MICROS / 10L;
        }
        final long read = check(CdbType.TIMESTAMP, times, 1, "m", List.of(), List.of(COUNT, SUM));
        assertThat(read).isBetween((long) times.length, times.length + 2L * (times.length / FRAME_ROWS));
    }

    /// A month and a year have no length of their own, and a bucket of nanoseconds none in microseconds: however many
    /// rows such a bucket holds, every timestamp is read.
    @ParameterizedTest
    @CsvSource({"TIMESTAMP, 1, M, 30000000", "TIMESTAMP, 1, y, 400000000", "TIMESTAMP_NS, 1, M, 30000000000",
        "TIMESTAMP_NS, 1, y, 400000000000", "TIMESTAMP_NS, 40000, n, 1"})
    void unitsWithoutAStrideInMicrosReadEveryTimestamp(
            final CdbType type,
            final long count,
            final String unit,
            final long step
    ) {
        final long[] times = new long[100_000];
        for (int i = 0; i < times.length; i++) {
            times[i] = i * step;
        }
        assertThat(check(type, times, count, unit, List.of(), List.of(COUNT, SUM)))
                .isGreaterThanOrEqualTo(times.length);
    }

    /// An aggregate or a key that reads the timestamp is given every one.
    @Test
    void aTimestampReadElsewhereIsReadWhole() {
        final long[] times = new long[50_000];
        for (int i = 0; i < times.length; i++) {
            times[i] = i * SECOND_MICROS / 10L;
        }
        final Bound.Agg last = new Bound.Agg("last", List.of(TS), false, CdbType.TIMESTAMP);
        final Bound.Agg distinct = new Bound.Agg("count", List.of(TS), true, CdbType.LONG);
        assertThat(check(CdbType.TIMESTAMP, times, 1, "h", List.of(), List.of(last, distinct)))
                .isGreaterThanOrEqualTo(times.length);
        assertThat(check(CdbType.TIMESTAMP, times, 1, "h", List.of(TS), List.of(COUNT)))
                .isGreaterThanOrEqualTo(times.length);
    }

    /// Random times, dense for a while, then sparse, some equal, before and after the epoch, with and without a key.
    /// Seeds `cdb.buckets.seed0` and `cdb.buckets.seed1`.
    @ParameterizedTest
    @EnumSource(value = CdbType.class, names = {"TIMESTAMP", "TIMESTAMP_NS"})
    void randomTimesAnswerAsTheSerialOperator(final CdbType type) {
        final TwoSeedRandom random = TwoSeedRandom.of("cdb.buckets", "SampleByBucketsTest " + type);
        final long unitsPerMicro = type == CdbType.TIMESTAMP_NS ? 1_000L : 1L;
        for (int round = 0; round < ROUNDS; round++) {
            final long[] times = new long[random.nextInt(60_000) + 1];
            long ts = -random.nextInt(1_000_000) * SECOND_MICROS * unitsPerMicro;
            int step = 1;
            for (int i = 0; i < times.length; i++) {
                if (random.nextInt(15_000) == 0) {
                    step = 1 << random.nextInt(28);
                }
                ts += random.nextInt(step) * unitsPerMicro + random.nextInt((int) unitsPerMicro);
                times[i] = ts;
            }
            final List<Bound> keys = random.nextBoolean()
                    ? List.of()
                    : List.of(new Bound.Call("%", List.of(X, new Bound.Constant(3L, CdbType.LONG)), CdbType.LONG));
            check(type, times, random.nextInt(20) + 1, UNITS[random.nextInt(UNITS.length)], keys,
                    List.of(COUNT, SUM));
        }
    }

    /// Rows without a time, which sort first, and times at both ends of the range of a long, whose buckets' starts or
    /// ends wrap.
    @ParameterizedTest
    @EnumSource(value = CdbType.class, names = {"TIMESTAMP", "TIMESTAMP_NS"})
    void noTimeAndTheEndsOfTheRangeAnswerAsTheSerialOperator(final CdbType type) {
        final int part = 9_000;
        final long[] times = new long[6 * part];
        for (int i = 0; i < part; i++) {
            times[i] = Vector.NULL_LONG;
            times[part + i] = Vector.NULL_LONG + 1L + i;
            times[2 * part + i] = -part + i;
            times[3 * part + i] = i;
            times[4 * part + i] = Long.MAX_VALUE - 2L * part + i;
            times[5 * part + i] = Long.MAX_VALUE - part + 1L + i;
        }
        for (final int from : new int[] {0, 1, 2, 4, 5}) {
            final long[] some = new long[times.length - from * part];
            System.arraycopy(times, from * part, some, 0, some.length);
            check(type, some, 1, "h", List.of(), List.of(COUNT, SUM));
        }
    }

    // the hourly answer over frames, of rows numbered from 0
    private static List<List<Object>> overFrames(final long[] times, final List<Bound.Agg> aggs) {
        final long[] xs = new long[times.length];
        for (int i = 0; i < xs.length; i++) {
            xs[i] = i;
        }
        final TableDef def = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("x", CdbType.LONG)), 0, null, List.of(), 0);
        final List<Field> in = List.of(field("ts", CdbType.TIMESTAMP), field("x", CdbType.LONG));
        final Plan.Scan scan = new Plan.Scan("t", new int[] {0, 1}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false,
                in);
        final List<Field> out = new ArrayList<>();
        out.add(field("ts", CdbType.TIMESTAMP));
        for (final Bound.Agg agg : aggs) {
            out.add(field(agg.function(), agg.type()));
        }
        final FrameSource source = FrameSource.of(scan, new RowsFakes.FakeReader(def, List.of(
                new RowsFakes.FakePartition(times[0], times[times.length - 1], times.length,
                        new Object[] {times, xs}))), FRAME_ROWS, QueryContext.uncancellable());
        return drain(SampleByCursor.parallel(source,
                new Plan.SampleBy(scan, 0, 1, "h", List.of(), aggs, List.of(), out), 0L)).rows();
    }

    // the answer over frames is the serial one, on no worker and on three; returns the timestamps one run read
    private static long check(
            final CdbType type,
            final long[] times,
            final long count,
            final String unit,
            final List<Bound> keys,
            final List<Bound.Agg> aggs
    ) {
        final long[] xs = new long[times.length];
        for (int i = 0; i < xs.length; i++) {
            xs[i] = i;
        }
        final Counting rows = new Counting(new RowsFakes.FakePartition(times[0], times[times.length - 1],
                times.length, new Object[] {times, xs}));
        final TableDef def = new TableDef("t", List.of(new ColumnDef("ts", type), new ColumnDef("x", CdbType.LONG)),
                0, null, List.of(), 0);
        final Plan.Scan scan = new Plan.Scan("t", new int[] {0, 1}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false,
                List.of(field("ts", type), field("x", CdbType.LONG)));
        final List<Field> out = new ArrayList<>();
        out.add(field("ts", type));
        for (final Bound key : keys) {
            out.add(field("k", key.type()));
        }
        for (final Bound.Agg agg : aggs) {
            out.add(field(agg.function(), agg.type()));
        }
        final Plan.SampleBy spec = new Plan.SampleBy(scan, 0, count, unit, keys, aggs, List.of(), out);
        final List<List<Object>> serial = drain(new SampleByCursor(
                new ScanCursor(scan, new RowsFakes.FakeReader(def, List.of(rows))), spec, 0L)).rows();
        for (final int threads : new int[] {0, 3}) {
            rows.timesRead.set(0L);
            try (final QueryPool pool = QueryPool.of(threads)) {
                final FrameSource source = FrameSource.of(scan, new RowsFakes.FakeReader(def, List.of(rows)),
                        FRAME_ROWS, new QueryContext(null, pool));
                assertThat(drain(SampleByCursor.parallel(source, spec, 0L)).rows())
                        .as("%d rows by %d%s on %d workers", times.length, count, unit, threads).isEqualTo(serial);
            }
        }
        return rows.timesRead.get();
    }

    /// A partition that counts the values read of its column 0, the timestamp, on any thread.
    private record Counting(PartitionReader p, AtomicLong timesRead) implements PartitionReader {

        Counting(final PartitionReader p) {
            this(p, new AtomicLong());
        }

        @Override
        public long lowerBound() {
            return p.lowerBound();
        }

        @Override
        public long minTimestamp() {
            return p.minTimestamp();
        }

        @Override
        public long maxTimestamp() {
            return p.maxTimestamp();
        }

        @Override
        public long rowCount() {
            return p.rowCount();
        }

        @Override
        public void longs(final int column, final long from, final int n, final long[] dst) {
            if (column == 0) {
                timesRead.addAndGet(n);
            }
            p.longs(column, from, n, dst);
        }

        @Override
        public void doubles(final int column, final long from, final int n, final double[] dst) {
            p.doubles(column, from, n, dst);
        }

        @Override
        public void booleans(final int column, final long from, final int n, final byte[] dst) {
            p.booleans(column, from, n, dst);
        }

        @Override
        public void texts(final int column, final long from, final int n, final String[] dst) {
            p.texts(column, from, n, dst);
        }
    }
}
