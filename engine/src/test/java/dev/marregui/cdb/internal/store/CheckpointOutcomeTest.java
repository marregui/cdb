package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.Wal;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What each caller of a checkpoint makes of its three ends: `_txn` moved and durable, `_txn` not moved, `_txn` moved
/// and its folder's force failed. Every case replaces the table's one partition, so that the folder of the checkpoint
/// before is on the disk for as long as something may still need it: a `_txn` a power cut brings back names it.
///
/// [StoreFiles#recorder] is a static: safe because cdb's tests run no two classes at once in one JVM.
class CheckpointOutcomeTest {

    private static final long TS = micros("2026-11-01T00:00:00Z");
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    private static final String SEED = "1.0|" + (TS + 10L);
    private static final String LATE = "2.0|" + (TS + 5L);

    @AfterEach
    void clearRecorder() {
        StoreFiles.recorder = null;
    }

    /// The applier's checkpoint: the rows stay published on both sides, as the log has them, and a failure refuses the
    /// table's commits from then on.
    @ParameterizedTest
    @EnumSource(End.class)
    void theAppliersCheckpoint(final End end, @TempDir final Path root) throws IOException {
        try (final Store store = open(root); final Logged log = new Logged(Applier.class)) {
            final TableState state = store.states().iterator().next();
            final List<String> before = Folders.in(root.resolve("a"));
            commitLogged(store);
            ApplyLocks.lockApply(state);
            try {
                store.applier().applyAllHeld(state, false);
                fail(root, end);
                store.applier().checkpoint(state);
            } finally {
                state.applyLock.unlock();
            }
            assertThat(rows(store)).containsExactly(LATE, SEED);
            assertState(state, end, 2L);
            assertFolders(root, before, end);
            assertThat(state.poisoned()).isEqualTo(end != End.DURABLE);
            if (end == End.DURABLE) {
                assertThat(log.messages).isEmpty();
            } else {
                assertThat(log.messages).singleElement().asString()
                        .contains("refuse further commits, cannot checkpoint table, log kept", "table=a", "txn=2");
                assertThatThrownBy(() -> commit(store, 3.0, TS + 20L)).isInstanceOf(CdbException.class);
            }
            StoreFiles.recorder = null;
        }
        assertReopened(root, LATE, SEED);
    }

    /// A direct commit: refused and its row dropped while `_txn` is not moved; published once it is, and in doubt when
    /// the folder's force failed.
    @ParameterizedTest
    @EnumSource(End.class)
    void aDirectCommit(final End end, @TempDir final Path root) throws IOException {
        try (final Store store = open(root); final Logged log = new Logged(DefaultWriter.class)) {
            final TableState state = store.states().iterator().next();
            final List<String> before = Folders.in(root.resolve("a"));
            fail(root, end);
            try (final TableWriter writer = store.writer("a", WAIT_MILLIS)) {
                row(writer, 2.0, TS + 5L);
                if (end == End.NOT_MOVED) {
                    assertThatThrownBy(writer::commit).isInstanceOf(CdbException.class)
                            .hasCauseInstanceOf(IOException.class);
                    writer.rollback();
                } else {
                    writer.commit();
                }
                if (end == End.NOT_FORCED) {
                    assertThatThrownBy(() -> writer.ticket().await(0L)).isInstanceOf(CdbException.class);
                    assertThat(log.messages).singleElement().asString()
                            .contains("refuse further commits, a folder force left", "in doubt", "table=a", "txn=2");
                }
            }
            if (end == End.NOT_MOVED) {
                assertThat(rows(store)).containsExactly(SEED);
                assertThat(Folders.in(root.resolve("a"))).containsAll(before);
            } else {
                assertThat(rows(store)).containsExactly(LATE, SEED);
                assertFolders(root, before, end);
            }
            assertState(state, end, 2L);
            assertThat(state.poisoned()).isEqualTo(end != End.DURABLE);
            StoreFiles.recorder = null;
        }
        if (end == End.NOT_MOVED) {
            assertReopened(root, SEED);
        } else {
            assertReopened(root, LATE, SEED);
        }
    }

