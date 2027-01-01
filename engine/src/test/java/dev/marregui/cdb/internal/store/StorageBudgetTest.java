package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.schema.MessageType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbHealth;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.partition.ParquetFormats;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.WalStatus;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// The storage budget on a store in a temporary folder: what the root takes, each file counted once though versions
/// share it through hard links; a limit and the file system's free space refuse a statement that adds rows or rewrites
/// columns before it writes, while reads and statements that free space go on; and the applier's writes of commits
/// already answered are never refused, so a full disk no longer leaves a table's log unapplied.
class StorageBudgetTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long WAIT_MILLIS = 1_000L;
    private static final long NOW_MICROS = DAY1 + 10 * Retention.DAY_MICROS;
    // free space for the tests that replace the file system's: far above the reserve the tests set
    private static final long PLENTY = 1L << 40;
    private static final String LIMIT = "refuse write, the storage limit is reached";

    @TempDir
    private Path root;

    /// An unreadable degraded table keeps its diagnostic visible and its unknown size cannot bypass a storage limit.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inaccessibleDegradedTableDoesNotHideStorageStatus(final boolean restrictPartition) throws IOException {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("CREATE TABLE damaged (x LONG)");
            cdb.run("INSERT INTO healthy VALUES (1)");
            cdb.run("INSERT INTO damaged VALUES (2)");
        }
        final Path damaged = root.resolve("damaged");
        final Path restricted;
        try (final Stream<Path> files = Files.list(damaged)) {
            restricted = restrictPartition ? files.filter(Files::isDirectory).findFirst().orElseThrow() : damaged;
        }
        final Set<PosixFilePermission> original = Files.getPosixFilePermissions(restricted);
        Files.setPosixFilePermissions(restricted,
                restrictPartition ? Set.of() : Set.of(PosixFilePermission.OWNER_EXECUTE));
        try {
            assumeTrue(!Files.isReadable(restricted));
            for (final long limit : new long[]{0L, PLENTY}) {
                try (final Cdb cdb = Cdb.open(root, new CdbOptions(0L, limit))) {
                    final CdbResult status = cdb.run(
                            "SELECT state, error, total_bytes FROM storage() WHERE table_name = 'damaged'");
                    assertThat(status.getText(0, 0)).isEqualTo("degraded");
                    assertThat(status.getText(0, 1)).contains("damaged");
                    assertThat(status.isNull(0, 2)).isTrue();
                    assertThat(cdb.run("SELECT total_bytes FROM storage() WHERE table_name IS NULL").isNull(0, 0))
                            .isTrue();
                    assertThat(cdb.run("SELECT x FROM healthy WHERE x = 1").getLong(0, 0)).isEqualTo(1L);
                    if (limit == 0L) {
                        cdb.run("INSERT INTO healthy VALUES (3)");
                        assertThat(cdb.run("SELECT x FROM healthy WHERE x = 3").getLong(0, 0)).isEqualTo(3L);
                    } else {
                        assertThatThrownBy(() -> cdb.run("INSERT INTO healthy VALUES (4)"))
                                .isInstanceOf(CdbException.class).hasMessageContaining("storage usage is unknown");
                    }
                }
            }
        } finally {
            Files.setPosixFilePermissions(restricted, original);
        }
        try (final Cdb cdb = Cdb.open(root, new CdbOptions(0L, PLENTY))) {
            assertThat(cdb.run("SELECT x FROM damaged").getLong(0, 0)).isEqualTo(2L);
            cdb.run("INSERT INTO healthy VALUES (4)");
            assertThat(cdb.run("SELECT x FROM healthy WHERE x = 4").getLong(0, 0)).isEqualTo(4L);
        }
    }

    /// After an UPDATE of one day while a reader holds the version before, the table's bytes split into the versions
    /// its committed state names, the older version and the log; each file counts once, so the older version's bytes
    /// are only those of the files it does not share with the newer one; and the parts add up to the bytes of the
    /// table folder's distinct files.
    @Test
    void usageCountsASharedFileOnceInTheNewerVersion() throws IOException {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 3, 1_000);
            store.checkpoint("m");
            try (final TableReader held = store.reader("m")) {
                assertThat(sql(store, "UPDATE m SET l = l + 1 WHERE ts < '2026-11-02'")).isEqualTo(1_000);
                store.checkpoint("m");
                final StorageUsage usage = store.storageUsage();
                assertThat(usage.tables()).hasSize(1);
                final StorageUsage.Table m = usage.tables().getFirst();
                assertThat(m.table()).isEqualTo("m");
                assertThat(m.dataBytes() + m.versionBytes() + m.logBytes()).isEqualTo(distinctBytes(root.resolve("m")));
                assertThat(m.versionBytes()).isEqualTo(unsharedBytesOfOldestDay1(root.resolve("m")));
                assertThat(m.versionBytes()).isPositive();
                assertThat(rows(held)).hasSize(3_000);
            }
            assertThat(store.storageUsage().totalBytes()).isEqualTo(distinctBytes(root));
        }
    }

    /// With a limit just above what the root takes, an INSERT that would pass it is refused and writes nothing: the
    /// log keeps its length and the rows stay readable. A DELETE and a DROP PARTITION still run, and once they freed
    /// space a smaller INSERT goes in.
    @Test
    void aLimitRefusesRowsButNotWhatFreesSpace() throws IOException {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 4, 2_000);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 4_096;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final long logBytes = Files.size(root.resolve("m").resolve("_wal"));
            assertThatThrownBy(() -> insert(store, "m", DAY1 + 5 * Retention.DAY_MICROS, 1_000))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(Files.size(root.resolve("m").resolve("_wal"))).isEqualTo(logBytes);
            assertThat(count(store, "m")).isEqualTo(8_000);
            assertThatThrownBy(() -> sql(store, "UPDATE m SET l = 0"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(sql(store, "DELETE FROM m WHERE ts < '2026-11-02'")).isEqualTo(2_000);
            assertThat(sql(store, "ALTER TABLE m DROP PARTITION LIST '2026-11-02'")).isEqualTo(1);
            store.checkpoint("m");
            // the first try may be refused on the measure from before the drop; the refusal has the root measured anew
            insertEventually(store, "m", DAY1 + 5 * Retention.DAY_MICROS, 10);
            assertThat(count(store, "m")).isEqualTo(4_010);
        }
    }

    /// A commit admitted before a measure begins, and written after the measure passed its log, is in no file the
    /// measure saw: its bytes stay admitted, so the commits after it cannot pass the limit by them. They are counted
    /// twice at most until the next measure, which takes them off.
    @Test
    void aMeasureKeepsTheBytesOfACommitNotYetWritten() {
        final long limit = emptyBytes() + 130_000L;
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final StorageBudget budget = store.budget();
            budget.admit("a", 60_000L, 60_000L, () -> 0L);
            budget.usage();
            // the record is written and its apply done: only the admission still counts it
            budget.applyQueued(60_000L);
            assertThat(budget.admittedBytes()).isEqualTo(60_000L);
            assertThatThrownBy(() -> budget.admit("b", 40_000L, 40_000L, () -> 0L))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            budget.usage();
            assertThat(budget.admittedBytes()).isZero();
            budget.admit("b", 40_000L, 40_000L, () -> 0L);
            budget.applyQueued(40_000L);
        }
    }

    /// A measure that runs between the two counts of an admission takes none of its bytes off either.
    @Test
    void aMeasureInTheMiddleOfAnAdmissionKeepsItsBytes() {
        final long limit = emptyBytes() + 200_000L;
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final StorageBudget budget = store.budget();
            final AtomicLong measures = new AtomicLong();
            budget.betweenCounts = () -> {
                budget.usage();
                measures.incrementAndGet();
            };
            budget.admit("a", 60_000L, 60_000L, () -> 0L);
            budget.applyQueued(60_000L);
            assertThat(measures).hasValue(1L);
            assertThat(budget.admittedBytes()).isEqualTo(60_000L);
        }
    }

    /// A partitioned UPDATE is checked at its commit by the new files of every partition it rewrites: one that would
    /// pass the limit is refused and the values stay as they were, before and after a reopen.
    @Test
    void aLimitRefusesAnUpdateWhoseNewFilesWouldPassIt() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 2_000);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 1_024;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            assertThatThrownBy(() -> sql(store, "UPDATE m SET l = -1 WHERE ts < '2026-11-02'"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(sql(store, "UPDATE m SET l = -1 WHERE l = -1")).isZero();
        }
        try (final Store store = Store.open(root); final TableReader r = store.reader("m")) {
            assertThat(rows(r)).hasSize(4_000).noneMatch(row -> row.contains("|-1|"));
        }
    }

    /// With little free space, a commit is refused before it is logged, and the table is not suspended: reads go on,
    /// and once space is back, commits are taken again.
    @Test
    void littleFreeSpaceRefusesACommitAndKeepsTheTableWorking() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 100);
            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            budget.usableBytes = () -> 2_048L;
            assertThatThrownBy(() -> insert(store, "m", DAY1 + Retention.DAY_MICROS, 1_000))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            assertThat(suspended(store, "m")).isFalse();
            assertThat(count(store, "m")).isEqualTo(100);
            budget.usableBytes = () -> PLENTY;
            insert(store, "m", DAY1 + Retention.DAY_MICROS, 1_000);
            assertThat(count(store, "m")).isEqualTo(1_100);
        }
    }

    /// The health a monitor reads: the queued commits and their age while the applier is paused; a disk below the
    /// reserve takes no rows and counts each refusal; space back, the store is healthy and the count stays.
    @Test
    void healthTellsTheBacklogAndAFullDisk() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 10);
            store.applierPaused = true;
            insert(store, "m", DAY1 + Retention.DAY_MICROS, 100);
            final CdbHealth behind = store.health();
            assertThat(behind.tables()).isEqualTo(1);
            assertThat(behind.pendingCommits()).isPositive();
            assertThat(behind.pendingRows()).isGreaterThanOrEqualTo(100L);
            assertThat(behind.pendingBytes()).isPositive();
            assertThat(behind.degraded()).isFalse();
            assertThat(behind.usedBytes()).isEqualTo(-1L);
            store.applierPaused = false;
            assertThat(count(store, "m")).isEqualTo(110);
            assertThat(store.health().pendingRows()).isZero();

            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            budget.usableBytes = () -> 1_024L;
            assertThatThrownBy(() -> insert(store, "m", DAY1 + 2 * Retention.DAY_MICROS, 1))
                    .isInstanceOf(CdbException.class);
            final CdbHealth full = store.health();
            assertThat(full.freeBytes()).isEqualTo(1_024L);
            assertThat(full.acceptsRows()).isFalse();
            assertThat(full.degraded()).isTrue();
            assertThat(full.diskRefusals()).isEqualTo(1L);
            budget.usableBytes = () -> PLENTY;
            assertThat(store.health().degraded()).isFalse();
            assertThat(store.health().diskRefusals()).isEqualTo(1L);
        }
    }

    /// With a storage limit the health carries the limit and what the root takes, and a store at its limit takes no
    /// rows.
    @Test
    void healthTellsTheStorageLimit() {
        final long used;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 100);
            store.checkpoint("m");
            used = store.storageUsage().totalBytes();
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, PLENTY))) {
            assertThat(store.health().storageLimitBytes()).isEqualTo(PLENTY);
            assertThat(store.health().usedBytes()).isPositive();
            assertThat(store.health().acceptsRows()).isTrue();
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, used / 2L))) {
            assertThat(store.health().acceptsRows()).isFalse();
            assertThatThrownBy(() -> insert(store, "m", DAY1 + Retention.DAY_MICROS, 1))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(store.health().limitRefusals()).isEqualTo(1L);
        }
    }

    /// Commits answered from the log while the applier is behind count against the free space, by the bytes their
    /// applies will write: with the applier paused, commits are refused once those, twice the next commit and the
    /// reserve no longer fit, so the space the applier needs stays free. A drop of the free space after the commits
    /// were answered does not stop their apply: the applier is never refused, and every answered row becomes readable.
    @Test
    void queuedCommitsCountAgainstFreeSpaceAndAreAlwaysApplied() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 10);
            final StorageBudget budget = store.budget();
            final long free = 4L << 20;
            budget.reserveBytes = 1L << 20;
            budget.usableBytes = () -> free;
            store.applierPaused = true;
            long answered = 10;
            long refusedAt = -1;
            for (int batch = 0; batch < 100 && refusedAt < 0; batch++) {
                try {
                    insert(store, "m", DAY1 + Retention.DAY_MICROS + batch * 1_000_000L, 1_000);
                    answered += 1_000;
                } catch (final CdbException _) {
                    refusedAt = store.queuedDiskBytes();
                }
            }
            assertThat(refusedAt).isPositive().isLessThanOrEqualTo(free - budget.reserveBytes);
            budget.usableBytes = () -> 0L;
            store.applierPaused = false;
            assertThat(count(store, "m")).isEqualTo(answered);
            assertThat(suspended(store, "m")).isFalse();
        }
    }

    /// A row older than the last row of the partition it falls in makes the apply write that partition anew, whole:
    /// the free space must hold the partition too. Such a late row is refused when it does not, and a row after the
    /// partition's last one, which is appended, is taken with the same free space.
    @Test
    void aLateRowNeedsFreeSpaceForItsPartitionWrittenAnew() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 50_000);
            store.checkpoint("m");
            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            budget.usableBytes = () -> 256L << 10;
            assertThatThrownBy(() -> insert(store, "m", DAY1 + 10 * 1_000_000L, 1))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            insert(store, "m", DAY1 + 50_000 * 1_000_000L, 1);
            assertThat(count(store, "m")).isEqualTo(50_001);
            assertThat(suspended(store, "m")).isFalse();
        }
    }

    /// A late row at the edges of time needs free space for its partition as any other does, alone or in one commit
    /// with a row of the partition before: in the first partition of the microsecond range, whose start lies before the
    /// range and wraps to its other end, in a month whose end is computed to wrap, and at the turn of a year before
    /// year 0.
    @ParameterizedTest
    @CsvSource({"DAY, -9223372036854775807, -9223372022400000000", "MONTH, -9223372036854775807, -9223371158400000000",
            "MONTH, -9223134768000000000, -9223134681600000000", "YEAR, -62261913600000000, -62261827200000000"})
    void aLateRowLongBeforeTheEpochNeedsFreeSpaceForItsPartition(final PartitionBy partitionBy, final long first,
            final long second) {
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("m", List.of(
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, partitionBy, List.of(), 0L), false);
            insert(store, "m", second, 10_000);
            insert(store, "m", DAY1, 1);
            insert(store, "m", first, 10_000);
            store.checkpoint("m");
            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            budget.usableBytes = () -> 64L << 10;
            assertThatThrownBy(() -> insert(store, "m", first + 10 * 1_000_000L, 1))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                for (final long t : new long[] {first + 10_000 * 1_000_000L, second + 10 * 1_000_000L}) {
                    w.newRow(t);
                    w.endRow();
                }
                assertThatThrownBy(w::commit)
                        .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            }
            insert(store, "m", first + 10_000 * 1_000_000L, 1);
            assertThat(count(store, "m")).isEqualTo(20_002);
        }
    }

    /// A row at the partition's last timestamp on a table with dedup keys may replace a row, so the apply writes the
    /// partition anew; so does any row into a partition that lacks a column added since. Each needs free space for the
    /// partition, and is refused without it.
    @Test
    void everyRowThatRewritesItsPartitionNeedsSpaceForIt() {
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("d", List.of(
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.DAY, List.of("ts", "l"), 0L), false);
            insert(store, "d", DAY1, 50_000);
            seed(store, "a", 1, 50_000);
            store.checkpoint("d");
            store.checkpoint("a");
            assertThat(sql(store, "ALTER TABLE a ADD COLUMN x LONG")).isZero();
            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            budget.usableBytes = () -> 256L << 10;
            final long last = DAY1 + 49_999 * 1_000_000L;
            assertThatThrownBy(() -> insert(store, "d", last, 1))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            assertThatThrownBy(() -> insert(store, "a", last + 1_000_000L, 1))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            budget.usableBytes = () -> PLENTY;
            insert(store, "a", last + 1_000_000L, 1);
            assertThat(count(store, "a")).isEqualTo(50_001);
            assertThat(suspended(store, "d")).isFalse();
            assertThat(suspended(store, "a")).isFalse();
        }
    }

    /// An UPDATE of a table without partitions writes the whole table anew, so its commit is checked by the size of
    /// the table's new values: refused when that would pass the limit, the rows unchanged.
    @Test
    void anUpdateOfATableWithoutPartitionsIsCheckedByItsSize() {
        final long limit;
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("u", List.of(
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.NONE, List.of(), 0L), false);
            insert(store, "u", DAY1, 4_000);
            store.checkpoint("u");
            limit = store.storageUsage().totalBytes() + 4_096;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            assertThatThrownBy(() -> sql(store, "UPDATE u SET l = -1"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            try (final TableReader r = store.reader("u")) {
                assertThat(rows(r)).hasSize(4_000).noneMatch(row -> row.contains("|-1|"));
            }
        }
    }

    /// At the limit, an ATTACH of a partition kept as Parquet, which writes its column files, is refused; an ATTACH of
    /// one detached in column files writes nothing and goes through.
    @Test
    void aLimitRefusesAParquetAttachButNotANativeOne() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 2_000);
            store.checkpoint("m");
            assertThat(sql(store, "ALTER TABLE m DETACH PARTITION LIST '2026-11-01' TO PARQUET")).isEqualTo(1);
            assertThat(sql(store, "ALTER TABLE m DETACH PARTITION LIST '2026-11-02'")).isEqualTo(1);
            limit = store.storageUsage().totalBytes() + 1_024;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            assertThatThrownBy(() -> sql(store, "ALTER TABLE m ATTACH PARTITION LIST '2026-11-01'"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(sql(store, "ALTER TABLE m ATTACH PARTITION LIST '2026-11-02'")).isEqualTo(1);
            assertThat(count(store, "m")).isEqualTo(2_000);
        }
    }

    /// A logged INSERT holds its rows twice until its checkpoint, the log record then the columns, each text in its
    /// UTF-8 bytes: text of three-byte characters that fits the free space once, but not twice, is refused, and with
    /// room for both it goes in.
    @Test
    void aLoggedInsertNeedsRoomForItsTextTwiceInUtf8() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 10);
            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            // 20 rows of 1,000 three-byte characters: about 60,000 bytes written once, 120,000 twice
            budget.usableBytes = () -> 1_024L + 90_000L;
            final String text = "\u6f22".repeat(1_000);
            assertThatThrownBy(() -> insertText(store, "m", DAY1 + Retention.DAY_MICROS, 20, text))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            budget.usableBytes = () -> 1_024L + 130_000L;
            insertText(store, "m", DAY1 + Retention.DAY_MICROS, 20, text);
            assertThat(count(store, "m")).isEqualTo(30);
        }
    }

    /// A logged commit counts the elements of its arrays, 8 bytes each, twice as it counts a text: arrays that fit the
    /// free space once, but not twice, are refused, and with room for both they go in.
    @Test
    void aLoggedCommitNeedsRoomForItsArraysTwice() {
        try (final Store store = Store.open(root)) {
            sql(store, "CREATE TABLE a (ts TIMESTAMP, l LONG[]) TIMESTAMP(ts) PARTITION BY DAY");
            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            // 20 rows of 1,000 elements: about 160,000 bytes written once, 320,000 twice
            budget.usableBytes = () -> 1_024L + 240_000L;
            assertThatThrownBy(() -> insertArrays(store, 20, 1_000)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("refuse write, the disk is nearly full");
            budget.usableBytes = () -> 1_024L + 330_000L;
            insertArrays(store, 20, 1_000);
            assertThat(count(store, "a")).isEqualTo(20);
        }
    }

    /// An UPDATE of several partitions writes all their new columns at one commit, so it is checked by their sum: one
    /// whose partitions each fit the free space, but not together, is refused, and the values stay as they were.
    @Test
    void aPartitionedUpdateIsCheckedByAllItsPartitionsTogether() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 6, 2_000);
            store.checkpoint("m");
            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            // each partition's new l column is 16,000 bytes, the six 96,000
            budget.usableBytes = () -> 1_024L + 88_000L;
            assertThatThrownBy(() -> sql(store, "UPDATE m SET l = -1"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            assertThat(sql(store, "UPDATE m SET l = -1 WHERE l = -1")).isZero();
            budget.usableBytes = () -> PLENTY;
            assertThat(sql(store, "UPDATE m SET l = -1")).isEqualTo(12_000);
        }
    }

    /// An UPDATE that makes the text of a table without partitions longer is checked by the new values, not by the
    /// table's size before: refused when the longer text would pass the limit, though the table would fit it again.
    @Test
    void anUpdateOfATableWithoutPartitionsIsCheckedByItsNewValues() {
        final long limit;
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("u", List.of(
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.NONE, List.of(), 0L), false);
            insert(store, "u", DAY1, 4_000);
            store.checkpoint("u");
            final long total = store.storageUsage().totalBytes();
            // room for the table written again as it is, not for 4,000 texts of 500 bytes
            limit = 3 * total;
            assertThat(4_000L * 500L).isGreaterThan(2 * total);
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            assertThatThrownBy(() -> sql(store, "UPDATE u SET v = '" + "x".repeat(500) + "'"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            try (final TableReader r = store.reader("u")) {
                assertThat(rows(r)).hasSize(4_000).noneMatch(row -> row.contains("xxxx"));
            }
        }
    }

    /// An ATTACH of a Parquet partition writes its values decoded, so it is checked by the size its footer records
    /// decoded, not by the compressed file: a partition of repeated text, small as Parquet, is refused at a limit that
    /// its file would fit, and goes in once the limit holds its values.
    @Test
    void aParquetAttachIsCheckedByItsDecodedSize() {
        final long limit;
        final long total;
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("p", List.of(
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.DAY, List.of(), 0L), false);
            insertText(store, "p", DAY1, 2_000, "x".repeat(500));
            insertText(store, "p", DAY1 + Retention.DAY_MICROS, 10, "x");
            store.checkpoint("p");
            assertThat(sql(store, "ALTER TABLE p DETACH PARTITION LIST '2026-11-01' TO PARQUET")).isEqualTo(1);
            total = store.storageUsage().totalBytes();
            // the 1,000,000 bytes of text decoded do not fit; the Parquet file and 8 bytes a value would
            limit = total + 300_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            assertThatThrownBy(() -> sql(store, "ALTER TABLE p ATTACH PARTITION LIST '2026-11-01'"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(count(store, "p")).isEqualTo(10);
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, total + 4_000_000))) {
            assertThat(sql(store, "ALTER TABLE p ATTACH PARTITION LIST '2026-11-01'")).isEqualTo(1);
            assertThat(count(store, "p")).isEqualTo(2_010);
        }
    }

    /// An ATTACH counts the elements of the arrays decoded, 8 bytes each: a partition of arrays of one number, small as
    /// Parquet, is refused at a limit that its file and 8 bytes an array would fit.
    @Test
    void aParquetAttachCountsTheElementsOfItsArrays() {
        final int arrays = 2_000;
        final int elements = 63;
        final long limit;
        try (final Store store = Store.open(root)) {
            sql(store, "CREATE TABLE p (ts TIMESTAMP, a DOUBLE[]) TIMESTAMP(ts) PARTITION BY DAY");
            // This test owns the only writer. The timeout bounds fixture failures.
            try (final TableWriter w = store.writer("p", 1_000L)) {
                for (int i = 0; i < arrays; i++) {
                    w.newRow(i);
                    w.putDoubleArray(1, new double[elements]);
                    w.endRow();
                }
                w.newRow(Retention.DAY_MICROS);
                w.endRow();
                w.commit();
            }
            store.checkpoint("p");
            assertThat(sql(store, "ALTER TABLE p DETACH PARTITION LIST '1970-01-01' TO PARQUET")).isEqualTo(1);
            limit = store.storageUsage().totalBytes() + 300_000L;
            assertThat((long) arrays * elements * Double.BYTES).isGreaterThan(3 * 300_000L);
        }
        final String attach = "ALTER TABLE p ATTACH PARTITION LIST '1970-01-01'";
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            assertThatThrownBy(() -> sql(store, attach)).isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(count(store, "p")).isEqualTo(1);
        }
        try (final Store store = Store.open(root)) {
            assertThat(sql(store, attach)).isEqualTo(1);
            assertThat(count(store, "p")).isEqualTo(arrays + 1);
        }
    }

    /// NULLs take next to nothing in Parquet and a whole slot in a column file, so an ATTACH counts each column's slot:
    /// three NULL UUID columns, 16 bytes a value, are refused at a limit that three NULL LONG columns fit, as three
    /// NULL array columns do, an end of 8 bytes a value.
    @ParameterizedTest
    @CsvSource({"UUID, false", "LONG, true", "LONG[], true"})
    void aParquetAttachCountsTheSlotsOfItsNulls(final String type, final boolean fits) {
        final int attached = 200_000;
        final long limit;
        try (final Store store = Store.open(root)) {
            sql(store, "CREATE TABLE p (ts TIMESTAMP, a " + type + ", b " + type + ", c " + type
                    + ") TIMESTAMP(ts) PARTITION BY DAY");
            sql(store, "INSERT INTO p (ts) SELECT x FROM long_sequence(" + attached + ")");
            sql(store, "INSERT INTO p (ts) VALUES (" + Retention.DAY_MICROS + ")");
            store.checkpoint("p");
            assertThat(sql(store, "ALTER TABLE p DETACH PARTITION LIST '1970-01-01' TO PARQUET")).isEqualTo(1);
            // the LONGs take 6,400,000 bytes attached, the UUIDs 11,200,000
            limit = store.storageUsage().totalBytes() + 9_000_000L;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final String attach = "ALTER TABLE p ATTACH PARTITION LIST '1970-01-01'";
            if (fits) {
                assertThat(sql(store, attach)).isEqualTo(1);
            } else {
                assertThatThrownBy(() -> sql(store, attach))
                        .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            }
            assertThat(count(store, "p")).isEqualTo(fits ? attached + 1 : 1);
        }
        try (final Store store = Store.open(root)) {
            assertThat(store.storageUsage().totalBytes()).isLessThanOrEqualTo(limit);
        }
    }

    /// What the applier wrote for queued commits counts against the limit from when it lands until the next walk, as
    /// an admission does: bytes landed and a commit that each fit the room left, but not together, see it refused.
    @Test
    void landedBytesCountUntilTheNextWalk() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 100);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final StorageBudget budget = store.budget();
            budget.landed(60_000L);
            assertThatThrownBy(() -> budget.admit("m", 60_000L, 0L, () -> 0L))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
        }
    }

    /// A commit large enough to skip the log is written once, so it needs room for its rows once: text that fits the
    /// free space once is taken directly, where the same rows logged are refused.
    @Test
    void aDirectCommitNeedsRoomForItsRowsOnce() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 10);
            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            // 20 rows of 1,000 three-byte characters: about 60,000 bytes written once, 120,000 twice
            budget.usableBytes = () -> 1_024L + 90_000L;
            final String text = "\u6f22".repeat(1_000);
            assertThatThrownBy(() -> insertText(store, "m", DAY1 + Retention.DAY_MICROS, 20, text))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            store.directRows = 20;
            insertText(store, "m", DAY1 + Retention.DAY_MICROS, 20, text);
            assertThat(count(store, "m")).isEqualTo(30);
        }
    }

    /// An UPDATE of a column added after a partition was written writes, NULL, every column added before it that the
    /// partition lacks: it is checked by all of them, and refused when they do not fit, though the column it sets does.
    @Test
    void anUpdateOfAnAddedColumnNeedsRoomForTheColumnsItFills() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 2_000);
            store.checkpoint("m");
            for (int a = 1; a <= 10; a++) {
                assertThat(sql(store, "ALTER TABLE m ADD COLUMN a" + a + " LONG")).isZero();
            }
            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            // a10 alone is 16,000 bytes; a1 to a10, written together, 160,000
            budget.usableBytes = () -> 1_024L + 100_000L;
            assertThatThrownBy(() -> sql(store, "UPDATE m SET a10 = 1"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            budget.usableBytes = () -> PLENTY;
            assertThat(sql(store, "UPDATE m SET a10 = 1")).isEqualTo(2_000);
        }
    }

    /// A late row into a partition written before columns were added makes the apply write it anew with those columns,
    /// NULL in every row: the free space must hold them too, not only the partition's files.
    @Test
    void aLateRowNeedsRoomForTheColumnsItsPartitionLacks() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 50_000);
            store.checkpoint("m");
            final long partition = store.storageUsage().tables().getFirst().dataBytes();
            for (int a = 1; a <= 10; a++) {
                assertThat(sql(store, "ALTER TABLE m ADD COLUMN a" + a + " LONG")).isZero();
            }
            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            // the files fit; with ten columns of 400,000 bytes each they do not
            budget.usableBytes = () -> 1_024L + partition + 1_000_000L;
            assertThatThrownBy(() -> insert(store, "m", DAY1 + 10 * 1_000_000L, 1))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            budget.usableBytes = () -> PLENTY;
            insert(store, "m", DAY1 + 10 * 1_000_000L, 1);
            assertThat(count(store, "m")).isEqualTo(50_001);
        }
    }

    /// A partition a queued commit will write anew is not on disk until the applier writes it, so a measure of the
    /// root does not see it: it still counts against the limit, and rows that fit only without it are refused.
    @Test
    void aQueuedRewriteCountsAfterTheRootIsMeasured() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 50_000);
            store.checkpoint("m");
            // room for the partition written anew, plus 200,000 bytes
            limit = 2 * store.storageUsage().totalBytes() + 200_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            store.applierPaused = true;
            insert(store, "m", DAY1 + 10 * 1_000_000L, 1);
            assertThat(store.storageUsage().totalBytes()).isLessThan(limit / 2 + 100_000);
            // 4,500 rows logged: about 350,000 bytes, within the room left but not beside the queued partition
            assertThatThrownBy(() -> insert(store, "m", DAY1 + Retention.DAY_MICROS, 4_500))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            store.applierPaused = false;
            assertThat(count(store, "m")).isEqualTo(50_001);
        }
    }

    /// A logged commit's apply counts once, as queued, until the applier writes it: after a late row queues its
    /// partition's rewrite, rows that fit beside it are taken without a measure of the root in between.
    @Test
    void aQueuedApplyCountsOnce() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 50_000);
            store.checkpoint("m");
            // room for the partition written anew, plus 200,000 bytes
            limit = 2 * store.storageUsage().totalBytes() + 200_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            store.applierPaused = true;
            insert(store, "m", DAY1 + 10 * 1_000_000L, 1);
            // 1,000 rows logged: about 70,000 bytes, beside the queued partition
            insert(store, "m", DAY1 + Retention.DAY_MICROS, 1_000);
            store.applierPaused = false;
            assertThat(count(store, "m")).isEqualTo(51_001);
        }
    }

    /// A suspended table's queued commits wait for the reopen, so they no longer count against the other tables:
    /// the store's queued bytes drop to 0 once the applier gives up on the table.
    @Test
    void aSuspendedTablesQueueNoLongerCounts() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 10);
            store.checkpoint("m");
            final Path folder = root.resolve("m");
            StoreFiles.recorder = new FailingWrites(folder, ".d");
            try {
                insert(store, "m", DAY1 + Retention.DAY_MICROS, 100);
                final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
                long pauseNanos = TimeUnit.MICROSECONDS.toNanos(100L);
                // the status reports a poisoned table as suspended before the applier suspends it and takes its
                // queue off the budget, so the wait is for both
                while ((!suspended(store, "m") || store.queuedDiskBytes() != 0L)
                        && System.nanoTime() - deadlineNanos < 0L) {
                    LockSupport.parkNanos(pauseNanos);
                    pauseNanos = Math.min(2L * pauseNanos, TimeUnit.MILLISECONDS.toNanos(50L));
                }
                assertThat(suspended(store, "m")).isTrue();
                assertThat(store.queuedDiskBytes()).isZero();
                final CdbHealth health = store.health();
                assertThat(health.suspendedTables()).isEqualTo(1);
                // the commits that wait for the reopen are the suspended table's, not the applier's backlog
                assertThat(store.walStatus().getFirst().pendingTxns()).isPositive();
                assertThat(health.pendingCommits()).isZero();
                assertThat(health.lagMillis()).isZero();
                assertThat(health.acceptsRows()).isTrue();
                assertThat(health.degraded()).isTrue();
            } finally {
                StoreFiles.recorder = null;
            }
        }
    }

    /// A symbol new to the table writes its 4-byte key and, in the dictionary, its UTF-8 bytes and their 4-byte length:
    /// 1,000 distinct symbols that fit the free space at 4 bytes plus their text are refused at 8 plus their text.
    @Test
    void aNewSymbolNeedsRoomForItsKeyAndDictionaryEntry() {
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("s", List.of(
                    new ColumnDef("k", CdbType.SYMBOL),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L), false);
            final StorageBudget budget = store.budget();
            budget.reserveBytes = 1_024L;
            // logged, twice: 1,000 x (8 + 8 + 8) = 24,000 written once, 48,000 twice; at 4 + 8 + 8, 40,000 twice
            budget.usableBytes = () -> 1_024L + 44_000L;
            assertThatThrownBy(() -> insertSymbols(store, "s", 1_000))
                    .isInstanceOf(CdbException.class).hasMessageContaining("refuse write, the disk is nearly full");
            budget.usableBytes = () -> PLENTY;
            insertSymbols(store, "s", 1_000);
            assertThat(count(store, "s")).isEqualTo(1_000);
        }
    }

    /// A logged commit's apply counts from its check, through its log write and force, until it is queued: a check of
    /// another table in between sees it, and refuses rows that fit only without it; once queued, the queue counts it.
    @Test
    void anApplyCountsBetweenItsCheckAndItsQueue() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 100);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final StorageBudget budget = store.budget();
            budget.admit("a", 0L, 60_000L, () -> 0L);
            assertThatThrownBy(() -> budget.admit("b", 60_000L, 0L, () -> 0L))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            budget.applyQueued(60_000L);
            budget.admit("b", 60_000L, 0L, () -> 0L);
        }
    }

    /// A logged commit's apply counts as applying while its record is written, and stops once the commit is queued, or
    /// once it fails: during the log write it is there; after an answered commit and after one whose log write fails,
    /// nothing is left applying.
    @Test
    void aLoggedCommitLeavesNothingApplying() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 10);
            store.applierPaused = true;
            final AtomicLong duringLogWrite = new AtomicLong(-1L);
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void wrote(final Path file, final long position, final ByteBuffer bytes) {
                    if (file.getFileName().toString().equals("_wal")) {
                        duringLogWrite.compareAndSet(-1L, store.budget().applyingBytes());
                    }
                }
            };
            try {
                insert(store, "m", DAY1 + Retention.DAY_MICROS, 100);
            } finally {
                StoreFiles.recorder = null;
            }
            assertThat(duringLogWrite.get()).isPositive();
            assertThat(store.budget().applyingBytes()).isZero();
            StoreFiles.recorder = new FailingWrites(root.resolve("m"), "_wal");
            try {
                assertThatThrownBy(() -> insert(store, "m", DAY1 + 2 * Retention.DAY_MICROS, 100))
                        .isInstanceOf(OutOfMemoryError.class).hasMessage("injected");
            } finally {
                StoreFiles.recorder = null;
            }
            assertThat(store.budget().applyingBytes()).isZero();
            store.applierPaused = false;
        }
    }

    /// A check reads the applies in flight before the queue, the order an apply moves in: a commit that leaves the
    /// applying count for the queue while another table's check reads them is counted by that check.
    @Test
    void aCheckSeesAnApplyThatMovesToTheQueueWhileItReads() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 100);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final StorageBudget budget = store.budget();
            budget.admit("a", 0L, 60_000L, () -> 0L);
            // the queue is read empty, then commit a is queued and leaves the applying count
            final LongSupplier queuedThenMoved = () -> {
                budget.applyQueued(60_000L);
                return 0L;
            };
            assertThatThrownBy(() -> budget.admit("b", 60_000L, 0L, queuedThenMoved))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
        }
    }

    /// Through the embedded writer, a truncate followed by fewer rows of longer text writes the table anew beside the
    /// old one: it is checked by the rows it appends, and refused when they pass the limit, the table kept as it was.
    @Test
    void aTruncateThenFewerLongerRowsIsCheckedByTheRowsItAppends() {
        final long limit;
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("u", List.of(
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.NONE, List.of(), 0L), false);
            insert(store, "u", DAY1, 1_000);
            store.checkpoint("u");
            // room for 100 of the 999 texts of 1,000 bytes
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final String text = "x".repeat(1_000);
            assertThatThrownBy(() -> {
                try (final TableWriter w = store.writer("u", WAIT_MILLIS)) {
                    w.truncate();
                    for (int i = 0; i < 999; i++) {
                        w.newRow(DAY1 + i * 1_000_000L);
                        w.putLong(0, i);
                        w.putText(1, text);
                        w.endRow();
                    }
                    w.commit();
                }
            }).isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(count(store, "u")).isEqualTo(1_000);
        }
    }

    /// Through the embedded writer, rows appended in the commit that drops a partition are checked as any rows are: a
    /// day of long text appended past the limit is refused, and neither the drop nor the rows take effect.
    @Test
    void aPartitionDropThenAppendIsCheckedByTheRowsItAppends() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 100);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final String text = "x".repeat(1_000);
            assertThatThrownBy(() -> {
                try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                    w.dropPartitions(DAY1, DAY1 + Retention.DAY_MICROS);
                    for (int i = 0; i < 1_000; i++) {
                        w.newRow(DAY1 + 8 * Retention.DAY_MICROS + i * 1_000_000L);
                        w.putLong(0, i);
                        w.putText(1, text);
                        w.endRow();
                    }
                    w.commit();
                }
            }).isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(count(store, "m")).isEqualTo(200);
        }
    }

    /// A DELETE writes the partitions it touches anew without the rows it removes, and frees space: at a limit far
    /// below the rows it keeps, a DELETE of one row a day still runs, partitioned or not.
    @Test
    void aDeleteThatKeepsRowsRunsAtTheLimit() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 4, 2_000);
            store.create(new TableDef("u", List.of(
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.NONE, List.of(), 0L), false);
            insert(store, "u", DAY1, 2_000);
            store.checkpoint("m");
            store.checkpoint("u");
            limit = store.storageUsage().totalBytes() + 4_096;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            assertThat(sql(store, "DELETE FROM m WHERE l = 0")).isEqualTo(4);
            assertThat(sql(store, "DELETE FROM u WHERE l = 0")).isEqualTo(1);
            assertThat(count(store, "m")).isEqualTo(7_996);
            assertThat(count(store, "u")).isEqualTo(1_999);
        }
    }

    /// A direct commit's files count against the limit from when they land: a measure of the root that begins after
    /// the commit's check, while its files are written, may miss them, and leaves them counted until the next one.
    @Test
    void aDirectWriteThatLandsDuringAMeasureStaysCounted() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 1, 10);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 10_000_000L;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            store.directRows = 20;
            final AtomicLong measures = new AtomicLong();
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void wrote(final Path file, final long position, final ByteBuffer bytes) {
                    if (file.startsWith(root.resolve("m")) && measures.getAndIncrement() == 0L) {
                        store.storageUsage();
                    }
                }
            };
            try {
                insertText(store, "m", DAY1 + Retention.DAY_MICROS, 20, "x".repeat(1_000));
            } finally {
                StoreFiles.recorder = null;
            }
            assertThat(measures.get()).isPositive();
            // 20 texts of 1,000 bytes, each with its offset, and the other two columns
            assertThat(store.budget().admittedBytes()).isGreaterThanOrEqualTo(20_000L);
            assertThat(store.budget().applyingBytes()).isZero();
        }
    }

    /// A Parquet file from another writer can hold its text dictionary-encoded, its footer then recording the
    /// dictionary and its indices, not the values: an ATTACH of such a partition is checked by its values read, and
    /// refused at a limit its file and its footer fit; the file is a valid partition, as a higher limit attaches it.
    @Test
    void aDictionaryEncodedParquetAttachIsCheckedByItsValues() throws IOException {
        final long limit;
        final long total;
        final String text = "x".repeat(500);
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("p", List.of(
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.DAY, List.of(), 0L), false);
            insertText(store, "p", DAY1, 2_000, text);
            insertText(store, "p", DAY1 + Retention.DAY_MICROS, 10, "x");
            store.checkpoint("p");
            assertThat(sql(store, "ALTER TABLE p DETACH PARTITION LIST '2026-11-01' TO PARQUET")).isEqualTo(1);
            rewriteDictionaryEncoded(parquetFile(root.resolve("p")), 2_000, text);
            total = store.storageUsage().totalBytes();
            // the 1,000,000 bytes of text decoded do not fit; the file, its footer and 8 bytes a value would
            limit = total + 300_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            assertThatThrownBy(() -> sql(store, "ALTER TABLE p ATTACH PARTITION LIST '2026-11-01'"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(count(store, "p")).isEqualTo(10);
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, total + 4_000_000))) {
            assertThat(sql(store, "ALTER TABLE p ATTACH PARTITION LIST '2026-11-01'")).isEqualTo(1);
            assertThat(count(store, "p")).isEqualTo(2_010);
        }
    }

    /// A partition cdb detached to Parquet keeps its text in plain pages and a SYMBOL's values in a dictionary, so its
    /// decoded size is read from its footer: a symbol repeated in every row counts once, as the table keeps it once.
    @Test
    void aSymbolInACdbParquetPartitionCountsByItsDictionary() throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("s", List.of(
                    new ColumnDef("s", CdbType.SYMBOL),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.DAY, List.of(), 0L), false);
            final String symbol = "y".repeat(100);
            try (final TableWriter w = store.writer("s", WAIT_MILLIS)) {
                for (int i = 0; i < 2_000; i++) {
                    w.newRow(DAY1 + i * 1_000_000L);
                    w.putText(0, symbol);
                    w.putText(1, "value " + i);
                    w.endRow();
                }
                w.commit();
            }
            store.checkpoint("s");
            assertThat(sql(store, "ALTER TABLE s DETACH PARTITION LIST '2026-11-01' TO PARQUET")).isEqualTo(1);
            // the 2,000 symbols read one by one would be 200,000 bytes
            assertThat(ParquetFormats.installed().decodedBytes(parquetFile(root.resolve("s")))).isLessThan(100_000L);
        }
    }

    /// The DELETE mark belongs to the commit after it: a logged commit takes it away, so a truncate and longer rows in
    /// the next commit of the same writer are checked, and refused past the limit.
    @Test
    void aDeleteMarkEndsWithTheCommitAfterIt() {
        final long limit;
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("u", List.of(
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.NONE, List.of(), 0L), false);
            insert(store, "u", DAY1, 1_000);
            store.checkpoint("u");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final String text = "x".repeat(1_000);
            try (final TableWriter w = store.writer("u", WAIT_MILLIS)) {
                w.markDelete();
                w.newRow(DAY1 + 2_000 * 1_000_000L);
                w.putLong(0, -1L);
                w.putText(1, "one");
                w.endRow();
                w.commit();
                w.truncate();
                for (int i = 0; i < 999; i++) {
                    w.newRow(DAY1 + i * 1_000_000L);
                    w.putLong(0, i);
                    w.putText(1, text);
                    w.endRow();
                }
                assertThatThrownBy(w::commit).isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            }
            assertThat(count(store, "u")).isEqualTo(1_001);
        }
    }

    /// A DELETE whose write fails keeps its mark for the retry: through the embedded writer, a marked truncate and
    /// re-append whose first commit fails is retried at a limit far below its rows, and goes through.
    @Test
    void aFailedDeleteKeepsItsMarkForTheRetry() {
        final long limit;
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("u", List.of(
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.NONE, List.of(), 0L), false);
            insert(store, "u", DAY1, 2_000);
            store.checkpoint("u");
            limit = store.storageUsage().totalBytes() + 4_096;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            try (final TableWriter w = store.writer("u", WAIT_MILLIS)) {
                w.markDelete();
                w.truncate();
                for (int i = 1; i < 2_000; i++) {
                    w.newRow(DAY1 + i * 1_000_000L);
                    w.putLong(0, i);
                    w.putText(1, "value " + i);
                    w.endRow();
                }
                final AtomicBoolean failed = new AtomicBoolean();
                StoreFiles.recorder = new SilentRecorder() {
                    @Override
                    public void wrote(final Path file, final long position, final ByteBuffer bytes) {
                        if (file.startsWith(root.resolve("u")) && failed.compareAndSet(false, true)) {
                            throw new UncheckedIOException(new IOException("injected"));
                        }
                    }
                };
                try {
                    assertThatThrownBy(w::commit).hasRootCauseInstanceOf(IOException.class);
                } finally {
                    StoreFiles.recorder = null;
                }
                w.commit();
            }
            assertThat(count(store, "u")).isEqualTo(1_999);
        }
    }

    /// A partition membership change is a transaction of its own: a DELETE mark set before it ends with it, so a
    /// truncate and longer rows after it are checked, and refused past the limit.
    @Test
    void aDeleteMarkEndsWithAPartitionMembershipChange() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 100);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final String text = "x".repeat(1_000);
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                w.markDelete();
                assertThat(w.changePartitionMembership(PartitionAction.DETACH,
                        new long[] {DAY1 + Retention.DAY_MICROS})).isEqualTo(1L);
                w.truncate();
                for (int i = 0; i < 1_000; i++) {
                    w.newRow(DAY1 + i * 1_000_000L);
                    w.putLong(0, i);
                    w.putText(1, text);
                    w.endRow();
                }
                assertThatThrownBy(w::commit).isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            }
            assertThat(count(store, "m")).isEqualTo(100);
        }
    }

    /// A partition membership change ends a DELETE mark even when it moves no partition: a truncate and longer rows
    /// after it are checked, and refused past the limit.
    @Test
    void aDeleteMarkEndsWithAMembershipChangeThatMovesNothing() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 100);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final String text = "x".repeat(1_000);
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                w.markDelete();
                assertThat(w.changePartitionMembership(PartitionAction.DETACH,
                        new long[] {DAY1 + 7 * Retention.DAY_MICROS})).isZero();
                w.truncate();
                for (int i = 0; i < 1_000; i++) {
                    w.newRow(DAY1 + i * 1_000_000L);
                    w.putLong(0, i);
                    w.putText(1, text);
                    w.endRow();
                }
                assertThatThrownBy(w::commit).isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            }
            assertThat(count(store, "m")).isEqualTo(200);
        }
    }

    /// A membership change refused because a DELETE is pending leaves the DELETE as it was: its mark stays, and the
    /// DELETE then runs at a limit far below the rows it keeps.
    @Test
    void aRefusedMembershipChangeKeepsAPendingDeleteMark() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 2_000);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 4_096;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                w.markDelete();
                w.dropPartition(DAY1);
                for (int i = 1; i < 2_000; i++) {
                    w.newRow(DAY1 + i * 1_000_000L);
                    w.putLong(0, i);
                    w.putText(1, "value " + i);
                    w.endRow();
                }
                assertThatThrownBy(() -> w.changePartitionMembership(PartitionAction.DETACH,
                        new long[] {DAY1 + Retention.DAY_MICROS})).isInstanceOf(CdbException.class);
                w.commit();
            }
            assertThat(count(store, "m")).isEqualTo(3_999);
        }
    }

    /// A membership change refused for its arguments, with no DELETE pending, ends a DELETE mark as one that runs
    /// does: a truncate and longer rows after it are checked, and refused past the limit.
    @Test
    void aDeleteMarkEndsWithARefusedMembershipChange() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 100);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final String text = "x".repeat(1_000);
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                w.markDelete();
                assertThatThrownBy(() -> w.changePartitionMembership(PartitionAction.DROP, new long[] {DAY1}))
                        .isInstanceOf(CdbException.class);
                w.truncate();
                for (int i = 0; i < 1_000; i++) {
                    w.newRow(DAY1 + i * 1_000_000L);
                    w.putLong(0, i);
                    w.putText(1, text);
                    w.endRow();
                }
                assertThatThrownBy(w::commit).isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            }
            assertThat(count(store, "m")).isEqualTo(200);
        }
    }

    /// An import refused because a DELETE is pending leaves the DELETE as it was: its mark stays, and the DELETE then
    /// runs at a limit far below the rows it keeps.
    @Test
    void aRefusedImportKeepsAPendingDeleteMark() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 2_000);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 4_096;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                w.markDelete();
                w.dropPartition(DAY1);
                for (int i = 1; i < 2_000; i++) {
                    w.newRow(DAY1 + i * 1_000_000L);
                    w.putLong(0, i);
                    w.putText(1, "value " + i);
                    w.endRow();
                }
                assertThatThrownBy(() -> w.importDetachedParquet(null, ParquetPartition.Origin.CDB))
                        .isInstanceOf(CdbException.class);
                w.commit();
            }
            assertThat(count(store, "m")).isEqualTo(3_999);
        }
    }

    /// A membership change refused because rows are pending leaves the transaction as it was: its DELETE mark stays,
    /// so a drop after it commits with those rows at a limit far below them.
    @Test
    void aRefusedMembershipChangeKeepsTheMarkOfPendingRows() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 2_000);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 4_096;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                w.markDelete();
                for (int i = 1; i < 2_000; i++) {
                    w.newRow(DAY1 + 2 * Retention.DAY_MICROS + i * 1_000_000L);
                    w.putLong(0, i);
                    w.putText(1, "value " + i);
                    w.endRow();
                }
                assertThatThrownBy(() -> w.changePartitionMembership(PartitionAction.DETACH,
                        new long[] {DAY1 + Retention.DAY_MICROS})).isInstanceOf(CdbException.class);
                w.dropPartition(DAY1);
                w.commit();
            }
            assertThat(count(store, "m")).isEqualTo(3_999);
        }
    }

    /// An import is a transaction of its own: with nothing pending, it ends a DELETE mark even when it is refused, so
    /// a truncate and longer rows after it are checked, and refused past the limit.
    @Test
    void aDeleteMarkEndsWithAnImport() {
        final long limit;
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 100);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final String text = "x".repeat(1_000);
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                w.markDelete();
                assertThatThrownBy(() -> w.importDetachedParquet(null, ParquetPartition.Origin.CDB))
                        .isInstanceOf(CdbException.class);
                w.truncate();
                for (int i = 0; i < 1_000; i++) {
                    w.newRow(DAY1 + i * 1_000_000L);
                    w.putLong(0, i);
                    w.putText(1, text);
                    w.endRow();
                }
                assertThatThrownBy(w::commit).isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            }
            assertThat(count(store, "m")).isEqualTo(200);
        }
    }

    /// A column replacement pending is a change pending: a membership change or an import before its commit is
    /// refused, and the replacement then commits as it would have.
    @Test
    void aMembershipChangeIsRefusedWhileAReplacementIsPending() {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 10);
            store.checkpoint("m");
            seed(store, "n", 0, 0);
            insert(store, "n", DAY1 + 5 * Retention.DAY_MICROS, 10);
            store.checkpoint("n");
            assertThat(sql(store, "ALTER TABLE n DETACH PARTITION LIST '2026-11-06' TO PARQUET")).isEqualTo(1);
            try (final TableReader backup = store.backupReader("n");
                 final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                final ParquetPartition parquet = backup.parquetPartitions().getFirst();
                for (int i = 0; i < 10; i++) {
                    w.newRow(DAY1 + i * 1_000_000L);
                    w.putLong(0, -1L);
                    w.endRow();
                }
                w.replaceColumns(DAY1, new int[] {0});
                assertThatThrownBy(() -> w.changePartitionMembership(PartitionAction.DETACH,
                        new long[] {DAY1 + Retention.DAY_MICROS})).isInstanceOf(CdbException.class);
                assertThatThrownBy(() -> w.importDetachedParquet(parquet, ParquetPartition.Origin.CDB))
                        .isInstanceOf(CdbException.class);
                w.commit();
            }
            assertThat(count(store, "m")).isEqualTo(20);
            assertThat(sql(store, "UPDATE m SET l = -2 WHERE l = -1")).isEqualTo(10);
        }
    }

    /// A Parquet partition imported from another table, as a restore from a backup does, is a copy of its file: the
    /// import needs room for the file, and is refused when the free space cannot hold it.
    @Test
    void aParquetImportNeedsRoomForItsFile() throws IOException {
        try (final Store store = Store.open(root)) {
            seed(store, "m", 2, 2_000);
            seed(store, "n", 0, 0);
            store.checkpoint("m");
            assertThat(sql(store, "ALTER TABLE m DETACH PARTITION LIST '2026-11-01' TO PARQUET")).isEqualTo(1);
            try (final TableReader backup = store.backupReader("m")) {
                final ParquetPartition parquet = backup.parquetPartitions().getFirst();
                final long size = Files.size(parquet.file());
                final StorageBudget budget = store.budget();
                budget.reserveBytes = 1_024L;
                budget.usableBytes = () -> 1_024L + size / 2;
                try (final TableWriter w = store.writer("n", WAIT_MILLIS)) {
                    assertThatThrownBy(() -> w.importDetachedParquet(parquet, ParquetPartition.Origin.CDB))
                            .isInstanceOf(CdbException.class)
                            .hasMessageContaining("refuse write, the disk is nearly full");
                    budget.usableBytes = () -> PLENTY;
                    assertThat(w.importDetachedParquet(parquet, ParquetPartition.Origin.CDB)).isEqualTo(2_000L);
                }
            }
        }
    }

    // the one Parquet file under dir
    private static Path parquetFile(final Path dir) throws IOException {
        try (final Stream<Path> files = Files.walk(dir)) {
            final List<Path> found = files.filter(f -> f.getFileName().toString().endsWith(".parquet")).toList();
            assertThat(found).hasSize(1);
            return found.getFirst();
        }
    }

    // writes file again as another writer would, its schema and metadata kept, every text dictionary-encoded: the rows
    // insertText wrote from DAY1, rows of them, each with text
    private static void rewriteDictionaryEncoded(final Path file, final int rows, final String text)
            throws IOException {
        final MessageType schema;
        final Map<String, String> metadata;
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file))) {
            schema = reader.getFileMetaData().getSchema();
            metadata = reader.getFileMetaData().getKeyValueMetaData();
        }
        final Path copy = file.resolveSibling(file.getFileName() + ".copy");
        final SimpleGroupFactory groups = new SimpleGroupFactory(schema);
        try (final ParquetWriter<Group> writer = ExampleParquetWriter.builder(new LocalOutputFile(copy))
                .withConf(new PlainParquetConfiguration())
                .withType(schema)
                .withExtraMetaData(metadata)
                .withDictionaryEncoding(true)
                .build()) {
            for (int i = 0; i < rows; i++) {
                writer.write(groups.newGroup()
                        .append("l", (long) i)
                        .append("v", text)
                        .append("ts", DAY1 + i * 1_000_000L));
            }
        }
        Files.move(copy, file, StandardCopyOption.REPLACE_EXISTING);
    }

    private static boolean suspended(final Store store, final String table) {
        for (final WalStatus status : store.walStatus()) {
            if (status.table().equals(table)) {
                return status.suspended();
            }
        }
        throw new AssertionError("no table " + table);
    }

    // a table of days partitions, each of rows rows: ts, l (the row's number), v (text)
    private static void seed(final Store store, final String table, final int days, final int rows) {
        store.create(new TableDef(table, List.of(
                new ColumnDef("l", CdbType.LONG),
                new ColumnDef("v", CdbType.VARCHAR),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.DAY, List.of(), 0L), false);
        for (int d = 0; d < days; d++) {
            insert(store, table, DAY1 + d * Retention.DAY_MICROS, rows);
        }
    }

    // rows rows from fromMicros, one a second, in one commit
    private static void insert(final Store store, final String table, final long fromMicros, final int rows) {
        try (final TableWriter w = store.writer(table, WAIT_MILLIS)) {
            for (int i = 0; i < rows; i++) {
                w.newRow(fromMicros + i * 1_000_000L);
                w.putLong(0, i);
                w.putText(1, "value " + i);
                w.endRow();
            }
            w.commit();
        }
    }

    // rows arrays of elements elements into table a, a second apart, in one commit
    private static void insertArrays(final Store store, final int rows, final int elements) {
        try (final TableWriter w = store.writer("a", WAIT_MILLIS)) {
            for (int i = 0; i < rows; i++) {
                w.newRow(DAY1 + i * 1_000_000L);
                w.putLongArray(1, new long[elements]);
                w.endRow();
            }
            w.commit();
        }
    }

    // rows rows from fromMicros, one a second, each with text as v, in one commit
    private static void insertText(
            final Store store,
            final String table,
            final long fromMicros,
            final int rows,
            final String text
    ) {
        try (final TableWriter w = store.writer(table, WAIT_MILLIS)) {
            for (int i = 0; i < rows; i++) {
                w.newRow(fromMicros + i * 1_000_000L);
                w.putLong(0, i);
                w.putText(1, text);
                w.endRow();
            }
            w.commit();
        }
    }

    // rows rows of distinct 8-character symbols from DAY1, one a second, in one commit
    private static void insertSymbols(final Store store, final String table, final int rows) {
        try (final TableWriter w = store.writer(table, WAIT_MILLIS)) {
            for (int i = 0; i < rows; i++) {
                w.newRow(DAY1 + i * 1_000_000L);
                w.putText(0, String.format("k%07d", i));
                w.endRow();
            }
            w.commit();
        }
    }

    // insert, retried with a doubling pause while the limit refuses it, for at most 10 s
    private static void insertEventually(final Store store, final String table, final long fromMicros, final int rows) {
        final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
        long pauseMillis = 10L;
        while (true) {
            try {
                insert(store, table, fromMicros, rows);
                return;
            } catch (final CdbException e) {
                if (System.nanoTime() - deadlineNanos > 0L) {
                    throw e;
                }
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(pauseMillis));
            pauseMillis = Math.min(pauseMillis * 2L, 500L);
        }
    }

    // what the root of a store without tables takes
    private long emptyBytes() {
        try (final Store store = Store.open(root)) {
            return store.storageUsage().totalBytes();
        }
    }

    private static long count(final Store store, final String table) {
        try (final TableReader r = store.reader(table)) {
            return r.rowCount();
        }
    }

    // runs sql as a client's statement runs; its update count
    private static long sql(final Store store, final String sql) {
        final Plan plan = Planner.plan(Parser.parse(sql), store::def, NOW_MICROS);
        return Executor.execute((Plan.Change) plan, store, NOW_MICROS);
    }

    // the bytes of the distinct files under dir, a hard-linked file once
    private static long distinctBytes(final Path dir) throws IOException {
        final Set<Object> seen = new HashSet<>();
        long bytes = 0L;
        try (final Stream<Path> files = Files.walk(dir)) {
            for (final Path file : files.toList()) {
                final BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (!a.isDirectory() && (a.fileKey() == null || seen.add(a.fileKey()))) {
                    bytes += a.size();
                }
            }
        }
        return bytes;
    }

    // the bytes of the files in the older of day 1's two version folders that the newer one does not link
    private static long unsharedBytesOfOldestDay1(final Path dir) throws IOException {
        final Map<String, Path> day1 = new HashMap<>();
        try (final Stream<Path> folders = Files.list(dir)) {
            for (final Path folder : folders.filter(Files::isDirectory).toList()) {
                final String name = folder.getFileName().toString();
                if (name.startsWith("2026-11-01.")) {
                    day1.put(name, folder);
                }
            }
        }
        assertThat(day1).hasSize(2);
        final List<String> names = day1.keySet().stream()
                .sorted((a, b) -> Long.compare(txn(a), txn(b))).toList();
        final Set<Object> newer = new HashSet<>();
        try (final Stream<Path> files = Files.list(day1.get(names.get(1)))) {
            for (final Path file : files.toList()) {
                newer.add(Files.readAttributes(file, BasicFileAttributes.class).fileKey());
            }
        }
        long bytes = 0L;
        try (final Stream<Path> files = Files.list(day1.get(names.get(0)))) {
            for (final Path file : files.toList()) {
                final BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
                if (!newer.contains(a.fileKey())) {
                    bytes += a.size();
                }
            }
        }
        return bytes;
    }

    private static long txn(final String folder) {
        return Long.parseLong(folder.substring(folder.indexOf('.') + 1));
    }

    /// A recorder that fails every write under one table's folder to a file whose name ends with a suffix, as a full
    /// disk fails it: an `Error`, as the applier suspends a table after one.
    private static final class FailingWrites extends SilentRecorder {

        private final Path folder;
        private final String suffix;

        private FailingWrites(final Path folder, final String suffix) {
            this.folder = folder;
            this.suffix = suffix;
        }

        @Override
        public void wrote(final Path file, final long position, final ByteBuffer bytes) {
            if (file.startsWith(folder) && file.getFileName().toString().endsWith(suffix)) {
                throw new OutOfMemoryError("injected");
            }
        }
    }
}
