package dev.marregui.cdb.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.exec.Executor;
import dev.marregui.cdb.plan.Plan;
import dev.marregui.cdb.plan.Planner;
import dev.marregui.cdb.sql.Parser;

import static dev.marregui.cdb.store.StoreRows.micros;
import static dev.marregui.cdb.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    /// After an UPDATE of one day while a reader holds the version before, the table's bytes split into the versions
    /// its committed state names, the older version and the log; each file counts once, so the older version's bytes
    /// are only those of the files it does not share with the newer one; and the parts add up to the bytes of the
    /// table folder's distinct files.
    @Test
    void usageCountsASharedFileOnceInTheNewerVersion() throws IOException {
        try (Store store = Store.open(root)) {
            seed(store, "m", 3, 1_000);
            store.checkpoint("m");
            try (TableReader held = store.reader("m")) {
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
        try (Store store = Store.open(root)) {
            seed(store, "m", 4, 2_000);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 4_096;
        }
        try (Store store = Store.open(root, new StoreOptions(0L, limit))) {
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

    /// A partitioned UPDATE is checked at its commit by the new files of every partition it rewrites: one that would
    /// pass the limit is refused and the values stay as they were, before and after a reopen.
    @Test
    void aLimitRefusesAnUpdateWhoseNewFilesWouldPassIt() {
        final long limit;
        try (Store store = Store.open(root)) {
            seed(store, "m", 2, 2_000);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 1_024;
        }
        try (Store store = Store.open(root, new StoreOptions(0L, limit))) {
            assertThatThrownBy(() -> sql(store, "UPDATE m SET l = -1 WHERE ts < '2026-11-02'"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(sql(store, "UPDATE m SET l = -1 WHERE l = -1")).isZero();
        }
        try (Store store = Store.open(root); TableReader r = store.reader("m")) {
            assertThat(rows(r)).hasSize(4_000).noneMatch(row -> row.contains("|-1|"));
        }
    }

    /// With little free space, a commit is refused before it is logged, and the table is not suspended: reads go on,
    /// and once space is back, commits are taken again.
    @Test
    void littleFreeSpaceRefusesACommitAndKeepsTheTableWorking() {
        try (Store store = Store.open(root)) {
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

    /// Commits answered from the log while the applier is behind count against the free space, by the bytes their
    /// applies will write: with the applier paused, commits are refused once those, twice the next commit and the
    /// reserve no longer fit, so the space the applier needs stays free. A drop of the free space after the commits
    /// were answered does not stop their apply: the applier is never refused, and every answered row becomes readable.
    @Test
    void queuedCommitsCountAgainstFreeSpaceAndAreAlwaysApplied() {
        try (Store store = Store.open(root)) {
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
                } catch (final CdbException e) {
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
        try (Store store = Store.open(root)) {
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

    /// A row at the partition's last timestamp on a table with dedup keys may replace a row, so the apply writes the
    /// partition anew; so does any row into a partition that lacks a column added since. Each needs free space for the
    /// partition, and is refused without it.
    @Test
    void everyRowThatRewritesItsPartitionNeedsSpaceForIt() {
        try (Store store = Store.open(root)) {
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
        try (Store store = Store.open(root)) {
            store.create(new TableDef("u", List.of(
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.NONE, List.of(), 0L), false);
            insert(store, "u", DAY1, 4_000);
            store.checkpoint("u");
            limit = store.storageUsage().totalBytes() + 4_096;
        }
        try (Store store = Store.open(root, new StoreOptions(0L, limit))) {
            assertThatThrownBy(() -> sql(store, "UPDATE u SET l = -1"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            try (TableReader r = store.reader("u")) {
                assertThat(rows(r)).hasSize(4_000).noneMatch(row -> row.contains("|-1|"));
            }
        }
    }

    /// At the limit, an ATTACH of a partition kept as Parquet, which writes its column files, is refused; an ATTACH of
    /// one detached in column files writes nothing and goes through.
    @Test
    void aLimitRefusesAParquetAttachButNotANativeOne() {
        final long limit;
        try (Store store = Store.open(root)) {
            seed(store, "m", 2, 2_000);
            store.checkpoint("m");
            assertThat(sql(store, "ALTER TABLE m DETACH PARTITION LIST '2026-11-01' TO PARQUET")).isEqualTo(1);
            assertThat(sql(store, "ALTER TABLE m DETACH PARTITION LIST '2026-11-02'")).isEqualTo(1);
            limit = store.storageUsage().totalBytes() + 1_024;
        }
        try (Store store = Store.open(root, new StoreOptions(0L, limit))) {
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
        try (Store store = Store.open(root)) {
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

    /// An UPDATE of several partitions writes all their new columns at one commit, so it is checked by their sum: one
    /// whose partitions each fit the free space, but not together, is refused, and the values stay as they were.
    @Test
    void aPartitionedUpdateIsCheckedByAllItsPartitionsTogether() {
        try (Store store = Store.open(root)) {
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
        try (Store store = Store.open(root)) {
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
        try (Store store = Store.open(root, new StoreOptions(0L, limit))) {
            assertThatThrownBy(() -> sql(store, "UPDATE u SET v = '" + "x".repeat(500) + "'"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            try (TableReader r = store.reader("u")) {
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
        try (Store store = Store.open(root)) {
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
        try (Store store = Store.open(root, new StoreOptions(0L, limit))) {
            assertThatThrownBy(() -> sql(store, "ALTER TABLE p ATTACH PARTITION LIST '2026-11-01'"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(LIMIT);
            assertThat(count(store, "p")).isEqualTo(10);
        }
        try (Store store = Store.open(root, new StoreOptions(0L, total + 4_000_000))) {
            assertThat(sql(store, "ALTER TABLE p ATTACH PARTITION LIST '2026-11-01'")).isEqualTo(1);
            assertThat(count(store, "p")).isEqualTo(2_010);
        }
    }

    /// What the applier wrote for queued commits counts against the limit from when it lands until the next walk, as
    /// an admission does: bytes landed and a commit that each fit the room left, but not together, see it refused.
    @Test
    void landedBytesCountUntilTheNextWalk() {
        final long limit;
        try (Store store = Store.open(root)) {
            seed(store, "m", 1, 100);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (Store store = Store.open(root, new StoreOptions(0L, limit))) {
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
        try (Store store = Store.open(root)) {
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
        try (Store store = Store.open(root)) {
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
        try (Store store = Store.open(root)) {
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
        try (Store store = Store.open(root)) {
            seed(store, "m", 1, 50_000);
            store.checkpoint("m");
            // room for the partition written anew, plus 200,000 bytes
            limit = 2 * store.storageUsage().totalBytes() + 200_000;
        }
        try (Store store = Store.open(root, new StoreOptions(0L, limit))) {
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
        try (Store store = Store.open(root)) {
            seed(store, "m", 1, 50_000);
            store.checkpoint("m");
            // room for the partition written anew, plus 200,000 bytes
            limit = 2 * store.storageUsage().totalBytes() + 200_000;
        }
        try (Store store = Store.open(root, new StoreOptions(0L, limit))) {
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
        try (Store store = Store.open(root)) {
            seed(store, "m", 1, 10);
            store.checkpoint("m");
            final Path folder = root.resolve("m");
            StoreFiles.recorder = new FailingWrites(folder, ".d");
            try {
                insert(store, "m", DAY1 + Retention.DAY_MICROS, 100);
                final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
                long pauseNanos = TimeUnit.MICROSECONDS.toNanos(100L);
                while (!suspended(store, "m") && System.nanoTime() - deadlineNanos < 0L) {
                    LockSupport.parkNanos(pauseNanos);
                    pauseNanos = Math.min(2L * pauseNanos, TimeUnit.MILLISECONDS.toNanos(50L));
                }
                assertThat(suspended(store, "m")).isTrue();
                assertThat(store.queuedDiskBytes()).isZero();
            } finally {
                StoreFiles.recorder = null;
            }
        }
    }

    /// A symbol new to the table writes its 4-byte key and, in the dictionary, its UTF-8 bytes and their 4-byte length:
    /// 1,000 distinct symbols that fit the free space at 4 bytes plus their text are refused at 8 plus their text.
    @Test
    void aNewSymbolNeedsRoomForItsKeyAndDictionaryEntry() {
        try (Store store = Store.open(root)) {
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
        try (Store store = Store.open(root)) {
            seed(store, "m", 1, 100);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (Store store = Store.open(root, new StoreOptions(0L, limit))) {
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
        try (Store store = Store.open(root)) {
            seed(store, "m", 1, 10);
            store.applierPaused = true;
            final AtomicLong duringLogWrite = new AtomicLong(-1L);
            StoreFiles.recorder = new Recording() {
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
        try (Store store = Store.open(root)) {
            seed(store, "m", 1, 100);
            store.checkpoint("m");
            limit = store.storageUsage().totalBytes() + 100_000;
        }
        try (Store store = Store.open(root, new StoreOptions(0L, limit))) {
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
        try (TableWriter w = store.writer(table, WAIT_MILLIS)) {
            for (int i = 0; i < rows; i++) {
                w.newRow(fromMicros + i * 1_000_000L);
                w.putLong(0, i);
                w.putText(1, "value " + i);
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
        try (TableWriter w = store.writer(table, WAIT_MILLIS)) {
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
        try (TableWriter w = store.writer(table, WAIT_MILLIS)) {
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

    private static long count(final Store store, final String table) {
        try (TableReader r = store.reader(table)) {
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
        try (Stream<Path> files = Files.walk(dir)) {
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
        try (Stream<Path> folders = Files.list(dir)) {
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
        try (Stream<Path> files = Files.list(day1.get(names.get(1)))) {
            for (final Path file : files.toList()) {
                newer.add(Files.readAttributes(file, BasicFileAttributes.class).fileKey());
            }
        }
        long bytes = 0L;
        try (Stream<Path> files = Files.list(day1.get(names.get(0)))) {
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

    /// A recorder that sees nothing; a test overrides the operation it watches or fails.
    private static class Recording implements StoreFiles.Recorder {

        @Override
        public void created(final Path path) {
        }

        @Override
        public void wrote(final Path file, final long position, final ByteBuffer bytes) {
        }

        @Override
        public void truncated(final Path file, final long size) {
        }

        @Override
        public void forcing(final Path file) {
        }

        @Override
        public void folderForcing(final Path folder) {
        }

        @Override
        public void moved(final Path from, final Path to) {
        }

        @Override
        public void deleted(final Path path) {
        }
    }

    /// A recorder that fails every write under one table's folder to a file whose name ends with a suffix, as a full
    /// disk fails it: an `Error`, as the applier suspends a table after one.
    private static final class FailingWrites extends Recording {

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
