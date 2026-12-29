package dev.marregui.cdb.internal.exec;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.TableDef;

/**
 * Runs {@code ALTER TABLE DROP COLUMN} and {@code RENAME COLUMN} through the table's writer as one direct transaction:
 * each partition gets a new version whose files are the kept columns' files, shared with the version before under
 * their new names, so no row is written and the cost grows with the partitions, not the rows. A power cut leaves the
 * change done or undone; a reader holding an older snapshot reads on under the old definition. The materialised
 * views that read the table are planned again after it, however it ends.
 */
final class ColumnRunner {

    private ColumnRunner() {
    }

    /**
     * Drops the column; answers 0. A table without it is left untouched: a plan under IF EXISTS, or a column dropped
     * since the plan.
     */
    static long dropColumn(final Plan.DropColumn drop, final Store store) {
        ViewRunner.changeColumns(drop.table(), store, () -> {
            try (final TableWriter writer = store.writer(drop.table(), UpdateRunner.WAIT_MILLIS)) {
                if (writer.def().columnIndex(drop.column()) >= 0) {
                    writer.dropColumn(drop.column());
                    UpdateRunner.commitCheckpoint(writer);
                }
            }
        });
        return 0L;
    }

    /** Renames the column; answers 0. */
    static long renameColumn(final Plan.RenameColumn rename, final Store store) {
        ViewRunner.changeColumns(rename.table(), store, () -> {
            try (final TableWriter writer = store.writer(rename.table(), UpdateRunner.WAIT_MILLIS)) {
                final TableDef def = writer.def();
                final int c = def.columnIndex(rename.from());
                if (c >= 0 && c == def.timestampIndex()) {
                    throw new CdbException("cannot rename the designated timestamp [table=" + def.name()
                            + ", column=" + def.columns().get(c).name() + ']', -1);
                }
                writer.renameColumn(rename.from(), rename.to());
                UpdateRunner.commitCheckpoint(writer);
            }
        });
        return 0L;
    }
}
