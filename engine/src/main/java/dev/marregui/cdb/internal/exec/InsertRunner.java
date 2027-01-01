package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.Serial;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import dev.marregui.cdb.CommitInDoubtException;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.ForceTicket;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.partition.WriteFrames;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * INSERT: appends every row of the sources through the table's writer, a page at once where no value needs a
 * conversion or a check, and commits once, the files written on the statement's pool, so the rows are deduplicated and
 * expired as an append is; a failure on any row rolls back the whole statement. Columns the INSERT leaves out read as
 * NULL. Within {@link #DURABLE} bound true, an INSERT returns once its rows are durable. With {@code REPLACE WHERE}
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

    /**
     * The number of rows inserted. {@code direct} commits them as a checkpoint whatever their number, as a
     * materialised view's refresh does.
     */
    static long run(
            final Plan.Insert insert,
            final Store store,
            final long nowMicros,
            final QueryContext ctx,
            final boolean direct
    ) {
        return run(insert, store, nowMicros, ctx, direct, TableChange.WAIT_MILLIS, Steps.NONE);
    }

    /**
     * {@link #run(Plan.Insert, Store, long, QueryContext, boolean)}, waiting at most {@code waitMillis} for the table's
     * writer and telling {@code steps} how far it is while it holds it.
     */
    static long run(
            final Plan.Insert insert,
            final Store store,
            final long nowMicros,
            final QueryContext ctx,
            final boolean direct,
            final long waitMillis,
            final Steps steps
    ) {
        final long count;
        final ForceTicket ticket;
        try (final TableWriter writer = store.writer(insert.table(), waitMillis)) {
            steps.taken();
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
                try (final Cursor cursor = Executor.openWhole(source, store, nowMicros, ctx)) {
                    final List<Field> fields = cursor.fields();
                    Page page;
                    while ((page = cursor.next()) != null) {
                        ctx.check();
                        pending.add(page.usedBytes());
                        if (replaced != null) {
                            ReplaceRunner.check(replaced, writer.def(), page, timestamp);
                        }
                        if (!writer.putPage(page, columns)) {
                            putRows(writer, page, columns, timestamp, fields);
                        }
                        inserted += page.size;
                    }
                }
            }
            ctx.check();
            steps.read();
            // a direct one that changes nothing writes no version
            final boolean commits = !direct || removed || inserted > 0;
            if (removed || direct && commits) {
                if (inserted == 0) {
                    // rows go and none come: it frees space, as a DELETE does
                    writer.markDelete();
                }
                TableChange.commitCheckpoint(writer);
            } else if (commits) {
                writer.commit(frames(ctx.pool()));
            }
            steps.stored();
            count = inserted;
            ticket = commits ? writer.ticket() : null;
        }
        // the writer is released first: the wait holds no lease, so the table's other writers go on meanwhile
        if (ticket != null && DURABLE.isBound() && DURABLE.get()) {
            awaitDurable(ticket, insert.table());
        }
        return count;
    }

    // a page the writer takes only row by row: a value is converted, checked or refused, and the refusal names it
    private static void putRows(final TableWriter writer, final Page page, final int[] columns, final int timestamp,
            final List<Field> fields) {
        for (int r = 0; r < page.size; r++) {
            writer.newRow(timestamp < 0 ? Vector.NULL_LONG : page.columns[timestamp].getLong(r));
            for (int i = 0; i < columns.length; i++) {
                if (i != timestamp && !putUtf8(writer, columns[i], page.columns[i], r)) {
                    TableChange.put(writer, columns[i], fields.get(i).type(), page.columns[i], r);
                }
            }
            writer.endRow();
        }
    }

    // the commit's files written by the statement's pool and this thread; a commit under way finishes or fails, so its
    // parts have no cancel. An interrupt of this thread's wait is a failed disk operation, as it is when it closes the
    // file under this thread's own write or force: during the forces the store then refuses the table's further commits
    private static WriteFrames frames(final QueryPool pool) {
        return (count, part) -> {
            final AtomicReference<Throwable> failed = new AtomicReference<>();
            try (final Job<Boolean> job = pool.submit(count, frame -> {
                try {
                    part.write(frame);
                } catch (final IOException e) {
                    failed.accumulateAndGet(e, InsertRunner::first);
                    throw new PartFailure(e);
                } catch (final RuntimeException | Error e) {
                    failed.accumulateAndGet(e, InsertRunner::first);
                    throw e;
                }
                return Boolean.TRUE;
            }, new QueryContext(null, pool))) {
                for (int frame = 0; frame < count; frame++) {
                    job.await(frame);
                }
            } catch (final PartFailure e) {
                throw e.failure;
            } catch (final RuntimeException e) {
                // the job is closed: no part runs, and what one failed with that e hides is in failed
                throw ended(e, failed.get());
            }
        };
    }

    // what ends a commit whose wait for its parts ended with e, part being the first failure of theirs: one of the disk
    // or an Error goes before e, as the store refuses the table's further commits after it
    private static IOException ended(final RuntimeException e, final Throwable part) {
        if (part instanceof final IOException failure) {
            failure.addSuppressed(e);
            return failure;
        }
        if (part instanceof final Error failure) {
            throw failure;
        }
        if (part == e || !Thread.currentThread().isInterrupted()) {
            throw e;
        }
        final InterruptedIOException stopped = new InterruptedIOException(e.getMessage());
        stopped.initCause(e);
        if (part != null) {
            stopped.addSuppressed(part);
        }
        return stopped;
    }

    // which of two failures of parts to keep: the one before, unless only the later one is the disk's or an Error
    private static Throwable first(final Throwable before, final Throwable later) {
        return before == null || before instanceof RuntimeException && !(later instanceof RuntimeException) ? later
                : before;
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

    /** Told of an INSERT's steps on its thread, the table's writer held; what a step throws rolls it back. */
    interface Steps {

        /** Does nothing at any step. */
        Steps NONE = new Steps() {

            @Override
            public void read() {
            }

            @Override
            public void stored() {
            }

            @Override
            public void taken() {
            }
        };

        /** Every row is read, and nothing is committed yet. */
        void read();

        /** The rows are committed; a throw here changes nothing of it. */
        void stored();

        /** The writer is taken, and nothing is read yet. */
        void taken();
    }

    /** Carries a part's {@link IOException} out of the pool, which passes unchecked failures only. */
    private static final class PartFailure extends RuntimeException {

        @Serial
        private static final long serialVersionUID = 1L;

        private final IOException failure;

        PartFailure(final IOException failure) {
            super(failure);
            this.failure = failure;
        }
    }
}
