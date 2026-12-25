package dev.marregui.cdb.internal.store.partition;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;

import static org.assertj.core.api.Assertions.assertThat;

/// [SymbolKeys] gives a block's rows the keys the dictionary gives them asked row by row.
class SymbolKeysTest {

    private static final int ROWS = 5_000;

    /// NULL is -1, the empty text a value of its own, values whose bytes hash alike (`Aa`, `BB`) stay apart, and more
    /// values than the first slots hold keep their keys: the same keys, and the same dictionary, as one intern a row.
    @Test
    void keysAreTheDictionarysOwn(@TempDir final Path dir) {
        try (RowBlock block = new RowBlock("t", List.of(new ColumnDef("s", CdbType.SYMBOL)), ROWS);
                SymbolTable expected = SymbolTable.open(dir.resolve("expected.sym"));
                SymbolTable actual = SymbolTable.open(dir.resolve("actual.sym"))) {
            expected.intern("sensor-3");
            actual.intern("sensor-3");
            for (int r = 0; r < ROWS; r++) {
                block.setText(0, r, value(r));
            }
            final SymbolKeys keys = new SymbolKeys(actual, block, 0);
            for (int r = ROWS - 1; r >= 0; r--) {
                assertThat(keys.key(r)).as("row %d", r).isEqualTo(expected.intern(value(r)));
            }
            assertThat(actual.size()).isEqualTo(expected.size());
            for (int key = 0; key < expected.size(); key++) {
                assertThat(actual.value(key)).isEqualTo(expected.value(key));
            }
        }
    }

    private static String value(final int row) {
        return switch (row % 7) {
            case 0 -> null;
            case 1 -> "";
            case 2 -> "Aa";
            case 3 -> "BB";
            case 4 -> "\u00e9\u20ac";
            default -> "sensor-" + row % 1_999;
        };
    }
}
