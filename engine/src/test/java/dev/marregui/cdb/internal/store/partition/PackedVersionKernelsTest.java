package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;

/// [VersionKernelsTest] over the same columns compressed: numbers of a few digits in the first two blocks, which hold
/// codes of one and of two bytes, the second's with NULLs, and in the third those of the plain test, which need every
/// byte.
class PackedVersionKernelsTest extends VersionKernelsTest {

    private static final int WHOLE = 9_000;

    /// The blocks' own bounds serve as the zone map, so a refine builds none; the fixture's columns are packed, but
    /// for the types without a form.
    @Test
    @Tag("refine")
    @Override
    void refineReadsTheZoneMapOfTheBlocksItMeets() throws IOException {
        try (final Fixture f = fixture(WHOLE, 0, false)) {
            final int[] sel = {1, ZoneMap.BLOCK_ROWS * 2 + 5};
            f.version().refineLong(1, 0L, WHOLE, sel, sel.length, Compare.GT, 0L);
            assertThat(f.version().zoneBlocksBuilt(1)).isZero();
            for (int c = 0; c < 6; c++) {
                assertThat(f.version().isPacked(c)).as("column %d", c).isEqualTo(c != 3 && c != 5);
            }
        }
    }

    @Override
    Version open(final Path folder, final TableDef def, final int rows, final List<SymbolTable> symbols)
            throws IOException {
        final Version plain = Version.open(folder, def, rows, symbols);
        final Path packed = folder.resolveSibling(folder.getFileName() + "-packed");
        try {
            PartitionRewrite.createFolder(packed);
            ColumnPacker.compress(packed, def, plain);
        } finally {
            plain.unmap();
        }
        return Version.openPacked(packed, def, rows, symbols, -1, new Mappings());
    }

    @Override
    long longValue(final int row) {
        return switch (row >> ZoneMap.BLOCK_SHIFT) {
            case 0 -> 5L + 3L * random.nextInt(200);
            case 1 -> -1_000L * random.nextInt(60_000);
            default -> super.longValue(row);
        };
    }

    @Override
    double doubleValue(final int row) {
        return switch (row >> ZoneMap.BLOCK_SHIFT) {
            case 0 -> (random.nextInt(200) - 100) / 10.0;
            case 1 -> random.nextInt(50_000) / 100.0;
            default -> super.doubleValue(row);
        };
    }
}
