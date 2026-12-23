package dev.marregui.cdb.internal.store.partition;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A VARCHAR column whose end offsets are corrupt at one row. `refineText` refuses the chunk that holds it whichever
/// rows survived the earlier terms: otherwise whether a query fails would depend on the order its terms run in.
class RefineCorruptTextTest {

    private static final int ROWS = 2_048;
    private static final int CHUNK = 1_024;
    private static final int BAD = 100;
    private static final TableDef DEF = new TableDef("t", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("l", CdbType.LONG),
            new ColumnDef("v", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0L);

    @TempDir
    private Path dir;

    /// Survivors all after the corrupt row: the refine still refuses the chunk.
    @Test
    void refineOverSurvivorsAfterTheCorruptRowRefuses() throws IOException {
        assertRefineRefuses(Compare.GT, 500L);
    }

    /// Survivors all before the corrupt row: the refine still refuses the chunk.
    @Test
    void refineOverSurvivorsBeforeTheCorruptRowRefuses() throws IOException {
        assertRefineRefuses(Compare.LT, 50L);
    }

    /// The whole chunk offered, as to the term that runs first: the refine refuses it.
    @Test
    void refineOverTheWholeChunkRefuses() throws IOException {
        final Version version = open();
        try {
            final int[] sel = new int[CHUNK];
            assertThatThrownBy(() -> version.refineText(2, 0L, CHUNK, sel, CHUNK, Compare.EQ, "ok"))
                    .isInstanceOf(CdbException.class);
        } finally {
            version.unmap();
        }
    }

    private void assertRefineRefuses(final Compare op, final long constant) throws IOException {
        final Version version = open();
        try {
            final int[] sel = new int[CHUNK];
            Arrays.setAll(sel, i -> i);
            final int count = version.refineLong(1, 0L, CHUNK, sel, CHUNK, op, constant);
            assertThatThrownBy(() -> version.refineText(2, 0L, CHUNK, sel, count, Compare.EQ, "ok"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("corrupt text offsets");
        } finally {
            version.unmap();
        }
    }

    private Version open() throws IOException {
        final Path folder = dir.resolve("p");
        Files.createDirectories(folder);
        final List<SymbolTable> symbols = new ArrayList<>();
        for (final ColumnDef c : DEF.columns()) {
            symbols.add(SymbolTable.open(folder.resolve(c.name() + ".sym")));
        }
        final ByteBuffer ts = ByteBuffer.allocate(ROWS * 8).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer l = ByteBuffer.allocate(ROWS * 8).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer vi = ByteBuffer.allocate(ROWS * 8).order(ByteOrder.LITTLE_ENDIAN);
        final ByteArrayOutputStream vd = new ByteArrayOutputStream();
        for (int r = 0; r < ROWS; r++) {
            ts.putLong(1_700_000_000_000_000L + r);
            l.putLong(r);
            vd.writeBytes("ok".getBytes(StandardCharsets.UTF_8));
            // row BAD ends before it starts: corrupt
            vi.putLong(r == BAD ? 1L : vd.size());
        }
        Files.write(folder.resolve("ts.d"), ts.array());
        Files.write(folder.resolve("l.d"), l.array());
        Files.write(folder.resolve("v.i"), vi.array());
        Files.write(folder.resolve("v.d"), vd.toByteArray());
        return Version.open(folder, DEF, ROWS, symbols);
    }
}
