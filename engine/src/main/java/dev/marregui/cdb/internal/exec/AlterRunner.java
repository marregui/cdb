package dev.marregui.cdb.internal.exec;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.ColumnDef;

/** ALTER TABLE: one transaction through the table's writer; rows written before an added column read it as NULL. */
final class AlterRunner {

    private AlterRunner() {
    }

    /** Adds the columns in order and commits; none added changes nothing. Returns 0, the rows changed. */
    static long addColumns(final Plan.AddColumns add, final Store store) {
        if (add.columns().isEmpty()) {
            return 0;
        }
        try (TableWriter writer = store.writer(add.table(), UpdateRunner.WAIT_MILLIS)) {
            for (final ColumnDef column : add.columns()) {
                writer.addColumn(column);
            }
            UpdateRunner.commitCheckpoint(writer);
        }
        return 0;
    }

    static long setJsonSchema(final Plan.SetJsonSchema set, final Store store) {
        try (final TableWriter writer = store.writer(set.table(), UpdateRunner.WAIT_MILLIS)) {
            final String name = set.column().name();
            final int column = writer.def().columnIndex(name);
            // Direct Executor callers do not necessarily have Cdb.run's planned definition guard.
            if (column < 0 || !set.column().equals(writer.def().columns().get(column))) {
                throw new CdbException("refuse schema change planned against another column definition [table="
                        + set.table() + ", column=" + name + ']', -1);
            }
            writer.setJsonSchema(name, set.schema(), set.pending());
            UpdateRunner.commitCheckpoint(writer);
        }
        return 0;
    }

    /** Sets the TTL and commits, which drops the partitions the new TTL expires. Returns 0, the rows changed. */
    static long setTtl(final Plan.SetTtl set, final Store store) {
        try (TableWriter writer = store.writer(set.table(), UpdateRunner.WAIT_MILLIS)) {
            writer.setTtl(set.ttlMicrosOrMonths());
            UpdateRunner.commitCheckpoint(writer);
        }
        return 0;
    }
}
