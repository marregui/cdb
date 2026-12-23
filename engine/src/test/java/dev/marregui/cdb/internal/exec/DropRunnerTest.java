package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.StoreHooks;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [DropRunner] on a store in a temporary folder: TRUNCATE, DROP PARTITION and DROP TABLE planned from SQL and run
/// directly on the [Store]; the table set up and read back through [Cdb], each in its own open of the folder.
class DropRunnerTest {

    // a fixed now(): no test here compares with it
    private static final long NOW_MICROS = 0;
    // a read lag no test outlasts: a reader never waits for the commits the held applier queues
    private static final long LAG_MILLIS = 3_600_000L;

    private static final String THREE_DAYS = "INSERT INTO t VALUES ('2026-11-14T10:00:00.000000Z', 1),"
            + " ('2026-11-14T20:00:00.000000Z', 2), ('2026-11-15T10:00:00.000000Z', 3),"
            + " ('2026-11-16T10:00:00.000000Z', 4)";

    @TempDir
    private Path root;

    /// TRUNCATE removes every row and says how many; the table stays and takes rows again.
    @Test
    void truncateRemovesEveryRow() {
        sql("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY", THREE_DAYS);
        try (final Store store = Store.open(root)) {
            assertThat(DropRunner.truncate((Plan.Truncate) plan(store, "TRUNCATE TABLE t"), store)).isEqualTo(4);
            assertThat(DropRunner.truncate((Plan.Truncate) plan(store, "TRUNCATE TABLE t"), store)).isZero();
        }
        assertThat(select("SELECT count() FROM t")).containsExactly("0");
        sql("INSERT INTO t VALUES ('2026-11-17T10:00:00.000000Z', 5)");
        assertThat(select("SELECT * FROM t")).containsExactly("2026-11-17T10:00:00Z|5");
    }

    /// DROP PARTITION LIST drops the named partitions and counts them; a name with no partition drops nothing.
    @Test
    void dropPartitionListDropsTheNamedPartitions() {
        sql("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY", THREE_DAYS);
        assertThat(dropPartitions("ALTER TABLE t DROP PARTITION LIST '2026-11-14', '2026-11-16'")).isEqualTo(2);
        assertThat(select("SELECT * FROM t")).containsExactly("2026-11-15T10:00:00Z|3");
        assertThat(dropPartitions("ALTER TABLE t DROP PARTITION LIST '2026-10-01'")).isZero();
        assertThat(select("SELECT x FROM t")).containsExactly("3");
    }

