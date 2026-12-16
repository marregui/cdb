package dev.marregui.cdb.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A direct commit keeps the previous snapshot on failure before replacing `_txn`. After the rename it publishes
/// the new snapshot even if forcing the table folder fails. These tests cover row commits and partition changes.
class StoreTxnFolderForceTest {

    private static final long DAY1 = StoreRows.micros("2026-11-01T00:00:00Z");

    private enum Failure {IO, ERROR, RUNTIME}

    /// A failure before the rename keeps the old snapshot. An I/O failure or error also refuses further writes.
    @ParameterizedTest
    @CsvSource({"false, IO", "true, IO", "false, ERROR", "true, ERROR", "false, RUNTIME", "true, RUNTIME"})
    void failureBeforeReplaceKeepsThePreviousSnapshot(
            final boolean detach,
            final Failure fault,
            @TempDir final Path root
    ) {
        final DiskModel disk = new DiskModel(root);
        StoreFiles.recorder = disk;
        try (final Store store = Store.open(root)) {
            store.directRows = 0;
            store.create(table(), false);
            try (final TableWriter w = store.writer("m", 1_000L)) {
                row(w, DAY1 + 10L, 1.0, "one");
                w.commit();
                if (!detach) {
                    row(w, DAY1 + 20L, 2.0, "two");
                }
                final Runnable change = detach
                        ? () -> w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1})
                        : w::commit;
                final Runnable beforeReplace = store.beforeTxnReplace;
                try {
                    switch (fault) {
                        case IO -> {
                            disk.failForce(root.resolve("m").resolve(TableFiles.TXN + ".tmp")::equals);
                            assertThatThrownBy(change::run).isInstanceOf(CdbException.class)
                                    .hasCauseInstanceOf(IOException.class);
                        }
                        case ERROR -> {
                            final AssertionError failure = new AssertionError("injected error before txn replace");
                            store.beforeTxnReplace = () -> {
                                throw failure;
                            };
                            assertThatThrownBy(change::run).isSameAs(failure);
                        }
                        case RUNTIME -> {
                            final IllegalStateException failure = new IllegalStateException("injected commit failure");
                            store.beforeTxnReplace = () -> {
                                throw failure;
                            };
                            if (detach) {
                                assertThatThrownBy(change::run).isSameAs(failure);
                            } else {
                                assertThatThrownBy(change::run).isInstanceOf(CdbException.class).hasCause(failure);
                            }
                        }
                    }
                } finally {
                    store.beforeTxnReplace = beforeReplace;
                    disk.failForce(_ -> false);
                }
                w.rollback();
                assertAttachedRows(store, 1);
                final boolean poisoned = fault != Failure.RUNTIME;
                assertThat(store.states().iterator().next().poisoned()).isEqualTo(poisoned);
                if (poisoned) {
                    assertThatThrownBy(() -> w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1}))
                            .isInstanceOf(CdbException.class).hasNoCause();
                } else {
                    row(w, DAY1 + 30L, 3.0, "three");
                    w.commit();
                    assertAttachedRows(store, 2);
                }
            }
        } finally {
            StoreFiles.recorder = null;
        }
        try (final Store store = Store.open(root)) {
            assertAttachedRows(store, fault == Failure.RUNTIME ? 2 : 1);
        }
    }

    /// After the rename, a failed folder force still publishes the detach and preserves the held reader's snapshot.
    @Test
    void aDetachIsVisibleWhenTheFolderForceFails(@TempDir final Path root) {
        final Path tableDir = root.resolve("m");
        try (final Store store = Store.open(root)) {
            store.directRows = 0;
            store.create(table(), false);
            try (final TableWriter w = store.writer("m", 1_000L)) {
                row(w, DAY1 + 10L, 1.0, "one");
                w.commit();
                try (final TableReader held = store.reader("m")) {
                    final Runnable beforeReplace = store.beforeTxnReplace;
                    store.beforeTxnReplace = () -> permissions(tableDir, "-wx------");
                    try {
                        assertThatThrownBy(() ->
                                w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1}))
                                .isInstanceOf(CdbException.class).hasNoCause();
                    } finally {
                        store.beforeTxnReplace = beforeReplace;
                        permissions(tableDir, "rwx------");
                    }
                    assertThat(held.rowCount()).isEqualTo(1);
                    assertThat(store.states().iterator().next().poisoned()).isTrue();
                    assertDetachedRow(store);
                }
            }
        }
        try (final Store store = Store.open(root)) {
            assertDetachedRow(store);
        }
    }

    private static void assertAttachedRows(final Store store, final int rows) {
        try (final TableReader r = store.reader("m")) {
            assertThat(r.rowCount()).isEqualTo(rows);
        }
        try (final TableReader r = store.backupReader("m")) {
            assertThat(r.detachedPartitions()).isEmpty();
        }
    }

    private static void assertDetachedRow(final Store store) {
        try (final TableReader r = store.reader("m")) {
            assertThat(r.rowCount()).isZero();
        }
        try (final TableReader r = store.backupReader("m")) {
            assertThat(r.detachedPartitions()).singleElement().satisfies(
                    partition -> assertThat(partition.rowCount()).isEqualTo(1));
        }
    }

    private static TableDef table() {
        return new TableDef("m", List.of(
                new ColumnDef("value", CdbType.DOUBLE),
                new ColumnDef("note", CdbType.VARCHAR),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.DAY, List.of(), 0L);
    }

    private static void row(final TableWriter w, final long ts, final double value, final String note) {
        w.newRow(ts);
        w.putDouble(0, value);
        w.putText(1, note);
        w.endRow();
    }

    private static void permissions(final Path dir, final String perms) {
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString(perms));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> rows(final Path root) {
        try (Store store = Store.open(root); TableReader r = store.reader("m")) {
            return StoreRows.rows(r);
        }
    }

    /// Initial rows committed first, then `late` committed with the folder unreadable: the second commit returns,
    /// and after a reopen every row of both reads back.
    private static List<String> commitWithUnreadableFolder(final Path root, final double[] late) {
        final Path table = root.resolve("m");
        try (Store store = Store.open(root)) {
            store.directRows = 0;
            store.create(table(), false);
            try (TableWriter w = store.writer("m", 1_000L)) {
                row(w, DAY1 + 10L, 1.0, "one");
                row(w, DAY1 + 20L, 2.0, "two");
                w.commit();
                // right before the move: the table folder's force ahead of it still holds, the one after cannot open
                final Runnable beforeReplace = store.beforeTxnReplace;
                store.beforeTxnReplace = () -> permissions(table, "-wx------");
                try {
                    for (final double v : late) {
                        row(w, DAY1 + (long) v, v, "late");
                    }
                    w.commit();
                    assertThatThrownBy(() -> w.ticket().await(0L)).isInstanceOf(CdbException.class);
                    assertThat(store.states().iterator().next().poisoned()).isTrue();
                } finally {
                    store.beforeTxnReplace = beforeReplace;
                    permissions(table, "rwx------");
                }
                try (final TableReader r = store.reader("m")) {
                    assertThat(r.rowCount()).isEqualTo(2L + late.length);
                }
            }
        }
        return rows(root);
    }

    /// A commit that rewrites the partition (a row before the committed ones) keeps every row.
    @Test
    void aRewriteCommitStandsWhenTheFolderForceFails(@TempDir final Path root) {
        final List<String> rows = commitWithUnreadableFolder(root, new double[] {5.0});
        assertThat(rows).hasSize(3).noneMatch(r -> r.startsWith("null|null"));
    }

    /// A commit that appends in place (a row after the committed ones) keeps every row, the appended one once.
    @Test
    void anAppendCommitStandsWhenTheFolderForceFails(@TempDir final Path root) {
        final List<String> rows = commitWithUnreadableFolder(root, new double[] {30.0});
        assertThat(rows).hasSize(3).noneMatch(r -> r.startsWith("null|null"));
    }
}
