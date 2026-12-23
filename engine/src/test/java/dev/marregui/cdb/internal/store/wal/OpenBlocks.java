package dev.marregui.cdb.internal.store.wal;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import dev.marregui.cdb.internal.store.schema.TableDef;

/// The row blocks a test made or a scan handed it, closed together after the test: a block left open keeps its epoch's
/// arena, and the leak check of a later test in the same JVM then finds memory held.
final class OpenBlocks implements AutoCloseable {

    private final List<RowBlock> blocks = new ArrayList<>();

    /// Closes every block kept; one the test closed already stays closed.
    @Override
    public void close() {
        blocks.forEach(RowBlock::close);
        blocks.clear();
    }

    /// Keeps `block` and returns it.
    RowBlock keep(final RowBlock block) {
        blocks.add(block);
        return block;
    }

    /// Scans `wal` as [Wal#scan(long, TableDef)] does and keeps the entries' blocks.
    List<Wal.Entry> scan(final Wal wal, final long afterTxn, final TableDef def) throws IOException {
        final List<Wal.Entry> entries = wal.scan(afterTxn, def);
        for (final Wal.Entry entry : entries) {
            if (entry.rows() != null) {
                blocks.add(entry.rows());
            }
        }
        return entries;
    }
}
