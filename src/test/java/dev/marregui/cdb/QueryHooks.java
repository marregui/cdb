package dev.marregui.cdb;

/// Lets a test outside this package run code as each query of a [Cdb] starts, on the querying thread.
public final class QueryHooks {

    private QueryHooks() {
    }

    /// Runs `hook` at the start of each query `cdb` runs. A pgwire session has registered the statement's cancel by
    /// then, so a CancelRequest sent after the hook ran reaches that statement.
    public static void beforeEachQuery(final Cdb cdb, final Runnable hook) {
        cdb.beforeQuery = hook;
    }
}
