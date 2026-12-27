package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;

import static org.assertj.core.api.Assertions.assertThat;

/// A rewrite of a partition gives its SYMBOL rows the values they had, whether the dictionary it writes with is the
/// one the committed version was read with, whose keys it copies, or another, which gives the values other keys.
class PartitionRewriteKeysTest {

    private static final TableDef DEF = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("s", CdbType.SYMBOL)), 0, PartitionBy.DAY, List.of(), 0L);

    @TempDir
    private Path dir;

    /// The committed rows b, NULL, a at 10, 20 and 30 and a new row c at 15, written with the version's own dictionary
    /// and with one that knows a and b by each other's keys.
    @Test
    void theValuesSurviveUnderEitherDictionary() throws IOException {
        try (final SymbolTable own = SymbolTable.open(dir.resolve("own.sym"));
             final SymbolTable other = SymbolTable.open(dir.resolve("other.sym"))) {
            write("v1", own, null, new long[] {10L, 20L, 30L}, "b", null, "a");
            final Version old = Version.open(dir.resolve("v1"), DEF, 3L, Arrays.asList(null, own));
            try {
                other.intern("a");
                other.intern("b");
                assertThat(other.keyOf("a")).isNotEqualTo(own.keyOf("a"));
                write("v2", own, old, new long[] {15L}, "c");
                write("v3", other, old, new long[] {15L}, "c");
                assertThat(symbols("v2", own)).containsExactly("b", "c", null, "a");
                assertThat(symbols("v3", other)).containsExactly("b", "c", null, "a");
            } finally {
                old.unmap();
            }
        }
    }

    private void write(final String folder, final SymbolTable symbols, final Version old, final long[] times,
            final String... values) throws IOException {
        try (final RowBlock rows = new RowBlock("t", DEF.columns(), times.length)) {
            final int[] order = new int[times.length];
            for (int r = 0; r < times.length; r++) {
                rows.setLong(0, r, times[r]);
                rows.setText(1, r, values[r]);
                order[r] = r;
            }
            rows.size = times.length;
            PartitionRewrite.write(dir.resolve(folder), DEF, Arrays.asList(null, symbols), old, rows, order,
                    new int[0]);
        }
    }

    private String[] symbols(final String folder, final SymbolTable symbols) {
        final Version version = Version.open(dir.resolve(folder), DEF, 4L, Arrays.asList(null, symbols));
        try {
            final String[] values = new String[4];
            version.texts(1, 0L, 4, values);
            return values;
        } finally {
            version.unmap();
        }
    }
}
