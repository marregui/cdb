package dev.marregui.cdb.internal.entry;

import java.util.function.Function;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbHealth;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.request.StatementOptions;

/**
 * The engine as the servers use it: one call takes a statement with everything a server asks of it and answers with the
 * rows and the kind of statement that ran. {@link Cdb} offers a program the same engine with fewer choices.
 * Thread-safe.
 */
public interface Engine {

    /** The engine behind {@code cdb}. */
    static Engine of(final Cdb cdb) {
        return Access.opener.apply(cdb);
    }

    /**
     * Runs {@code sql} as {@link Cdb#run(String, long, int, dev.marregui.cdb.CdbCancel)} does. What kind of statement
     * it is, is known before it runs, so nothing fails once a change has committed.
     */
    Answer run(String sql, StatementOptions options);

    /**
     * Runs the query {@code sql} as {@link Cdb#stream} does and hands its pages to {@code pages} as they are found, one
     * without rows when there are none.
     */
    <X extends Throwable> void stream(String sql, StatementOptions options, Pages<X> pages) throws X;

    /** The columns {@code sql} would answer, as {@link Cdb#describe} says; its plan too ends when it is cancelled. */
    CdbResult describe(String sql, StatementOptions options);

    /** A line-protocol appender; the caller closes it. */
    CdbAppender appender();

    /** Whether table {@code table} exists, its name compared without regard to case, as the store compares names. */
    boolean exists(String table);

    /** See {@link Cdb#health}. */
    CdbHealth health();

    /** Takes a query's pages as they are found. */
    @FunctionalInterface
    interface Pages<X extends Throwable> {

        /** Takes the next rows, which are the callee's to keep or drop. */
        void accept(RowPage page) throws X;
    }

    /** How {@link #of} reaches the engine of a {@link Cdb}, which offers no public way to it. */
    final class Access {

        // written by Cdb's static initialiser, which has run on or before any thread that holds a Cdb; read by of
        private static volatile Function<Cdb, Engine> opener;

        private Access() {
        }

        /** For {@link Cdb} alone. */
        public static void openWith(final Function<Cdb, Engine> function) {
            opener = function;
        }
    }
}
