package dev.marregui.cdb.internal.exec;

import java.util.List;
import java.util.concurrent.TimeUnit;

import dev.marregui.cdb.CommitInDoubtException;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.ForceTicket;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * INSERT: appends every row of the sources through the table's writer and commits once, so the rows are deduplicated
 * and expired as an append is; a failure on any row rolls back the whole statement. Columns the INSERT leaves out read
 * as NULL. Within {@link #DURABLE} bound true, an INSERT returns once its rows are durable. With {@code REPLACE WHERE}
 * the rows of its ranges leave in that one commit ({@link ReplaceRunner}); the sources read the table with them.
 */
public final class InsertRunner {

    /**
     * Bound true, an INSERT of the scope returns only once the log force covering its commit held, waiting at most
     * {@link #DURABLE_WAIT_MILLIS} after it committed; unbound or false, once it is committed, as before. A wait that
     * runs out, or a force that failed, fails the statement with its rows written.
     */
    public static final ScopedValue<Boolean> DURABLE = ScopedValue.newInstance();

    /**
     * The longest a durable write waits for its force after its commit: 10 s, as long as the store's close waits for a
     * table's writer. A durable waiter asks the store's log forcer to force its log now, so the wait is one force of
     * one file; not measured, a disk that cannot force one file in 10 s is failing.
     */
    public static final long DURABLE_WAIT_MILLIS = 10_000L;

    private InsertRunner() {
    }

    /** The number of rows inserted. */
    static long run(final Plan.Insert insert, final Store store, final long nowMicros, final QueryContext ctx) {
        final long count;
        final ForceTicket ticket;
        try (TableWriter writer = store.writer(insert.table(), UpdateRunner.WAIT_MILLIS)) {
            final int[] columns = insert.columns();
            final int timestamp = timestampField(columns, writer.def().timestampIndex());
            long inserted = 0;
            // the writer keeps every row until the commit: what the pages took stands for what it keeps
            final QueryMemory.Holding pending = QueryMemory.hold();
            final Plan.TimeRanges replaced = insert.replaced();
            // drops first: they would take the pending rows of their partitions with them
            final boolean removed = replaced != null && ReplaceRunner.remove(replaced, store, writer, pending, ctx);
            for (final Plan source : insert.sources()) {
                ctx.check();
                try (Cursor cursor = Executor.open(source, store, nowMicros, ctx)) {
                    final List<Field> fields = cursor.fields();
                    Page page;
                    while ((page = cursor.next()) != null) {
                        ctx.check();
                        pending.add(page.usedBytes());
                        if (replaced != null) {
                            ReplaceRunner.check(replaced, writer.def(), page, timestamp);
                        }
                        for (int r = 0; r < page.size; r++) {
                            writer.newRow(timestamp < 0 ? Vector.NULL_LONG : page.columns[timestamp].getLong(r));
                            for (int i = 0; i < columns.length; i++) {
                                if (i != timestamp && !putUtf8(writer, columns[i], page.columns[i], r)) {
                                    UpdateRunner.put(writer, columns[i], fields.get(i).type(), page.columns[i], r);
                                }
                            }
                            writer.endRow();
                        }
                        inserted += page.size;
                    }
                }
            }
            ctx.check();
            if (removed) {
                if (inserted == 0) {
                    // rows go and none come: it frees space, as a DELETE does
                    writer.markDelete();
                }
                UpdateRunner.commitCheckpoint(writer);
            } else {
                writer.commit();
            }
            count = inserted;
            ticket = writer.ticket();
        }
        // the writer is released first: the wait holds no lease, so the table's other writers go on meanwhile
        if (DURABLE.isBound() && DURABLE.get()) {
            awaitDurable(ticket, insert.table());
        }
        return count;
    }

    // the commit is answered and visible; a wait that runs out or is interrupted leaves its rows written, not durable,
    // and a failed force throws the store's "commit in doubt"
    private static void awaitDurable(final ForceTicket ticket, final String table) {
        try {
            if (!ticket.await(TimeUnit.MILLISECONDS.toNanos(DURABLE_WAIT_MILLIS))) {
                throw new CommitInDoubtException("wrote rows, not yet durable [table=" + table + ", waitMillis="
                        + DURABLE_WAIT_MILLIS + ']', null);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CommitInDoubtException("wrote rows, not yet durable, wait interrupted [table=" + table + ']', e);
        }
    }

    // whether the writer took value row of v as the text bytes v holds
    private static boolean putUtf8(final TableWriter writer, final int column, final Vector v, final int row) {
        if (!v.type.isText()) {
            return false;
        }
        final byte[] utf8 = v.utf8(row);
        return utf8 != null && writer.putUtf8(column, utf8, v.utf8Start(row), v.utf8Length(row));
    }

    /** The position of the designated timestamp {@code timestamp} among {@code columns}; -1 for a table without one. */
    private static int timestampField(final int[] columns, final int timestamp) {
        for (int i = 0; i < columns.length; i++) {
            if (columns[i] == timestamp) {
                return i;
            }
        }
        return -1;
    }
}
