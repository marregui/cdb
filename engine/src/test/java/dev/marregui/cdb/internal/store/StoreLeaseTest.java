package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static org.assertj.core.api.Assertions.assertThat;

/// How a wait ends that is neither served nor timed out: a writer's for its table's lease, and a close's for an apply.
class StoreLeaseTest {

    // past every bound of these tests: a wait that runs to its end fails them
    private static final long WAIT_MILLIS = 600_000L;

    /// A writer that waits behind another ends with its statement's cancel, or its thread's interrupt, which is kept;
    /// the lease is free for the next once its holder closes.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWaitingWriterEnds(final boolean cancelled, @TempDir final Path root) {
        try (final Store store = open(root)) {
            final AtomicReference<RuntimeException> failure = new AtomicReference<>();
            final AtomicBoolean interrupted = new AtomicBoolean();
            final CdbCancel cancel = new CdbCancel();
            try (final TableWriter _ = store.writer("a", 0L)) {
                final Thread waiter = start(() -> ScopedValue.where(Store.READ_CANCEL, cancel).run(() -> {
                    try (final TableWriter writer = store.writer("a", WAIT_MILLIS)) {
                        writer.rollback();
                    } catch (final RuntimeException e) {
                        failure.set(e);
                    }
                    interrupted.set(Thread.currentThread().isInterrupted());
                }));
                assertEventually(() -> waiter.getState() == Thread.State.TIMED_WAITING, "the writer waits");
                if (cancelled) {
                    cancel.cancel();
                } else {
                    waiter.interrupt();
                }
                assertEventually(() -> !waiter.isAlive(), "the writer ends");
            }
            assertThat(failure.get()).isInstanceOf(CdbException.class);
            if (cancelled) {
                assertThat(failure.get()).hasMessage(CdbException.queryCancelled().getMessage());
            } else {
                assertThat(failure.get()).hasMessageContaining("cannot open writer, interrupted")
                        .hasCauseInstanceOf(InterruptedException.class);
            }
            assertThat(interrupted.get()).as("the interrupt kept").isEqualTo(!cancelled);
            try (final TableWriter writer = store.writer("a", 0L)) {
                writer.rollback();
            }
        }
    }

    /// A close interrupted while an apply holds the table goes on waiting, closes the store, and keeps the interrupt.
    @Test
    void anInterruptedCloseGoesOn(@TempDir final Path root) {
        final Store store = open(root);
        final TableState state = store.states().iterator().next();
        final AtomicReference<RuntimeException> failure = new AtomicReference<>();
        final AtomicBoolean interrupted = new AtomicBoolean();
        ApplyLocks.lockApply(state);
        final Thread closer;
        try {
            closer = start(() -> {
                try {
                    store.close();
                } catch (final RuntimeException e) {
                    failure.set(e);
                }
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            assertEventually(() -> state.applyLock.hasQueuedThread(closer), "the close waits");
            closer.interrupt();
            // the interrupt is taken, and the wait goes on
            assertEventually(() -> !closer.isInterrupted() && state.applyLock.hasQueuedThread(closer),
                    "the close waits again");
        } finally {
            state.applyLock.unlock();
        }
        assertEventually(() -> !closer.isAlive(), "the close ends");
        assertThat(failure.get()).isNull();
        assertThat(interrupted.get()).as("the interrupt kept").isTrue();
        assertThat(state.closed()).isTrue();
        try (final Store reopened = Store.open(root); final TableReader reader = reopened.reader("a")) {
            assertThat(reader.rowCount()).isZero();
        }
    }

    private static Store open(final Path root) {
        final Store store = Store.open(root);
        store.create(new TableDef("a", List.of(
                new ColumnDef("value", CdbType.DOUBLE),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L), false);
        return store;
    }

    private static Thread start(final Runnable body) {
        return Thread.ofPlatform().daemon().name("lease-test").start(body);
    }
}
