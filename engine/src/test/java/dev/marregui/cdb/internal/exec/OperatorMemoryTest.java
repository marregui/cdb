package dev.marregui.cdb.internal.exec;

import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What single operators count of the arrays they make while they run and of those they let go. Each runs on the
/// calling thread over pages made here, so its need is the same on any machine. A budget is set about halfway between
/// that need and the need without the part the test is about, both in MiB and found by halving.
class OperatorMemoryTest {

    private static final int ROWS = 200_000;
    private static final double LARGE_MEBIBYTES = 4_096.0;
    private static final String LONG_TEXT = "x".repeat(1 << 19);
    private static final Bound.Agg COUNT = new Bound.Agg("count", List.of(), false, CdbType.LONG);
    private static final Bound TS = new Bound.Column(0, CdbType.TIMESTAMP);
    private static final Bound ID = new Bound.Column(1, CdbType.LONG);
    private static final Bound TEXT = new Bound.Column(2, CdbType.VARCHAR);
    // a row a second of a new id, its text of 100 characters and a few digits
    private static final List<Field> FIELDS = List.of(new Field("ts", CdbType.TIMESTAMP),
            new Field("id", CdbType.LONG), new Field("s", CdbType.VARCHAR));
    private static final List<Field> SHORT_FIELDS = FIELDS.subList(0, 2);

    /// The keys of PARTITION BY take the place of the arrays made after they are let go: a budget that holds either,
    /// and not both, answers. One a little below the need does not.
    @Test
    void theKeysOfAWindowTakeThePlaceOfItsLaterArrays() {
        answers(9.7, OperatorMemoryTest::numbered);
        refuses(7.4, OperatorMemoryTest::numbered);
    }

    /// The values a window's aggregate keeps for each partition count, with ORDER BY and without.
    @ParameterizedTest
    @CsvSource({"false, 26.5", "true, 25.5"})
    void theAggregateOfAWindowCounts(final boolean ordered, final double mebibytes) {
        refuses(mebibytes, () -> lastTexts(ordered));
        answers(LARGE_MEBIBYTES, () -> lastTexts(ordered));
    }

    /// What the aggregate of one window call kept is given back before the reader takes the answer.
    @Test
    void theAggregateOfAWindowIsGivenBack() {
        answers(31.0, OperatorMemoryTest::lastTextsAndNumbers);
    }

    /// The group map of a merge counts while it runs, here the only bytes a merge into the same keys adds.
    @Test
    void theGroupMapOfAMergeCounts() {
        refuses(9.4, OperatorMemoryTest::mergeOfTheSameKeys);
        answers(LARGE_MEBIBYTES, OperatorMemoryTest::mergeOfTheSameKeys);
    }

    /// A partial whose count of distinct values got its chains from the merge counts them until it is released.
    @Test
    void theChainsOfAMergedPartialCount() {
        QueryMemory.scoped(new QueryMemory.Budget(bytes(LARGE_MEBIBYTES)), () -> {
            final List<Bound.Agg> distinct = List.of(new Bound.Agg("count_distinct", List.of(ID), false,
                    CdbType.LONG));
            final AggTable partial = table(List.of(), distinct);
            final long before = QueryMemory.current().heldBytes();
            final AggTable merged = new AggTable(List.of(), distinct, 0L);
            merged.merge(partial, QueryContext.uncancellable());
            final long after = QueryMemory.current().heldBytes();
            partial.release();
            // a slot a value at least, and two ints a slot
            assertThat(after - QueryMemory.current().heldBytes()).isGreaterThanOrEqualTo(before
                    + 2L * Integer.BYTES * ROWS);
            merged.release();
            assertThat(QueryMemory.current().heldBytes()).isZero();
            return null;
        });
    }

    /// The buckets of the groups are let go once the cells are laid out, so the reader may keep the answer in their
    /// place.
    @Test
    void theBucketsOfAFillAreGivenBack() {
        answers(14.0, () -> read(sampled(List.of("NULL")), true));
    }

    /// SAMPLE BY without FILL counts the buckets of its groups while it sorts them.
    @Test
    void theBucketsOfASampleCount() {
        refuses(8.3, () -> read(sampled(List.of()), false));
        answers(LARGE_MEBIBYTES, () -> read(sampled(List.of()), false));
    }

    /// While SAMPLE BY without FILL is read, the order of its groups counts beside their table.
    @Test
    void theOrderOfASampleCounts() {
        QueryMemory.scoped(new QueryMemory.Budget(bytes(LARGE_MEBIBYTES)), () -> {
            final AggTable table = table(List.of(TS), List.of(COUNT));
            final long tableBytes = QueryMemory.current().heldBytes();
            table.release();
            try (final Cursor cursor = sampled(List.of())) {
                assertThat(cursor.next()).isNotNull();
                assertThat(QueryMemory.current().heldBytes()).isEqualTo(tableBytes + (long) Integer.BYTES * ROWS);
            }
            return null;
        });
    }

