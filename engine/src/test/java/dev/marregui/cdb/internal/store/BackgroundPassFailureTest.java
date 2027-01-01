package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// A failure inside the store's checkpointer or its compressor costs that pass alone: the thread goes on, and the work
/// is done by a later pass.
class BackgroundPassFailureTest {

    private static final TableDef T = new TableDef("t", List.of(
            new ColumnDef("n", CdbType.LONG),
            new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L);
    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    // no test holds a writer across another's request: a wait this long is a leak
    private static final long WAIT_MILLIS = 5_000L;

    @TempDir
    private Path root;

    /// No test's recorder reaches the next.
    @AfterEach
    void clear() {
        StoreFiles.recorder = null;
    }

    /// The checkpointer fails as it hands a table back: the commits after it are checkpointed all the same.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theCheckpointerGoesOnAfterAFailure(final boolean error) {
        final AtomicBoolean failed = new AtomicBoolean();
        try (final Store store = Store.open(root)) {
            store.checkpointRecords = 1;
            store.create(T, false);
            store.beforeCheckpointEnded = () -> {
                if (!failed.getAndSet(true)) {
                    fail(error);
                }
            };
            insert(store, 1L, DAY1);
            assertEventually(failed::get, "a failure of the checkpointer");
            insert(store, 2L, DAY1);
            final TableState state = store.states().iterator().next();
            assertEventually(() -> state.checkpointed().txn() == 2L, "the second commit checkpointed");
        }
        assertRows("1|" + DAY1, "2|" + DAY1);
    }

    /// The compressor fails in a partition's new folder: the partition stays plain and readable, and a later pass
    /// compresses it.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void thePartitionIsCompressedAfterAFailure(final boolean error) {
        final AtomicBoolean failed = new AtomicBoolean();
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void created(final Path path) {
                if (Thread.currentThread().getName().startsWith("cdb-compressor-") && !failed.getAndSet(true)) {
                    fail(error);
                }
            }
        };
        try (final Store store = Store.open(root)) {
            store.compressor().quietNanos = 1L;
            store.create(T.withCompressed(true), false);
            insert(store, 1L, DAY1);
            insert(store, 2L, DAY2);
            assertEventually(() -> {
                store.compressor().wake();
                return formats(store).equals(List.of("compressed", "native"));
            }, "the closed partition compressed");
            assertThat(failed).isTrue();
        }
        assertRows("1|" + DAY1, "2|" + DAY2);
    }

    private static void fail(final boolean error) {
        if (error) {
            throw new OutOfMemoryError("pass");
        }
        throw new IllegalStateException("pass");
    }

    private static List<String> formats(final Store store) {
        return store.partitionListing("t").partitions().stream().map(PartitionInfo::format).toList();
    }

    private static void insert(final Store store, final long n, final long ts) {
        try (final TableWriter writer = store.writer("t", WAIT_MILLIS)) {
            writer.newRow(ts);
            writer.putLong(0, n);
            writer.endRow();
            writer.commit();
        }
    }

    private void assertRows(final String... expected) {
        try (final Store store = Store.open(root); final TableReader reader = store.reader("t")) {
            assertThat(rows(reader)).containsExactly(expected);
        }
    }
}
