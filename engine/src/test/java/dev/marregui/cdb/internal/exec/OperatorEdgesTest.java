package dev.marregui.cdb.internal.exec;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.RowsFakes.FakePartition;
import dev.marregui.cdb.internal.exec.RowsFakes.FakeReader;
import dev.marregui.cdb.internal.exec.RowsFakes.ListCursor;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.exec.RowsFakes.cursor;
import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static dev.marregui.cdb.internal.exec.RowsFakes.partition;
import static dev.marregui.cdb.internal.exec.RowsFakes.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the operators do with input no statement gives them today, and the work they leave out where its answer is
/// known: terms and conditions of a type that cannot be one, texts of two dictionaries, and a bound no row is left for.
class OperatorEdgesTest {

    private static final List<Field> LONGS = List.of(field("x", CdbType.LONG));

    /// A bound that leaves no row of a chunk after its lower end does not ask for the upper end, which then reads
    /// the column for nothing.
    @Test
    void aBoundAsksNothingMoreOnceNoRowIsLeft() {
        final RuntimeBound bound = new RuntimeBound(0, CdbType.DOUBLE);
        bound.narrow(100.0, 200.0);
        final List<Compare> asked = new ArrayList<>();
        final FakePartition low = new FakePartition(0L, 1L, 2, new Object[] {new double[] {1.5, 2.5}});
        final FakePartition mixed = new FakePartition(0L, 2L, 3, new Object[] {new double[] {1.5, 150.5, 250.5}});

        assertThat(bound.refine(noting(low, asked), 0, 0L, 2, new int[2])).isZero();
        assertThat(asked).containsExactly(Compare.GE);
        final int[] kept = new int[3];
        assertThat(bound.refine(noting(mixed, asked), 0, 0L, 3, kept)).isOne();
        assertThat(kept[0]).isOne();
    }

    /// Two SYMBOL values of two dictionaries are the same where their texts are, whatever their keys, and so are one
    /// with a key and one without.
    @Test
    void symbolsOfTwoDictionariesCompareByTheirText() {
        final Words first = new Words(List.of("a", "b"));
        final Page left = symbols(first, 0, 1);
        final Page right = symbols(new Words(List.of("b", "a")), 0, 1);
        final Page plain = cursor(List.of(field("s", CdbType.SYMBOL)), 1, 1, _ -> new Object[] {"a"}).pages()
                .getFirst();

        assertThat(Rows.same(left, 0, right, 0)).as("one key, two texts").isFalse();
        assertThat(Rows.same(left, 0, right, 1)).as("two keys, one text").isTrue();
        assertThat(Rows.same(left, 0, symbols(first, 1, 0), 1)).as("one dictionary").isTrue();
        assertThat(Rows.same(left, 0, plain, 0)).as("no key, one text").isTrue();
        assertThat(Rows.same(left, 1, plain, 0)).as("no key, another text").isFalse();
    }