    /// ASOF JOIN gives back the slots of its key table: closed, it holds nothing.
    @Test
    void theSlotsOfAnAsOfJoinAreGivenBack() {
        answers(LARGE_MEBIBYTES, OperatorMemoryTest::joined);
    }

    /// A row put in the place of a kept one counts the bytes its text adds.
    @Test
    void theTextOfAReplacedRowCounts() {
        final Page kept = textPage(CdbType.VARCHAR);
        kept.columns[0].setText(0, "");
        final Page next = textPage(CdbType.VARCHAR);
        next.columns[0].setText(0, LONG_TEXT);
        assertThat(replacingAdds(CdbType.VARCHAR, kept, next)).isGreaterThanOrEqualTo(LONG_TEXT.length());
    }

    /// So does a SYMBOL of another dictionary: the page keeps the keys of one, and the text of any other's.
    @Test
    void theSymbolOfAnotherDictionaryCounts() {
        final Page kept = textPage(CdbType.SYMBOL);
        kept.columns[0].setSymbol(0, new OneValue("a"), 0);
        final Page next = textPage(CdbType.SYMBOL);
        next.columns[0].setSymbol(0, new OneValue(LONG_TEXT), 0);
        assertThat(next.columns[0].textBytes()).isZero();
        assertThat(replacingAdds(CdbType.SYMBOL, kept, next)).isGreaterThanOrEqualTo(LONG_TEXT.length());
    }

    /// LATEST ON counts the order of its keys, and read oldest first the sort's scratch copy.
    @ParameterizedTest
    @CsvSource({"false, 16.15", "true, 8.4"})
    void theOrderOfLatestOnCounts(final boolean newestFirst, final double mebibytes) {
        refuses(mebibytes, () -> latest(newestFirst));
        answers(LARGE_MEBIBYTES, () -> latest(newestFirst));
    }

    /// ORDER BY with a limit counts its heap as it makes it: refused then, it reads no more of its input.
    @Test
    void theHeapOfASortCounts() {
        final RowsFakes.ListCursor input = rows(2 * ROWS, SHORT_FIELDS);
        refuses(3.2, () -> firstRows(input, false));
        assertThat(input.pulled()).isEqualTo(ROWS / Page.CAPACITY + 1);
        answers(LARGE_MEBIBYTES, () -> firstRows(rows(2 * ROWS, SHORT_FIELDS), false));
    }

    /// The scratch copy of that sort is given back before the reader takes the answer.
    @Test
    void theScratchCopyOfASortIsGivenBack() {
        answers(7.8, () -> firstRows(rows(2 * ROWS, SHORT_FIELDS), true));
    }

    private static long numbered() {
        return read(window("row_number", List.of(), List.of(), CdbType.LONG, rows(ROWS, SHORT_FIELDS)), false);
    }

    private static long lastTexts(final boolean ordered) {
        final List<Plan.SortKey> orderBy = ordered ? List.of(new Plan.SortKey(0, false)) : List.of();
        return read(window("last_value", List.of(TEXT), orderBy, CdbType.VARCHAR, rows(ROWS / 4, FIELDS)), false);
    }

    private static long lastTextsAndNumbers() {
        final Cursor input = rows(ROWS / 4, FIELDS);
        final List<Bound.WindowCall> calls = List.of(
                new Bound.WindowCall("last_value", List.of(TEXT), List.of(ID), List.of(), CdbType.VARCHAR),
                new Bound.WindowCall("row_number", List.of(), List.of(ID), List.of(), CdbType.LONG));
        return read(new WindowCursor(input, new Plan.Window(null, calls, input.fields()), 0L), true);
    }

    private static long mergeOfTheSameKeys() {
        final AggTable merged = table(List.of(ID), List.of());
        merged.merge(table(List.of(ID), List.of()), QueryContext.uncancellable());
        return merged.groups();
    }

    // a page of one row: a text to set, then a number
    private static Page textPage(final CdbType type) {
        final Page page = Page.allocate(List.of(new Field("s", type), new Field("id", CdbType.LONG)));
        page.size = 1;
        return page;
    }

