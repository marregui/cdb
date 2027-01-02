package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static org.assertj.core.api.Assertions.assertThat;

/// A total over frames asks the partition for the sum of a full page, and reads the values only where it needs them.
class SumsAloneTest {

    private static final int FRAME_PAGES = 20;
    private static final int ROWS = 2 * FRAME_PAGES * Page.CAPACITY;
    private static final Bound X = new Bound.Column(1, CdbType.DOUBLE);
    private static final Bound.Agg SUM = new Bound.Agg("sum", List.of(X), false, CdbType.DOUBLE);
    private static final Bound.Agg AVG = new Bound.Agg("avg", List.of(X), false, CdbType.DOUBLE);
    private static final Bound.Agg MIN = new Bound.Agg("min", List.of(X), false, CdbType.DOUBLE);

    /// `sum` and `avg` of a column without a NULL read none of its values, over the whole table.
    @Test
    void aTotalReadsNoValue() {
        final Counting rows = rows(-1);
        final List<List<Object>> out = total(rows, List.of(SUM, AVG));
        assertThat(rows.valuesRead.get()).isZero();
        assertThat(out).isEqualTo(List.of(List.of(0.5 * ROWS, 0.5)));
    }

    /// By buckets of 30,000 rows, only the pages in which a bucket or its frame's search ends are read.
    @Test
    void longBucketsReadTheirLastPagesAlone() {
        final Counting rows = rows(-1);
        final List<List<Object>> out = sampled(rows, List.of(SUM));
        assertThat(rows.valuesRead.get()).isPositive().isLessThanOrEqualTo(4L * Page.CAPACITY);
        assertThat(out.stream().mapToDouble(row -> (double) row.get(1)).sum()).isEqualTo(0.5 * ROWS);
    }

    /// A NULL makes its page be read, and the pages of its frame after it.
    @Test
    void aNullMakesTheRestOfItsFrameBeRead() {
        final int nullPage = 5;
        final Counting rows = rows(nullPage * Page.CAPACITY + 7);
        final List<List<Object>> out = total(rows, List.of(SUM));
        assertThat(rows.valuesRead.get()).isEqualTo((long) (FRAME_PAGES - nullPage) * Page.CAPACITY);
        assertThat(out).isEqualTo(List.of(List.of(0.5 * (ROWS - 1))));
    }

    /// Another use of the column beside the sum reads every value, once.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherUseOfTheColumnReadsItsValues(final boolean first) {
        final Counting rows = rows(-1);
        assertThat(total(rows, first ? List.of(MIN, SUM) : List.of(SUM, MIN))).hasSize(1);
        assertThat(rows.valuesRead.get()).isEqualTo(ROWS);
    }

    // a row a second, each 0.5, the one at nullRow NULL when that is not negative
    private static Counting rows(final int nullRow) {
        final long[] times = new long[ROWS];
        final double[] xs = new double[ROWS];
        for (int i = 0; i < ROWS; i++) {
            times[i] = i * 1_000_000L;
            xs[i] = i == nullRow ? Double.NaN : 0.5;
        }
        return new Counting(new RowsFakes.FakePartition(0L, times[ROWS - 1], ROWS, new Object[] {times, xs}),
                new AtomicLong());
    }

    private static List<List<Object>> total(final Counting rows, final List<Bound.Agg> aggs) {
        final Plan.Scan scan = scan();
        return drain(GroupByCursor.parallel(new ExchangeCursor(source(scan, rows)),
                new Plan.Aggregate(scan, List.of(), aggs, fields(aggs)), 0L)).rows();
    }

    private static List<List<Object>> sampled(final Counting rows, final List<Bound.Agg> aggs) {
        final Plan.Scan scan = scan();
        final List<Field> out = new ArrayList<>(List.of(field("ts", CdbType.TIMESTAMP)));
        out.addAll(fields(aggs));
        return drain(SampleByCursor.parallel(source(scan, rows),
                new Plan.SampleBy(scan, 0, 30_000, "s", List.of(), aggs, List.of(), out), 0L)).rows();
    }

    private static FrameSource source(final Plan.Scan scan, final Counting rows) {
        final TableDef def = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("x", CdbType.DOUBLE)), 0, null, List.of(), 0);
        return FrameSource.of(scan, new RowsFakes.FakeReader(def, List.of(rows)), FRAME_PAGES * Page.CAPACITY,
                QueryContext.uncancellable());
    }

    private static Plan.Scan scan() {
        return new Plan.Scan("t", new int[] {0, 1}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false,
                List.of(field("ts", CdbType.TIMESTAMP), field("x", CdbType.DOUBLE)));
    }

    private static List<Field> fields(final List<Bound.Agg> aggs) {
        final List<Field> fields = new ArrayList<>();
        for (final Bound.Agg agg : aggs) {
            fields.add(field(agg.function(), agg.type()));
        }
        return fields;
    }

    /// A partition that counts the values read of its DOUBLE column, and sums it without that.
    private record Counting(PartitionReader p, AtomicLong valuesRead) implements PartitionReader {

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
            p.longs(column, from, n, dst);
        }

        @Override
        public void doubles(final int column, final long from, final int n, final double[] dst) {
            valuesRead.addAndGet(n);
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

        @Override
        public double sum(final int column, final long from, final int n) {
            final Vector values = Vector.of(CdbType.DOUBLE, n);
            p.read(column, from, n, values, 0);
            return values.sum(0, n);
        }
    }
}
