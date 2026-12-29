package dev.marregui.cdb.internal.store;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;
import dev.marregui.cdb.internal.store.wal.Wal;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/// A failure at a step nobody expects to fail, memory running out above all, leaves no commit its caller saw fail, no
/// half-made table, and both of the store's threads serving the other tables.
///
/// [Unprintable] stands for memory running out while a failure is being reported: whoever describes it fails again.
/// The class sets [StoreFiles#recorder], a static, and clears it after each test.
class StoreErrorTest {

    private static final TableDef M = table("m");
    private static final TableDef N = table("n");
    private static final long TS = micros("2026-11-01T00:00:00Z");
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // far past what a thread needs to act: only a dead one reaches it
    private static final long EVENTUALLY_NANOS = TimeUnit.SECONDS.toNanos(10L);
    // an interval no test waits out: a force before it is a durable waiter's
    private static final long LONG_INTERVAL_MILLIS = 60_000L;

    @AfterEach
    void clearRecorder() {
        StoreFiles.recorder = null;
    }

    /// The record of a commit that failed before it was queued is cut and its rows' memory freed: the next commit takes
    /// its number, and a reopen finds the answered commits alone.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailureAfterTheRecordLeavesNoCommit(final boolean error, @TempDir final Path root) {
        final long liveBefore = RowBlock.liveBytes();
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            commit(store, M, 1.0, TS);
            store.beforeEnqueue = () -> {
                store.beforeEnqueue = () -> {
                };
                if (error) {
                    throw new OutOfMemoryError("injected");
                }
                throw new IllegalStateException("injected");
            };
            assertThatThrownBy(() -> commit(store, M, 2.0, TS + 1L)).hasMessage("injected");
            commit(store, M, 3.0, TS + 2L);
            assertThat(read(store, M)).hasSize(2);
        }
        assertThat(RowBlock.liveBytes()).isEqualTo(liveBefore);
        try (final Store store = Store.open(root)) {
            assertThat(read(store, M)).hasSize(2).noneMatch(row -> row.startsWith("2.0"));
        }
    }

    /// A commit that fails before the first byte of its record is written refuses itself alone.
    @Test
    void aFailureBeforeTheRecordRefusesThatCommitAlone(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            try (final TableWriter writer = store.writer(M.name(), WAIT_MILLIS)) {
                writer.newRow(TS);
                writer.putDouble(0, 1.0);
                writer.endRow();
                store.beforeWalAppend = ((DefaultWriter) writer).pending()::close;
                assertThatThrownBy(writer::commit).isInstanceOf(IndexOutOfBoundsException.class);
            }
            store.beforeWalAppend = () -> {
            };
            assertThat(state(store, M).poisoned()).isFalse();
            commit(store, M, 2.0, TS + 1L);
            assertThat(read(store, M)).hasSize(1);
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store, M)).hasSize(1);
        }
    }

    /// An Error once the record's bytes are in the file refuses the table's commits, and the record is cut: a reopen
    /// finds the answered commits alone.
    @Test
    void anErrorAfterTheRecordsBytesLeavesNoRecord(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            commit(store, M, 1.0, TS);
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void wrote(final Path file, final long position, final ByteBuffer bytes) {
                    if (file.getFileName().toString().equals(Wal.FILE)) {
                        StoreFiles.recorder = null;
                        throw new OutOfMemoryError("injected");
                    }
                }
            };
            assertThatThrownBy(() -> commit(store, M, 2.0, TS + 1L)).isInstanceOf(OutOfMemoryError.class);
            assertThatThrownBy(() -> commit(store, M, 3.0, TS + 2L)).isInstanceOf(CdbException.class);
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store, M)).hasSize(1);
        }
    }

    /// A create stopped by an Error leaves no folder a later open would take for a table.
    @Test
    void anErrorDuringCreateLeavesNoTable(@TempDir final Path root) {
        final AtomicBoolean failing = new AtomicBoolean(true);
        try (final Store store = Store.open(root)) {
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void folderForcing(final Path folder) {
                    if (folder.equals(root) && failing.getAndSet(false)) {
                        throw new OutOfMemoryError("injected");
                    }
                }
            };
            assertThatThrownBy(() -> store.create(M, false)).isInstanceOf(OutOfMemoryError.class);
            assertThat(Files.exists(root.resolve(M.name()))).isFalse();
            assertThat(store.create(M, false)).isTrue();
        }
    }

    /// A failed force whose failure cannot be described still refuses the table's commits, and the forcer goes on
    /// forcing the other table.
    @Test
    void theForcerOutlivesAFailureItCannotReport(@TempDir final Path root) {
        final AtomicInteger forces = new AtomicInteger();
        try (final Store store = Store.open(root, new CdbOptions(LONG_INTERVAL_MILLIS))) {
            store.create(M, false);
            store.create(N, false);
            final LogForcer forcer = store.forcer();
            forcer.forceLog = _ -> {
                if (forces.getAndIncrement() == 0) {
                    throw new Unprintable();
                }
            };
            commit(store, M, 1.0, TS);
            forcer.urgent(state(store, M));
            assertEventually(() -> state(store, M).poisoned(), "table m refused");
            assertThatThrownBy(() -> commit(store, M, 2.0, TS + 1L)).isInstanceOf(CdbException.class);
            commit(store, N, 1.0, TS);
            forcer.urgent(state(store, N));
            assertEventually(() -> forcer.status(state(store, N)).forces() == 1L, "the force of table n");
        }
    }

    /// An apply whose failure cannot be described does not end the applier: it goes on applying the other table.
    @Test
    void theApplierOutlivesAFailureItCannotReport(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            store.create(N, false);
            final Path broken = root.resolve(M.name());
            final AtomicInteger failures = new AtomicInteger();
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void wrote(final Path file, final long position, final ByteBuffer bytes) {
                    if (file.startsWith(broken) && file.getFileName().toString().endsWith(".d")) {
                        failures.incrementAndGet();
                        throw new Unprintable();
                    }
                }
            };
            commit(store, M, 1.0, TS);
            assertEventually(() -> failures.get() > 0, "the apply of table m");
            commit(store, N, 1.0, TS);
            assertEventually(() -> state(store, N).appliedTxn() == 1L, "the apply of table n");
        }
    }

    /// The close waits its bound once, not once per table whose writer stays open.
    @Test
    void closeWaitsOnceForEveryTable(@TempDir final Path root) {
        final Store store = Store.open(root);
        final long waitMillis = 400L;
        store.closeWaitMillis = waitMillis;
        final int tables = 5;
        final List<TableWriter> writers = new ArrayList<>();
        for (int i = 0; i < tables; i++) {
            store.create(table("t" + i), false);
            writers.add(store.writer("t" + i, WAIT_MILLIS));
        }
        try {
            final long startNanos = System.nanoTime();
            assertThatThrownBy(store::close).isInstanceOf(CdbException.class).hasMessageContaining("root lock kept");
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos))
                    .isBetween(waitMillis, (tables - 1L) * waitMillis);
        } finally {
            // a failed assertion must not leave the writers' row blocks to the tests that run after this one
            writers.forEach(TableWriter::close);
            store.close();
        }
    }

    private static TableDef table(final String name) {
        return new TableDef(name, List.of(new ColumnDef("value", CdbType.DOUBLE),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L);
    }

    private static void commit(final Store store, final TableDef def, final double value, final long ts) {
        try (final TableWriter writer = store.writer(def.name(), WAIT_MILLIS)) {
            writer.newRow(ts);
            writer.putDouble(0, value);
            writer.endRow();
            writer.commit();
        }
    }

    private static List<String> read(final Store store, final TableDef def) {
        try (final TableReader reader = store.reader(def.name())) {
            return rows(reader);
        }
    }

    private static TableState state(final Store store, final TableDef def) {
        for (final TableState state : store.states()) {
            if (state.key.equals(def.name())) {
                return state;
            }
        }
        throw new AssertionError("no table " + def.name());
    }

    private static void assertEventually(final BooleanSupplier condition, final String what) {
        final long deadlineNanos = System.nanoTime() + EVENTUALLY_NANOS;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadlineNanos > 0L) {
                fail("not within its bound: " + what);
            }
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100L));
        }
    }

    // an Error whose description fails, as one does when memory ran out
    private static final class Unprintable extends Error {

        private static final long serialVersionUID = 1L;

        @Override
        public String toString() {
            throw new IllegalStateException("cannot describe the failure");
        }
    }
}
