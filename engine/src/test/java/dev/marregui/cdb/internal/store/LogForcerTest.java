package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A [LogForcer] on its own, beside a store that has none: what it answers of a log it does not know, the forces it
/// makes on its caller's thread, and the interrupts of its callers, which reach no force and are not lost.
class LogForcerTest {

    private static final TableDef M = new TableDef("m", List.of(
            new ColumnDef("value", CdbType.DOUBLE),
            new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L);
    // an interval no test waits out
    private static final long LONG_INTERVAL_MILLIS = 60_000L;

    /// An interval of 0 or less is refused.
    @ParameterizedTest
    @ValueSource(longs = {0L, -1L, Long.MIN_VALUE})
    void anIntervalThatIsNotPositiveIsRefused(final long intervalMillis) {
        assertThatThrownBy(() -> new LogForcer("x", intervalMillis)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("intervalMillis=" + intervalMillis);
    }

    /// A table whose log was never dirty has no force, and may be hurried and forgotten.
    @Test
    void aLogNeverDirtyIsUnknown(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            final TableState state = state(store);
            final LogForcer forcer = new LogForcer("x", LONG_INTERVAL_MILLIS);
            forcer.urgent(state);
            forcer.forget(state);
            assertThat(forcer.status(state)).isEqualTo(new LogForcer.Status(0L, 0L, 0L));
        }
    }

    /// A forcer that never started forces the dirty logs on the thread that stops it, once.
    @Test
    void aForcerNeverStartedForcesAtItsStop(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            final TableState state = state(store);
            final LogForcer forcer = new LogForcer("x", LONG_INTERVAL_MILLIS);
            final AtomicInteger forces = new AtomicInteger();
            forcer.forceLog = _ -> forces.incrementAndGet();
            forcer.dirty(state);
            forcer.dirty(state);
            assertThat(forces).hasValue(0);
            assertThat(forcer.stop()).isTrue();
            assertThat(forces).hasValue(1);
            assertThat(forcer.stop()).isTrue();
            assertThat(forces).hasValue(1);
            assertThat(forcer.status(state).forces()).isEqualTo(1L);
        }
    }

    /// A record dirtied after the stop is forced on its writer's thread: an interrupt of that thread is off during the
    /// force, which it would end by closing the log, and on again after it. A dropped table's log is not forced.
    @Test
    void aForceAfterTheStopSeesNoInterrupt(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            final TableState state = state(store);
            final LogForcer forcer = new LogForcer("x", LONG_INTERVAL_MILLIS);
            final AtomicBoolean interruptedInForce = new AtomicBoolean();
            final AtomicInteger forces = new AtomicInteger();
            forcer.forceLog = _ -> {
                forces.incrementAndGet();
                interruptedInForce.set(Thread.currentThread().isInterrupted());
            };
            forcer.close();
            Thread.currentThread().interrupt();
            forcer.dirty(state);
            assertThat(Thread.interrupted()).isTrue();
            assertThat(interruptedInForce).isFalse();
            assertThat(forces).hasValue(1);
            forcer.dirty(state);
            assertThat(Thread.interrupted()).isFalse();
            assertThat(forces).hasValue(2);
            // a hurry after the stop forces nothing: every record dirtied since was forced by its writer
            forcer.urgent(state);
            assertThat(forces).hasValue(2);
        }
    }

    /// A stop whose caller is interrupted still waits for the last round, and hands the interrupt back.
    @Test
    void aStopKeepsTheInterruptOfItsCaller(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            final TableState state = state(store);
            final LogForcer forcer = new LogForcer("x", LONG_INTERVAL_MILLIS);
            final AtomicInteger forces = new AtomicInteger();
            forcer.forceLog = _ -> forces.incrementAndGet();
            forcer.start();
            forcer.dirty(state);
            Thread.currentThread().interrupt();
            assertThat(forcer.stop()).isTrue();
            assertThat(Thread.interrupted()).isTrue();
            assertThat(forces).hasValue(1);
        }
    }

    /// An interrupt that arrives while the stop waits for the last round does not end the wait, and is handed back.
    @Test
    void anInterruptDuringTheStopIsKept(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            final TableState state = state(store);
            final LogForcer forcer = new LogForcer("x", LONG_INTERVAL_MILLIS);
            final Thread stopper = Thread.currentThread();
            final AtomicInteger forces = new AtomicInteger();
            forcer.forceLog = _ -> {
                assertEventually(() -> stopper.getState() == Thread.State.TIMED_WAITING, "the stop waiting");
                stopper.interrupt();
                assertEventually(() -> !stopper.isInterrupted(), "the interrupt taken");
                forces.incrementAndGet();
            };
            forcer.start();
            forcer.dirty(state);
            assertThat(forcer.stop()).isTrue();
            assertThat(Thread.interrupted()).isTrue();
            assertThat(forces).hasValue(1);
            assertThat(state.poisoned()).isFalse();
        }
    }

    /// A force that fails because its table was dropped meanwhile is nobody's failure: the table is not poisoned. The
    /// same failure of a table still there poisons it.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aForceOfADroppedTableFailsInSilence(final boolean dropped, @TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            final TableState state = state(store);
            final LogForcer forcer = new LogForcer("x", LONG_INTERVAL_MILLIS);
            forcer.forceLog = _ -> {
                if (dropped) {
                    forcer.forget(state);
                }
                throw new IOException("closed");
            };
            forcer.dirty(state);
            assertThat(forcer.stop()).isTrue();
            assertThat(state.poisoned()).isEqualTo(!dropped);
        }
    }

    /// A failed force that cannot even be logged poisons its table all the same, and the other table's log is forced.
    @Test
    void aFailureThatCannotBeLoggedPoisonsItsTable(@TempDir final Path root) {
        final Logger logger = Logger.getLogger(LogForcer.class.getName());
        final Handler full = new Handler() {
            @Override
            public void close() {
            }

            @Override
            public void flush() {
            }

            @Override
            public void publish(final LogRecord record) {
                throw new IllegalStateException("log full");
            }
        };
        try (final Store store = Store.open(root)) {
            final TableState first = state(store);
            store.create(new TableDef("other", M.columns(), 1, PartitionBy.DAY, List.of(), 0L), false);
            final List<TableState> states = new ArrayList<>();
            store.states().forEach(states::add);
            final LogForcer forcer = new LogForcer("x", LONG_INTERVAL_MILLIS);
            final AtomicInteger forced = new AtomicInteger();
            forcer.forceLog = wal -> {
                if (wal == first.wal) {
                    throw new IOException("disk");
                }
                forced.incrementAndGet();
            };
            states.forEach(forcer::dirty);
            logger.addHandler(full);
            try {
                assertThat(forcer.stop()).isTrue();
            } finally {
                logger.removeHandler(full);
            }
            assertThat(forced).hasValue(1);
            assertThat(states).filteredOn(TableState::poisoned).containsExactly(first);
        }
    }

    private static TableState state(final Store store) {
        store.create(M, false);
        return store.states().iterator().next();
    }
}
