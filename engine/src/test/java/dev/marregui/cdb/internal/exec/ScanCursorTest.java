package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

import static dev.marregui.cdb.internal.exec.RowsFakes.SIZES;
import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static dev.marregui.cdb.internal.exec.RowsFakes.partition;
import static dev.marregui.cdb.internal.exec.RowsFakes.range;
import static dev.marregui.cdb.internal.exec.RowsFakes.rows;
import static dev.marregui.cdb.internal.exec.RowsFakes.table;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [ScanCursor] reads a table reader's partitions that meet the time range, the listed columns, in full pages, and
/// closes the reader after the last page or on close.
class ScanCursorTest {

    private static final List<Field> X = List.of(field("x", CdbType.LONG));
    private static final int BANDED_ROWS = 256 * Page.CAPACITY;
    private static final int LONG_TEXT_CHARS = 32_000;

    private static Plan.Scan scan(
            final int[] columns,
            final long fromMicros,
            final long toMicros,
            final List<Field> fields
    ) {
        return new Plan.Scan("t", columns, fromMicros, toMicros, List.of(), false, fields);
    }

    /// One partition of each size comes out whole, in order, in full pages but the last, and the reader is closed.
    @Test
    void readsOnePartitionInFullPagesAtEverySize() {
        for (final int n : SIZES) {
            final RowsFakes.FakeReader reader = new RowsFakes.FakeReader(table(),
                    n == 0 ? List.of() : List.of(partition(0, n)));
            final RowsFakes.Drained out = drain(new ScanCursor(scan(new int[] {1}, Long.MIN_VALUE, Long.MAX_VALUE, X),
                    reader));
            assertThat(out.longs()).as("n=%d", n).isEqualTo(range(0, n));
            assertThat(out.packed()).as("n=%d", n).isTrue();
            assertThat(out.pages()).hasSize((n + Page.CAPACITY - 1) / Page.CAPACITY);
            assertThat(reader.closes()).as("n=%d", n).isEqualTo(1);
        }
    }

    /// Pages are full across partition ends, an empty partition included.
    @Test
    void packsRowsAcrossPartitions() {
        final List<PartitionReader> parts = List.of(partition(0, 700), partition(700, 0), partition(700, 1500),
                partition(2200, 800));
        final RowsFakes.Drained out = drain(new ScanCursor(scan(new int[] {1}, Long.MIN_VALUE, Long.MAX_VALUE, X),
                new RowsFakes.FakeReader(table(), parts)));
        assertThat(out.sizes()).containsExactly(1024, 1024, 952);
        assertThat(out.longs()).isEqualTo(range(0, 3000));
    }

