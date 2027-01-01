package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.Wal;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static dev.marregui.cdb.internal.store.Eventually.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A measure of the root that fails changes nothing: the budget starts and keeps its last measure, its walker goes on
/// to the next one, and a stop waits for the walker without losing its caller's interrupt.
class StorageBudgetFailureTest {

    private static final long WAIT_SECONDS = 30L;
    private static final long LIMIT_BYTES = 1_000L;
    private static final TableDef T = new TableDef("t", List.of(new ColumnDef("v", CdbType.LONG),
            new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L);

    @TempDir
    Path root;

    /// The first measure fails as the budget starts, the next two in the walker, one with an Error; the fourth counts
    /// the file of the root, and a commit that passed the limit only by its bytes is refused from there on.
    @Test
    void theWalkerOutlivesMeasuresThatFail() throws IOException {
        Files.write(root.resolve("file"), new byte[900]);
        final AtomicInteger measures = new AtomicInteger();
        final Iterable<TableState> states = () -> {
            switch (measures.incrementAndGet()) {
                case 1, 2 -> throw new CdbException("refuse this measure", -1);
                case 3 -> throw new StackOverflowError("this measure");
                default -> {
                    return List.<TableState>of().iterator();
                }
            }
        };
        final StorageBudget budget = new StorageBudget(root, LIMIT_BYTES, states, List.of(), "failing");
        budget.start();
        try {
            assertThat(measures).hasValue(1);
            // nothing is measured yet: the root counts as empty
            budget.admit("t", 0L, 500L, () -> 0L);
            budget.applyQueued(500L);
            assertEventually(() -> {
                // each refusal has the root measured again
                assertThatThrownBy(() -> budget.admit("t", 0L, 2L * LIMIT_BYTES, () -> 0L))
                        .isInstanceOf(CdbException.class);
                return measures.get() >= 4;
            }, "the measure after the failures");
            assertThat(budget.usage().totalBytes()).isEqualTo(900L);
            assertThatThrownBy(() -> budget.admit("t", 0L, 500L, () -> 0L)).isInstanceOf(CdbException.class);
        } finally {
            budget.stop();
        }
    }

    /// A stop whose caller is interrupted returns while the walker is still held, the interrupt kept; a second stop is
    /// quiet, and a measure after it is refused.
    @Test
    void aStopKeepsTheInterruptOfItsCaller() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger measures = new AtomicInteger();
        final Iterable<TableState> states = () -> {
            if (measures.incrementAndGet() == 2) {
                entered.countDown();
                await(release, "the test lets the measure go");
            }
            return List.<TableState>of().iterator();
        };
        final StorageBudget budget = new StorageBudget(root, LIMIT_BYTES, states, List.of(), "held");
        budget.start();
        try {
            assertThatThrownBy(() -> budget.admit("t", 0L, 2L * LIMIT_BYTES, () -> 0L))
                    .isInstanceOf(CdbException.class);
            await(entered, "the second measure");
            Thread.currentThread().interrupt();
            budget.stop();
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            release.countDown();
            budget.stop();
        }
        Files.write(root.resolve("file"), new byte[1]);
        assertThatThrownBy(budget::usage).isInstanceOf(CdbException.class);
    }

    /// A budget without a limit has no walker: its start and its stop do nothing, and it still measures.
    @Test
    void aBudgetWithoutALimitStillMeasures() throws IOException {
        Files.write(root.resolve("file"), new byte[7]);
        final StorageBudget budget = new StorageBudget(root, 0L, List.of(), List.of(), "free");
        budget.start();
        assertThat(budget.usage().totalBytes()).isEqualTo(7L);
        assertThat(budget.limitBytes()).isZero();
        budget.stop();
    }

    /// A root that cannot be listed, and a table folder that cannot, fail the measure, and the error names the folder.
    @Test
    void aFolderThatCannotBeListedFailsTheMeasure() throws IOException {
        final StorageBudget budget = new StorageBudget(root, 0L, List.of(), List.of(), "closed");
        withoutPermissions(root, () -> assertThatThrownBy(budget::usage).isInstanceOf(CdbException.class)
                .hasMessageContaining("root=" + root));
        try (final Store store = Store.open(root)) {
            store.create(T, false);
            final Path table = root.resolve("t");
            withoutPermissions(table, () -> assertThatThrownBy(store::storageUsage).isInstanceOf(CdbException.class)
                    .hasMessageContaining("dir=" + table));
            assertThat(store.storageUsage().totalBytes()).isPositive();
        }
    }