    /// EXPLAIN distinguishes changes to partition membership from dropping attached partitions.
    @Test
    void explainsPartitionActions() {
        sql("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
        final String suffix = " t [2026-11-14T00:00:00Z, 2026-11-15T00:00:00Z)";
        assertThat(select("EXPLAIN ALTER TABLE t DROP PARTITION LIST '2026-11-14'"))
                .containsExactly("DropPartitions" + suffix);
        assertThat(select("EXPLAIN ALTER TABLE t DETACH PARTITION LIST '2026-11-14'"))
                .containsExactly("DetachPartitions" + suffix);
        assertThat(select("EXPLAIN ALTER TABLE t DETACH PARTITION LIST '2026-11-14' TO PARQUET"))
                .containsExactly("DetachPartitionsToParquet" + suffix);
        assertThat(select("EXPLAIN ALTER TABLE t ATTACH PARTITION LIST '2026-11-14'"))
                .containsExactly("AttachPartitions" + suffix);
        assertThat(select("EXPLAIN ALTER TABLE t DROP DETACHED PARTITION LIST '2026-11-14'"))
                .containsExactly("DropDetachedPartitions" + suffix);
    }

    /// Partition membership changes on an unpartitioned table fail with the operation the caller requested.
    @Test
    void refusalNamesTheRequestedPartitionAction() {
        sql("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts)", "CREATE TABLE u (x LONG)");
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("ALTER TABLE t DETACH PARTITION LIST '2026-11-14'"))
                    .isInstanceOf(CdbException.class).hasMessageStartingWith("cannot detach partitions");
            assertThatThrownBy(() -> cdb.run("ALTER TABLE t ATTACH PARTITION LIST '2026-11-14'"))
                    .isInstanceOf(CdbException.class).hasMessageStartingWith("cannot attach partitions");
            assertThatThrownBy(() -> cdb.run("ALTER TABLE t DROP DETACHED PARTITION LIST '2026-11-14'"))
                    .isInstanceOf(CdbException.class).hasMessageStartingWith("cannot drop detached partitions");
            assertThatThrownBy(() -> cdb.run("ALTER TABLE u DETACH PARTITION LIST '2026-11-14'"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("without designated timestamp");
        }
    }

    /// A detach publishes a new snapshot while the old reader keeps its rows, including through a detached drop.
    @Test
    void detachedDropKeepsAnEarlierReader() {
        sql("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY", THREE_DAYS);
        try (final Store store = Store.open(root); final TableReader held = store.reader("t")) {
            final Plan.Change detach = (Plan.Change) plan(store, "ALTER TABLE t DETACH PARTITION LIST '2026-11-14'");
            assertThat(Executor.execute(detach, store, NOW_MICROS)).isEqualTo(1);
            assertThat(store.partitions("t")).allSatisfy(partition -> assertThat(partition.detached()).isFalse())
                    .hasSize(2);
            try (final TableReader fresh = store.reader("t")) {
                assertThat(fresh.rowCount()).isEqualTo(2);
            }
            final Plan.Change drop = (Plan.Change) plan(store,
                    "ALTER TABLE t DROP DETACHED PARTITION LIST '2026-11-14'");
            assertThat(Executor.execute(drop, store, NOW_MICROS)).isEqualTo(1);
            assertThat(held.rowCount()).isEqualTo(4);
            final long[] values = new long[2];
            held.partitions().getFirst().longs(1, 0, values.length, values);
            assertThat(values).containsExactly(1L, 2L);
        }
        assertThat(select("SELECT x FROM t")).containsExactly("3", "4");
    }

    /// Detach takes queued commits before changing membership; deleting detached days leaves attached days alone.
    @Test
    void detachAppliesQueuedWritesAndDetachedDropSkipsAttachedDays() {
        sql("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY", THREE_DAYS);
        try (final Store store = Store.open(root)) {
            store.readMaxLagMillis(LAG_MILLIS);
            StoreHooks.pauseApplier(store, true);
            insert(store, "2026-11-17T10:00:00Z", 5);
            final Plan.Change detach = (Plan.Change) plan(store, "ALTER TABLE t DETACH PARTITION LIST '2026-11-17'");
            assertThat(Executor.execute(detach, store, NOW_MICROS)).isEqualTo(1);
            assertThat(Executor.execute(detach, store, NOW_MICROS)).isZero();
            final Plan.Change drop = (Plan.Change) plan(store,
                    "ALTER TABLE t DROP DETACHED PARTITION LIST '2026-11-14'");
            assertThat(Executor.execute(drop, store, NOW_MICROS)).isZero();
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(rows(cdb.run("SELECT name, active, state FROM table_partitions('t') ORDER BY name")))
                    .containsExactly("2026-11-14|false|attached", "2026-11-15|false|attached",
                            "2026-11-16|true|attached", "2026-11-17|false|detached");
            cdb.run("TRUNCATE TABLE t");
            assertThat(cdb.run("ALTER TABLE t ATTACH PARTITION LIST '2026-11-17'").updateCount()).isEqualTo(1);
            assertThat(rows(cdb.run("SELECT x FROM t"))).containsExactly("5");
        }
    }

    /// The low-level writer also refuses a timestamp overwritten into a detached day before it enters the WAL.
    @Test
    void cannotOverwriteTimestampIntoDetachedDay() {
        sql("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY", THREE_DAYS,
                "ALTER TABLE t DETACH PARTITION LIST '2026-11-14'");
        try (final Store store = Store.open(root); final TableWriter writer = store.writer("t", 1000)) {
            writer.newRow(Instant.parse("2026-11-17T10:00:00Z").toEpochMilli() * 1_000L);
            final long detachedMicros = Instant.parse("2026-11-14T22:00:00Z").toEpochMilli() * 1_000L;
            assertThatThrownBy(() -> writer.putLong(0, detachedMicros))
                    .isInstanceOf(CdbException.class).hasMessageContaining("detached partition");
        }
    }

    /// Backups preserve the detached state and the rows, including across a compatible column addition.
    @Test
    void detachedPartitionsSurviveRestartAndBackup(@TempDir final Path backups) {
        final Path backup = backups.resolve("copy");
        sql("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY", THREE_DAYS,
                "ALTER TABLE t DETACH PARTITION LIST '2026-11-14'");
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(rows(cdb.run("SELECT tableName, state FROM table_partitions('t') WHERE name = '2026-11-14'")))
                    .containsExactly("t|detached");
            assertThatThrownBy(() -> cdb.run("INSERT INTO t VALUES ('2026-11-14T22:00:00Z', 5)"))
                    .isInstanceOf(CdbException.class);
            assertThatThrownBy(() -> cdb.run("ALTER TABLE t RENAME COLUMN x TO y"))
                    .isInstanceOf(CdbException.class);
            cdb.run("ALTER TABLE t ADD COLUMN extra LONG");
            cdb.run("BACKUP TO '" + backup + "'");
        }
        try (final Cdb cdb = Cdb.open(backup)) {
            assertThat(rows(cdb.run("SELECT x FROM t"))).containsExactly("3", "4");
            assertThat(cdb.run("ALTER TABLE t ATTACH PARTITION LIST '2026-11-14'").updateCount()).isEqualTo(1);
            assertThat(rows(cdb.run("SELECT x FROM t WHERE extra IS NULL"))).containsExactly("1", "2", "3", "4");
        }
    }

