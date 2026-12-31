package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.exec.RowsFakes.SIZES;
import static dev.marregui.cdb.internal.exec.RowsFakes.cursor;
import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static dev.marregui.cdb.internal.exec.RowsFakes.longs;
import static dev.marregui.cdb.internal.exec.RowsFakes.range;
import static org.assertj.core.api.Assertions.assertThat;

/// [ReversedCursor] gives its input's rows from last to first in full pages, and holds them in the query's memory only
/// until they leave.
class ReversedCursorTest {

    /// Every size, in full pages and in others, comes out last row first and packed.
    @Test
    void turnsTheRowsRoundAtEverySize() {
        for (final int n : SIZES) {
            for (final int pageSize : new int[] {Page.CAPACITY, 700, 1}) {
                final RowsFakes.ListCursor child = longs(n, pageSize);
                final RowsFakes.Drained out = drain(new ReversedCursor(child));
                assertThat(out.longs()).as("n=%d page=%d", n, pageSize).isEqualTo(range(0, n).reversed());
                assertThat(out.packed()).as("n=%d page=%d", n, pageSize).isTrue();
                assertThat(child.closed()).isTrue();
            }
        }
    }

    /// Values of every kind of storage stay with their row, NULLs too, texts that repeat the one before among them.
    @Test
    void keepsEachRowWhole() {
        final List<Field> fields = List.of(field("l", CdbType.LONG), field("d", CdbType.DOUBLE),
                field("b", CdbType.BOOLEAN), field("s", CdbType.SYMBOL), field("v", CdbType.VARCHAR));
        final int rows = 2_500;
        final List<List<Object>> forward = drain(mixed(fields, rows)).rows();
        assertThat(forward).hasSize(rows);
        assertThat(drain(new ReversedCursor(mixed(fields, rows))).rows()).isEqualTo(forward.reversed());
    }

    /// A page of long texts closes at its bound of bytes, past it by no more than its last row.
    @Test
    void longTextsFillAPageByTheirBytes() {
        final int textBytes = 10_000;
        final int rows = 400;
        final String tail = "x".repeat(textBytes - 4);
        final RowsFakes.ListCursor child = cursor(List.of(field("s", CdbType.VARCHAR)), rows, 90,
                r -> new Object[] {"%04d".formatted(r) + tail});
        final RowsFakes.Drained out = drain(new ReversedCursor(child));
        final List<List<Object>> expected = new ArrayList<>();
        for (int r = rows - 1; r >= 0; r--) {
            expected.add(List.of("%04d".formatted(r) + tail));
        }
        assertThat(out.rows()).isEqualTo(expected);
        final int most = Page.TEXT_BYTES / textBytes + 1;
        assertThat(out.sizes().subList(0, out.sizes().size() - 1)).containsOnly(most);
        assertThat(out.sizes().getLast()).isLessThanOrEqualTo(most);
    }

    /// One vector given as two columns of a page is turned once.
    @Test
    void aVectorGivenTwiceIsTurnedOnce() {
        final Vector shared = Vector.of(CdbType.LONG, Page.CAPACITY);
        for (int i = 0; i < Page.CAPACITY; i++) {
            shared.setLong(i, i);
        }
        final Page page = new Page(new Vector[] {shared, shared}, Page.CAPACITY);
        final RowsFakes.Drained out = drain(new ReversedCursor(new RowsFakes.ListCursor(
                List.of(field("a", CdbType.LONG), field("b", CdbType.LONG)), List.of(page))));
        assertThat(out.rows().getFirst()).containsExactly(Page.CAPACITY - 1L, Page.CAPACITY - 1L);
        assertThat(out.rows().getLast()).containsExactly(0L, 0L);
    }

    /// The pages held count in the query's memory: whole after the first call, none at the end or after a close.
    @Test
    void countsWhatItHolds() {
        final long pageBytes = (long) Long.BYTES * Page.CAPACITY;
        QueryMemory.scoped(new QueryMemory.Budget(1L << 30), () -> {
            final RowsFakes.ListCursor child = longs(10 * Page.CAPACITY, Page.CAPACITY);
            final ReversedCursor cursor = new ReversedCursor(child);
            assertThat(cursor.next()).isNotNull();
            assertThat(child.closed()).as("the input is closed once read").isTrue();
            assertThat(QueryMemory.current().heldBytes()).isEqualTo(9 * pageBytes);
            for (int p = 1; p < 10; p++) {
                assertThat(cursor.next()).isNotNull();
            }
            assertThat(QueryMemory.current().heldBytes()).isZero();
            assertThat(cursor.next()).isNull();
            cursor.close();

            final ReversedCursor left = new ReversedCursor(longs(10 * Page.CAPACITY, Page.CAPACITY));
            assertThat(left.next()).isNotNull();
            left.close();
            left.close();
            assertThat(QueryMemory.current().heldBytes()).isZero();
            return null;
        });
    }

    // runs of equal texts, and a NULL in each column now and then
    private static RowsFakes.ListCursor mixed(final List<Field> fields, final int rows) {
        return cursor(fields, rows, 700, r -> new Object[] {
            r % 7 == 0 ? null : (long) r,
            r % 5 == 0 ? null : r / 4.0,
            r % 3 == 0 ? null : r % 2 == 0,
            r % 11 == 0 ? null : "s" + r / 10,
            r % 13 == 0 ? null : "v" + r / 6});
    }
}
