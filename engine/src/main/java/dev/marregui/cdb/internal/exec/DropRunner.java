package dev.marregui.cdb.internal.exec;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.PartitionAction;

/** Executes truncation, partition changes and table drops through the table's writer. */
final class DropRunner {

    private DropRunner() {
    }

    /** The number of rows removed. */
    static long truncate(final Plan.Truncate truncate, final Store store) {
        try (final TableWriter writer = store.writer(truncate.table(), UpdateRunner.WAIT_MILLIS)) {
            final long rows = rowCount(store, truncate.table());
            writer.truncate();
            UpdateRunner.commitCheckpoint(writer);
            return rows;
        }
    }

    /**
     * Returns the number of partitions affected. For DROP PARTITION, counts the decrease in attached partitions
     * while holding the writer lease. For the other actions, uses the writer's membership change count.
     */
    static long dropPartitions(final Plan.DropPartitions drop, final Store store) {
        final long[] from = drop.fromMicros();
        final long[] to = drop.toMicros();
        if (from.length != to.length) {
            throw new CdbException("cannot drop partitions with unpaired range bounds [table=" + drop.table()
                    + ", from=" + from.length + ", to=" + to.length + ']', -1);
        }
        try (final TableWriter writer = store.writer(drop.table(), UpdateRunner.WAIT_MILLIS)) {
            if (drop.action() != PartitionAction.DROP) {
                return writer.changePartitionMembership(drop.action(), from);
            }
            final long before = partitionCount(store, drop.table());
            for (int i = 0; i < from.length; i++) {
                writer.dropPartitions(from[i], to[i]);
            }
            UpdateRunner.commitCheckpoint(writer);
            return before - partitionCount(store, drop.table());
        }
    }

    /** 0, as for every DDL statement; a missing table is refused unless the statement says IF EXISTS. */
    static long dropTable(final Plan.DropTable drop, final Store store) {
        if (!store.dropTable(drop.table(), UpdateRunner.WAIT_MILLIS) && !drop.ifExists()) {
            throw new CdbException("cannot find table [table=" + drop.table() + ']', drop.pos());
        }
        return 0;
    }

    // read fresh, as a lagged reader misses the commits the held writer answered and the applier has not published
    private static long rowCount(final Store store, final String table) {
        try (final TableReader reader = store.freshReader(table)) {
            return reader.rowCount();
        }
    }

    private static long partitionCount(final Store store, final String table) {
        try (final TableReader reader = store.freshReader(table)) {
            return PartitionReader.countPartitions(reader.partitions());
        }
    }
}
