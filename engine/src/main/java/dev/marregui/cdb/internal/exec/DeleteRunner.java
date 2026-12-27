package dev.marregui.cdb.internal.exec;

import java.util.Arrays;

import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;

/**
 * DELETE: rewrites, in one transaction, the partitions holding a row where the condition is TRUE, without those rows;
 * the other partitions keep their files (a table without partitions is rewritten whole). A condition is never
 * NULL, as in QuestDB: where x is NULL, {@code x > 3} is FALSE while {@code x != 3} and {@code NOT (x > 3)} are TRUE,
 * so those two delete the rows where x is NULL. A delete that matches no row commits nothing.
 */
final class DeleteRunner {

    private DeleteRunner() {
    }

    /** The number of rows removed. */
    static long run(final Plan.Delete delete, final Store store, final long nowMicros) {
        // the writer first: no commit can land between the snapshot read and the rewrite
        try (final TableWriter writer = store.writer(delete.table(), UpdateRunner.WAIT_MILLIS)) {
            writer.markDelete();
            final TableReader reader = store.freshReader(delete.table());
            if (delete.where() == null) {
                final long rows;
                try (reader) {
                    rows = reader.rowCount();
                }
                if (rows == 0) {
                    writer.rollback();
                } else {
                    writer.truncate();
                    UpdateRunner.commitCheckpoint(writer);
                }
                return rows;
            }
            final boolean[] reads = new boolean[reader.def().columns().size()];
            Arrays.fill(reads, true);
            return UpdateRunner.rewritePartitions("DELETE", delete.table(), delete.where(), reader, writer, nowMicros,
                    (fields, timestamp) -> (page, hit) -> {
                        for (int r = 0; r < page.size; r++) {
                            if (!hit[r]) {
                                UpdateRunner.append(writer, fields, timestamp, page, r, null, 0);
                            }
                        }
                    }, null, reads);
        }
    }
}