    /// The store's own checkpoint tells its caller which of the two failures it met, and keeps the log on both.
    @ParameterizedTest
    @EnumSource(End.class)
    void theStoresCheckpoint(final End end, @TempDir final Path root) throws IOException {
        try (final Store store = open(root)) {
            final TableState state = store.states().iterator().next();
            final List<String> before = Folders.in(root.resolve("a"));
            commitLogged(store);
            fail(root, end);
            switch (end) {
                case DURABLE -> store.checkpoint("a");
                case NOT_MOVED -> assertThatThrownBy(() -> store.checkpoint("a")).isInstanceOf(CdbException.class)
                        .hasMessageContaining("cannot checkpoint table").hasCauseInstanceOf(IOException.class);
                case NOT_FORCED -> assertThatThrownBy(() -> store.checkpoint("a")).isInstanceOf(CdbException.class)
                        .hasMessageContaining("cannot force folder after checkpoint, log kept")
                        .hasCauseInstanceOf(IOException.class);
            }
            assertThat(rows(store)).containsExactly(LATE, SEED);
            assertState(state, end, 2L);
            assertFolders(root, before, end);
            assertThat(state.wal.records() == 0L).as("the log emptied").isEqualTo(end == End.DURABLE);
            StoreFiles.recorder = null;
        }
        assertReopened(root, LATE, SEED);
    }

    /// The close's checkpoint: a failure is logged as what it is, and the close ends with the log kept.
    @ParameterizedTest
    @EnumSource(End.class)
    void theClosesCheckpoint(final End end, @TempDir final Path root) throws IOException {
        final List<String> before;
        try (final Logged log = new Logged(Store.class)) {
            final TableState state;
            try (final Store store = open(root)) {
                state = store.states().iterator().next();
                before = Folders.in(root.resolve("a"));
                commitLogged(store);
                fail(root, end);
            }
            StoreFiles.recorder = null;
            switch (end) {
                case DURABLE -> assertThat(log.messages).isEmpty();
                case NOT_MOVED -> assertThat(log.messages).singleElement().asString()
                        .contains("cannot checkpoint table on close, log kept", "table=a", "txn=2");
                case NOT_FORCED -> assertThat(log.messages).singleElement().asString()
                        .contains("cannot force folder after checkpoint, log kept", "table=a", "txn=2");
            }
            assertState(state, end, 2L);
            // a closing store deletes no folder: the next open does
            assertThat(Folders.in(root.resolve("a"))).hasSize(2).containsAll(before);
        }
        assertReopened(root, LATE, SEED);
    }

    /// The checkpoint that ends a replay: a failure leaves the table unavailable with its log, both rows in it, and the
    /// next open replays them.
    @ParameterizedTest
    @EnumSource(End.class)
    void aReplaysCheckpoint(final End end, @TempDir final Path root) throws IOException {
        final List<String> before;
        try (final Store store = open(root)) {
            before = Folders.in(root.resolve("a"));
            commitLogged(store);
            // the log is left with the commit
            fail(root, End.NOT_MOVED);
        }
        fail(root, end);
        try (final Store store = Store.open(root)) {
            if (end == End.DURABLE) {
                assertThat(rows(store)).containsExactly(LATE, SEED);
                assertThat(Folders.in(root.resolve("a"))).hasSize(1).doesNotContainAnyElementsOf(before);
            } else {
                assertThat(store.degradedDefinition("a")).isNotNull();
                assertThatThrownBy(() -> rows(store)).isInstanceOf(CdbException.class)
                        .hasStackTraceContaining("injected force failure");
                assertThat(Folders.in(root.resolve("a"))).containsAll(before);
            }
        }
        StoreFiles.recorder = null;
        assertReopened(root, LATE, SEED);
    }

    /// A checkpoint whose log cannot be cut is done: `_txn` holds the rows, and a reopen skips the records left. The
    /// one that ends a replay fails the table's open instead, which the next one repeats.
    @Test
    void aLogThatCannotBeCut(@TempDir final Path root) throws IOException {
        try (final Store store = open(root); final Logged log = new Logged(Checkpoint.class)) {
            final TableState state = store.states().iterator().next();
            commitLogged(store);
            failLogForce(root);
            store.checkpoint("a");
            assertThat(log.messages).singleElement().asString()
                    .contains("cannot reset log after checkpoint", "table=a", "txn=2");
            assertState(state, End.DURABLE, 2L);
            StoreFiles.recorder = null;
        }
        assertReopened(root, LATE, SEED);
        try (final Store store = Store.open(root)) {
            store.applierPaused = true;
            store.directRows = 100;
            commit(store, 3.0, TS + 20L);
            fail(root, End.NOT_MOVED);
        }
        failLogForce(root);
        try (final Store store = Store.open(root)) {
            assertThat(store.degradedDefinition("a")).isNotNull();
        }
        StoreFiles.recorder = null;
        assertReopened(root, LATE, SEED, "3.0|" + (TS + 20L));
    }