    /// Two comparisons of numbers, with no column read, are counted together in 15 chunks of 16 where both keep many
    /// rows, and one after the other where one keeps few or a column is read: the rows are as many. One that keeps
    /// many in the first chunk alone is counted in the 15 after it and no more.
    @Test
    void countsTwoTermsTogetherWhereBothKeepManyRows() {
        final int chunks = 50;
        final int n = chunks * Page.CAPACITY;
        final long[] ts = range(0, n).stream().mapToLong(Long::longValue).toArray();
        final long[] tens = new long[n];
        final long[] rare = new long[n];
        final long[] half = new long[n];
        final long[] once = new long[n];
        for (int i = 0; i < n; i++) {
            tens[i] = i % 10;
            rare[i] = i % 500;
            once[i] = i < Page.CAPACITY ? 3L : 0L;
            half[i] = i % 2;
        }
        final Counted p = new Counted(new RowsFakes.FakePartition(0L, n - 1L, n, new Object[] {ts, tens, rare, half,
                once}),
                new AtomicInteger());
        final TableDef def = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("tens", CdbType.LONG), new ColumnDef("rare", CdbType.LONG),
                new ColumnDef("half", CdbType.LONG), new ColumnDef("once", CdbType.LONG)), 0, null, List.of(), 0);
        final List<Field> in = List.of(field("tens", CdbType.LONG), field("rare", CdbType.LONG),
                field("half", CdbType.LONG), field("once", CdbType.LONG));
        for (final int first : new int[] {0, 1, 3}) {
            for (final boolean reads : new boolean[] {false, true}) {
                final Plan.Scan scan = new Plan.Scan("t", new int[] {1, 2, 3, 4}, Long.MIN_VALUE, Long.MAX_VALUE,
                        List.of(new Plan.ScanTerm(first, Compare.EQ, 3L, 0.0, null),
                                new Plan.ScanTerm(2, Compare.EQ, 1L, 0.0, null)), false, in);
                p.calls.set(0);
                int rows = 0;
                try (final ScanCursor cursor = new ScanCursor(scan, new RowsFakes.FakeReader(def, List.of(p)),
                        new boolean[] {reads, false, false, false})) {
                    for (Page page = cursor.borrow(); page != null; page = cursor.borrow()) {
                        rows += page.size;
                    }
                }
                assertThat(rows).isEqualTo(first == 0 ? 5_120 : first == 1 ? 103 : 512);
                assertThat(p.calls.get()).as("column %d, read %s", first, reads)
                        .isEqualTo(reads || first == 1 ? 0 : first == 0 ? chunks - 4 : 15);
            }
        }
    }

    /// The first chunk of each partition is selected term by term, also right after one that was counted.
    @Test
    void eachPartitionStartsTermByTerm() {
        final int n = 2 * Page.CAPACITY;
        final AtomicInteger calls = new AtomicInteger();
        final List<PartitionReader> parts = new ArrayList<>();
        for (int part = 0; part < 2; part++) {
            final long[] ts = new long[n];
            final long[] x = new long[n];
            for (int i = 0; i < n; i++) {
                ts[i] = (long) part * n + i;
                x[i] = i % 4;
            }
            parts.add(new Counted(new RowsFakes.FakePartition(ts[0], ts[n - 1], n, new Object[] {ts, x}), calls));
        }
        final Plan.Scan scan = new Plan.Scan("t", new int[] {1}, Long.MIN_VALUE, Long.MAX_VALUE,
                List.of(new Plan.ScanTerm(0, Compare.GT, 0L, 0.0, null),
                        new Plan.ScanTerm(0, Compare.LT, 3L, 0.0, null)), false, X);
        int rows = 0;
        try (final ScanCursor cursor = new ScanCursor(scan, new RowsFakes.FakeReader(table(), parts),
                new boolean[] {false})) {
            for (Page page = cursor.borrow(); page != null; page = cursor.borrow()) {
                rows += page.size;
            }
        }
        assertThat(rows).isEqualTo(n);
        assertThat(calls.get()).isEqualTo(2);
    }

    /// Rows kept a few to a chunk fill a page from many chunks, and every row kept comes once, in order, with its
    /// other columns and its place, whether a chunk keeps none, one, most or all of its rows.
    @Test
    void theRowsKeptOfManyChunksFillAPage() {
        final int n = 40 * Page.CAPACITY + 17;
        final long[] ts = new long[n];
        final long[] x = new long[n];
        final double[] d = new double[n];
        final List<List<Object>> expected = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final int chunk = i / Page.CAPACITY;
            final boolean kept = switch (chunk % 20) {
                case 3, 4 -> true;
                case 5 -> i % 3 != 0;
                case 7 -> false;
                default -> i % 611 == 0;
            };
            ts[i] = i;
            x[i] = kept ? 1L : 0L;
            d[i] = i / 2.0;
            if (kept) {
                expected.add(List.of(1L, i / 2.0, LateReadCursor.position(0, i)));
            }
        }
        final Plan.Scan scan = new Plan.Scan("t", new int[] {1, 2, ScanCursor.POSITION}, Long.MIN_VALUE,
                Long.MAX_VALUE, List.of(new Plan.ScanTerm(0, Compare.EQ, 1L, Double.NaN, null)), false,
                List.of(field("x", CdbType.LONG), field("d", CdbType.DOUBLE), field("at", CdbType.LONG)));
        final RowsFakes.Drained out = drain(new ScanCursor(scan, new RowsFakes.FakeReader(table(),
                List.of(new RowsFakes.FakePartition(0, n - 1, n, new Object[] {ts, x, d, null})))));
        assertThat(out.rows()).isEqualTo(expected);
        assertThat(out.packed()).isTrue();
    }

    /// Rows kept of two partitions share a page, the second's after the first's, and so does a partition's short last
    /// chunk, kept whole, after the rows kept of the chunks before it.
    @Test
    void theRowsKeptOfTwoPartitionsAndAShortChunkShareAPage() {
        final int n = 3 * Page.CAPACITY + 40;
        final List<PartitionReader> parts = new ArrayList<>();
        final List<List<Object>> expected = new ArrayList<>();
        for (int part = 0; part < 2; part++) {
            final long[] ts = new long[n];
            final long[] x = new long[n];
            final double[] d = new double[n];
            for (int i = 0; i < n; i++) {
                final boolean kept = i % 300 == 7 || i >= 3 * Page.CAPACITY;
                ts[i] = (long) part * n + i;
                x[i] = kept ? 1L : 0L;
                d[i] = ts[i] / 2.0;
                if (kept) {
                    expected.add(List.of(1L, d[i]));
                }
            }
            parts.add(new RowsFakes.FakePartition(ts[0], ts[n - 1], n, new Object[] {ts, x, d, null}));
        }
        final Plan.Scan scan = new Plan.Scan("t", new int[] {1, 2}, Long.MIN_VALUE, Long.MAX_VALUE,
                List.of(new Plan.ScanTerm(0, Compare.EQ, 1L, Double.NaN, null)), false,
                List.of(field("x", CdbType.LONG), field("d", CdbType.DOUBLE)));
        final RowsFakes.Drained out = drain(new ScanCursor(scan, new RowsFakes.FakeReader(table(), parts)));
        assertThat(out.rows()).isEqualTo(expected);
        assertThat(out.pages()).hasSize(1);
    }

    /// Of several damaged values the error names the one of the earliest chunk, whichever column it is in and whether
    /// the condition or the read of the rows kept meets it.
    @Test
    void theErrorNamesTheEarliestDamagedChunk() {
        final int n = 4 * Page.CAPACITY;
        final long[] ts = new long[n];
        final double[] d = new double[n];
        final String[] s = new String[n];
        for (int i = 0; i < n; i++) {
            ts[i] = i;
            d[i] = i % 100 == 0 ? 1.0 : 0.0;
            s[i] = "s";
        }
        final Plan.Scan scan = new Plan.Scan("t", new int[] {2, 1, 3}, Long.MIN_VALUE, Long.MAX_VALUE,
                List.of(new Plan.ScanTerm(0, Compare.EQ, 0L, 1.0, null)), false,
                List.of(field("d", CdbType.DOUBLE), field("x", CdbType.LONG), field("s", CdbType.SYMBOL)));
        // the row from which each of the columns x, d and s is damaged, and the column the error is to name
        final int[][] cases = {{2_100, n, 1_100, 3}, {1_100, n, 2_100, 1}, {n, 2_048, 1_100, 3}, {n, 2_048, n, 2}};
        for (final int[] damaged : cases) {
            final RowsFakes.FakePartition rows = new RowsFakes.FakePartition(0, n - 1, n, new Object[] {ts, ts, d, s});
            final PartitionReader broken = new DamagedPartition(rows, damaged);
            try (final ScanCursor cursor = new ScanCursor(scan, new RowsFakes.FakeReader(table(), List.of(broken)))) {
                assertThatThrownBy(cursor::next).isInstanceOf(DamagedPartition.Damage.class)
                        .extracting(e -> ((DamagedPartition.Damage) e).column).isEqualTo(damaged[3]);
            }
        }
    }

    /// A filtered scan of long texts, whose pages hold a few rows of a chunk each, selects every row once and gives
    /// each kept one once, in time order and newest first.
    @Test
    void aChunkIsSelectedOnceHoweverManyPagesItFills() {
        final int n = 2 * Page.CAPACITY + 100;
        final long[] xs = new long[n];
        final String[] texts = new String[n];
        final List<Long> expected = new ArrayList<>();
        final String text = "x".repeat(LONG_TEXT_CHARS);
        for (int i = 0; i < n; i++) {
            xs[i] = i;
            texts[i] = text;
            if (i != 5) {
                expected.add((long) i);
            }
        }
        final TableDef def = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("x", CdbType.LONG), new ColumnDef("s", CdbType.VARCHAR)), 0, null, List.of(), 0);
        for (final boolean newest : new boolean[] {false, true}) {
            final RowsFakes.FirstTerms rows = new RowsFakes.FirstTerms(
                    new RowsFakes.FakePartition(0, n - 1, n, new Object[] {xs, xs, texts}));
            final ScanCursor cursor = new ScanCursor(new Plan.Scan("t", new int[] {1, 2}, Long.MIN_VALUE,
                    Long.MAX_VALUE, List.of(new Plan.ScanTerm(0, Compare.NE, 5L, Double.NaN, null)), newest,
                    List.of(field("x", CdbType.LONG), field("s", CdbType.VARCHAR))),
                    new RowsFakes.FakeReader(def, List.of(rows)));
            rows.watch(cursor);
            final RowsFakes.Drained out = drain(cursor);
            assertThat(out.longs()).as("newest=%s", newest).isEqualTo(newest ? expected.reversed() : expected);
            assertThat(out.pages()).as("pages of a few rows, newest=%s", newest)
                    .hasSizeGreaterThan(n * LONG_TEXT_CHARS / Page.TEXT_BYTES - 1);
            assertThat(rows.refined()).as("rows selected, newest=%s", newest).isEqualTo(n);
        }
    }

    /// A page of long texts holds them in one array of their size, made before they are read: with every row of the
    /// chunk kept and with some, in time order and newest first.
    @Test
    void aPageOfLongTextsHasAnArrayOfTheirSize() {
        final int n = Page.CAPACITY;
        final long[] xs = new long[n];
        final String[] texts = new String[n];
        for (int i = 0; i < n; i++) {
            xs[i] = i;
            texts[i] = "x".repeat(LONG_TEXT_CHARS + i % 7);
        }
        final TableDef def = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("x", CdbType.LONG), new ColumnDef("s", CdbType.VARCHAR)), 0, null, List.of(), 0);
        final List<List<Plan.ScanTerm>> filters = List.of(List.of(),
                List.of(new Plan.ScanTerm(0, Compare.GT, 0L, Double.NaN, null)),
                List.of(new Plan.ScanTerm(0, Compare.NE, n / 2, Double.NaN, null)));
        for (final List<Plan.ScanTerm> terms : filters) {
            for (final boolean newest : new boolean[] {false, true}) {
                try (final ScanCursor cursor = new ScanCursor(new Plan.Scan("t", new int[] {1, 2}, Long.MIN_VALUE,
                        Long.MAX_VALUE, terms, newest, List.of(field("x", CdbType.LONG), field("s", CdbType.VARCHAR))),
                        new RowsFakes.FakeReader(def,
                                List.of(new RowsFakes.FakePartition(0, n - 1, n, new Object[] {xs, xs, texts}))))) {
                    final Page page = cursor.next();
                    int bytes = 0;
                    for (int r = 0; r < page.size; r++) {
                        bytes += page.columns[1].utf8Length(r);
                    }
                    assertThat(page.size).as("rows of %s, newest=%s", terms, newest).isLessThan(n);
                    assertThat(page.columns[1].utf8(0)).as("array of %s, newest=%s", terms, newest).hasSize(bytes);
                }
            }
        }
    }

    /// Only the rows inside `[from, to)` are read: the upper bound is exclusive, the lower inclusive, across
    /// partitions.
    @Test
    void readsOnlyTheRowsInsideTheTimeRange() {
        final List<PartitionReader> parts = List.of(partition(0, 10), partition(10, 10), partition(20, 10));
        assertThat(drain(new ScanCursor(scan(new int[] {1}, 10, 20, X), new RowsFakes.FakeReader(table(), parts)))
                .longs()).isEqualTo(range(10, 20));
        assertThat(drain(new ScanCursor(scan(new int[] {1}, 19, 21, X), new RowsFakes.FakeReader(table(), parts)))
                .longs()).isEqualTo(range(19, 21));
        assertThat(drain(new ScanCursor(scan(new int[] {1}, 30, 40, X), new RowsFakes.FakeReader(table(), parts)))
                .pages()).isEmpty();
    }

    /// The listed columns come out in the listed order, NULLs of every type as NULL.
    @Test
    void readsTheListedColumnsWithTheirNulls() {
        final List<Field> fields = List.of(field("s", CdbType.SYMBOL), field("d", CdbType.DOUBLE),
                field("ts", CdbType.TIMESTAMP));
        final List<List<Object>> rows = drain(new ScanCursor(scan(new int[] {3, 2, 0}, Long.MIN_VALUE, Long.MAX_VALUE,
                fields), new RowsFakes.FakeReader(table(), List.of(partition(6, 3))))).rows();
        assertThat(rows).isEqualTo(rows(new Object[] {"s6", 3.0, 6L}, new Object[] {null, null, 7L},
                new Object[] {"s8", 4.0, 8L}));
    }

    /// Closing before the end closes the reader once, however often close is called.
    @Test
    void closeBeforeTheEndClosesTheReaderOnce() {
        final RowsFakes.FakeReader reader = new RowsFakes.FakeReader(table(), List.of(partition(0, 3000)));
        final ScanCursor cursor = new ScanCursor(scan(new int[] {1}, Long.MIN_VALUE, Long.MAX_VALUE, X), reader);
        assertThat(cursor.next().size).isEqualTo(Page.CAPACITY);
        cursor.close();
        cursor.close();
        assertThat(reader.closes()).isEqualTo(1);
        assertThat(cursor.next()).isNull();
    }

    /// Four terms over LONG, DOUBLE and SYMBOL columns keep the same rows in the same order whichever order they are
    /// written in, all 24 of them, in time order and newest first, and those rows are the ones every term keeps
    /// (none keeps a NULL); the scan crosses partitions and many re-orderings.
    @Test
    void everyOrderOfTheTermsKeepsTheSameRows() {
        final List<Field> fields = List.of(field("x", CdbType.LONG), field("d", CdbType.DOUBLE),
                field("s", CdbType.SYMBOL));
        final List<Plan.ScanTerm> written = List.of(
                new Plan.ScanTerm(0, Compare.GT, 100L, Double.NaN, null),
                new Plan.ScanTerm(1, Compare.LT, Long.MIN_VALUE, 9_000.0, null),
                new Plan.ScanTerm(2, Compare.NE, Long.MIN_VALUE, Double.NaN, "s3"),
                new Plan.ScanTerm(0, Compare.LE, 22_000L, Double.NaN, null));
        final List<Long> expected = new ArrayList<>();
        for (long v = 0; v < 23_001; v++) {
            final boolean nullRow = v % 7 == 0;
            if (v > 100 && v / 2.0 < 9_000.0 && !nullRow && v % 10 != 3 && v <= 22_000) {
                expected.add(v);
            }
        }
        final List<Long> newestFirst = new ArrayList<>(expected.reversed());
        for (final List<Plan.ScanTerm> terms : permutations(written)) {
            for (final boolean newest : new boolean[] {false, true}) {
                final List<PartitionReader> parts = List.of(partition(0, 20_000), partition(20_000, 3_001));
                final Plan.Scan scan = new Plan.Scan("t", new int[] {1, 2, 3}, Long.MIN_VALUE, Long.MAX_VALUE, terms,
                        newest, fields);
                final RowsFakes.Drained out = drain(new ScanCursor(scan, new RowsFakes.FakeReader(table(), parts)));
                assertThat(out.longs()).as("terms=%s newest=%s", terms, newest)
                        .isEqualTo(newest ? newestFirst : expected);
                assertThat(out.packed()).isTrue();
            }
        }
    }

    /// A term that keeps 1 % of the rows, written after one that keeps half of them, runs first once the cursor has
    /// seen a few chunks; written first, it stays first; both orders give the same rows.
    @Test
    void theMostSelectiveTermMovesFirst() {
        final List<Field> fields = List.of(field("x", CdbType.LONG), field("d", CdbType.DOUBLE));
        final Plan.ScanTerm half = new Plan.ScanTerm(1, Compare.EQ, Long.MIN_VALUE, 0.0, null);
        final Plan.ScanTerm onePercent = new Plan.ScanTerm(0, Compare.EQ, 0L, Double.NaN, null);
        final List<List<Long>> outputs = new ArrayList<>();
        for (final List<Plan.ScanTerm> terms : List.of(List.of(half, onePercent), List.of(onePercent, half))) {
            final ScanCursor cursor = new ScanCursor(new Plan.Scan("t", new int[] {1, 2}, Long.MIN_VALUE,
                    Long.MAX_VALUE, terms, false, fields), new RowsFakes.FakeReader(table(), List.of(sparse())));
            assertThat(cursor.termOrder()).containsExactly(0, 1);
            outputs.add(drain(cursor).longs());
            assertThat(cursor.termOrder()).as("terms=%s", terms)
                    .containsExactly(terms.getFirst() == half ? new int[] {1, 0} : new int[] {0, 1});
        }
        assertThat(outputs.getFirst()).isNotEmpty().isEqualTo(outputs.getLast());
    }

    /// Before its first chunk, a cursor runs the equalities first, each group in the order written: `x < 50, d = 0,
    /// x != 3, x = 7` starts as `d = 0, x = 7, x < 50, x != 3`; written with the equalities first, it starts as
    /// written; both give the same rows.
    @Test
    void equalitiesRunFirstUntilTheFirstReordering() {
        final List<Field> fields = List.of(field("x", CdbType.LONG), field("d", CdbType.DOUBLE));
        final Plan.ScanTerm below = new Plan.ScanTerm(0, Compare.LT, 50L, Double.NaN, null);
        final Plan.ScanTerm zero = new Plan.ScanTerm(1, Compare.EQ, Long.MIN_VALUE, 0.0, null);
        final Plan.ScanTerm notThree = new Plan.ScanTerm(0, Compare.NE, 3L, Double.NaN, null);
        final Plan.ScanTerm seven = new Plan.ScanTerm(0, Compare.EQ, 7L, Double.NaN, null);
        final List<List<Long>> outputs = new ArrayList<>();
        for (final List<Plan.ScanTerm> terms : List.of(List.of(below, zero, notThree, seven),
                List.of(zero, seven, below, notThree))) {
            final ScanCursor cursor = new ScanCursor(new Plan.Scan("t", new int[] {1, 2}, Long.MIN_VALUE,
                    Long.MAX_VALUE, terms, false, fields), new RowsFakes.FakeReader(table(), List.of(sparse())));
            assertThat(cursor.termOrder()).as("terms=%s", terms)
                    .containsExactly(terms.getFirst() == below ? new int[] {1, 3, 0, 2} : new int[] {0, 1, 2, 3});
            outputs.add(drain(cursor).longs());
        }
        assertThat(outputs.getFirst()).isNotEmpty().isEqualTo(outputs.getLast());
    }

    /// Two terms that rarely keep a row together: `x < 20` keeps 10 % of the rows, `d = 0` (x in `[19, 60)`) 20.5 %,
    /// both 0.5 %, so each keeps a smaller share than the other of the rows the other kept. Written either way, over
    /// 32 re-orderings the order settles with the 10 % term first after at most two changes, the other term still
    /// running first on some chunks to be measured again; both give the same rows.
    @Test
    void antiCorrelatedTermsKeepAStableOrder() {
        final List<Field> fields = List.of(field("ts", CdbType.TIMESTAMP), field("x", CdbType.LONG),
                field("d", CdbType.DOUBLE));
        final Plan.ScanTerm tenPercent = new Plan.ScanTerm(1, Compare.LT, 20L, Double.NaN, null);
        final Plan.ScanTerm band = new Plan.ScanTerm(2, Compare.EQ, Long.MIN_VALUE, 0.0, null);
        final List<Long> expected = new ArrayList<>();
        for (long i = 19; i < BANDED_ROWS; i += 200) {
            expected.add(i);
        }
        for (final List<Plan.ScanTerm> terms : List.of(List.of(tenPercent, band), List.of(band, tenPercent))) {
            final RowsFakes.FirstTerms firsts = new RowsFakes.FirstTerms(banded());
            final ScanCursor cursor = new ScanCursor(new Plan.Scan("t", new int[] {0, 1, 2}, Long.MIN_VALUE,
                    Long.MAX_VALUE, terms, false, fields), new RowsFakes.FakeReader(table(), List.of(firsts)));
            firsts.watch(cursor);
            assertThat(drain(cursor).longs()).as("terms=%s", terms).isEqualTo(expected);
            assertThat(terms.get(cursor.termOrder()[0])).as("terms=%s", terms).isSameAs(tenPercent);
            assertThat(terms.get(firsts.lastLead())).as("terms=%s", terms).isSameAs(tenPercent);
            assertThat(firsts.changes()).as("terms=%s", terms).isLessThanOrEqualTo(2);
            assertThat(firsts.ranFirst(band.column())).as("terms=%s", terms).isPositive();
        }
    }

    /// 256 pages, 32 re-orderings, of rows of the table `ts, x, d, s`: x is `i % 200`, d is 0 where x is in
    /// `[19, 60)` and 1 elsewhere.
    private static RowsFakes.FakePartition banded() {
        final long[] ts = new long[BANDED_ROWS];
        final long[] x = new long[BANDED_ROWS];
        final double[] d = new double[BANDED_ROWS];
        final String[] s = new String[BANDED_ROWS];
        for (int i = 0; i < BANDED_ROWS; i++) {
            ts[i] = i;
            x[i] = i % 200;
            d[i] = x[i] >= 19 && x[i] < 60 ? 0.0 : 1.0;
            s[i] = "s";
        }
        return new RowsFakes.FakePartition(0, BANDED_ROWS - 1, BANDED_ROWS, new Object[] {ts, x, d, s});
    }

    /// 32 pages of rows of the table `ts, x, d, s`: x is `i % 100`, so `x = 0` keeps 1 %, and d alternates 0 and 1
    /// every three rows, so `d = 0` keeps half of the rows, and about half of those x keeps.
    private static RowsFakes.FakePartition sparse() {
        final int n = 32 * Page.CAPACITY;
        final long[] ts = new long[n];
        final long[] x = new long[n];
        final double[] d = new double[n];
        final String[] s = new String[n];
        for (int i = 0; i < n; i++) {
            ts[i] = i;
            x[i] = i % 100;
            d[i] = (i / 3) % 2;
            s[i] = "s";
        }
        return new RowsFakes.FakePartition(0, n - 1, n, new Object[] {ts, x, d, s});
    }

    /// Every order of `items`.
    private static List<List<Plan.ScanTerm>> permutations(final List<Plan.ScanTerm> items) {
        if (items.size() <= 1) {
            return List.of(items);
        }
        final List<List<Plan.ScanTerm>> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            final List<Plan.ScanTerm> rest = new ArrayList<>(items);
            final Plan.ScanTerm head = rest.remove(i);
            for (final List<Plan.ScanTerm> tail : permutations(rest)) {
                final List<Plan.ScanTerm> one = new ArrayList<>();
                one.add(head);
                one.addAll(tail);
                out.add(one);
            }
        }
        return out;
    }

    /// A reader that fails while the cursor is built is closed before the failure reaches the caller.
    @Test
    void aFailedConstructionClosesTheReader() {
        final RowsFakes.FakeReader reader = new RowsFakes.FakeReader(table(), null);
        assertThatThrownBy(() -> new ScanCursor(scan(new int[] {1}, 0, 1, X), reader))
                .isInstanceOf(NullPointerException.class);
        assertThat(reader.closes()).isEqualTo(1);
    }

    /// A partition that counts two terms of LONG columns, and how often it is asked to.
    private record Counted(PartitionReader p, AtomicInteger calls) implements PartitionReader {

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
        public int countBoth(final NumberTerm a, final NumberTerm b, final long from, final int n) {
            calls.incrementAndGet();
            final int[] sel = new int[n];
            final int kept = refineLong(a.column(), from, n, sel, n, a.op(), a.longValue(), false);
            return refineLong(b.column(), from, n, sel, kept, b.op(), b.longValue(), false);
        }
    }
}
