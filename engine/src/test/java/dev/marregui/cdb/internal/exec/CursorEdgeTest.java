package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.expr.InSet;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.NumberedDictionary;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// Small operators at the edges of what they take: a key far from the others, a sort that is not read late, a page
/// with one vector twice, and shared rows whose first reader stops.
class CursorEdgeTest {

    private static final Field X = new Field("x", CdbType.LONG);
    private static final Field Y = new Field("y", CdbType.LONG);

    @TempDir
    private Path root;

    /// A few groups among thousands of symbols are counted right, one read by its key alone and one by its text: their
    /// keys lie far past the number of groups.
    @Test
    void aGroupOfAHighSymbolKey() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, i LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
            final StringBuilder insert = new StringBuilder("INSERT INTO t VALUES ");
            for (int i = 0; i < 5_000; i++) {
                insert.append(i == 0 ? "" : ", ").append("(").append(i).append("::TIMESTAMP, ").append(i)
                        .append(", 'k").append(i).append("')");
            }
            cdb.run(insert.toString());
            assertThat(rows(cdb.run("SELECT s, count() FROM t WHERE i >= 4998 GROUP BY s ORDER BY s")))
                    .containsExactly("k4998|1", "k4999|1");
            assertThat(rows(cdb.run("SELECT s, sum(i) FROM t WHERE i >= 4999 GROUP BY s")))
                    .containsExactly("k4999|4999");
            assertThat(rows(cdb.run("SELECT ts, s, count() FROM t WHERE i >= 4999 SAMPLE BY 1d")))
                    .containsExactly("1970-01-01T00:00:00Z|k4999|1");
        }
    }

    /// The groups of a page are found in bulk for one SYMBOL column only, and there are none to find without a row.
    @Test
    void groupsOfAPageNeedASymbolAndARow() {
        final int[] out = new int[1];
        final Vector[] none = {Vector.of(CdbType.SYMBOL, 1)};
        assertThat(new AggKeys(List.of(CdbType.SYMBOL)).groupsOf(none, 0, out)).isFalse();
        final Vector[] number = {Vector.of(CdbType.LONG, 1)};
        assertThat(new AggKeys(List.of(CdbType.LONG)).groupsOf(number, 1, out)).isFalse();
    }

    /// The direct table of (bucket, SYMBOL) keys takes no room until a key is added.
    @Test
    void aBucketTableStartsEmpty() {
        assertThat(new AggKeys(List.of(CdbType.LONG, CdbType.SYMBOL), true).bucketCacheSlots()).isZero();
        assertThat(new AggKeys(List.of(CdbType.LONG, CdbType.SYMBOL), false).bucketCacheSlots()).isZero();
    }

    /// A sort is read late only with a limit it can hold, a key, a scan under no more than a filter of the row's own
    /// values, and a column to leave for later.
    @Test
    void whichSortsAreReadLate() {
        final Plan.Scan scan = new Plan.Scan("t", new int[] {1, 2}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false,
                List.of(X, Y));
        final List<Plan.SortKey> byX = List.of(new Plan.SortKey(0, false));
        final Bound half = new Bound.Constant(0.5, CdbType.DOUBLE);
        final Plan own = new Plan.Filter(scan, new Bound.Call("=",
                List.of(new Bound.Column(0, CdbType.LONG), new Bound.Column(0, CdbType.LONG)), CdbType.BOOLEAN));
        final Plan random = new Plan.Filter(scan, new Bound.Call("<",
                List.of(new Bound.Call("rnd_double", List.of(), CdbType.DOUBLE), half), CdbType.BOOLEAN));
        assertThat(late(scan, byX, 5)).isTrue();
        assertThat(late(own, byX, 5)).isTrue();
        assertThat(late(scan, byX, LateReadCursor.MAX_LIMIT)).isTrue();
        assertThat(late(scan, byX, -1)).isFalse();
        assertThat(late(scan, byX, LateReadCursor.MAX_LIMIT + 1L)).isFalse();
        assertThat(late(scan, List.of(), 5)).isFalse();
        assertThat(late(random, byX, 5)).isFalse();
        assertThat(late(new Plan.Distinct(scan), byX, 5)).isFalse();
        assertThat(late(new Plan.Filter(new Plan.Distinct(scan), half), byX, 5)).isFalse();
        assertThat(late(scan, List.of(new Plan.SortKey(0, false), new Plan.SortKey(1, false)), 5)).isFalse();
    }

    /// A vector a page holds as two of its columns is turned round once, not twice: both columns read backwards.
    @Test
    void aVectorHeldTwiceIsTurnedOnce() {
        final Vector x = Vector.of(CdbType.LONG, Page.CAPACITY);
        final Vector y = Vector.of(CdbType.LONG, Page.CAPACITY);
        for (int i = 0; i < Page.CAPACITY; i++) {
            x.setLong(i, i);
            y.setLong(i, -i);
        }
        final Page page = new Page(new Vector[] {x, y, x}, Page.CAPACITY);
        final List<List<Object>> expected = new ArrayList<>();
        for (long i = Page.CAPACITY - 1L; i >= 0; i--) {
            expected.add(List.of(i, -i, i));
        }
        assertThat(RowsFakes.drain(new ReversedCursor(new RowsFakes.ListCursor(List.of(X, Y, X), List.of(page))))
                .rows()).isEqualTo(expected);
    }

    /// Rows that come without frames are shared without frames, asked once or twice, and are then read through `next`.
    @Test
    void sharedRowsWithoutFramesAreReadByPage() {
        final SharedRows shared = new SharedRows(QueryContext.uncancellable());
        final FramedCursor first = shared.reader(RowsFakes.longs(3, 3));
        final FramedCursor second = shared.reader(RowsFakes.longs(3, 3));
        assertThat(first.frames()).isNull();
        assertThat(second.frames()).isNull();
        assertThat(RowsFakes.drain(first).longs()).containsExactly(0L, 1L, 2L);
        assertThat(RowsFakes.drain(second).longs()).containsExactly(0L, 1L, 2L);
    }

    /// A first reader that stops early, after one frame or after one page, keeps nothing a second can use: the second
    /// reads every row itself.
    @Test
    void aReaderThatStopsLeavesTheNextItsOwnRows() {
        for (final boolean byFrame : new boolean[] {true, false}) {
            final SharedRows shared = new SharedRows(QueryContext.uncancellable());
            final FramedCursor first = shared.reader(byFrame ? new TwoFrames(2, 2) : RowsFakes.longs(6, 2));
            final FramedCursor second = shared.reader(RowsFakes.longs(6, 2));
            if (byFrame) {
                try (final Cursor frame = first.frames().open(1)) {
                    assertThat(frame.next().size).isEqualTo(2);
                    assertThat(frame.next()).isNull();
                    assertThat(frame.next()).as("asked again").isNull();
                }
            } else {
                assertThat(first.next().size).isEqualTo(2);
            }
            first.close();
            assertThat(RowsFakes.drain(second).longs()).isEqualTo(LongStream.range(0, 6).boxed().toList());
        }
    }

    /// A set read for IN says what it holds: its type and how many values, one for two that are equal.
    @Test
    void aSetSaysItsTypeAndSize() {
        assertThat(InSet.read(RowsFakes.longs(3, 3), CdbType.LONG, 0L, 10, -1))
                .hasToString("InSet[domain=LONG, size=3]");
    }

    /// Rows are kept while a reader of them is open: one that comes after the last has closed reads its own.
    @Test
    void aReaderAfterTheLastReadsItsOwnRows() {
        final SharedRows shared = new SharedRows(QueryContext.uncancellable());
        final List<FramedCursor> together = List.of(shared.reader(RowsFakes.longs(6, 2)),
                shared.reader(RowsFakes.longs(6, 2)));
        for (final FramedCursor reader : together) {
            assertThat(RowsFakes.drain(reader).longs()).isEqualTo(LongStream.range(0, 6).boxed().toList());
        }
        final RowsFakes.ListCursor own = RowsFakes.longs(4, 2);
        assertThat(RowsFakes.drain(shared.reader(own)).longs()).containsExactly(0L, 1L, 2L, 3L);
        assertThat(own.closed()).isTrue();
    }

    /// What others of the query have read ahead leaves less to keep: without room beside it the next reader reads its
    /// own rows, with room it reads none.
    @Test
    void rowsAreKeptOnlyInTheRoomLeftByWhatIsReadAhead() {
        final int pages = 10;
        final long limitBytes = 4L << 20;
        for (final long aheadBytes : new long[] {0L, limitBytes / 4L}) {
            QueryMemory.scoped(new QueryMemory.Budget(limitBytes), () -> {
                assertThat(QueryMemory.current().addPartial(aheadBytes)).isTrue();
                final SharedRows shared = new SharedRows(QueryContext.uncancellable());
                final RowsFakes.ListCursor second = RowsFakes.longs(100, 100 / pages);
                final List<FramedCursor> readers = List.of(shared.reader(RowsFakes.longs(100, 100 / pages)),
                        shared.reader(second));
                for (final FramedCursor reader : readers) {
                    assertThat(RowsFakes.drain(reader).longs()).isEqualTo(LongStream.range(0, 100).boxed().toList());
                }
                if (aheadBytes == 0L) {
                    assertThat(second.pulled()).isZero();
                } else {
                    assertThat(second.pulled()).isGreaterThanOrEqualTo(pages);
                }
                QueryMemory.current().removeAhead(aheadBytes);
                return 0;
            });
        }
    }

    /// The newest row of each symbol is looked for until every value of the dictionary is found. Older rows of another
    /// dictionary may hold more values than the newest rows' has: all of them are found too.
    @Test
    void theNewestRowsOfTwoDictionariesAreAllFound() {
        final TableDef def = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("s", CdbType.SYMBOL)), 0, null, List.of(), 0);
        final Plan.Scan scan = new Plan.Scan("t", new int[] {0, 1}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), true,
                List.of(new Field("ts", CdbType.TIMESTAMP), new Field("s", CdbType.SYMBOL)));
        final Plan.LatestOn spec = new Plan.LatestOn(scan, 0, new int[] {1}, true);
        final RowsFakes.FakeReader reader = new RowsFakes.FakeReader(def, List.of(
                new SymbolPartition(0L, 6, new NumberedDictionary("old", 3)),
                new SymbolPartition(100L, 2, new NumberedDictionary("new", 1))));
        final Cursor latest = LatestOnCursor.newestFirst(FrameSource.of(scan, reader, 10,
                QueryContext.uncancellable()), spec);
        assertThat(RowsFakes.drain(latest).rows()).containsExactlyInAnyOrder(List.of(3L, "old0"), List.of(4L, "old1"),
                List.of(5L, "old2"), List.of(101L, "new0"));
        assertThat(reader.closes()).isOne();
    }

    /// Too little memory to keep a reader's rows loses none: the next reader reads its own, by frame or by page.
    @Test
    void sharedRowsThatAreNotKeptAreReadAgain() {
        final int rows = 4 * Page.CAPACITY;
        final List<Long> all = LongStream.range(0, rows).boxed().toList();
        for (long bytes = 1L; bytes <= 1L << 20; bytes *= 4) {
            QueryMemory.scoped(new QueryMemory.Budget(bytes), () -> {
                final SharedRows paged = new SharedRows(QueryContext.uncancellable());
                final List<FramedCursor> pages = List.of(paged.reader(RowsFakes.longs(rows, Page.CAPACITY)),
                        paged.reader(RowsFakes.longs(rows, Page.CAPACITY)));
                final SharedRows framed = new SharedRows(QueryContext.uncancellable());
                final List<FramedCursor> frames = List.of(framed.reader(new TwoFrames(rows, Page.CAPACITY)),
                        framed.reader(new TwoFrames(rows, Page.CAPACITY)));
                for (final FramedCursor reader : pages) {
                    assertThat(RowsFakes.drain(reader).longs()).isEqualTo(all);
                }
                for (final FramedCursor reader : frames) {
                    final FrameInput input = reader.frames();
                    for (int f = 0; f < 2; f++) {
                        assertThat(RowsFakes.drain(input.open(f)).longs()).isEqualTo(all);
                    }
                }
                frames.forEach(FramedCursor::close);
                return 0;
            });
        }
    }

    /// A text longer than a page's bytes ends the page it is added to. Rows that share it may open a page together, and
    /// the next input page, whose rows do not share it, ends that page: read backwards and in a `UNION` alike.
    @Test
    void aLongTextEndsItsPage() {
        final List<Field> fields = List.of(X, new Field("s", CdbType.VARCHAR));
        final Supplier<Cursor> input = () -> {
            final List<Page> pages = new ArrayList<>();
            for (int p = 0; p < 3; p++) {
                final Page page = Page.allocate(fields);
                page.size = p == 1 ? 3 : 1;
                page.columns[1].setText(0, p == 1 ? "d".repeat(Page.TEXT_BYTES + 1) : "short");
                for (int i = 0; i < page.size; i++) {
                    page.columns[0].setLong(i, 10L * p + i);
                    if (i > 0) {
                        page.columns[1].copy(page.columns[1], i - 1, i);
                    }
                }
                pages.add(page);
            }
            return new RowsFakes.ListCursor(fields, pages);
        };
        assertThat(numbersAndLengths(new ReversedCursor(input.get()))).containsExactly("|20:5", "12:983041",
                "|11:983041", "10:983041", "|0:5");
        assertThat(numbersAndLengths(new SetOpCursor("union", input.get(), RowsFakes.cursor(fields, 0, 1, _ -> null))))
                .containsExactly("|0:5", "10:983041", "|11:983041", "12:983041", "|20:5");
    }

    /// Each row's number, a colon and the length of its text, after a bar where the row opens a page.
    private static List<String> numbersAndLengths(final Cursor cursor) {
        final List<String> out = new ArrayList<>();
        try (cursor) {
            for (Page page = cursor.next(); page != null; page = cursor.next()) {
                for (int r = 0; r < page.size; r++) {
                    out.add((r == 0 ? "|" : "") + page.columns[0].getLong(r) + ":"
                            + page.columns[1].textAt(r).length());
                }
            }
        }
        return out;
    }

    private static boolean late(final Plan child, final List<Plan.SortKey> keys, final long limit) {
        return LateReadCursor.applies(new Plan.Sort(child, keys, limit), Map.of());
    }

    /// Two frames of the same rows.
    private static final class TwoFrames implements FramedCursor {

        private final int rows;
        private final int pageSize;

        TwoFrames(final int rows, final int pageSize) {
            this.rows = rows;
            this.pageSize = pageSize;
        }

        @Override
        public List<Field> fields() {
            return List.of(X);
        }

        @Override
        public QueryContext context() {
            return QueryContext.uncancellable();
        }

        @Override
        public FrameInput frames() {
            return new FrameInput() {
                @Override
                public QueryContext context() {
                    return QueryContext.uncancellable();
                }

                @Override
                public int frames() {
                    return 2;
                }

                @Override
                public Cursor open(final int frame) {
                    return RowsFakes.longs(rows, pageSize);
                }
            };
        }

        @Override
        public Page next() {
            throw new AssertionError("read as frames only");
        }

        @Override
        public void close() {
            // it holds nothing
        }
    }

    /// A partition of a time and a symbol: times one apart from `first`, the values of `dictionary` in turn.
    private record SymbolPartition(long first, int rows, SymbolDictionary dictionary) implements PartitionReader {

        @Override
        public long lowerBound() {
            return first;
        }

        @Override
        public long minTimestamp() {
            return first;
        }

        @Override
        public long maxTimestamp() {
            return first + rows - 1L;
        }

        @Override
        public long rowCount() {
            return rows;
        }

        @Override
        public void longs(final int column, final long from, final int n, final long[] dst) {
            for (int i = 0; i < n; i++) {
                dst[i] = first + from + i;
            }
        }

        @Override
        public void doubles(final int column, final long from, final int n, final double[] dst) {
            throw new AssertionError("no DOUBLE column");
        }

        @Override
        public void booleans(final int column, final long from, final int n, final byte[] dst) {
            throw new AssertionError("no BOOLEAN column");
        }

        @Override
        public void texts(final int column, final long from, final int n, final String[] dst) {
            for (int i = 0; i < n; i++) {
                dst[i] = dictionary.valueOf(key(from + i));
            }
        }

        @Override
        public void read(final int column, final long from, final int n, final Vector dst, final int at) {
            for (int i = 0; i < n; i++) {
                if (dst.type == CdbType.SYMBOL) {
                    dst.setSymbol(at + i, dictionary, key(from + i));
                } else {
                    dst.setLong(at + i, first + from + i);
                }
            }
        }

        private int key(final long row) {
            return (int) (row % dictionary.size());
        }
    }
}
