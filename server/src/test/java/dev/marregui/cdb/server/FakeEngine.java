package dev.marregui.cdb.server;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbHealth;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.entry.Answer;
import dev.marregui.cdb.internal.entry.Engine;
import dev.marregui.cdb.internal.request.StatementOptions;

/// An engine for a test to give the calls it takes: any other is refused, as a store that cannot answer does, but a
/// table always exists.
abstract class FakeEngine implements Engine {

    @Override
    public Answer run(final String sql, final StatementOptions options) {
        throw new UnsupportedOperationException("refuse statement [sql=" + sql + ']');
    }

    @Override
    public <X extends Throwable> void stream(final String sql, final StatementOptions options, final Pages<X> pages)
            throws X {
        throw new CdbException("cannot stream a query", -1);
    }

    @Override
    public CdbResult describe(final String sql, final StatementOptions options) {
        throw new UnsupportedOperationException("refuse describe [sql=" + sql + ']');
    }

    @Override
    public CdbAppender appender() {
        throw new UnsupportedOperationException("refuse writes");
    }

    @Override
    public boolean exists(final String table) {
        return true;
    }

    @Override
    public CdbHealth health() {
        throw new CdbException("cannot tell the store's health", -1);
    }
}
