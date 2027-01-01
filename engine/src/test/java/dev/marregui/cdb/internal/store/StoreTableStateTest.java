package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.WalStatus;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the store answers for a table that is missing, failed, dropped, or whose log holds more rows than one batch.
class StoreTableStateTest {

    private static final TableDef M = new TableDef("m", List.of(
            new ColumnDef("value", CdbType.DOUBLE),
            new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L);
    private static final long TS = micros("2026-11-01T00:00:00Z");
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // no timed force falls within a test
    private static final long LONG_INTERVAL_MILLIS = 3_600_000L;

    /// The partitions of a table that does not exist are refused by its name.
    @Test
    void thePartitionsOfAMissingTableAreRefused(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            assertThatThrownBy(() -> store.partitionListing("m")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("table does not exist [table=m");
        }
    }

    /// A table whose log failed is not checkpointed: its `_txn` stays as it was, and the next open has the committed
    /// row from the log.
    @Test
    void aFailedTableIsNotCheckpointed(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            commit(store, 1, 0);
            final Path txn = root.resolve("m").resolve(TableFiles.TXN);
            store.states().iterator().next().poison("injected log failure", new IOException("injected log failure"));
            final byte[] before = Files.exists(txn) ? Files.readAllBytes(txn) : null;
            assertThatThrownBy(() -> store.checkpoint("m")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("refuse checkpoint of failed table [table=m");
            assertThat(Files.exists(txn) ? Files.readAllBytes(txn) : null).as("_txn").isEqualTo(before);
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).containsExactly("0.0|" + TS);
        }
    }

    /// A log of one full batch, and one with a commit past it, is replayed whole: the open has each row once, and the
    /// commits go on.
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void aLogOfAFullBatchIsReplayedWhole(final int past, @TempDir final Path root) {
        final int half = Applier.MAX_BATCH_ROWS / 2;
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            commit(store, half, 0);
            commit(store, half, half);
            if (past > 0) {
                commit(store, past, 2 * half);
            }
            // a failed table is not checkpointed at close: its log stays for the next open
            store.states().iterator().next().poison("injected log failure", new IOException("injected log failure"));
            assertThat(store.walStatus().getFirst().logBytes()).isGreaterThan(2L * half * Long.BYTES);
        }
        try (final Store store = Store.open(root)) {
            assertThat(count(store)).isEqualTo(2L * half + past);
            commit(store, 1, 2 * half + past);
            assertThat(count(store)).isEqualTo(2L * half + past + 1L);
        }
    }

    /// With a log force interval, a dropped table's log is forced no more, and a table made again under its name keeps
    /// its own rows alone.
    @Test
    void aDropInATimedStoreLeavesTheNameFree(@TempDir final Path root) {
        try (final Store store = Store.open(root, new CdbOptions(LONG_INTERVAL_MILLIS))) {
            store.create(M, false);
            commit(store, 1, 0);
            assertThat(store.dropTable("m", WAIT_MILLIS)).isTrue();
            store.create(M, false);
            commit(store, 1, 7);
            assertThat(store.walStatus()).singleElement().extracting(WalStatus::suspended).isEqualTo(false);
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).containsExactly("7.0|" + (TS + 7L));
        }
    }

    // one commit of count rows, the value and the time of each counted from first
    private static void commit(final Store store, final int count, final int first) {
        try (final TableWriter writer = store.writer("m", WAIT_MILLIS)) {
            for (int i = first; i < first + count; i++) {
                writer.newRow(TS + i);
                writer.putDouble(0, i);
                writer.endRow();
            }
            writer.commit();
        }
    }

    private static long count(final Store store) {
        try (final TableReader reader = store.reader("m")) {
            return reader.rowCount();
        }
    }

    private static List<String> read(final Store store) {
        try (final TableReader reader = store.reader("m")) {
            return rows(reader);
        }
    }
}
