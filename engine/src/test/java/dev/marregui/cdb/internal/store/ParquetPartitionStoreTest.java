package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/// Detached partitions kept as Parquet: every value survives the round trip to Parquet and back, the change is one
/// transaction that a failure at any step leaves undone, the column files stay while a reader holds them, and the
/// partition survives a restart, a column added while it is detached, a drop, TTL, an import into another store and
/// readers and writers running beside the change.
class ParquetPartitionStoreTest {

    private static final TableDef ALL = new TableDef("all", List.of(
            new ColumnDef("sym", CdbType.SYMBOL),
            new ColumnDef("l", CdbType.LONG),
            new ColumnDef("d", CdbType.DOUBLE),
            new ColumnDef("b", CdbType.BOOLEAN),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("j", CdbType.JSON),
            new ColumnDef("ts", CdbType.TIMESTAMP)), 6, PartitionBy.DAY, List.of(), 0L);
    // a table made before a BOOLEAN could be NULL, and a column it got since
    private static final TableDef BOTH = new TableDef("both", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("n", CdbType.LONG),
            new ColumnDef("old", CdbType.BOOLEAN).asNullAsFalse(),
            new ColumnDef("fresh", CdbType.BOOLEAN)), 0, PartitionBy.DAY, List.of(), 0L);
    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    private static final long DAY3 = DAY2 + Retention.DAY_MICROS;
    // a bound on a hang, not on speed: the whole class runs in under 40 s on a laptop, 3x that for a slow runner
    private static final long RUN_SECONDS = 120L;
    private static final long SEED = Long.getLong("cdb.parquet.seed", System.nanoTime());
    // the tests hold no writer across another's request: a wait this long is a leak
    private static final long WAIT_MILLIS = 5_000L;

    @BeforeAll
    static void printSeed() {
        System.out.println("ParquetPartitionStoreTest seed=" + SEED + " (replay with -Dcdb.parquet.seed)");
    }

    /// Every type, NULL, signed zero, extreme values and text beyond the BMP read back unchanged after a detach to
    /// Parquet and an attach, and the partitions are listed as Parquet while detached.
    @Test
    void everyValueSurvivesTheRoundTrip(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED), 300);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                assertThat(w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1, DAY2}))
                        .isEqualTo(2L);
            }
            assertThat(store.partitionListing("all").partitions()).extracting(PartitionInfo::detached,
                    PartitionInfo::format).containsExactly(
                            tuple(true, PartitionInfo.PARQUET), tuple(true, PartitionInfo.PARQUET),
                            tuple(false, PartitionInfo.NATIVE));
            assertThat(parquetFiles(root)).hasSize(2);
            try (final TableReader r = store.reader("all")) {
                assertThat(r.rowCount()).isEqualTo(100L);
            }
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                assertThat(w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1, DAY2})).isEqualTo(2L);
            }
            assertThat(allRows(store)).isEqualTo(before);
            assertThat(parquetFiles(root)).isEmpty();
        }
    }

    /// Parquet partitions survive a restart: listed, hidden from queries, and attached back whole.
    @Test
    void aRestartKeepsParquetPartitions(@TempDir final Path root) {
        final List<String> before;
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            before = fill(store, new Random(SEED + 1), 90);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY2});
            }
        }
        try (final Store store = Store.open(root)) {
            assertThat(store.partitionListing("all").partitions()).filteredOn(PartitionInfo::detached)
                    .singleElement().satisfies(p -> {
                        assertThat(p.format()).isEqualTo(PartitionInfo.PARQUET);
                        assertThat(p.rows()).isEqualTo(30L);
                        assertThat(p.diskBytes()).isPositive();
                    });
            try (final TableReader r = store.reader("all")) {
                assertThat(r.rowCount()).isEqualTo(60L);
            }
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY2});
            }
            assertThat(allRows(store)).isEqualTo(before);
        }
    }

    /// A reader opened before the detach keeps reading the column files; they are deleted once it closes.
    @Test
    void aHeldReaderKeepsTheColumnFilesUntilItCloses(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED + 2), 60);
            final Path table = root.resolve("all");
            final List<Path> nativeDay1;
            try (final TableReader held = store.reader("all")) {
                nativeDay1 = folders(table, "2026-11-01");
                try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                    w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
                }
                assertThat(nativeDay1).allMatch(Files::isDirectory);
                assertThat(rows(held)).isEqualTo(before);
            }
            assertThat(nativeDay1).noneMatch(Files::exists);
        }
    }

    /// A partition already detached in column files is converted to Parquet where it is; a second request is a
    /// no-op, and a plain DETACH does not touch a Parquet partition.
    @Test
    void aNativeDetachedPartitionConvertsInPlace(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED + 3), 60);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                assertThat(w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1})).isEqualTo(1L);
                assertThat(w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1}))
                        .isEqualTo(1L);
                assertThat(w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1}))
                        .isZero();
                assertThat(w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1})).isZero();
                assertThat(w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1})).isEqualTo(1L);
            }
            assertThat(allRows(store)).isEqualTo(before);
        }
    }

    /// A column added while a partition is in Parquet reads NULL for its rows once attached; the older columns read
    /// back unchanged.
    @Test
    void aColumnAddedWhileDetachedReadsNull(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED + 4), 60);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
                w.addColumn(new ColumnDef("extra", CdbType.LONG));
                w.commit();
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1});
            }
            final List<String> after = allRows(store);
            assertThat(after).hasSameSizeAs(before);
            for (int i = 0; i < before.size(); i++) {
                assertThat(after.get(i)).isEqualTo(before.get(i) + "|null");
            }
        }
    }

    /// A BOOLEAN added while a partition is in Parquet reads NULL for its rows once attached.
    @Test
    void aBooleanAddedWhileDetachedReadsNull(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED + 14), 60);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
                w.addColumn(new ColumnDef("extra", CdbType.BOOLEAN));
                w.commit();
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1});
            }
            assertThat(allRows(store)).isEqualTo(before.stream().map(row -> row + "|null").toList());
        }
    }

    /// In one table, a BOOLEAN that can be NULL keeps NULL through a detach to Parquet, a restart, an attach, an
    /// UPDATE of the attached rows and another restart; one made before NULL reads false for a value it misses.
    @Test
    void eachBooleanColumnKeepsItsNullRule(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(BOTH, false);
            try (final TableWriter w = store.writer(BOTH.name(), WAIT_MILLIS)) {
                for (int i = 0; i < 3; i++) {
                    w.newRow(DAY1 + i);
                    w.putLong(1, i);
                    if (i < 2) {
                        w.putBoolean(2, i == 0);
                        w.putBoolean(3, i == 0);
                    }
                    w.endRow();
                }
                w.commit();
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
            }
        }
        try (final Store store = Store.open(root)) {
            try (final TableWriter w = store.writer(BOTH.name(), WAIT_MILLIS)) {
                assertThat(w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1})).isEqualTo(1L);
            }
            assertThat(bothRows(store)).containsExactly("0|true|true", "1|false|false", "2|false|null");
            ViewDirtyPowerCutTest.change(store, "UPDATE both SET n = n + 10");
            assertThat(bothRows(store)).containsExactly("10|true|true", "11|false|false", "12|false|null");
            ViewDirtyPowerCutTest.change(store, "UPDATE both SET fresh = NULL WHERE n = 10");
        }
        try (final Store store = Store.open(root)) {
            assertThat(store.def(BOTH.name())).isEqualTo(BOTH);
            assertThat(bothRows(store)).containsExactly("10|true|null", "11|false|false", "12|false|null");
        }
    }

    /// DROP DETACHED deletes a Parquet partition's file at its checkpoint; DROP COLUMN stays refused while one is
    /// detached, and a write into its range is refused.
    @Test
    void parquetPartitionsKeepTheDetachedRules(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            fill(store, new Random(SEED + 5), 60);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
                assertThatThrownBy(() -> {
                    row(w, new Random(SEED), DAY1 + 5L);
                    w.commit();
                }).isInstanceOf(CdbException.class);
                w.rollback();
                assertThatThrownBy(() -> {
                    w.dropColumn("l");
                    w.commit();
                }).isInstanceOf(CdbException.class);
                w.rollback();
                assertThat(w.changePartitionMembership(PartitionAction.DROP_DETACHED, new long[] {DAY1}))
                        .isEqualTo(1L);
            }
            assertThat(parquetFiles(root)).isEmpty();
            assertThat(store.partitionListing("all").partitions()).noneMatch(PartitionInfo::detached);
        }
    }

    /// A `_txn` whose Parquet record names a range outside its folder's partition, or more columns than the table
    /// has, leaves the table degraded and refuses writes.
    @ParameterizedTest
    @ValueSource(strings = {"shifted", "spanning", "columns"})
    void aParquetRecordThatDisagreesWithItsFolderIsRefused(final String damage, @TempDir final Path root)
            throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            fill(store, new Random(SEED + 13), 60);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
            }
        }
        final Path txn = root.resolve(ALL.name()).resolve(TableFiles.TXN);
        final List<String> lines = new ArrayList<>(Files.readAllLines(txn));
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).startsWith("@parquet=")) {
                final String[] f = lines.get(i).split("\t");
                switch (damage) {
                    case "shifted" -> {
                        f[3] = Long.toString(Long.parseLong(f[3]) + Retention.DAY_MICROS);
                        f[4] = Long.toString(Long.parseLong(f[4]) + Retention.DAY_MICROS);
                    }
                    case "spanning" -> f[4] = Long.toString(Long.parseLong(f[4]) + Retention.DAY_MICROS);
                    default -> f[2] = Integer.toString(ALL.columns().size() + 1);
                }
                lines.set(i, String.join("\t", f));
            }
        }
        Files.write(txn, lines);
        try (final Store store = Store.open(root)) {
            assertThatThrownBy(() -> store.writer(ALL.name(), WAIT_MILLIS).close()).isInstanceOf(CdbException.class)
                    .hasMessageContaining("table=" + ALL.name())
                    .hasMessageContaining("Parquet partition record");
        }
    }

    /// TTL drops attached partitions only: a Parquet partition older than the window stays until attached.
    @Test
    void ttlLeavesParquetPartitionsAlone(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            fill(store, new Random(SEED + 6), 60);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
                w.setTtl(Retention.DAY_MICROS);
                row(w, new Random(SEED), DAY3 + 10L);
                w.commit();
            }
            assertThat(store.partitionListing("all").partitions()).filteredOn(PartitionInfo::detached)
                    .extracting(PartitionInfo::format).containsExactly(PartitionInfo.PARQUET);
            assertThat(parquetFiles(root)).hasSize(1);
        }
    }

    /// A failure while the files are written, or before `_txn` is replaced, deletes every staged folder and leaves
    /// the table as it was: a runtime failure keeps it writable, an I/O failure or an Error refuses commits until a
    /// reopen, which reads the old state. A retry after the reopen succeeds.
    @ParameterizedTest
    @EnumSource(Fault.class)
    void aFailureBeforeTheRenameUndoesTheChange(final Fault fault, @TempDir final Path scratch) throws IOException {
        final Path root = Files.createDirectory(scratch.resolve("live"));
        final List<String> before;
        final DiskModel disk = new DiskModel(root);
        StoreFiles.recorder = disk;
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            before = fill(store, new Random(SEED + 7), 90);
            final Runnable saved = store.beforeTxnReplace;
            switch (fault) {
                // the force of the new _txn fails, as on a full disk
                case IO -> disk.failForce(root.resolve(ALL.name()).resolve(TableFiles.TXN + ".tmp")::equals);
                case RUNTIME -> store.beforeTxnReplace = () -> {
                    throw new IllegalStateException("injected failure before txn replace");
                };
                case ERROR -> store.beforeTxnReplace = () -> {
                    throw new OutOfMemoryError("injected: Java heap space");
                };
            }
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                assertThatThrownBy(() -> w.changePartitionMembership(PartitionAction.DETACH_PARQUET,
                        new long[] {DAY1, DAY2})).isInstanceOfAny(RuntimeException.class, Error.class);
            } finally {
                store.beforeTxnReplace = saved;
                disk.failForce(_ -> false);
            }
            assertThat(parquetFiles(root)).isEmpty();
            assertThat(allRows(store)).isEqualTo(before);
            assertThat(store.states().iterator().next().poisoned()).isEqualTo(fault != Fault.RUNTIME);
        } finally {
            StoreFiles.recorder = null;
        }
        try (final Store store = Store.open(root)) {
            assertThat(allRows(store)).isEqualTo(before);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                assertThat(w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1, DAY2}))
                        .isEqualTo(2L);
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1, DAY2});
            }
            assertThat(allRows(store)).isEqualTo(before);
        }
    }

    /// A force that fails while the second partition's Parquet file is made durable (a full disk reports itself so)
    /// fails the change before any checkpoint: the first partition's staged file is deleted too, and the table stays
    /// writable. The same failure on an attach's column files leaves the partition in Parquet.
    @Test
    void aFailedForceWhileConvertingLeavesTheTableAsItWas(@TempDir final Path scratch) throws IOException {
        final Path root = Files.createDirectory(scratch.resolve("live"));
        final DiskModel disk = new DiskModel(root);
        StoreFiles.recorder = disk;
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED + 8), 90);
            final AtomicInteger parquetForces = new AtomicInteger();
            disk.failForce(p -> p.getFileName().toString().equals(TableFiles.PARQUET_FILE)
                    && parquetForces.incrementAndGet() == 2);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                assertThatThrownBy(() -> w.changePartitionMembership(PartitionAction.DETACH_PARQUET,
                        new long[] {DAY1, DAY2})).isInstanceOf(CdbException.class).hasRootCauseInstanceOf(
                                IOException.class);
                disk.failForce(_ -> false);
                assertThat(parquetFiles(root)).isEmpty();
                assertThat(allRows(store)).isEqualTo(before);
                assertThat(store.states().iterator().next().poisoned()).isFalse();
                assertThat(w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1}))
                        .isEqualTo(1L);
            }
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// An attach that cannot write its column files (a full disk) deletes them and keeps the partition in Parquet.
    @Test
    void aFailedWriteWhileAttachingKeepsTheParquetPartition(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            final List<String> before = fill(store, new Random(SEED + 9), 60);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
            }
            final Path table = root.resolve("all");
            final int txnBefore = folders(table, "2026-11-01").size();
            // the attach's folder name is taken by a file: its creation fails as a full disk would
            final long next = store.states().iterator().next().current().txn() + 1L;
            final Path blocker = table.resolve(TableFiles.folder(DAY1, PartitionBy.DAY, next));
            Files.writeString(blocker, "not a folder");
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                assertThatThrownBy(() -> w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1}))
                        .isInstanceOf(CdbException.class);
            }
            Files.delete(blocker);
            assertThat(folders(table, "2026-11-01")).hasSize(txnBefore);
            assertThat(store.partitionListing("all").partitions()).filteredOn(PartitionInfo::detached)
                    .extracting(PartitionInfo::format).containsExactly(PartitionInfo.PARQUET);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1});
            }
            assertThat(allRows(store)).isEqualTo(before);
        }
    }

    /// A backup reader lists Parquet partitions apart and holds their files; another store imports a copy, refuses
    /// a second one over it and a record whose column count differs from the file, and attaches it to the same rows.
    @Test
    void anotherStoreImportsAParquetPartition(@TempDir final Path scratch) throws IOException {
        final Path source = Files.createDirectory(scratch.resolve("source"));
        final Path target = Files.createDirectory(scratch.resolve("target"));
        try (final Store from = Store.open(source); final Store to = Store.open(target)) {
            from.create(ALL, false);
            final List<String> before = fill(from, new Random(SEED + 10), 90);
            try (final TableWriter w = from.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
            }
            to.create(ALL, false);
            try (final TableReader backup = from.backupReader("all")) {
                assertThat(backup.partitions()).hasSize(2);
                assertThat(backup.detachedPartitions()).isEmpty();
                assertThat(backup.rowCount()).isEqualTo(60L);
                final ParquetPartition parquet = backup.parquetPartitions().getFirst();
                assertThat(parquet.rows()).isEqualTo(30L);
                try (final TableWriter w = from.writer("all", WAIT_MILLIS)) {
                    w.changePartitionMembership(PartitionAction.DROP_DETACHED, new long[] {DAY1});
                }
                // the reader holds the file past the drop's checkpoint
                assertThat(parquet.file()).exists();
                try (final TableWriter w = to.writer("all", WAIT_MILLIS)) {
                    final ParquetPartition wrongColumns = new ParquetPartition(parquet.lowerBoundMicros(),
                            parquet.file(), parquet.rows(), parquet.minTimestamp(), parquet.maxTimestamp(),
                            parquet.columns() - 1);
                    assertThatThrownBy(() -> w.importDetachedParquet(wrongColumns, ParquetPartition.Origin.IMPORTED))
                            .isInstanceOf(CdbException.class);
                    assertThat(w.importDetachedParquet(parquet, ParquetPartition.Origin.IMPORTED)).isEqualTo(30L);
                    assertThatThrownBy(() -> w.importDetachedParquet(parquet, ParquetPartition.Origin.IMPORTED))
                            .isInstanceOf(CdbException.class);
                    w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1});
                }
                assertThat(parquetFiles(target)).isEmpty();
                assertThat(allRows(to)).isEqualTo(before.subList(0, 30));
            }
            assertThat(parquetFiles(source)).isEmpty();
        }
    }

    /// An import checks JSON against the target's schema only for a file from outside: the same file, with a value the
    /// target's schema refuses, is refused as `IMPORTED` and taken as `CDB`.
    @Test
    void anImportChecksJsonOnlyFromOutside(@TempDir final Path scratch) throws IOException {
        final TableDef plain = new TableDef("docs", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("doc", CdbType.JSON)), 0, PartitionBy.DAY, List.of(), 0L);
        final TableDef strict = plain.withColumnSchema(1, plain.columns().get(1)
                .withSchema(JsonSchema.compile("{\"properties\":{\"id\":{\"type\":\"integer\"}}}"), false));
        try (final Store from = Store.open(Files.createDirectory(scratch.resolve("source")));
             final Store to = Store.open(Files.createDirectory(scratch.resolve("target")))) {
            from.create(plain, false);
            try (final TableWriter w = from.writer("docs", WAIT_MILLIS)) {
                w.newRow(DAY1);
                w.putText(1, "{\"id\":\"x\"}");
                w.endRow();
                w.commit();
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
            }
            to.create(strict, false);
            try (final TableReader backup = from.backupReader("docs");
                 final TableWriter w = to.writer("docs", WAIT_MILLIS)) {
                final ParquetPartition parquet = backup.parquetPartitions().getFirst();
                assertThatThrownBy(() -> w.importDetachedParquet(parquet, ParquetPartition.Origin.IMPORTED))
                        .isInstanceOf(CdbException.class).hasMessageContaining("column=doc, violation=");
                assertThat(w.importDetachedParquet(parquet, ParquetPartition.Origin.CDB)).isEqualTo(1L);
            }
        }
    }

    /// A partition larger than the attach's buffers comes back unchanged: 10,000 rows put 80,000 bytes in each fixed
    /// column file, past its 64 KiB buffer, and texts of 100,000 to 300,000 UTF-8 bytes, with characters of one to
    /// four bytes, each span several buffer fills.
    @Test
    void aPartitionLargerThanTheBuffersSurvivesTheRoundTrip(@TempDir final Path root) {
        final Random random = new Random(SEED + 13);
        final String[] alphabet = {"a", "ñ", "€", "😀"};
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                for (int i = 0; i < 10_000; i++) {
                    w.newRow(DAY1 + i);
                    w.putLong(1, random.nextLong());
                    if (i % 2_000 == 0) {
                        final StringBuilder text = new StringBuilder();
                        for (int c = 0; c < 100_000; c++) {
                            text.append(alphabet[random.nextInt(alphabet.length)]);
                        }
                        w.putText(4, text.toString());
                    }
                    w.endRow();
                }
                w.commit();
            }
            final List<String> before = allRows(store);
            try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1});
            }
            assertThat(allRows(store)).isEqualTo(before);
        }
    }

    /// An attach of an imported partition, whose SYMBOL values the table's dictionary lacks, that fails on its first
    /// column-file write, after every row's value was interned, leaves those values interned but unused: the table
    /// stays in Parquet and writable, a new row with a new value commits, and after a reopen the attach gives back
    /// every row with its values.
    @Test
    void aFailedAttachLeavesItsInternedSymbolsHarmless(@TempDir final Path scratch) throws IOException {
        final Path source = Files.createDirectory(scratch.resolve("source"));
        final Path target = Files.createDirectory(scratch.resolve("target"));
        final List<String> before;
        final AtomicBoolean failWrites = new AtomicBoolean();
        try (final Store from = Store.open(source)) {
            from.create(ALL, false);
            before = new ArrayList<>(fill(from, new Random(SEED + 12), 90).subList(0, 30));
            try (final TableWriter w = from.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
            }
            StoreFiles.recorder = new FailingWrites(failWrites);
            try (final Store to = Store.open(target); final TableReader backup = from.backupReader("all")) {
                to.create(ALL, false);
                try (final TableWriter w = to.writer("all", WAIT_MILLIS)) {
                    w.importDetachedParquet(backup.parquetPartitions().getFirst(), ParquetPartition.Origin.IMPORTED);
                    failWrites.set(true);
                    assertThatThrownBy(() -> w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1}))
                            .isInstanceOf(UncheckedIOException.class);
                    failWrites.set(false);
                }
                assertThat(to.states().iterator().next().poisoned()).isFalse();
                assertThat(to.partitionListing("all").partitions()).extracting(PartitionInfo::format)
                        .containsExactly(PartitionInfo.PARQUET);
                try (final TableWriter w = to.writer("all", WAIT_MILLIS)) {
                    w.newRow(DAY2);
                    w.putText(0, "after-the-failed-attach");
                    w.endRow();
                    w.commit();
                }
            } finally {
                StoreFiles.recorder = null;
            }
        }
        try (final Store to = Store.open(target)) {
            final List<String> fresh = allRows(to);
            assertThat(fresh).hasSize(1).allMatch(row -> row.startsWith("\"after-the-failed-attach\"|"));
            try (final TableWriter w = to.writer("all", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1});
            }
            final List<String> expected = new ArrayList<>(before);
            expected.addAll(fresh);
            assertThat(allRows(to)).isEqualTo(expected);
        }
    }

    /// Readers running beside repeated detaches to Parquet and attaches, and beside a writer appending to the newest
    /// day, always see a whole snapshot: the first day holds all its rows or none, and no read fails.
    @Test
    void readersAndWritersBesideTheChangeSeeWholeSnapshots(@TempDir final Path root) throws Exception {
        try (final Store store = Store.open(root)) {
            store.create(ALL, false);
            fill(store, new Random(SEED + 11), 300);
            final int readers = 4;
            final int rounds = 25;
            final CyclicBarrier start = new CyclicBarrier(readers + 2);
            final CountDownLatch done = new CountDownLatch(readers + 2);
            final AtomicBoolean stop = new AtomicBoolean();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicInteger snapshots = new AtomicInteger();
            final List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < readers; i++) {
                threads.add(Thread.ofPlatform().name("parquet-test-reader-" + i).start(() -> {
                    try {
                        start.await(WAIT_MILLIS, TimeUnit.MILLISECONDS);
                        while (!stop.get()) {
                            try (final TableReader r = store.reader("all")) {
                                long day1 = 0L;
                                for (final PartitionReader p : r.partitions()) {
                                    rows(r.def(), p);
                                    if (p.lowerBound() == DAY1) {
                                        day1 = p.rowCount();
                                    }
                                }
                                if (day1 != 0L && day1 != 100L) {
                                    throw new AssertionError("half a partition [rows=" + day1 + ']');
                                }
                                snapshots.incrementAndGet();
                            }
                        }
                    } catch (final Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                }));
            }
            threads.add(Thread.ofPlatform().name("parquet-test-membership").start(() -> {
                try {
                    start.await(WAIT_MILLIS, TimeUnit.MILLISECONDS);
                    for (int i = 0; i < rounds; i++) {
                        try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                            w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
                            w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1});
                        }
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    stop.set(true);
                    done.countDown();
                }
            }));
            threads.add(Thread.ofPlatform().name("parquet-test-appender").start(() -> {
                final Random random = new Random(SEED + 12);
                try {
                    start.await(WAIT_MILLIS, TimeUnit.MILLISECONDS);
                    long ts = DAY3 + Retention.DAY_MICROS / 2;
                    while (!stop.get()) {
                        try (final TableWriter w = store.writer("all", WAIT_MILLIS)) {
                            row(w, random, ts++);
                            w.commit();
                        }
                    }
                } catch (final Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            }));
            final boolean finished = done.await(RUN_SECONDS, TimeUnit.SECONDS);
            stop.set(true);
            assertThat(finished).as("threads finished").isTrue();
            assertThat(failure.get()).as("seed=" + SEED).isNull();
            assertThat(snapshots.get()).isPositive();
            for (final Thread t : threads) {
                t.join(WAIT_MILLIS);
            }
            assertThat(parquetFiles(root)).isEmpty();
        }
    }

    // rows / 3 rows a day over DAY1..DAY3, committed; every row of the table, in read order
    private static List<String> fill(final Store store, final Random random, final int rows) {
        try (final TableWriter w = store.writer(ALL.name(), WAIT_MILLIS)) {
            final int perDay = rows / 3;
            for (final long day : new long[] {DAY1, DAY2, DAY3}) {
                for (int i = 0; i < perDay; i++) {
                    row(w, random, day + (long) i * 1_000_000L + random.nextInt(1_000));
                }
            }
            w.commit();
        }
        return allRows(store);
    }

    // one row of random values, NULLs and edge values included
    private static void row(final TableWriter w, final Random random, final long ts) {
        w.newRow(ts);
        final int shape = random.nextInt(8);
        if (shape != 0) {
            w.putText(0, "sym-" + random.nextInt(5));
        }
        switch (shape) {
            case 1 -> w.putLong(1, Long.MAX_VALUE);
            case 2 -> w.putLong(1, Long.MIN_VALUE + 1L);
            case 0 -> { }
            default -> w.putLong(1, random.nextLong());
        }
        switch (shape) {
            case 1 -> w.putDouble(2, -0.0);
            case 2 -> w.putDouble(2, Double.MAX_VALUE);
            case 3 -> w.putDouble(2, Double.MIN_VALUE);
            case 4 -> w.putDouble(2, Double.NEGATIVE_INFINITY);
            case 0 -> { }
            default -> w.putDouble(2, random.nextGaussian());
        }
        if (shape != 0) {
            w.putBoolean(3, random.nextBoolean());
        }
        switch (shape) {
            case 1 -> w.putText(4, "");
            case 2 -> w.putText(4, "caf\u00e9 \ud83d\ude00 \u4e2d\u6587");
            case 0 -> { }
            default -> w.putText(4, "v" + random.nextInt());
        }
        if (shape != 0) {
            w.putText(5, "{\"k\":" + random.nextInt(100) + ",\"s\":\"\\u00e9\"}");
        }
        w.endRow();
    }

    private static List<String> allRows(final Store store) {
        try (final TableReader r = store.reader(ALL.name())) {
            return rows(r);
        }
    }

    // every row of the table BOTH without its time
    private static List<String> bothRows(final Store store) {
        try (final TableReader r = store.reader(BOTH.name())) {
            return rows(r).stream().map(row -> row.substring(row.indexOf('|') + 1)).toList();
        }
    }

    // the partition folders of table whose name starts with partition
    private static List<Path> folders(final Path table, final String partition) throws IOException {
        try (final Stream<Path> entries = Files.list(table)) {
            return entries.filter(p -> Files.isDirectory(p) && p.getFileName().toString().startsWith(partition + '.'))
                    .toList();
        }
    }

    private static List<Path> parquetFiles(final Path root) {
        try (final Stream<Path> files = Files.walk(root)) {
            return files.filter(p -> p.getFileName().toString().equals(TableFiles.PARQUET_FILE)).toList();
        } catch (final IOException e) {
            throw new AssertionError("cannot list the store [root=" + root + ']', e);
        }
    }

    private enum Fault {IO, RUNTIME, ERROR}

    /// Fails every write while its flag is set, as a full disk would; sees nothing else.
    private static final class FailingWrites extends SilentRecorder {

        private final AtomicBoolean on;

        private FailingWrites(final AtomicBoolean on) {
            this.on = on;
        }

        @Override
        public void wrote(final Path file, final long position, final ByteBuffer bytes) {
            if (on.get()) {
                throw new UncheckedIOException(new IOException("injected: no space left [file=" + file + ']'));
            }
        }
    }
}