    // the bytes counted more once the row of next has taken the place of the one of kept
    private static long replacingAdds(final CdbType type, final Page kept, final Page next) {
        return QueryMemory.scoped(new QueryMemory.Budget(bytes(LARGE_MEBIBYTES)), () -> {
            final RowsBuffer rows = new RowsBuffer(List.of(new Field("s", type), new Field("id", CdbType.LONG)));
            rows.add(kept, 0);
            final long before = QueryMemory.current().heldBytes();
            rows.set(0, next, 0);
            final long added = QueryMemory.current().heldBytes() - before;
            rows.release();
            return added;
        });
    }

    private static Cursor sampled(final List<String> fill) {
        final List<Field> fields = List.of(new Field("ts", CdbType.TIMESTAMP), new Field("count", CdbType.LONG));
        final Plan.SampleBy spec = new Plan.SampleBy(null, 0, 1L, "s", List.of(), List.of(COUNT), fill, fields);
        return new SampleByCursor(rows(ROWS, SHORT_FIELDS), spec, 0L);
    }

    private static long joined() {
        final List<Field> fields = Stream.concat(SHORT_FIELDS.stream(), SHORT_FIELDS.stream()).toList();
        final Plan.AsOfJoin join = new Plan.AsOfJoin(null, null, 0, 0, List.of(new Plan.AsOfKey(1, 1)), Long.MAX_VALUE,
                fields);
        return read(new AsOfJoinCursor(rows(ROWS, SHORT_FIELDS), rows(ROWS, SHORT_FIELDS), join,
                new boolean[] {true, true, true, true}, QueryContext.uncancellable()), false);
    }

    private static long latest(final boolean newestFirst) {
        return read(new LatestOnCursor(rows(ROWS, SHORT_FIELDS),
                new Plan.LatestOn(null, 0, new int[] {1}, newestFirst)), false);
    }

    private static long firstRows(final Cursor input, final boolean kept) {
        return read(new SortCursor(input, List.of(new Plan.SortKey(1, false)), ROWS), kept);
    }

    private static RowsFakes.ListCursor rows(final int rows, final List<Field> fields) {
        final String text = "x".repeat(100);
        return RowsFakes.cursor(fields, rows, Page.CAPACITY, r -> new Object[] {r * 1_000_000L, (long) r, text + r});
    }

    private static Cursor window(
            final String function,
            final List<Bound> args,
            final List<Plan.SortKey> orderBy,
            final CdbType type,
            final Cursor input
    ) {
        final Bound.WindowCall call = new Bound.WindowCall(function, args, List.of(ID), orderBy, type);
        return new WindowCursor(input, new Plan.Window(null, List.of(call), input.fields()), 0L);
    }

    // every row, one group an id when id is the key
    private static AggTable table(final List<Bound> keys, final List<Bound.Agg> aggs) {
        final AggTable table = new AggTable(keys.stream().map(Bound::type).toList(), aggs, 0L);
        for (final Page page : rows(ROWS, SHORT_FIELDS).pages()) {
            table.add(page, keys.stream().map(k -> page.columns[((Bound.Column) k).index()]).toArray(Vector[]::new));
        }
        return table;
    }

    // the rows of the cursor, their pages counted when the reader keeps the answer
    private static long read(final Cursor cursor, final boolean kept) {
        final QueryMemory.Holding answer = QueryMemory.hold();
        long rows = 0L;
        try (cursor) {
            Page page;
            while ((page = cursor.next()) != null) {
                answer.add(kept ? page.heapBytes() : 0L);
                rows += page.size;
            }
        }
        answer.release();
        // closed, an operator holds nothing; a statement gives back what is left only when it ends
        assertThat(QueryMemory.current().heldBytes()).isZero();
        return rows;
    }

    private static void answers(final double mebibytes, final Supplier<Long> query) {
        final QueryMemory.Budget budget = new QueryMemory.Budget(bytes(mebibytes));
        assertThat(QueryMemory.scoped(budget, query::get)).isPositive();
        assertThat(budget.refused()).isZero();
        assertThat(budget.usedBytes()).isZero();
    }

    private static void refuses(final double mebibytes, final Supplier<Long> query) {
        final QueryMemory.Budget budget = new QueryMemory.Budget(bytes(mebibytes));
        assertThatThrownBy(() -> QueryMemory.scoped(budget, query::get))
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOverMemory()).isTrue());
        assertThat(budget.refused()).isPositive();
        assertThat(budget.usedBytes()).isZero();
    }

    private static long bytes(final double mebibytes) {
        return (long) (mebibytes * (1L << 20));
    }

    /// A dictionary of one value.
    private record OneValue(String value) implements SymbolDictionary {

        @Override
        public String valueOf(final int key) {
            return value;
        }

        @Override
        public int size() {
            return 1;
        }

        @Override
        public int keyOf(final String text) {
            return value.equals(text) ? 0 : -1;
        }
    }
}
