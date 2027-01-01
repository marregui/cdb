package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.Wal;
import dev.marregui.cdb.internal.store.wal.WalStatus;

import static dev.marregui.cdb.internal.store.Eventually.await;
import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A folder the store can no longer delete, or still deletes, costs no row and no table: what fails is told in the log
/// or beside the refusal, the store goes on, and the next open removes what was left.
///
/// The cases set [StoreFiles#recorder], a static: safe because cdb's tests run no two classes at once in one JVM.
class StoreCleanupFailureTest {

    private static final TableDef M = new TableDef("m", List.of(
            new ColumnDef("value", CdbType.DOUBLE),
            new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L);
    private static final long TS = micros("2026-11-01T00:00:00Z");
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    private final Logged log = new Logged(Store.class);

    @AfterEach
    void letGo() {
        StoreFiles.recorder = null;
        log.close();
    }

    /// A version of a partition that its last reader cannot delete stays on disk, said in the log, and the reads go on.
    /// The next open deletes it and has every row.
    @Test
    void aPartitionVersionThatCannotBeDeletedGoesAtTheNextOpen(@TempDir final Path root) throws IOException {
        final Path dir = root.resolve("m");
        try (final Store store = Store.open(root)) {
            try (final TableReader old = olderVersion(store)) {
                assertThat(rows(old)).containsExactly("1.0|" + (TS + 1L));
                failDeletes(dir);
            }
            assertThat(log.messages).filteredOn(m -> m.contains("cannot delete partition version")).singleElement()
                    .asString().contains("dir=" + dir, "cause=");
            assertThat(read(store)).containsExactly("2.0|" + TS, "1.0|" + (TS + 1L));
            StoreFiles.recorder = null;
            assertThat(Folders.in(dir)).hasSize(2);
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).containsExactly("2.0|" + TS, "1.0|" + (TS + 1L));
            assertThat(Folders.in(dir)).hasSize(1);
        }
    }

