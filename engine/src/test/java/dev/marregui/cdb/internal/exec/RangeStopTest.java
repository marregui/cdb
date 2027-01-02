package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static dev.marregui.cdb.internal.exec.RowsFakes.longs;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// An operator whose value leaves its range for one row hands on every row before it, then raises the error of that
/// row, now and whenever it is asked again.
class RangeStopTest {

    private static final int ROWS = 2_500;

    /// A projection gives the rows before the one that fails, wherever in a page it stands, by `next` and by `borrow`.
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 511, 1_023, 1_024, 2_047, 2_048, 2_499})
    void aProjectionStopsAtTheRow(final int bad) {
        final Function<Cursor, Cursor> doubled = child -> new ProjectCursor(child,
                List.of(page -> page.columns[0], failingAt(bad, CdbType.LONG, true)),
                List.of(field("x", CdbType.LONG), field("y", CdbType.LONG)));
        assertStops(doubled, bad, bad);
    }

    /// A filter packs the rows it keeps before the one that fails, those of earlier pages too.
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 511, 1_023, 1_024, 2_047, 2_048, 2_499})
    void aFilterStopsAtTheRow(final int bad) {
        final Function<Cursor, Cursor> odd = child -> new FilterCursor(child, failingAt(bad, CdbType.BOOLEAN, true));
        assertStops(odd, bad, bad / 2);
    }

    /// A filter over an operator that stopped still gives the rows it holds of the pages before.
    @ParameterizedTest
    @ValueSource(ints = {1, 700, 1_030})
    void aFilterGivesWhatItHoldsWhenItsInputStops(final int bad) {
        final Function<Cursor, Cursor> both = child -> new FilterCursor(new ProjectCursor(child,
                List.of(failingAt(bad, CdbType.LONG, true)), List.of(field("x", CdbType.LONG))),
                failingAt(-1, CdbType.BOOLEAN, true));
        assertStops(both, bad, bad / 2);
    }

    /// A limit over an operator that stopped gives the rows it holds, from the row it starts at.
    @ParameterizedTest
    @ValueSource(ints = {1, 700, 1_024, 1_030})
    void aLimitGivesWhatItHoldsWhenItsInputStops(final int bad) {
        final Function<Cursor, Cursor> cut = child -> new LimitCursor(new ProjectCursor(child,
                List.of(failingAt(bad, CdbType.LONG, true)), List.of(field("x", CdbType.LONG))), 1, 2_400);
        assertStops(cut, bad, bad - 1);
    }

    /// A failure of another kind is raised at once, as the rows before it are no answer.
    @Test
    void anotherFailureIsNotPutOff() {
        try (final Cursor project = new ProjectCursor(longs(10, Page.CAPACITY),
                List.of(failingAt(5, CdbType.LONG, false)), List.of(field("y", CdbType.LONG)))) {
            assertThatThrownBy(project::next).isInstanceOf(CdbException.class).hasMessage("refused 5");
        }
        try (final Cursor filter = new FilterCursor(longs(10, Page.CAPACITY),
                failingAt(5, CdbType.BOOLEAN, false))) {
            assertThatThrownBy(filter::next).isInstanceOf(CdbException.class).hasMessage("refused 5");
        }
    }

    /// Of two columns that fail, the error is that of the earlier row, though the later column computes it.
    @Test
    void theErrorIsThatOfTheFirstRow() {
        try (final Cursor project = new ProjectCursor(longs(10, Page.CAPACITY),
                List.of(failingAt(7, CdbType.LONG, true), failingAt(3, CdbType.LONG, true)),
                List.of(field("y", CdbType.LONG), field("z", CdbType.LONG)))) {
            assertThat(project.next().size).isEqualTo(3);
            assertThatThrownBy(project::next).isInstanceOf(CdbException.class).hasMessage("range 3");
        }
    }

    private static void assertStops(final Function<Cursor, Cursor> operator, final int bad, final int rows) {
        for (final boolean borrows : new boolean[] {false, true}) {
            try (final Cursor cursor = operator.apply(longs(ROWS, Page.CAPACITY))) {
                final List<Long> read = new ArrayList<>();
                assertThatThrownBy(() -> {
                    Page page;
                    while ((page = borrows ? cursor.borrow() : cursor.next()) != null) {
                        assertThat(page.size).isPositive();
                        for (int i = 0; i < page.size; i++) {
                            read.add(page.columns[0].getLong(i));
                        }
                    }
                }).isInstanceOf(CdbException.class).hasMessage("range " + bad);
                assertThat(read).as("borrows=%s", borrows).hasSize(rows).isSorted();
                assertThatThrownBy(borrows ? cursor::borrow : cursor::next).hasMessage("range " + bad);
            }
        }
    }

    // of column 0, whether it is odd, or the value itself; fails for the value bad, out of range or refused
    private static VectorFn failingAt(final long bad, final CdbType type, final boolean range) {
        final Vector out = Vector.of(type, Page.CAPACITY);
        return page -> {
            for (int i = 0; i < page.size; i++) {
                final long value = page.columns[0].getLong(i);
                if (value == bad) {
                    throw range ? CdbException.numberOutOfRange("range " + value, -1)
                            : new CdbException("refused " + value, -1);
                }
                if (type == CdbType.BOOLEAN) {
                    out.setBoolean(i, (value & 1) == 1);
                } else {
                    out.setLong(i, value);
                }
            }
            return out;
        };
    }
}
