package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

import static dev.marregui.cdb.internal.exec.RowsFakes.SIZES;
import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static dev.marregui.cdb.internal.exec.RowsFakes.range;
import static dev.marregui.cdb.internal.exec.RowsFakes.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// [SortCursor] sorts stably by its keys, NULLs where the key puts them, text by `String.compareTo`.
class SortCursorTest {

    private static final List<Field> KEY_AND_INDEX = List.of(field("k", CdbType.LONG), field("i", CdbType.LONG));

    /// Rows `(n - 1 - i)` come out ascending, packed, and the child is closed once the input is read.
    @Test
    void sortsAtEverySize() {
        for (final int n : SIZES) {
            final RowsFakes.ListCursor child = RowsFakes.cursor(List.of(field("x", CdbType.LONG)), n, 700,
                    r -> new Object[] {(long) (n - 1 - r)});
            final SortCursor cursor = new SortCursor(child, List.of(new Plan.SortKey(0, false)));
            final RowsFakes.Drained out = drain(cursor);
            assertThat(out.longs()).as("n=%d", n).isEqualTo(range(0, n));
            assertThat(out.packed()).as("n=%d", n).isTrue();
            assertThat(child.closed()).isTrue();
        }
    }

    /// Rows with equal keys keep their input order, ascending and descending, over 3000 rows of 7 keys.
    @Test
    void isStable() {
        for (final boolean descending : new boolean[] {false, true}) {
            final RowsFakes.ListCursor child = RowsFakes.cursor(KEY_AND_INDEX, 3000, Page.CAPACITY,
                    r -> new Object[] {(long) (r * 5 % 7), (long) r});
            final List<List<Object>> out = drain(new SortCursor(child, List.of(new Plan.SortKey(0, descending))))
                    .rows();
            final List<List<Object>> expected = new ArrayList<>(drain(RowsFakes.cursor(KEY_AND_INDEX, 3000,
                    Page.CAPACITY, r -> new Object[] {(long) (r * 5 % 7), (long) r})).rows());
            final Comparator<List<Object>> byKey = Comparator.comparingLong(row -> (Long) row.getFirst());
            expected.sort(descending ? byKey.reversed() : byKey);
            assertThat(out).isEqualTo(expected);
        }
    }

    /// NULL sorts above every value, last ascending and first descending, for a LONG, a DOUBLE and a text alike; a key
    /// that says where its NULLs go puts them there.
    @Test
    void placesNullsWhereTheKeySays() {
        final List<Field> fields = List.of(field("l", CdbType.LONG), field("d", CdbType.DOUBLE),
                field("s", CdbType.VARCHAR));
        final Object[][] input = {{2L, 2.0, "b"}, {null, null, null}, {1L, -1.0, "a"}};
        for (int column = 0; column < 3; column++) {
            final int c = column;
            final List<List<Object>> up = drain(new SortCursor(RowsFakes.cursor(fields, 3, Page.CAPACITY,
                    r -> input[r]), List.of(new Plan.SortKey(c, false)))).rows();
            final List<List<Object>> down = drain(new SortCursor(RowsFakes.cursor(fields, 3, Page.CAPACITY,
                    r -> input[r]), List.of(new Plan.SortKey(c, true)))).rows();
            final List<List<Object>> upFirst = drain(new SortCursor(RowsFakes.cursor(fields, 3, Page.CAPACITY,
                    r -> input[r]), List.of(new Plan.SortKey(c, false, true)))).rows();
            final List<List<Object>> downLast = drain(new SortCursor(RowsFakes.cursor(fields, 3, Page.CAPACITY,
                    r -> input[r]), List.of(new Plan.SortKey(c, true, false)))).rows();
            assertThat(up).as("column %d", c).isEqualTo(rows(input[2], input[0], input[1]));
            assertThat(down).as("column %d", c).isEqualTo(rows(input[1], input[0], input[2]));
            assertThat(upFirst).as("column %d", c).isEqualTo(rows(input[1], input[2], input[0]));
            assertThat(downLast).as("column %d", c).isEqualTo(rows(input[0], input[2], input[1]));
        }
    }

    /// DOUBLE NULLs sort above every number and equal to each other: descending, the NULL rows come first, in their
    /// input order, across pages of two rows.
    @Test
    void keepsDoubleNullsStableAboveNumbers() {
        final List<Field> fields = List.of(field("d", CdbType.DOUBLE), field("i", CdbType.LONG));
        final Object[][] input = {{null, 0L}, {5.0, 1L}, {null, 2L}, {-5.0, 3L}, {null, 4L}};
        final List<List<Object>> down = drain(new SortCursor(RowsFakes.cursor(fields, 5, 2, r -> input[r]),
                List.of(new Plan.SortKey(0, true)))).rows();
        assertThat(down).isEqualTo(rows(input[0], input[2], input[4], input[1], input[3]));
    }

