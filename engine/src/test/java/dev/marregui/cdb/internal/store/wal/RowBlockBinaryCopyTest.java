package dev.marregui.cdb.internal.store.wal;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;

import static org.assertj.core.api.Assertions.assertThat;

/// Rows of a BINARY column, whose values have bytes and no characters, copied from one block to another.
class RowBlockBinaryCopyTest {

    private static final List<ColumnDef> COLUMNS = List.of(new ColumnDef("b", CdbType.BINARY));

    /// A run of rows and a choice of rows read as they did, NULL and empty ones included; a copy of no rows changes
    /// none.
    @Test
    void copiedValuesReadAsTheyDid() {
        final byte[][] values = {{1, 2, 3}, null, {}, {-1}};
        try (final RowBlock source = new RowBlock("t", COLUMNS, values.length);
                final RowBlock run = new RowBlock("t", COLUMNS, values.length + 1);
                final RowBlock chosen = new RowBlock("t", COLUMNS, 2)) {
            for (int r = 0; r < values.length; r++) {
                if (values[r] == null) {
                    source.setNull(0, r);
                } else {
                    source.setArray(0, r, values[r]);
                }
            }
            run.setArray(0, 0, new byte[] {9});
            run.copyRows(source, 0, 0, 0);
            assertThat(run.binaryAt(0, 0)).containsExactly(9);
            run.copyRows(source, 0, 1, values.length);
            for (int r = 0; r < values.length; r++) {
                assertThat(run.binaryAt(0, r + 1)).as("row %d", r).isEqualTo(values[r]);
            }
            chosen.copyRows(source, new int[] {3, 1}, 2);
            assertThat(chosen.binaryAt(0, 0)).containsExactly(-1);
            assertThat(chosen.binaryAt(0, 1)).isNull();
        }
    }
}