    /// A scan keeps every row for a term on a BOOLEAN column, as the filter above it decides them, and refuses one on
    /// an array.
    @Test
    void aTermOfATypeAScanCannotCompare() {
        final TableDef def = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("b", CdbType.BOOLEAN), new ColumnDef("a", CdbType.DOUBLE_ARRAY)), 0, null, List.of(), 0);
        final FakePartition rows = new FakePartition(1L, 3L, 3,
                new Object[] {new long[] {1L, 2L, 3L}, new boolean[] {true, false, true}, null});

        assertThat(drain(new ScanCursor(termOn(1, def), new FakeReader(def, List.of(rows)))).longs())
                .containsExactly(1L, 2L, 3L);
        try (final ScanCursor scan = new ScanCursor(termOn(2, def), new FakeReader(def, List.of(rows)))) {
            assertThatThrownBy(scan::next).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("cannot filter by an array");
        }
    }

    /// A subquery evaluated for the rows of a page has no table to read: a scan in one is refused.
    @Test
    void aScalarSubqueryReadsNoTable() {
        final Plan.Scan scan = new Plan.Scan("t", new int[] {0}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false,
                LONGS);
        final EachRows each = new EachRows(new Bound.EachQuery(scan, List.of(), new Bound.Constant(1L, CdbType.LONG)),
                QueryContext.uncancellable());

        assertThatThrownBy(() -> each.compile(List.of(), CdbType.LONG, 0L)).isInstanceOf(CdbException.class)
                .hasMessage("cannot run this node in a scalar subquery");
    }

    /// A join's condition that gives numbers is refused, not read as true or false, and both inputs are closed.
    @Test
    void aJoinConditionIsABoolean() {
        final ListCursor left = cursor(LONGS, 2, 2, r -> new Object[] {(long) r});
        final ListCursor right = cursor(LONGS, 2, 2, r -> new Object[] {(long) r});
        try (final JoinCursor join = new JoinCursor(left, right, "inner", page -> page.columns[0],
                List.of(LONGS.getFirst(), field("x1", CdbType.LONG)), QueryContext.uncancellable())) {
            assertThatThrownBy(join::next).isInstanceOf(CdbException.class)
                    .hasMessage("cannot join on a condition that is not BOOLEAN [type=LONG]");
        }
        assertThat(left.closed()).isTrue();
        assertThat(right.closed()).isTrue();
    }

    /// A left whose time is computed is not bounded by the times of its table's partitions: a right that is read from
    /// the first left row on is then read whole, and a left row with no time matches nothing.
    @Test
    void aLeftWithAComputedTimeBoundsNoRight() {
        final Plan.Scan scan = asOfScan();
        final Plan earlier = new Plan.Project(scan, List.of(
                new Bound.Call("-", List.of(new Bound.Column(0, CdbType.TIMESTAMP),
                        new Bound.Constant(10L, CdbType.LONG)), CdbType.TIMESTAMP),
                new Bound.Column(1, CdbType.LONG)), scan.fields());
        final List<List<Object>> expected = new ArrayList<>();
        for (long ts = 0L; ts < 10L; ts++) {
            expected.add(List.of(ts, ts + 10L, ts, ts));
        }

        assertThat(asOf(earlier, partition(10L, 10))).isEqualTo(expected);
    }

    /// A left row with no time in a partition's first place leaves the others their matches.
    @Test
    void aLeftRowWithNoTimeMatchesNothing() {
        final long none = Vector.NULL_LONG;
        final FakePartition left = new FakePartition(none, 20L, 3,
                new Object[] {new long[] {none, 10L, 20L}, new long[] {0L, 1L, 2L}});

        assertThat(asOf(asOfScan(), left)).isEqualTo(rows(
                new Object[] {null, 0L, null, null},
                new Object[] {10L, 1L, 10L, 10L},
                new Object[] {20L, 2L, 19L, 19L}));
    }

    // the rows of an ASOF join by frames of plan over left to the times 0 to 19, each match at most five units old
    private static List<List<Object>> asOf(final Plan plan, final PartitionReader left) {
        final Plan.Scan scan = asOfScan();
        final Plan.AsOfJoin join = new Plan.AsOfJoin(plan, scan, 0, 0, List.of(), 5L, List.of(
                field("ts", CdbType.TIMESTAMP), field("x", CdbType.LONG), field("ts1", CdbType.TIMESTAMP),
                field("x1", CdbType.LONG)));
        final AsOfRight right = new AsOfRight(source(scan, partition(0L, 20)), join);
        return drain(new AsOfFramesCursor(source(plan, left), right, join, new boolean[] {true, true, true, true}))
                .rows();
    }

    private static Plan.Scan asOfScan() {
        return new Plan.Scan("t", new int[] {0, 1}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false,
                List.of(field("ts", CdbType.TIMESTAMP), field("x", CdbType.LONG)));
    }

    // p, its calls for the rows of a DOUBLE column within a bound noted in asked
    private static PartitionReader noting(final PartitionReader p, final List<Compare> asked) {
        return (PartitionReader) Proxy.newProxyInstance(PartitionReader.class.getClassLoader(),
                new Class<?>[] {PartitionReader.class}, (_, method, args) -> {
                    if ("refineDouble".equals(method.getName())) {
                        asked.add((Compare) args[5]);
                    }
                    try {
                        return method.invoke(p, args);
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static FrameSource source(final Plan plan, final PartitionReader p) {
        return FrameSource.of(plan, new FakeReader(RowsFakes.table(), List.of(p)), Frames.FRAME_ROWS,
                QueryContext.uncancellable());
    }

    private static Page symbols(final SymbolDictionary words, final int... keys) {
        final Page page = Page.allocate(List.of(field("s", CdbType.SYMBOL)));
        for (int i = 0; i < keys.length; i++) {
            page.columns[0].setSymbol(i, words, keys[i]);
        }
        page.size = keys.length;
        return page;
    }

    // a scan of the times and of one column more, which a term compares
    private static Plan.Scan termOn(final int column, final TableDef def) {
        final ColumnDef c = def.columns().get(column);
        return new Plan.Scan("t", new int[] {0, column}, Long.MIN_VALUE, Long.MAX_VALUE,
                List.of(new Plan.ScanTerm(1, Compare.EQ, 1L, 1.0, "1")), false,
                List.of(field("ts", CdbType.TIMESTAMP), field(c.name(), c.type())));
    }

    /// A dictionary of given words, the key of each its place.
    private record Words(List<String> words) implements SymbolDictionary {

        @Override
        public int keyOf(final String value) {
            return words.indexOf(value);
        }

        @Override
        public int size() {
            return words.size();
        }

        @Override
        public String valueOf(final int key) {
            return words.get(key);
        }
    }
}