    /// The folder of a dropped table that cannot be deleted does not fail the drop, which holds: the log says the next
    /// open deletes it. A table of the same name made meanwhile gets a folder of its own and is the one the open finds.
    @Test
    void aDroppedTableThatCannotBeDeletedGoesAtTheNextOpen(@TempDir final Path root) throws IOException {
        final Path dir = root.resolve("m");
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            commit(store, 1.0, TS);
            failDeletes(dir);
            assertThat(store.dropTable("m", WAIT_MILLIS)).isTrue();
            assertThat(log.messages)
                    .filteredOn(m -> m.contains("cannot delete dropped table, the next open deletes it"))
                    .singleElement().asString().contains("table=m", "dir=" + dir, "cause=");
            assertThat(store.tables()).isEmpty();
            StoreFiles.recorder = null;
            store.create(M, false);
            commit(store, 2.0, TS);
            assertThat(Folders.in(root)).hasSize(2);
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).containsExactly("2.0|" + TS);
            assertThat(Folders.in(root)).hasSize(1).doesNotContain("m");
        }
    }

    /// A table dropped while the last reader of an old version deletes its folder: the drop holds at once, and the
    /// table's folder goes when that deletion ends, not under it.
    @Test
    void aDroppedTableGoesOnceTheLastPartitionDeletionEnds(@TempDir final Path root) throws Exception {
        final Path dir = root.resolve("m");
        try (final Store store = Store.open(root)) {
            final HeldDelete held = new HeldDelete(store, dir);
            try {
                assertThat(store.dropTable("m", WAIT_MILLIS)).isTrue();
                assertThat(store.tables()).isEmpty();
                assertThat(dir.resolve(TableFiles.DROPPED)).exists();
            } finally {
                held.release();
            }
            assertThat(dir).doesNotExist();
            assertThat(log.messages).noneMatch(m -> m.contains("cannot delete"));
        }
    }

    /// A close interrupted while a reader's deletion goes on says so, keeps the interrupt and the root's lock. A later
    /// close, the deletion over, lets the root go, and its rows are all there.
    @Test
    void aCloseInterruptedBehindADeletionKeepsTheRoot(@TempDir final Path root) throws Exception {
        try (final Store store = Store.open(root)) {
            final HeldDelete held = new HeldDelete(store, root.resolve("m"));
            try {
                Thread.currentThread().interrupt();
                assertThatThrownBy(store::close).isInstanceOf(CdbException.class)
                        .hasMessageContaining("interrupted waiting for retired folder deletion, root lock kept");
                assertThat(Thread.interrupted()).isTrue();
                assertThatThrownBy(() -> Store.open(root)).isInstanceOf(CdbException.class);
            } finally {
                // cleared for the waits below when the close did not get as far
                Thread.interrupted();
                held.release();
            }
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).containsExactly("2.0|" + TS, "1.0|" + (TS + 1L));
        }
    }

    /// A create refused because the root's force fails, its folder then not removed for good, as the force fails
    /// again, the folder takes no delete, or its walk throws: the refusal carries that failure. While it lasts
    /// another create of the table is refused too; after it the create removes the folder first, so the next open
    /// finds one table of that name, not two, which it would refuse.
    @ParameterizedTest
    @ValueSource(strings = {"force", "delete", "walk"})
    void aRefusedCreateWhoseFolderStaysIsMadeAgain(final String fails, @TempDir final Path root)
            throws IOException {
        final Path dir = root.resolve("m");
        try (final Store store = Store.open(root)) {
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void deleting(final Path path) {
                    if (fails.equals("walk")) {
                        throw new IllegalStateException("injected delete failure [path=" + path + ']');
                    }
                }

                @Override
                public void folderForcing(final Path folder) throws IOException {
                    if (folder.equals(root)) {
                        if (fails.equals("delete")) {
                            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"));
                        }
                        throw new IOException("injected force failure [folder=" + folder + ']');
                    }
                }
            };
            assertThatThrownBy(() -> store.create(M, false)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("cannot create table [table=m")
                    .satisfies(e -> assertThat(e.getSuppressed()).hasSize(1));
            assertThatThrownBy(() -> store.create(M, false)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("cannot remove folder of an earlier refused create [table=m");
            assertThat(store.tables()).isEmpty();
            StoreFiles.recorder = null;
            if (fails.equals("delete")) {
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
            }
            store.create(M, false);
            commit(store, 1.0, TS);
            assertThat(Folders.in(root)).containsExactly("m");
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).containsExactly("1.0|" + TS);
        }
    }

    /// A create refused while the dropped table of its name is still read leaves a folder of the next name, `m~1`.
    /// A table that is called `m~1` gets another one, so the create that removes the folder at last takes none of its
    /// rows, which a reopen shows too.
    @Test
    void theFolderOfARefusedCreateGoesToNoOtherTable(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            commit(store, 1.0, TS);
            try (final TableReader pinned = store.reader("m")) {
                assertThat(store.dropTable("m", WAIT_MILLIS)).isTrue();
                StoreFiles.recorder = new SilentRecorder() {
                    @Override
                    public void folderForcing(final Path folder) throws IOException {
                        if (folder.equals(root)) {
                            throw new IOException("injected force failure [folder=" + folder + ']');
                        }
                    }
                };
                assertThatThrownBy(() -> store.create(M, false)).isInstanceOf(CdbException.class)
                        .hasMessageContaining("dir=" + root.resolve("m~1"));
                StoreFiles.recorder = null;
                store.create(new TableDef("m~1", M.columns(), 1, PartitionBy.DAY, List.of(), 0L), false);
                commit(store, "m~1", 2.0, TS);
                store.create(M, false);
                commit(store, 3.0, TS);
                assertThat(rows(pinned)).containsExactly("1.0|" + TS);
            }
            assertThat(read(store, "m~1")).containsExactly("2.0|" + TS);
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store, "m~1")).containsExactly("2.0|" + TS);
            assertThat(read(store)).containsExactly("3.0|" + TS);
        }
    }

    /// A table whose `_txn` cannot be read and whose log is gone opens degraded: its log status says so, its size
    /// unknown, and a read is refused. With `_txn` back, the next open has its checkpointed rows.
    @Test
    void aDegradedTableWithoutItsLogIsToldOfUnknownSize(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            commit(store, 1.0, TS);
        }
        final Path txn = root.resolve("m").resolve(TableFiles.TXN);
        final byte[] good = Files.readAllBytes(txn);
        Files.writeString(txn, "no transaction");
        Files.delete(root.resolve("m").resolve(Wal.FILE));
        try (final Store store = Store.open(root)) {
            final WalStatus status = store.walStatus().getFirst();
            assertThat(status.suspended()).isTrue();
            assertThat(status.logBytes()).isEqualTo(Long.MIN_VALUE);
            assertThat(status.lastError()).isNotBlank();
            assertThatThrownBy(() -> store.reader("m")).isInstanceOf(CdbException.class);
        }
        Files.write(txn, good);
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).containsExactly("1.0|" + TS);
        }
    }

    // a reader of the first commit's version of the day, which a second commit has since written anew
    private static TableReader olderVersion(final Store store) {
        store.create(M, false);
        commit(store, 1.0, TS + 1L);
        final TableReader old = store.reader("m");
        commit(store, 2.0, TS);
        read(store);
        return old;
    }

    private static void failDeletes(final Path dir) {
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void deleting(final Path path) {
                if (path.startsWith(dir)) {
                    throw new IllegalStateException("injected delete failure [path=" + path + ']');
                }
            }
        };
    }

    private static void commit(final Store store, final double value, final long ts) {
        commit(store, "m", value, ts);
    }

    private static void commit(final Store store, final String table, final double value, final long ts) {
        try (final TableWriter writer = store.writer(table, WAIT_MILLIS)) {
            writer.newRow(ts);
            writer.putDouble(0, value);
            writer.endRow();
            writer.commit();
        }
    }

    private static List<String> read(final Store store) {
        return read(store, "m");
    }

    private static List<String> read(final Store store, final String table) {
        try (final TableReader reader = store.reader(table)) {
            return rows(reader);
        }
    }

    // the last reader of an old version closed on its own thread, which stands before the first delete of its folder
    private static final class HeldDelete {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private final Thread closing;

        private HeldDelete(final Store store, final Path dir) throws InterruptedException {
            final TableReader old = olderVersion(store);
            closing = Thread.ofPlatform().name("test-reader-close").unstarted(old::close);
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void deleting(final Path path) {
                    if (Thread.currentThread() != closing || !path.startsWith(dir)) {
                        return;
                    }
                    entered.countDown();
                    await(released, "the test lets the delete go");
                }
            };
            closing.start();
            await(entered, "a delete held");
        }

        private void release() throws InterruptedException {
            released.countDown();
            closing.join(TimeUnit.NANOSECONDS.toMillis(Eventually.EVENTUALLY_NANOS));
            assertThat(closing.isAlive()).as("the reader's close still runs").isFalse();
        }
    }
}