    /// A degraded table whose checkpoint names its folders is measured by kind: those folders and its own files as
    /// data, the other folders as versions, its log by the bytes written and the copy of a cut log as log.
    @Test
    void aDegradedTableIsMeasuredByKind() throws IOException {
        final Path dir = degradedFolder();
        final StorageUsage usage = measure(degraded(dir, Set.of("day.1"), 60L));
        assertThat(usage.tables()).containsExactly(new StorageUsage.Table("t", 10L + 3L, 20L, 60L + 7L, "broken"));
        assertThat(usage.totalBytes()).isEqualTo(100L);
        // a log whose written bytes could not be read counts whole
        assertThat(measure(degraded(dir, Set.of("day.1"), Long.MIN_VALUE)).tables())
                .containsExactly(new StorageUsage.Table("t", 10L + 3L, 20L, 100L + 7L, "broken"));
    }

    /// A degraded table without a checkpoint to read has an unknown size of its own, yet the root's total counts its
    /// files, its log without the space laid out after its records where that is known.
    @Test
    void aDegradedTableWithoutACheckpointCountsInTheTotal() throws IOException {
        final Path dir = degradedFolder();
        final StorageUsage.Table unknown = new StorageUsage.Table("t", Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE,
                "broken");
        final StorageUsage usage = measure(degraded(dir, null, 60L));
        assertThat(usage.tables()).containsExactly(unknown);
        assertThat(usage.totalBytes()).isEqualTo(100L);
        assertThat(measure(degraded(dir, null, Long.MIN_VALUE)).totalBytes()).isEqualTo(140L);
        Files.delete(dir.resolve(Wal.FILE));
        assertThat(measure(degraded(dir, null, 60L)).totalBytes()).isEqualTo(40L);
    }

    /// A degraded table that cannot be read leaves the total unknown, and the healthy ones measured; a store closed
    /// while it measures a degraded table refuses the measure, and does not call the table's size unknown.
    @Test
    void aDegradedTableThatCannotBeReadLeavesTheTotalUnknown() throws IOException {
        final Path dir = degradedFolder();
        final Store.DegradedTable table = degraded(dir, Set.of("day.1"), 60L);
        withoutPermissions(dir.resolve("day.1"), () -> {
            final StorageUsage usage = measure(table);
            assertThat(usage.totalBytes()).isEqualTo(Long.MIN_VALUE);
            assertThat(usage.tables()).singleElement().satisfies(t -> assertThat(t.error()).isEqualTo("broken"));
        });
        final StorageBudget[] budget = new StorageBudget[1];
        budget[0] = new StorageBudget(root, 0L, List.of(), () -> {
            budget[0].stop();
            return List.of(table).iterator();
        }, "closing");
        assertThatThrownBy(budget[0]::usage).isInstanceOf(CdbException.class)
                .hasMessageContaining("refuse to measure a closed store");
    }

    /// A table dropped since the walk listed it has no row in the measure, and a folder that went while it is walked
    /// counts nothing.
    @Test
    void aTableDroppedWhileWalkedCountsNothing() throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(T, false);
            final TableState state = store.states().iterator().next();
            final StorageBudget budget = new StorageBudget(root, 0L, List.of(state), List.of(), "dropped");
            assertThat(budget.usage().tables()).hasSize(1);
            assertThat(store.dropTable("t", TimeUnit.SECONDS.toMillis(WAIT_SECONDS))).isTrue();
            assertThat(budget.usage().tables()).isEmpty();
        }
        assertThat(measure(degraded(root.resolve("gone"), Set.of("day.1"), 0L)).tables())
                .containsExactly(new StorageUsage.Table("t", 0L, 0L, 0L, "broken"));
    }

    private static Store.DegradedTable degraded(final Path dir, final Set<String> checkpointed, final long logBytes) {
        return new Store.DegradedTable(dir, T, checkpointed, 1L, logBytes, "broken", new IOException("broken"));
    }

    // a table's folder: 10 bytes in day.1, 20 in day.2, 3 in _meta, 7 in the copy of a cut log, and a log of 100
    private Path degradedFolder() throws IOException {
        final Path dir = Files.createDirectory(root.resolve("t"));
        Files.write(Files.createDirectory(dir.resolve("day.1")).resolve("v.d"), new byte[10]);
        Files.write(Files.createDirectory(dir.resolve("day.2")).resolve("v.d"), new byte[20]);
        Files.write(dir.resolve("_meta"), new byte[3]);
        Files.write(dir.resolve(Wal.CUT_FILE), new byte[7]);
        Files.write(dir.resolve(Wal.FILE), new byte[100]);
        return dir;
    }

    private StorageUsage measure(final Store.DegradedTable table) {
        try {
            return new StorageBudget(root, 0L, List.of(), List.of(table), "degraded").usage();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void withoutPermissions(final Path folder, final Runnable check) throws IOException {
        final Set<PosixFilePermission> before = Files.getPosixFilePermissions(folder);
        Files.setPosixFilePermissions(folder, Set.of());
        try {
            check.run();
        } finally {
            Files.setPosixFilePermissions(folder, before);
        }
    }
}