    /// Backup preserves a reattached partition until the first ordinary commit applies the saved TTL.
    @Test
    void backupKeepsReattachedRowsPendingTtl(@TempDir final Path backups) {
        final Path backup = backups.resolve("copy");
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run(THREE_DAYS);
            cdb.run("ALTER TABLE t DETACH PARTITION LIST '2026-11-14', '2026-11-15'");
            cdb.run("ALTER TABLE t SET TTL 1 DAY");
            cdb.run("ALTER TABLE t ATTACH PARTITION LIST '2026-11-14'");
            assertThat(rows(cdb.run("SELECT x FROM t"))).containsExactly("1", "2", "4");
            cdb.run("BACKUP TO '" + backup + "'");
        }
        try (final Cdb cdb = Cdb.open(backup)) {
            assertThat(rows(cdb.run("SELECT x FROM t"))).containsExactly("1", "2", "4");
            cdb.run("INSERT INTO t VALUES ('2026-11-17T10:00:00Z', 5)");
            assertThat(rows(cdb.run("SELECT x FROM t"))).containsExactly("4", "5");
            assertThat(rows(cdb.run("SELECT name FROM table_partitions('t') WHERE state = 'detached'")))
                    .containsExactly("2026-11-15");
        }
    }

    /// DROP PARTITION WHERE drops only the partitions whose whole day lies in the range: a day the range covers in
    /// part stays, all its rows with it.
    @Test
    void dropPartitionWhereDropsWholePartitionsOnly() {
        sql("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY", THREE_DAYS);
        assertThat(dropPartitions("ALTER TABLE t DROP PARTITION WHERE ts < '2026-11-15T12:00:00'")).isEqualTo(1);
        assertThat(select("SELECT x FROM t")).containsExactly("3", "4");
        assertThat(dropPartitions("ALTER TABLE t DROP PARTITION WHERE ts >= '2026-11-15'")).isEqualTo(2);
        assertThat(select("SELECT count() FROM t")).containsExactly("0");
    }

    /// TRUNCATE and DROP PARTITION count from every answered commit: with the applier held, and a read lag that lets
    /// a reader miss the queued commits, a dropped partition that only a queued commit made is counted, and so are the
    /// queued rows a truncate removes.
    @Test
    void theCountsTakeTheCommitsNotYetApplied() {
        sql("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY", THREE_DAYS);
        try (final Store store = Store.open(root)) {
            store.readMaxLagMillis(LAG_MILLIS);
            StoreHooks.pauseApplier(store, true);
            insert(store, "2026-11-17T10:00:00Z", 5);
            assertThat(DropRunner.dropPartitions((Plan.DropPartitions) plan(store,
                    "ALTER TABLE t DROP PARTITION LIST '2026-11-17'"), store)).isEqualTo(1);
            insert(store, "2026-11-17T10:00:00Z", 6);
            assertThat(DropRunner.truncate((Plan.Truncate) plan(store, "TRUNCATE TABLE t"), store)).isEqualTo(5);
            StoreHooks.pauseApplier(store, false);
        }
        assertThat(select("SELECT count() FROM t")).containsExactly("0");
    }

    /// DROP TABLE removes the table and returns 0; a missing table is refused, unless the plan says IF EXISTS.
    @Test
    void dropTableRemovesTheTable() {
        sql("CREATE TABLE t (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY", THREE_DAYS);
        try (final Store store = Store.open(root)) {
            assertThat(DropRunner.dropTable((Plan.DropTable) plan(store, "DROP TABLE t"), store)).isZero();
            assertThat(store.def("t")).isNull();
            assertThat(DropRunner.dropTable(new Plan.DropTable("t", true), store)).isZero();
            assertThatThrownBy(() -> DropRunner.dropTable(new Plan.DropTable("t", false), store))
                    .isInstanceOf(CdbException.class)
                    .hasMessage("cannot find table [table=t]");
        }
        try (final Store store = Store.open(root)) {
            assertThat(store.tables()).isEmpty();
        }
    }

    private void sql(final String... statements) {
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String s : statements) {
                cdb.run(s);
            }
        }
    }

    private List<String> select(final String query) {
        try (final Cdb cdb = Cdb.open(root)) {
            return rows(cdb.run(query));
        }
    }

    private long dropPartitions(final String statement) {
        try (final Store store = Store.open(root)) {
            return DropRunner.dropPartitions((Plan.DropPartitions) plan(store, statement), store);
        }
    }

    private static void insert(final Store store, final String ts, final long x) {
        try (final TableWriter writer = store.writer("t", UpdateRunner.WAIT_MILLIS)) {
            writer.newRow(Instant.parse(ts).toEpochMilli() * 1_000L);
            writer.putLong(1, x);
            writer.endRow();
            writer.commit();
        }
    }

    private static Plan plan(final Store store, final String statement) {
        return Planner.plan(Parser.parse(statement), store::def, NOW_MICROS);
    }
}
