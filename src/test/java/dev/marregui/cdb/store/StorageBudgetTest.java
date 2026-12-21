package dev.marregui.cdb.store;

import java.io.IOException;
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
import java.util.concurrent.locks.LockSupport;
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

    /// A partitioned UPDATE is checked per partition by the size of its new files: one that would pass the limit is
    /// refused and the values stay as they were, before and after a reopen.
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

    /// Commits answered from the log while the applier is behind count against the free space: with the applier
    /// paused, commits are refused once the queued rows, twice the next commit and the reserve no longer fit, so the
    /// space the applier needs stays free. A drop of the free space after the commits were answered does not stop
    /// their apply: the applier is never refused, and every answered row becomes readable.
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
                    refusedAt = store.applier().queuedBytes();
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

    /// An UPDATE of a table without partitions writes the whole table anew, so it is checked by the table's size before
    /// it starts: refused when that would pass the limit, the rows unchanged.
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
}
