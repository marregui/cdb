package dev.marregui.cdb;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.internal.entry.Answer;
import dev.marregui.cdb.internal.entry.Engine;
import dev.marregui.cdb.internal.entry.StatementKind;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.exec.InsertRunner;
import dev.marregui.cdb.internal.exec.ViewRefresher;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.request.StatementOptions;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * The embedded entry point for cdb, a columnar database partitioned by time. It runs SQL and accepts line-protocol
 * writes through {@link #appender()}. While it is open one thread refreshes its materialised views.
 * Thread-safe: any number of queries at once, one writer per table.
 */
public final class Cdb implements AutoCloseable {

    // the plans of one statement a column change overtakes each time before it fails: not measured, a column change
    // holds its table's writer for a whole rewrite, so a second plan almost always runs
    private static final int PLAN_ATTEMPTS = 8;
    // the pages a streamed query's threads may read ahead of its receiver, together: some 25 pages of a table of ten
    // numbers, so its threads are busy while the receiver keeps up, and little for one that does not
    private static final long STREAM_AHEAD_BYTES = 2L << 20;

    static {
        Engine.Access.openWith(cdb -> cdb.engine);
    }

    private final Engine engine = new ServerEngine();
    private final ViewRefresher refresher;
    private final Store store;
    // written by a test before it queries, read by the querying threads; given the statement's cancel, null when the
    // statement cannot be cancelled
    @TestOnly
    volatile Consumer<CdbCancel> beforeQuery = _ -> {
    };

    private Cdb(final Store store, final ViewRefresher refresher) {
        this.store = store;
        this.refresher = refresher;
    }

    /** The database under {@code root}, created when the folder is missing. */
    public static Cdb open(final Path root) {
        return open(root, CdbOptions.DEFAULT);
    }

    /**
     * The database under {@code root}, created when the folder is missing, its commits made durable as {@code options}
     * says.
     */
    public static Cdb open(final Path root, final CdbOptions options) {
        final Store store = Store.open(root, options);
        try {
            store.logOpened();
            final ViewRefresher refresher = new ViewRefresher(store, String.valueOf(root.getFileName()));
            refresher.start();
            return new Cdb(store, refresher);
        } catch (final Throwable t) {
            try {
                store.close();
            } catch (final Throwable t2) {
                t.addSuppressed(t2);
            }
            throw t;
        }
    }

    /** Runs {@code sql}, every row of a query. */
    public CdbResult run(final String sql) {
        return run(sql, 0);
    }

    /** Runs {@code sql}; a query keeps at most {@code maxRows} rows (no bound when not positive). */
    public CdbResult run(final String sql, final int maxRows) {
        return run(sql, 0L, maxRows, null);
    }

    /**
     * Runs {@code sql} as {@link #run(String, int)} does, skipping a query's first {@code offset} rows.
     * Cancellation is checked while the files a query reads are found, during query execution, before changes begin,
     * while waiting for a writer lease, during an INSERT's source scan through the check immediately before commit, and
     * inside a LIKE over long texts, an UPDATE's or a DELETE's too, whose table then stays as it was.
     * A change that has begun committing reports its normal outcome, including any durability error. A written change
     * whose durability wait fails reports {@link CommitInDoubtException}. {@code cancel} may be null.
     */
    public CdbResult run(final String sql, final long offset, final int maxRows, final CdbCancel cancel) {
        return run(Parser.parse(sql), offset, maxRows, cancel);
    }

    private CdbResult run(
            final Ast.Statement statement,
            final long offset,
            final int maxRows,
            final CdbCancel cancel
    ) {
        return planned(statement, cancel, (planned, now) -> {
            if (planned.plan() instanceof Plan.Change change) {
                return CdbResult.updated(Executor.execute(change, store, now, context(cancel)));
            }
            return CdbResult.drain(Executor.open(planned.plan(), store, now, context(cancel)), offset, maxRows, cancel)
                    .withTimestampIndex(planned.timestamp());
        });
    }

    /**
     * Runs the query {@code sql} as {@link #run(String, long, int, CdbCancel)} does and hands its rows to
     * {@code batches} as they are found, holding none of them: at most a page of rows a call, in order, on this
     * thread. A query with no rows hands over one batch without rows, so {@code batches} always learns the columns.
     * While {@code batches} works the query's threads read at most 2 MiB of pages ahead, then stand still; the query
     * ends with what {@code batches} throws. What the query keeps to find its rows, as a sort keeps them all or a WITH
     * query read twice some of its own, is held until it ends. A statement that changes the store is refused and not
     * run. A failure after the first batch leaves {@code batches} with part of the rows.
     */
    public <X extends Throwable> void stream(
            final String sql,
            final long offset,
            final int maxRows,
            final CdbCancel cancel,
            final CdbResult.Batches<X> batches
    ) throws X {
        this.<X>streamPages(sql, offset, maxRows, cancel, page -> batches.accept(CdbResult.of(page)));
    }

    private <X extends Throwable> void streamPages(
            final String sql,
            final long offset,
            final int maxRows,
            final CdbCancel cancel,
            final Engine.Pages<X> pages
    ) throws X {
        this.<Void, X>planned(Parser.parse(sql), cancel, (planned, now) -> {
            if (planned.plan() instanceof Plan.Change) {
                throw new CdbException("refuse to stream a statement that changes the store", -1);
            }
            QueryMemory.current().limitAhead(STREAM_AHEAD_BYTES);
            CdbResult.stream(Executor.open(planned.plan(), store, now, context(cancel)), offset, maxRows, cancel,
                    planned.timestamp(), pages);
            return null;
        });
    }

    // the context a statement runs in, its account of memory told of cancel
    private static QueryContext context(final CdbCancel cancel) {
        QueryMemory.current().cancelledBy(cancel);
        return new QueryContext(cancel, QueryPool.shared());
    }

    // plans statement and runs it as planned, in a memory account of its own; run is called again, with a new plan,
    // when a column change or a view's drop refuses the first
    private <R, X extends Throwable> R planned(
            final Ast.Statement statement,
            final CdbCancel cancel,
            final PlannedRun<R, X> run
    ) throws X {
        beforeQuery.accept(cancel);
        final long now = nowMicros();
        for (int attempt = 1; ; attempt++) {
            // the definitions it planned under are checked as its readers and writers are taken: a column change
            // committed in between refuses them, and the statement is planned again
            final Store.PlannedDefs defs = store.plannedDefs();
            final Planner.Planned planned = ScopedValue.where(Store.READ_CANCEL, cancel)
                    .call(() -> Planner.planned(statement, defs, now));
            try {
                return ScopedValue.where(Store.PLANNED_UNDER, defs)
                        .where(Store.READ_CANCEL, cancel)
                        .<R, X>call(() -> QueryMemory.<R, X>scoped(() -> run.run(planned, now)));
            } catch (final Store.DefinitionChanged e) {
                if (attempt == PLAN_ATTEMPTS) {
                    throw new CdbException("cannot run a statement while table definitions keep changing [attempts="
                            + attempt + ']', e);
                }
            }
        }
    }

    /**
     * Runs {@code sql} as {@link #run(String, int)} does, its reads lagging the answered commits by at most
     * {@code maxLagMillis} milliseconds; negative is refused.
     */
    public CdbResult run(final String sql, final int maxRows, final long maxLagMillis) {
        return run(sql, maxRows, maxLagMillis, null);
    }

    /**
     * Runs {@code sql} as {@link #run(String, int, long)} does, with the cancellation checks of
     * {@link #run(String, long, int, CdbCancel)}.
     */
    public CdbResult run(final String sql, final int maxRows, final long maxLagMillis, final CdbCancel cancel) {
        if (maxLagMillis < 0L) {
            throw new CdbException("refuse negative read lag [millis=" + maxLagMillis + ']', -1);
        }
        return ScopedValue.where(Store.READ_MAX_LAG_MILLIS, maxLagMillis).call(() -> run(sql, 0L, maxRows, cancel));
    }

    /**
     * Sets the most a read may lag the answered commits when its caller names none; 0 by default, negative is
     * refused.
     */
    public void readMaxLagMillis(final long millis) {
        store.readMaxLagMillis(millis);
    }

    /**
     * The columns {@code sql} would answer, with no rows. A statement that changes the store has its syntax checked
     * and describes as no columns. Describe never runs the statement.
     */
    public CdbResult describe(final String sql) {
        return CdbResult.described(Planner.describe(Parser.parse(sql), store.plannedDefs(), nowMicros()));
    }

    /**
     * The plan of {@code sql} as text, with the executor's choices ({@link Executor#explain}): the rows
     * {@code EXPLAIN sql} answers, one per line. {@code sql} may itself be an {@code EXPLAIN}; a change is planned and
     * not run.
     */
    public String explain(final String sql) {
        final Ast.Statement statement = Parser.parse(sql);
        final Ast.Statement explained = statement instanceof Ast.Explain ? statement : new Ast.Explain(statement, 0);
        return planned(explained, null, (planned, now) -> Executor.explain(
                ((Plan.Explain) planned.plan()).plan(), store, now));
    }

    /** A line-protocol appender; the caller closes it. */
    public CdbAppender appender() {
        return store.appender();
    }

    /** The tables' names, sorted. */
    public List<String> tables() {
        return store.tables();
    }

    /**
     * The state a monitor reads: suspended tables, the logs' backlog, the disk; cheap enough to ask every few seconds.
     */
    public CdbHealth health() {
        return store.health();
    }

    /** Stops the refresh that runs, and closes the store; idempotent. */
    @Override
    public void close() {
        final long startNanos = System.nanoTime();
        try {
            refresher.close();
        } finally {
            store.close(System.nanoTime() - startNanos);
        }
    }

    private static long nowMicros() {
        final Instant now = Instant.now();
        return now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000;
    }

    // binds what the engine's packages read of options for the statement op runs on this thread
    private static <R, X extends Throwable> R bound(
            final StatementOptions options,
            final ScopedValue.CallableOp<R, X> op
    ) throws X {
        ScopedValue.Carrier scope = ScopedValue.where(InsertRunner.DURABLE, options.durable())
                .where(Store.READ_CANCEL, options.cancel());
        if (options.maxLagMillis() != null) {
            scope = scope.where(Store.READ_MAX_LAG_MILLIS, options.maxLagMillis());
        }
        if (options.texts() != null) {
            scope = scope.where(Parser.WIRE_TEXTS, options.texts());
        }
        if (options.parameterNullTypes() != null) {
            scope = scope.where(Parser.PARAMETER_NULL_TYPES, options.parameterNullTypes());
        }
        if (options.parameterEnds() != null) {
            scope = scope.where(Parser.DESCRIBE_PARAMETER_END, options.parameterEnds());
        }
        return scope.call(op);
    }

    /** This database as a server uses it. */
    private final class ServerEngine implements Engine {

        @Override
        public Answer run(final String sql, final StatementOptions options) {
            return bound(options, () -> {
                final Ast.Statement statement = Parser.parse(sql);
                final StatementKind kind = StatementKind.of(statement);
                return new Answer(Cdb.this.run(statement, options.offset(), options.maxRows(), options.cancel()),
                        kind);
            });
        }

        @Override
        public <X extends Throwable> void stream(
                final String sql,
                final StatementOptions options,
                final Pages<X> pages
        ) throws X {
            Cdb.<Void, X>bound(options, () -> {
                streamPages(sql, options.offset(), options.maxRows(), options.cancel(), pages);
                return null;
            });
        }

        @Override
        public CdbResult describe(final String sql, final StatementOptions options) {
            return bound(options, () -> Cdb.this.describe(sql));
        }

        @Override
        public CdbAppender appender() {
            return Cdb.this.appender();
        }

        @Override
        public boolean exists(final String table) {
            for (final String name : tables()) {
                if (name.equalsIgnoreCase(table)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public CdbHealth health() {
            return Cdb.this.health();
        }
    }

    /** Runs a planned statement, {@code nowMicros} the time it was planned at. */
    @FunctionalInterface
    private interface PlannedRun<R, X extends Throwable> {

        R run(Planner.Planned planned, long nowMicros) throws X;
    }
}
