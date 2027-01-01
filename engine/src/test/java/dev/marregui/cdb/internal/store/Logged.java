package dev.marregui.cdb.internal.store;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/// The warnings and errors a class logs from here until closed.
final class Logged extends Handler implements AutoCloseable {

    final Queue<String> messages = new ConcurrentLinkedQueue<>();
    private final Logger logger;

    Logged(final Class<?> owner) {
        this.logger = Logger.getLogger(owner.getName());
        logger.addHandler(this);
    }

    @Override
    public void close() {
        logger.removeHandler(this);
    }

    @Override
    public void flush() {
    }

    @Override
    public void publish(final LogRecord record) {
        if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
            messages.add(record.getMessage());
        }
    }
}
