package dev.marregui.cdb.server;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.internal.server.ingest.CommitQueue;

/** Takes a body's rows until the refused one, and refuses it with the store's reason. */
final class RefusingAppender implements CdbAppender {

    private final CommitQueue.Refusal refusal;
    private int rows;

    RefusingAppender(final CommitQueue.Refusal refusal) {
        this.refusal = refusal;
    }

    @Override
    public void at(final long micros) {
        // the queue wrote the rows
    }

    @Override
    public boolean awaitDurable(final long timeoutMillis) {
        // it writes nothing, so nothing is durable
        return false;
    }

    @Override
    public CdbAppender booleanColumn(final String column, final boolean value) {
        return this;
    }

    @Override
    public void close() {
        // nothing is held
    }

    @Override
    public void discard() {
        // the queue wrote the rows; nothing is held
    }

    @Override
    public CdbAppender doubleArrayColumn(final String column, final double[] value) {
        return this;
    }

    @Override
    public CdbAppender doubleColumn(final String column, final double value) {
        return this;
    }

    @Override
    public void flush() {
        // nothing is written here
    }

    @Override
    public CdbAppender longArrayColumn(final String column, final long[] value) {
        return this;
    }

    @Override
    public CdbAppender longColumn(final String column, final long value) {
        return this;
    }

    @Override
    public CdbAppender stringColumn(final String column, final String value) {
        return this;
    }

    @Override
    public CdbAppender symbol(final String column, final String value) {
        return this;
    }

    @Override
    public CdbAppender table(final String table) {
        if (rows++ == refusal.row()) {
            throw refusal.cause();
        }
        return this;
    }

    @Override
    public CdbAppender timestampColumn(final String column, final long micros) {
        return this;
    }
}
