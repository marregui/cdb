package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.wal.RowBlock;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The bound on what a store's symbol dictionaries hold: past it a row that brings its column a new value is refused
/// before it is logged, on every route that writes rows, while rows of known values, renames, replays and opens go
/// on; and what a dropped column or table held counts no more.
class SymbolBudgetTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long NOW_MICROS = DAY1 + 10L * Retention.DAY_MICROS;
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // any key at all is over it
    private static final long NOTHING = 1L;

    /// The recorder a test leaves is gone before the next.
    @AfterEach
    void clearRecorder() {
        StoreFiles.recorder = null;
    }

    /// INSERT, INSERT from a query and UPDATE refuse a value new to its column, naming the table, the column, the
    /// bytes, the limit and the type to use, and leave neither a row nor a suspended table; known values and NULL go
    /// in; the count includes the rows of a statement refused whole.
    @Test
    void sqlRefusesNewValuesAlone(@TempDir final Path root) {
        final long liveBefore = RowBlock.liveBytes();
        try (final Store store = seeded(root)) {
            assertRefused(store, () -> sql(store, "INSERT INTO m VALUES ('2026-11-01T01', 'new', 2)"));
            assertRefused(store, () -> sql(store, "INSERT INTO m VALUES ('2026-11-01T01', 'a', 2),"
                    + " ('2026-11-01T01', 'new', 3)"));
            assertRefused(store, () -> sql(store, "INSERT INTO m SELECT ts, 'new', n FROM m"));
            assertRefused(store, () -> sql(store, "UPDATE m SET s = 'new' WHERE n = 1"));
            assertThat(read(store, "m")).containsExactly(DAY1 + "|\"a\"|1", (DAY1 + 1L) + "|\"b\"|1");

            sql(store, "INSERT INTO m VALUES ('2026-11-02', 'b', 2), ('2026-11-02', NULL, 3)");
            sql(store, "UPDATE m SET s = 'b' WHERE n = 1");
            assertThat(read(store, "m")).hasSize(4).noneMatch(row -> row.contains("\"a\""));
            assertThat(store.health().suspendedTables()).isZero();
        }
        assertThat(RowBlock.liveBytes()).isEqualTo(liveBefore);
    }

    /// An appender's refused row is dropped alone, whether its column is there or the row would add it: the rows
    /// before and after it are committed by the flush they share.
    @Test
    void anAppenderDropsTheRefusedRowAlone(@TempDir final Path root) {
        try (final Store store = seeded(root)) {
            try (final CdbAppender appender = store.appender()) {
                appender.table("m").symbol("s", "a").longColumn("n", 5L).at(DAY1 + 5L);
                assertRefused(store, () -> appender.table("m").symbol("s", "new").longColumn("n", 6L).at(DAY1 + 6L));
                assertThatThrownBy(() -> appender.table("m").symbol("added", "new").longColumn("n", 6L).at(DAY1 + 6L))
                        .isInstanceOf(CdbException.class).hasMessageContaining("column=added");
                appender.table("m").symbol("s", "b").longColumn("n", 7L).at(DAY1 + 7L);
                appender.flush();
            }
            assertThat(store.def("m").columnIndex("added")).isNegative();
            assertThat(read(store, "m")).hasSize(4).endsWith((DAY1 + 5L) + "|\"a\"|5", (DAY1 + 7L) + "|\"b\"|7");
        }
    }

    /// A value of a commit already answered is known although the applier has not reached it: the row that repeats it
    /// waits for the applier, then goes in.
    @Test
    void aValueAnsweredButNotAppliedIsKnown(@TempDir final Path root) throws Exception {
        try (final Store store = seeded(root)) {
            store.symbolBudget.limitBytes(Long.MAX_VALUE);
            store.applierPaused = true;
            sql(store, "INSERT INTO m VALUES ('2026-11-02', 'late', 2)");
            store.symbolBudget.limitBytes(NOTHING);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread insert = Thread.ofPlatform().name("symbol-budget-test-insert").start(() -> {
                try {
                    sql(store, "INSERT INTO m VALUES ('2026-11-03', 'late', 3)");
                } catch (final Throwable t) {
                    failure.set(t);
                }
            });
            final long startNanos = System.nanoTime();
            // the insert waits for the applier, or ended: refused
            while (insert.getState() != Thread.State.TIMED_WAITING && insert.isAlive()) {
                assertThat(System.nanoTime() - startNanos).isLessThan(TimeUnit.SECONDS.toNanos(5L));
                LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100L));
            }
            store.applierPaused = false;
            assertThat(insert.join(Duration.ofSeconds(20L))).isTrue();
            assertThat(failure.get()).isNull();
            assertThat(read(store, "m")).hasSize(4);
        }
    }

    /// ATTACH of a Parquet partition from another table refuses a value its column lacks and leaves the partition
    /// detached; under the bound it attaches.
    @Test
    void anAttachOfForeignParquetIsRefused(@TempDir final Path scratch) {
        try (final Store from = seeded(scratch.resolve("from")); final Store to = seeded(scratch.resolve("to"))) {
            from.symbolBudget.limitBytes(Long.MAX_VALUE);
            sql(from, "INSERT INTO m VALUES ('2026-11-02', 'foreign', 2)");
            final long day2 = DAY1 + Retention.DAY_MICROS;
            try (final TableWriter w = from.writer("m", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {day2});
            }
            try (final TableReader source = from.backupReader("m"); final TableWriter w = to.writer("m", WAIT_MILLIS)) {
                w.importDetachedParquet(source.parquetPartitions().getFirst(), ParquetPartition.Origin.CDB);
                assertRefused(to, () -> w.changePartitionMembership(PartitionAction.ATTACH, new long[] {day2}));
            }
            assertThat(read(to, "m")).hasSize(2);
            to.symbolBudget.limitBytes(Long.MAX_VALUE);
            try (final TableWriter w = to.writer("m", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {day2});
            }
            assertThat(read(to, "m")).hasSize(3).endsWith(day2 + "|\"foreign\"|2");
        }
    }

    /// An ATTACH that begins under the bound is not refused half way, though its values pass it: it attaches whole, and
    /// the next new value is refused.
    @Test
    void anAttachBegunUnderTheBoundIsWhole(@TempDir final Path scratch) {
        try (final Store from = seeded(scratch.resolve("from")); final Store to = seeded(scratch.resolve("to"))) {
            from.symbolBudget.limitBytes(Long.MAX_VALUE);
            sql(from, "INSERT INTO m SELECT '2026-11-02'::TIMESTAMP, 'id' || x, x FROM long_sequence(100)");
            final long day2 = DAY1 + Retention.DAY_MICROS;
            try (final TableWriter w = from.writer("m", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {day2});
            }
            try (final TableReader source = from.backupReader("m"); final TableWriter w = to.writer("m", WAIT_MILLIS)) {
                w.importDetachedParquet(source.parquetPartitions().getFirst(), ParquetPartition.Origin.CDB);
                to.symbolBudget.limitBytes(to.symbolBudget.usedBytes() + 1L);
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {day2});
            }
            assertThat(read(to, "m")).hasSize(102);
            to.symbolBudget.limitBytes(NOTHING);
            assertRefused(to, () -> sql(to, "INSERT INTO m VALUES ('2026-11-03', 'new', 2)"));
        }
    }

    /// While the applier stands still, the rows of new values that follow a wait that timed out are refused at once,
    /// not after a wait each.
    @Test
    void oneWaitForTheApplierIsEnough(@TempDir final Path root) {
        try (final Store store = seeded(root)) {
            store.readWaitNanos = TimeUnit.MILLISECONDS.toNanos(500L);
            store.symbolBudget.limitBytes(Long.MAX_VALUE);
            store.applierPaused = true;
            sql(store, "INSERT INTO m VALUES ('2026-11-02', 'late', 2)");
            store.symbolBudget.limitBytes(NOTHING);
            final long startNanos = System.nanoTime();
            try (final CdbAppender appender = store.appender()) {
                for (int i = 0; i < 20; i++) {
                    final String value = "new" + i;
                    assertThatThrownBy(() -> appender.table("m").symbol("s", value).longColumn("n", 6L).at(DAY1))
                            .isInstanceOf(CdbException.class);
                }
            }
            assertThat(System.nanoTime() - startNanos).as("nanoseconds, a wait each is 10 s")
                    .isLessThan(TimeUnit.SECONDS.toNanos(5L));
            store.applierPaused = false;
        }
    }

    /// An Error in a rename leaves the values counted once, and dropping the table gives them back.
    @Test
    void anErrorInARenameCountsTheValuesOnce(@TempDir final Path root) {
        try (final Store store = seeded(root)) {
            final long one = store.symbolBudget.usedBytes();
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void forcing(final Path path) {
                    if (path.endsWith("t.sym")) {
                        assertThat(store.symbolBudget.usedBytes()).as("while it runs").isEqualTo(one);
                        throw new OutOfMemoryError("injected");
                    }
                }
            };
            assertThatThrownBy(() -> sql(store, "ALTER TABLE m RENAME COLUMN s TO t"))
                    .isInstanceOf(OutOfMemoryError.class);
            StoreFiles.recorder = null;
            assertThat(store.symbolBudget.usedBytes()).isEqualTo(one);
            sql(store, "DROP TABLE m");
            assertThat(store.symbolBudget.usedBytes()).isZero();
        }
    }

    /// A rename moves the values it has and is not refused; a rename leaves the count as it was, and dropping the
    /// column, then the table, takes back what each held.
    @Test
    void droppedColumnsAndTablesGiveTheirBytesBack(@TempDir final Path root) {
        try (final Store store = seeded(root)) {
            final long one = store.symbolBudget.usedBytes();
            assertThat(one).isPositive();
            sql(store, "ALTER TABLE m RENAME COLUMN s TO t");
            assertThat(store.symbolBudget.usedBytes()).isEqualTo(one);
            store.symbolBudget.limitBytes(Long.MAX_VALUE);
            sql(store, "CREATE TABLE other (s SYMBOL)");
            sql(store, "INSERT INTO other VALUES ('x')");
            assertThat(read(store, "other")).hasSize(1);
            assertThat(store.symbolBudget.usedBytes()).isGreaterThan(one);
            sql(store, "DROP TABLE other");
            assertThat(store.symbolBudget.usedBytes()).isEqualTo(one);
            sql(store, "ALTER TABLE m DROP COLUMN t");
            assertThat(store.symbolBudget.usedBytes()).isZero();
        }
    }

    /// The values a replayed log brings count: a copy of an open store's files, its rows in the log alone, opens with
    /// every row, and past the bound then takes no other new value.
    @Test
    void whatAReplayBringsCounts(@TempDir final Path scratch) throws Exception {
        final Path live = scratch.resolve("live");
        final Path copy = scratch.resolve("copy");
        try (final Store store = seeded(live)) {
            store.symbolBudget.limitBytes(Long.MAX_VALUE);
            store.applierPaused = true;
            sql(store, "INSERT INTO m VALUES ('2026-11-02', 'logged', 2)");
            copyTree(live, copy);
            store.applierPaused = false;
        }
        assertThat(Files.size(copy.resolve("m").resolve("_wal"))).isPositive();
        try (final Store store = Store.open(copy)) {
            store.symbolBudget.limitBytes(NOTHING);
            assertThat(read(store, "m")).hasSize(3);
            assertThat(store.symbolBudget.full()).isTrue();
            assertRefused(store, () -> sql(store, "INSERT INTO m VALUES ('2026-11-03', 'new', 2)"));
        }
    }

    /// Memory running out while a table's log is replayed leaves that table degraded, its reason naming the heap,
    /// and the others open; the next open reads all of it.
    @Test
    void memoryRunningOutInAReplayDegradesThatTable(@TempDir final Path scratch) throws Exception {
        final long liveBefore = RowBlock.liveBytes();
        final Path copy = logged(scratch);
        StoreFiles.recorder = failing(copy, new OutOfMemoryError("injected"));
        try (final Store store = Store.open(copy)) {
            StoreFiles.recorder = null;
            assertThatThrownBy(() -> read(store, "m")).isInstanceOf(CdbException.class)
                    .hasStackTraceContaining("a larger heap may open it [table=m, maxHeapBytes=");
            sql(store, "INSERT INTO healthy VALUES ('2026-11-02', 'c', 2)");
            assertThat(read(store, "healthy")).hasSize(2);
            assertThat(store.symbolBudget.usedBytes()).isPositive();
            assertThat(store.health().degraded()).isTrue();
        }
        try (final Store store = Store.open(copy)) {
            assertThat(read(store, "m")).hasSize(1);
            assertThat(store.health().degraded()).isFalse();
        }
        assertThat(RowBlock.liveBytes()).isEqualTo(liveBefore);
    }

    /// Any other Error ends the open.
    @Test
    void anotherErrorEndsTheOpen(@TempDir final Path scratch) throws Exception {
        final Path copy = logged(scratch);
        StoreFiles.recorder = failing(copy, new StackOverflowError("injected"));
        assertThatThrownBy(() -> Store.open(copy).close()).isInstanceOf(StackOverflowError.class);
        StoreFiles.recorder = null;
        try (final Store store = Store.open(copy)) {
            assertThat(read(store, "m")).hasSize(1);
        }
    }

    // a copy of a store with the tables healthy and m, one row each, m's in its log alone
    private static Path logged(final Path scratch) throws Exception {
        final Path live = scratch.resolve("live");
        final Path copy = scratch.resolve("copy");
        try (final Store store = Store.open(live)) {
            for (final String table : List.of("healthy", "m")) {
                sql(store, "CREATE TABLE " + table
                        + " (ts TIMESTAMP, s SYMBOL, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            }
            store.applierPaused = true;
            sql(store, "INSERT INTO healthy VALUES ('2026-11-01', 'a', 1)");
            sql(store, "INSERT INTO m VALUES ('2026-11-01', 'a', 1)");
            copyTree(live, copy);
            store.applierPaused = false;
        }
        return copy;
    }

    // the files of a store as they are now, as a killed process leaves them
    static void copyTree(final Path from, final Path to) throws IOException {
        try (final Stream<Path> paths = Files.walk(from)) {
            for (final Path path : paths.filter(p -> !p.endsWith("_lock")).toList()) {
                Files.copy(path, to.resolve(from.relativize(path)));
            }
        }
    }

    // throws error where the replay of table m under root writes its first partition folder
    private static SilentRecorder failing(final Path root, final Error error) {
        return new SilentRecorder() {
            @Override
            public void created(final Path path) {
                if (path.startsWith(root.resolve("m")) && Files.isDirectory(path)) {
                    throw error;
                }
            }
        };
    }

    // a store with table m of two rows, values a and b, whose budget is full
    private static Store seeded(final Path root) {
        final Store store = Store.open(root);
        sql(store, "CREATE TABLE m (ts TIMESTAMP, s SYMBOL, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
        sql(store, "INSERT INTO m VALUES ('2026-11-01', 'a', 1), ('2026-11-01T00:00:00.000001Z', 'b', 1)");
        assertThat(read(store, "m")).hasSize(2);
        store.symbolBudget.limitBytes(NOTHING);
        return store;
    }

    private static void assertRefused(final Store store, final ThrowingCallable write) {
        assertThatThrownBy(write).isInstanceOf(CdbException.class).hasStackTraceContaining("VARCHAR [table=m,"
                + " column=s, bytes=" + store.symbolBudget.usedBytes() + ", limit=" + NOTHING + ']');
    }

    private static List<String> read(final Store store, final String table) {
        try (final TableReader reader = store.reader(table)) {
            return rows(reader);
        }
    }

    // runs sql as a client's statement runs; its update count
    private static long sql(final Store store, final String sql) {
        final Plan plan = Planner.plan(Parser.parse(sql), store::def, NOW_MICROS);
        return Executor.execute((Plan.Change) plan, store, NOW_MICROS);
    }
}