    // a store whose applier does nothing of its own, its table holding one checkpointed row
    private static Store open(final Path root) {
        final Store store = Store.open(root);
        store.applierPaused = true;
        store.directRows = 0;
        store.create(new TableDef("a", List.of(
                new ColumnDef("value", CdbType.DOUBLE),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L), false);
        commit(store, 1.0, TS + 10L);
        return store;
    }

    // a row before the seed's, answered from the log: its apply replaces the partition
    private static void commitLogged(final Store store) {
        store.directRows = 100;
        commit(store, 2.0, TS + 5L);
    }

    private static void commit(final Store store, final double value, final long ts) {
        try (final TableWriter writer = store.writer("a", WAIT_MILLIS)) {
            row(writer, value, ts);
            writer.commit();
        }
    }

    private static void row(final TableWriter writer, final double value, final long ts) {
        writer.newRow(ts);
        writer.putDouble(0, value);
        writer.endRow();
    }

    private static List<String> rows(final Store store) {
        try (final TableReader reader = store.reader("a")) {
            return StoreRows.rows(reader);
        }
    }

    // the folder of the checkpoint before goes with a durable one alone
    private static void assertFolders(final Path root, final List<String> before, final End end) throws IOException {
        if (end == End.DURABLE) {
            assertThat(Folders.in(root.resolve("a"))).hasSize(1).doesNotContainAnyElementsOf(before);
        } else {
            assertThat(Folders.in(root.resolve("a"))).hasSize(2).containsAll(before);
        }
    }

    private static void assertState(final TableState state, final End end, final long txn) {
        assertThat(state.checkpointed().txn()).as("the durable checkpoint").isEqualTo(
                end == End.DURABLE ? txn : txn - 1L);
        assertThat(state.visibleCheckpoint().txn()).as("the checkpoint _txn names").isEqualTo(
                end == End.NOT_MOVED ? txn - 1L : txn);
    }

    private static void assertReopened(final Path root, final String... rows) throws IOException {
        try (final Store store = Store.open(root)) {
            assertThat(rows(store)).containsExactly(rows);
            assertThat(store.states().iterator().next().wal.records()).isZero();
            assertThat(Folders.in(root.resolve("a"))).hasSize(1);
        }
    }

    // fails every force of the table's log
    private static void failLogForce(final Path root) {
        final Path file = root.resolve("a").resolve(Wal.FILE);
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void forcing(final Path forced) throws IOException {
                if (forced.equals(file)) {
                    throw new IOException("injected force failure [file=" + forced + ']');
                }
            }
        };
    }

    // makes the table's next checkpoint end as `end`
    private static void fail(final Path root, final End end) {
        final Path table = root.resolve("a");
        final Path txn = table.resolve(TableFiles.TXN);
        StoreFiles.recorder = new SilentRecorder() {

            // the checkpoint's thread alone writes and reads it
            private boolean moved;

            @Override
            public void folderForcing(final Path folder) throws IOException {
                if (end == End.NOT_FORCED && moved && folder.equals(table)) {
                    throw new IOException("injected force failure [folder=" + folder + ']');
                }
            }

            @Override
            public void forcing(final Path file) throws IOException {
                if (end == End.NOT_MOVED && file.equals(table.resolve(TableFiles.TXN + ".tmp"))) {
                    throw new IOException("injected force failure [file=" + file + ']');
                }
            }

            @Override
            public void moved(final Path from, final Path to) {
                moved |= to.equals(txn);
            }
        };
    }

    /// How a checkpoint ends.
    private enum End {
        DURABLE,
        NOT_MOVED,
        NOT_FORCED
    }
}
