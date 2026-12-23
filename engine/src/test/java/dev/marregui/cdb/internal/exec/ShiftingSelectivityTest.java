package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static dev.marregui.cdb.internal.exec.RowsFakes.table;
import static org.assertj.core.api.Assertions.assertThat;

/// A scan's term order follows a change in the data: a term measured while it ran first is measured again once it
/// stops, so a share it kept then does not hold it back after the data changed under it.
class ShiftingSelectivityTest {

    private static final int PAGES = 256;
    private static final int ROWS = PAGES * Page.CAPACITY;
    // the first 16 pages: x = 0 everywhere, so `x = 0` keeps all of them
    private static final int PHASE_ROWS = 16 * Page.CAPACITY;

    /// `x = 0` keeps every row of the first 16 pages, so `d = 0`, which keeps half of them, moves ahead of it; then
    /// `x = 0` keeps 0.1 % of the rows, and it runs first again by the last chunk, which gives the same rows.
    @Test
    void aTermThatTurnsSelectiveRunsFirstAgain() {
        final List<Field> fields = List.of(field("ts", CdbType.TIMESTAMP), field("x", CdbType.LONG),
                field("d", CdbType.DOUBLE));
        final Plan.ScanTerm shifting = new Plan.ScanTerm(1, Compare.EQ, 0L, Double.NaN, null);
        final Plan.ScanTerm half = new Plan.ScanTerm(2, Compare.EQ, Long.MIN_VALUE, 0.0, null);
        final RowsFakes.FirstTerms firsts = new RowsFakes.FirstTerms(shifted());
        final ScanCursor cursor = new ScanCursor(new Plan.Scan("t", new int[] {0, 1, 2}, Long.MIN_VALUE,
                Long.MAX_VALUE, List.of(shifting, half), false, fields),
                new RowsFakes.FakeReader(table(), List.of(firsts)));
        firsts.watch(cursor);
        final List<Long> rows = drain(cursor).longs();
        assertThat(rows).isEqualTo(expected());
        assertThat(firsts.changes()).as("first-term changes").isGreaterThanOrEqualTo(1);
        assertThat(firsts.lastLead()).as("first term at the last chunk, %d changes", firsts.changes()).isEqualTo(0);
        assertThat(cursor.termOrder()[0]).isEqualTo(0);
    }

    /// The timestamps of the rows both terms keep.
    private static List<Long> expected() {
        final List<Long> rows = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            if (x(i) == 0L && d(i) == 0.0) {
                rows.add((long) i);
            }
        }
        return rows;
    }

    private static long x(final int i) {
        return i < PHASE_ROWS || i % 1_000 == 0 ? 0L : 1L;
    }

    private static double d(final int i) {
        return (i / 3) % 2;
    }

    private static RowsFakes.FakePartition shifted() {
        final long[] ts = new long[ROWS];
        final long[] x = new long[ROWS];
        final double[] d = new double[ROWS];
        final String[] s = new String[ROWS];
        for (int i = 0; i < ROWS; i++) {
            ts[i] = i;
            x[i] = x(i);
            d[i] = d(i);
            s[i] = "s";
        }
        return new RowsFakes.FakePartition(0, ROWS - 1, ROWS, new Object[] {ts, x, d, s});
    }
}
