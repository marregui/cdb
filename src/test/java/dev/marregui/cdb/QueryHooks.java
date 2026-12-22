package dev.marregui.cdb;

import java.util.function.Consumer;

/// Lets a test outside this package run code as each query of a [Cdb] starts, on the querying thread.
public final class QueryHooks {

    private QueryHooks() {
    }

    /// Runs `hook` at the start of each query `cdb` runs, given the statement's cancel (null when it cannot be
    /// cancelled). A pgwire session has registered that cancel by then, so a CancelRequest sent after the hook ran
    /// reaches that statement.
    public static void beforeEachQuery(final Cdb cdb, final Consumer<CdbCancel> hook) {
        cdb.beforeQuery = hook;
    }
}