    /// A row number from [WindowCursor] as a second key, descending, puts rows with equal timestamps last-written
    /// first under a descending timestamp, as QuestDB's backward table scan gives them.
    @Test
    void positionDescendingReversesTimestampTies() {
        final List<Field> fields = List.of(field("ts", CdbType.TIMESTAMP), field("i", CdbType.LONG));
        final Object[][] input = {{10L, 0L}, {10L, 1L}, {20L, 2L}, {20L, 3L}, {20L, 4L}, {30L, 5L}};
        final List<Bound.WindowCall> calls = List.of(new Bound.WindowCall("row_number", List.of(), List.of(),
                List.of(), CdbType.LONG));
        final List<Field> numbered = List.of(field("ts", CdbType.TIMESTAMP), field("i", CdbType.LONG),
                field("$position", CdbType.LONG));
        final WindowCursor window = new WindowCursor(RowsFakes.cursor(fields, 6, 4, r -> input[r]),
                new Plan.Window(null, calls, numbered), 0);
        final List<List<Object>> out = drain(new SortCursor(window, List.of(new Plan.SortKey(0, true),
                new Plan.SortKey(2, true)))).rows();
        assertThat(out).extracting(row -> row.get(1)).containsExactly(5L, 4L, 3L, 2L, 1L, 0L);
    }

    /// Text sorts by `String.compareTo`: upper case before lower case; false sorts before true.
    @Test
    void sortsTextByCompareToAndFalseBeforeTrue() {
        final List<Field> fields = List.of(field("s", CdbType.SYMBOL), field("b", CdbType.BOOLEAN));
        final Object[][] input = {{"b", true}, {"B", false}, {"a", true}, {"A", false}};
        final List<List<Object>> byText = drain(new SortCursor(RowsFakes.cursor(fields, 4, Page.CAPACITY,
                r -> input[r]), List.of(new Plan.SortKey(0, false)))).rows();
        assertThat(byText).isEqualTo(rows(input[3], input[1], input[2], input[0]));
        final List<List<Object>> byFlag = drain(new SortCursor(RowsFakes.cursor(fields, 4, Page.CAPACITY,
                r -> input[r]), List.of(new Plan.SortKey(1, false)))).rows();
        assertThat(byFlag).isEqualTo(rows(input[1], input[3], input[0], input[2]));
    }

    /// Sorted rows of long texts leave in pages that end at the row that takes their texts to the bound, one long
    /// text among short ones included.
    @Test
    void aPageOfLongTextsEndsAtItsBytes() {
        final List<Field> fields = List.of(field("i", CdbType.LONG), field("s", CdbType.VARCHAR));
        final String text = "x".repeat(32_000);
        for (final int every : new int[] {1, 7}) {
            final int n = 500;
            final RowsFakes.Drained out = drain(new SortCursor(RowsFakes.cursor(fields, n, 100,
                    r -> new Object[] {(long) (n - 1 - r), (r + 1) % every == 0 ? text : "short"}),
                    List.of(new Plan.SortKey(0, false))));
            assertThat(out.longs()).as("every=%d", every).isEqualTo(range(0, n));
            assertThat(out.pages()).as("every=%d", every).hasSizeGreaterThan(1);
            for (final Page page : out.pages()) {
                long bytes = 0L;
                for (int r = 0; r < page.size - 1; r++) {
                    bytes += page.columns[1].textAt(r).length();
                }
                assertThat(bytes).as("every=%d", every).isLessThan(Page.TEXT_BYTES);
            }
        }
    }

    /// A second key orders the rows the first leaves equal, each in its own direction.
    @Test
    void ordersByEveryKeyInTurn() {
        final Object[][] input = {{1L, 1L}, {0L, 1L}, {1L, 2L}, {0L, 2L}};
        final List<List<Object>> out = drain(new SortCursor(RowsFakes.cursor(KEY_AND_INDEX, 4, Page.CAPACITY,
                r -> input[r]), List.of(new Plan.SortKey(0, false), new Plan.SortKey(1, true)))).rows();
        assertThat(out).isEqualTo(rows(input[3], input[1], input[2], input[0]));
    }
}
