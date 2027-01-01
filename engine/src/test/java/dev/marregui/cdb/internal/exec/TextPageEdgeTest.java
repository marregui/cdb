package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.NumberedDictionary;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.SymbolDictionary;

import static org.assertj.core.api.Assertions.assertThat;

/// How many rows a sort puts on a page when their texts are long: as many as their text leaves room for, and no fewer
/// for a text that is not read.
class TextPageEdgeTest {

    private static final int LONG_TEXT = 3_000;

    /// Symbols of two dictionaries sorted together: a page holds the keys of one and the other's values as text, whose
    /// length then ends the page. Every row is right and in its place.
    @Test
    void symbolsOfTwoDictionariesEndAPageByTheirText() {
        final List<Field> fields = List.of(new Field("x", CdbType.LONG), new Field("s", CdbType.SYMBOL));
        final int half = Page.CAPACITY;
        final List<Page> pages = new ArrayList<>();
        final List<List<Object>> expected = new ArrayList<>();
        for (int p = 0; p < 2; p++) {
            final SymbolDictionary dictionary = new NumberedDictionary("ab".substring(p, p + 1).repeat(LONG_TEXT),
                    half);
            final Page page = Page.allocate(fields);
            for (int i = 0; i < half; i++) {
                page.columns[0].setLong(i, 2L * i + p);
                page.columns[1].setSymbol(i, dictionary, i);
            }
            page.size = half;
            pages.add(page);
        }
        for (int i = 0; i < 2 * half; i++) {
            expected.add(List.of((long) i, (i % 2 == 0 ? "a" : "b").repeat(LONG_TEXT) + i / 2));
        }
        final RowsFakes.Drained sorted = RowsFakes.drain(new SortCursor(new RowsFakes.ListCursor(fields, pages),
                List.of(new Plan.SortKey(0, false))));
        assertThat(sorted.rows()).isEqualTo(expected);
        // half of the rows are text on any page: no page has room for the text of a whole one
        assertThat(sorted.sizes()).hasSizeGreaterThan(2);
    }

    /// A late read asked for every column gives every column; asked for all but a long text, it gives the rows in full
    /// pages, as a text nobody reads takes no room.
    @Test
    void aTextThatIsNotReadTakesNoRoom() {
        final int rows = 500;
        final TableDef def = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("a", CdbType.VARCHAR), new ColumnDef("b", CdbType.VARCHAR)), 0, null, List.of(), 0);
        final long[] times = LongStream.range(0, rows).toArray();
        final String[] shorts = LongStream.range(0, rows).mapToObj(i -> "a" + i).toArray(String[]::new);
        final String[] longs = new String[rows];
        Arrays.fill(longs, "b".repeat(LONG_TEXT));
        final Plan.Scan scan = new Plan.Scan("t", new int[] {0, 1, 2}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false,
                List.of(new Field("ts", CdbType.TIMESTAMP), new Field("a", CdbType.VARCHAR),
                        new Field("b", CdbType.VARCHAR)));
        final Plan.Sort sort = new Plan.Sort(scan, List.of(new Plan.SortKey(0, true)), rows);
        for (final boolean all : new boolean[] {true, false}) {
            final RowsFakes.FakeReader reader = new RowsFakes.FakeReader(def,
                    List.of(new RowsFakes.FakePartition(0L, rows - 1L, rows, new Object[] {times, shorts, longs})));
            final Map<Plan.Scan, boolean[]> reads = all ? Map.of() : Map.of(scan, new boolean[] {true, true, false});
            final RowsFakes.Drained read = RowsFakes.drain(LateReadCursor.open(sort, reader, 0L, reads,
                    QueryContext.uncancellable()));
            assertThat(reader.closes()).isOne();
            if (!all) {
                assertThat(read.sizes()).containsExactly(rows);
            }
            final List<List<Object>> got = read.rows();
            assertThat(got).hasSize(rows);
            for (int r = 0; r < rows; r++) {
                final int from = rows - 1 - r;
                assertThat(got.get(r).subList(0, 2)).isEqualTo(List.of(times[from], shorts[from]));
                if (all) {
                    assertThat(got.get(r).getLast()).isEqualTo(longs[from]);
                }
            }
        }
    }
}
