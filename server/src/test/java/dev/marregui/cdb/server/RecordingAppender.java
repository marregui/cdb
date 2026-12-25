package dev.marregui.cdb.server;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;

/// An appender that records each call as text, `table(t)`, `long(n=1)`, `at(5)`, and moves the pending calls to
/// `flushed` on `flush()` and on `close()`, and drops the pending calls on `discard()`. Refuses the row whose `at` is
/// the `refuseAt`-th, counted from 1 (0: none). One thread writes; the lists and the close count are safe to read from
/// another.
public final class RecordingAppender implements CdbAppender {

    public final List<String> flushed = Collections.synchronizedList(new ArrayList<>());
    public final List<String> pending = Collections.synchronizedList(new ArrayList<>());
    public final AtomicInteger closes = new AtomicInteger();
    public final AtomicInteger discards = new AtomicInteger();
    private final int refuseAt;
    private final Runnable onClose;
    private int rows;

    public RecordingAppender() {
        this(0);
    }

    public RecordingAppender(final int refuseAt) {
        this(refuseAt, () -> { });
    }

    /// As above, `onClose` run on every `close()`, after the flush.
    public RecordingAppender(final int refuseAt, final Runnable onClose) {
        this.refuseAt = refuseAt;
        this.onClose = onClose;
    }

    /// How many times `close()` ran.
    public int closes() {
        return closes.get();
    }

    /// How many times `discard()` ran.
    public int discards() {
        return discards.get();
    }

    @Override
    public CdbAppender table(final String table) {
        pending.add("table(" + table + ')');
        return this;
    }

    @Override
    public CdbAppender symbol(final String column, final String value) {
        pending.add("symbol(" + column + '=' + value + ')');
        return this;
    }

    @Override
    public CdbAppender stringColumn(final String column, final String value) {
        pending.add("string(" + column + '=' + value + ')');
        return this;
    }

    @Override
    public CdbAppender longColumn(final String column, final long value) {
        pending.add("long(" + column + '=' + value + ')');
        return this;
    }

    @Override
    public CdbAppender doubleColumn(final String column, final double value) {
        pending.add("double(" + column + '=' + value + ')');
        return this;
    }

    @Override
    public CdbAppender booleanColumn(final String column, final boolean value) {
        pending.add("boolean(" + column + '=' + value + ')');
        return this;
    }

    @Override
    public CdbAppender timestampColumn(final String column, final long micros) {
        pending.add("timestamp(" + column + '=' + micros + ')');
        return this;
    }

    @Override
    public CdbAppender timestampNanosColumn(final String column, final long nanos) {
        pending.add("timestampNanos(" + column + '=' + nanos + ')');
        return this;
    }

    @Override
    public CdbAppender doubleArrayColumn(final String column, final double[] value) {
        pending.add("doubleArray(" + column + '=' + Arrays.toString(value) + ')');
        return this;
    }

    @Override
    public CdbAppender longArrayColumn(final String column, final long[] value) {
        pending.add("longArray(" + column + '=' + Arrays.toString(value) + ')');
        return this;
    }

    @Override
    public void at(final long micros) {
        rows++;
        if (rows == refuseAt) {
            throw new CdbException("refuse row [row=" + rows + ']', -1);
        }
        pending.add("at(" + micros + ')');
    }

    @Override
    public void discard() {
        discards.incrementAndGet();
        pending.clear();
    }

    @Override
    public void flush() {
        flushed.addAll(pending);
        pending.clear();
    }

    @Override
    public boolean awaitDurable(final long timeoutMillis) {
        return true;
    }

    @Override
    public void close() {
        closes.incrementAndGet();
        flush();
        onClose.run();
    }
}
