package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.CommitInDoubtException;
import dev.marregui.cdb.internal.exec.InsertRunner;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.BlockLeaks;
import dev.marregui.cdb.internal.store.wal.LogFrames;
import dev.marregui.cdb.internal.store.wal.RowBlock;
import dev.marregui.cdb.internal.store.wal.Wal;
import dev.marregui.cdb.server.CdbServer;
import dev.marregui.cdb.server.PgServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

/// A direct commit keeps the previous snapshot on failure before replacing `_txn`. After the rename it publishes
/// the new snapshot even if forcing the table folder fails. These tests cover row commits and partition changes.
class StoreTxnFolderForceTest {

    private static final long DAY1 = StoreRows.micros("2026-11-01T00:00:00Z");

    private enum Failure {IO, ERROR, RUNTIME}

    private enum Change {REWRITE, DETACH, RENAME}

    /// A durable INSERT whose log force has not finished by its deadline reports a written outcome.
    @Test
    void durableInsertTimeoutReportsWrittenRows(@TempDir final Path root) {
        final long liveBefore = RowBlock.liveBytes();
        final DiskModel disk = new DiskModel(root);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean forcing = new AtomicBoolean();
        final Path wal = root.resolve("m").resolve(Wal.FILE);
        StoreFiles.recorder = disk;
        // Only a waiter requests an immediate force: the timed interval is beyond the test's wait.
        try (final Cdb cdb = Cdb.open(root, new CdbOptions(TimeUnit.MINUTES.toMillis(1L)))) {
            cdb.run("CREATE TABLE m (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            disk.failForce(file -> {
                if (!wal.equals(file)) {
                    return false;
                }
                forcing.set(true);
                try {
                    // Bound the injected hold beyond the statement's own deadline.
                    return !release.await(2L * InsertRunner.DURABLE_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                    return true;
                }
            });
            final CommitInDoubtException failure;
            try {
                failure = assertThrows(CommitInDoubtException.class,
                        () -> ScopedValue.where(InsertRunner.DURABLE, true).call(
                                () -> cdb.run("INSERT INTO m VALUES ('2026-11-01T00:00:00Z', 42)")));
            } finally {
                release.countDown();
            }
            assertThat(forcing.get()).isTrue();
            assertThat(cdb.run("SELECT x FROM m").getLong(0, 0)).isEqualTo(42L);
            assertThat(failure).hasMessage("wrote rows, not yet durable [table=m, waitMillis=10000]");
            assertThat(failure.written()).isTrue();
        } finally {
            StoreFiles.recorder = null;
            BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
        }
    }

    /// UPDATE publishes its new row before reporting that the checkpoint folder force failed.
    @Test
    void updateWithFailedFolderForceReportsWrittenRows(@TempDir final Path root) {
        final long liveBefore = RowBlock.liveBytes();
        final DiskModel disk = new DiskModel(root);
        StoreFiles.recorder = disk;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE m (x LONG)");
            cdb.run("INSERT INTO m VALUES (42)");
            failCheckpointFolderForce(root.resolve("m"), disk);
            final CommitInDoubtException failure =
                    assertThrows(CommitInDoubtException.class, () -> cdb.run("UPDATE m SET x = 43"));
            assertThat(cdb.run("SELECT x FROM m").getLong(0, 0)).isEqualTo(43L);
            assertThat(failure).hasCauseInstanceOf(IOException.class);
            assertThat(failure.written()).isTrue();
        } finally {
            StoreFiles.recorder = null;
            BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
        }
    }

    /// DETACH reports a written outcome when its published checkpoint cannot be forced.
    @Test
    void detachWithFailedFolderForceReportsWrittenChange(@TempDir final Path root) {
        final long liveBefore = RowBlock.liveBytes();
        final DiskModel disk = new DiskModel(root);
        StoreFiles.recorder = disk;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE m (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO m VALUES ('2026-11-01T00:00:00Z', 42)");
            failCheckpointFolderForce(root.resolve("m"), disk);
            final CdbException failure = assertThrows(CdbException.class,
                    () -> cdb.run("ALTER TABLE m DETACH PARTITION LIST '2026-11-01'"));
            assertThat(cdb.run("SELECT x FROM m").rowCount()).isZero();
            assertThat(failure).hasCauseInstanceOf(IOException.class).isInstanceOfSatisfying(
                    CommitInDoubtException.class, outcome -> assertThat(outcome.written()).isTrue());
        } finally {
            StoreFiles.recorder = null;
            BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
        }
    }

    /// pgjdbc sees statement_completion_unknown for a visible UPDATE whose checkpoint force failed.
    @Test
    void pgReportsUnknownCompletionForAVisibleUpdate(@TempDir final Path root) throws SQLException {
        final long liveBefore = RowBlock.liveBytes();
        final DiskModel disk = new DiskModel(root);
        StoreFiles.recorder = disk;
        try (final Cdb cdb = Cdb.open(root);
             final PgServer pg = PgServer.start(cdb, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             final Connection connection = DriverManager.getConnection(
                     "jdbc:postgresql://127.0.0.1:" + pg.port() + "/qdb?connectTimeout=5&socketTimeout=30",
                     "admin", "quest");
             final Statement statement = connection.createStatement()) {
            cdb.run("CREATE TABLE m (x LONG)");
            cdb.run("INSERT INTO m VALUES (42)");
            failCheckpointFolderForce(root.resolve("m"), disk);
            final SQLException failure =
                    assertThrows(SQLException.class, () -> statement.executeUpdate("UPDATE m SET x = 43"));
            assertThat(cdb.run("SELECT x FROM m").getLong(0, 0)).isEqualTo(43L);
            assertThat(failure.getSQLState()).isEqualTo("40003");
        } finally {
            StoreFiles.recorder = null;
            BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
        }
    }

    private static void failCheckpointFolderForce(final Path folder, final DiskModel disk) {
        final Path txn = folder.resolve(TableFiles.TXN);
        final AtomicBoolean moved = new AtomicBoolean();
        disk.afterMove(path -> {
            if (txn.equals(path)) {
                moved.set(true);
            }
        });
        disk.failFolderForce(path -> folder.equals(path) && moved.get());
    }

    /// A killed store may reopen with the new transaction still in cache. If that first force fails too, files
    /// of the older durable checkpoint must remain on disk for recovery after a power cut.
    @Test
    void reopenKeepsOldPartitionFilesUntilTheVisibleTxnIsForced(@TempDir final Path scratch) throws IOException {
        final Path root = Files.createDirectory(scratch.resolve("live"));
        final Path folder = root.resolve("m");
        final Path txn = folder.resolve(TableFiles.TXN);
        final DiskModel disk = new DiskModel(root);
        StoreFiles.recorder = disk;
        try {
            final Path oldPartition;
            try (final Store store = Store.open(root)) {
                store.directRows = 0;
                store.create(table(), false);
                try (final TableWriter writer = store.writer("m", 1_000L)) {
                    row(writer, DAY1, 1.0, "seed");
                    writer.commit();
                    oldPartition = store.states().iterator().next().current().partitions().getFirst().dir;
                    final AtomicBoolean moved = new AtomicBoolean();
                    disk.afterMove(path -> {
                        if (txn.equals(path)) {
                            moved.set(true);
                        }
                    });
                    disk.failFolderForce(path -> folder.equals(path) && moved.get());
                    writer.truncate();
                    writer.commit();
                    assertThatThrownBy(() -> writer.ticket().await(0L)).hasCauseInstanceOf(IOException.class);
                    assertAttachedRows(store, 0);
                }
            }
            assertThat(oldPartition).isDirectory();
            try (final Store reopened = Store.open(root)) {
                assertThat(reopened.tables()).containsExactly("m");
                assertThatThrownBy(() -> assertAttachedRows(reopened, 0))
                        .isInstanceOf(CdbException.class).hasCauseInstanceOf(IOException.class);
            }
            assertThat(oldPartition).isDirectory();
        } finally {
            StoreFiles.recorder = null;
        }
        try (final Store reopened = Store.open(root)) {
            assertAttachedRows(reopened, 0);
        }
    }

    /// An HTTP client gets the force failure even when logging throws. Log messages encode the path's line break
    /// and the failed truncate or column rename leaves exactly the previous row.
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void commitFailureExplainsTheFailedForceOverHttp(
            final boolean rename,
            final boolean logFails,
            @TempDir final Path scratch
    ) throws Exception {
        final Path root = Files.createDirectory(scratch.resolve("store\nroot"));
        final DiskModel disk = new DiskModel(root);
        final Path txnTemp = root.resolve("m").resolve(TableFiles.TXN + ".tmp");
        final InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
        StoreFiles.recorder = disk;
        try (final Capture log = new Capture(DefaultWriter.class, logFails);
                final Cdb cdb = Cdb.open(root);
                final CdbServer server = CdbServer.start(cdb, loopback);
                final HttpClient http = HttpClient.newHttpClient()) {
            cdb.run("CREATE TABLE m (x LONG, s SYMBOL)");
            cdb.run("INSERT INTO m VALUES (42, 'seed')");
            final Path metaTemp = txnTemp.resolveSibling(TableFiles.META + ".tmp");
            final AtomicBoolean failedTxn = new AtomicBoolean();
            disk.failForce(file -> {
                if (txnTemp.equals(file)) {
                    failedTxn.set(true);
                    return true;
                }
                return rename && failedTxn.get() && metaTemp.equals(file);
            });
            final String change = rename ? "ALTER TABLE m RENAME COLUMN s TO label" : "TRUNCATE TABLE m";
            assertThat(httpError(http, server, 400, change))
                    .contains("cannot commit", "table=m", "txn=", "refuse force in a power-cut test");
            final CdbResult rows = cdb.run("SELECT x, s FROM m");
            assertThat(rows.rowCount()).isEqualTo(1);
            assertThat(rows.getLong(0, 0)).isEqualTo(42L);
            assertThat(rows.getText(0, 1)).isEqualTo("seed");
            assertThat(txnTemp.resolveSibling("label.sym")).doesNotExist();
            final LogRecord record = log.diagnostic.get();
            assertThat(record).isNotNull();
            assertThat(record.getMessage()).contains("cannot commit", "table=m", "txn=").doesNotContain("\n");
            assertThat(record.getThrown()).hasMessageContaining("refuse force in a power-cut test")
                    .hasMessageNotContaining("\n");
            assertThat(record.getThrown().getStackTrace()).isNotEmpty();
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// A failed folder force after the transaction rename leaves the change visible, and a 500 explains the
    /// uncertainty. The change after it is not written, so its refusal is a 400.
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void folderForceFailureAfterRenameExplainsInDoubtOverHttp(
            final boolean rename,
            final boolean logFails,
            @TempDir final Path scratch
    ) throws Exception {
        final Path root = Files.createDirectory(scratch.resolve("store\nroot"));
        final Path folder = root.resolve("m");
        final Path txn = folder.resolve(TableFiles.TXN);
        final DiskModel disk = new DiskModel(root);
        final InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
        StoreFiles.recorder = disk;
        try (final Capture log = new Capture(StoreFiles.class, logFails);
                final Cdb cdb = Cdb.open(root);
                final CdbServer server = CdbServer.start(cdb, loopback);
                final HttpClient http = HttpClient.newHttpClient()) {
            cdb.run("CREATE TABLE m (x LONG)");
            cdb.run("INSERT INTO m VALUES (42)");
            // a change of columns first replaces the _txn of the CREATE TABLE by one that names them
            final AtomicInteger movesLeft = new AtomicInteger(rename ? 2 : 1);
            final AtomicBoolean moved = new AtomicBoolean();
            disk.afterMove(path -> {
                if (txn.equals(path) && movesLeft.decrementAndGet() == 0) {
                    moved.set(true);
                }
            });
            disk.failFolderForce(path -> folder.equals(path) && moved.get());
            final String change = rename ? "ALTER TABLE m RENAME COLUMN x TO y" : "TRUNCATE TABLE m";
            assertThat(httpError(http, server, 500, change)).contains(
                    "commit in doubt", "table=m", "txn=", "refuse folder force in a power-cut test");
            if (rename) {
                final CdbResult rows = cdb.run("SELECT y FROM m");
                assertThat(rows.rowCount()).isEqualTo(1);
                assertThat(rows.getLong(0, 0)).isEqualTo(42L);
            } else {
                assertThat(cdb.run("SELECT x FROM m").rowCount()).isZero();
            }
            assertThatThrownBy(() -> cdb.run("INSERT INTO m VALUES (43)")).isInstanceOf(CdbException.class);
            assertThat(httpError(http, server, 400, "TRUNCATE TABLE m"))
                    .contains("table=m", "refuse folder force in a power-cut test");
            final LogRecord record = log.diagnostic.get();
            assertThat(record).isNotNull();
            assertThat(record.getThrown()).hasStackTraceContaining("refuse folder force in a power-cut test")
                    .hasStackTraceContaining("store\\u000aroot");
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// An asynchronous checkpoint failure includes the transaction's I/O error with a printable path in the log.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void applierLogsEncodedCheckpointFailure(final boolean fatal, @TempDir final Path scratch) throws Exception {
        final Path root = Files.createDirectory(scratch.resolve("store\nroot"));
        final DiskModel disk = new DiskModel(root);
        final Path txnTemp = root.resolve("m").resolve(TableFiles.TXN + ".tmp");
        StoreFiles.recorder = disk;
        try (final Capture log = new Capture(Applier.class, true); final Store store = Store.open(root)) {
            store.checkpointRecords = 1;
            // A one-row commit goes through the WAL and needs the applier to become visible.
            store.directRows = 2;
            store.create(table(), false);
            store.create(table("healthy"), false);
            if (fatal) {
                final AtomicBoolean first = new AtomicBoolean(true);
                store.beforeTxnReplace = () -> {
                    if (first.getAndSet(false)) {
                        throw new AssertionError("refuse force in a power-cut test [file=" + txnTemp + ']');
                    }
                };
            } else {
                disk.failForce(txnTemp::equals);
            }
            try (final TableWriter w = store.writer("m", 1_000L)) {
                row(w, DAY1, 1.0, "seed");
                w.commit();
            }
            assertThat(log.recorded.await(10L, TimeUnit.SECONDS)).isTrue();
            final LogRecord record = log.diagnostic.get();
            assertThat(record.getMessage()).contains("table=m");
            try (final TableWriter w = store.writer("healthy", 1_000L)) {
                row(w, DAY1, 2.0, "healthy");
                w.commit();
            }
            try (final TableReader r = store.reader("healthy")) {
                assertThat(r.rowCount()).isEqualTo(1L);
            }
            assertThat(record.getThrown()).hasStackTraceContaining("refuse force in a power-cut test")
                    .hasStackTraceContaining("store\\u000aroot");
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// An unforced replay checkpoint leaves the table degraded and the WAL intact. Reads and writes report the
    /// same cause. Storage counts the newly named partition as data. Both restart and power-cut recovery restore
    /// the acknowledged rows.
    @Test
    void replayCheckpointFailureDegradesTheTableOverHttp(@TempDir final Path scratch) throws Exception {
        final long liveBefore = RowBlock.liveBytes();
        final Path live = Files.createDirectory(scratch.resolve("live"));
        final Path recovered = scratch.resolve("recovered");
        final DiskModel disk = new DiskModel(live);
        final DiskModel recoveryDisk;
        StoreFiles.recorder = disk;
        try (final Store store = Store.open(live)) {
            store.applierPaused = true;
            store.directRows = 0;
            store.create(table(), false);
            store.create(new TableDef("healthy", List.of(new ColumnDef("n", CdbType.LONG)), -1,
                    PartitionBy.NONE, List.of(), 0L), false);
            try (final TableWriter writer = store.writer("m", 1_000L)) {
                row(writer, DAY1, 1.0, "seed");
                writer.commit();
            }
            store.directRows = 2;
            try (final TableWriter writer = store.writer("m", 1_000L)) {
                row(writer, DAY1 + Retention.DAY_MICROS, 42.0, "queued");
                writer.commit();
            }
            synchronized (disk) {
                DiskModel.write(recovered, disk.killImage());
                recoveryDisk = disk.afterKill(recovered);
            }
        } finally {
            StoreFiles.recorder = null;
        }
        final Path folder = recovered.resolve("m");
        final Path txn = folder.resolve(TableFiles.TXN);
        final Path wal = folder.resolve(Wal.FILE);
        // the records: the scan cuts the space after them before the replay fails
        final long walBytes = LogFrames.end(wal);
        final AtomicBoolean moved = new AtomicBoolean();
        recoveryDisk.afterMove(path -> {
            if (txn.equals(path)) {
                moved.set(true);
            }
        });
        recoveryDisk.failFolderForce(path -> folder.equals(path) && moved.get());
        final InetSocketAddress loopback = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
        StoreFiles.recorder = recoveryDisk;
        try (final Capture log = new Capture(Store.class, true);
                final Cdb cdb = Cdb.open(recovered);
                final CdbServer server = CdbServer.start(cdb, loopback);
                final HttpClient http = HttpClient.newHttpClient()) {
            assertThat(moved.get()).isTrue();
            assertThat(httpError(http, server, 400, "SELECT * FROM m"))
                    .contains("table=m", "refuse folder force in a power-cut test");
            assertThat(httpError(http, server, 400, "TRUNCATE TABLE m"))
                    .contains("table=m", "refuse folder force in a power-cut test");
            final LogRecord record = log.diagnostic.get();
            assertThat(record).isNotNull();
            assertThat(record.getMessage()).contains("degraded table", "table=m");
            assertThat(record.getThrown()).hasMessageContaining("refuse folder force in a power-cut test");
            assertThat(Files.size(wal)).isEqualTo(walBytes);
            final CdbResult storage = cdb.run("SELECT version_bytes FROM storage() WHERE table_name = 'm'");
            assertThat(storage.rowCount()).isEqualTo(1);
            assertThat(storage.getLong(0, 0)).isZero();
        } finally {
            StoreFiles.recorder = null;
        }
        StoreFiles.recorder = recoveryDisk;
        try (final Cdb cdb = Cdb.open(recovered)) {
            cdb.run("INSERT INTO healthy VALUES (1)");
            assertThat(cdb.run("SELECT n FROM healthy").getLong(0, 0)).isEqualTo(1L);
            final CdbResult storage = cdb.run("SELECT state, error FROM storage() WHERE table_name = 'm'");
            assertThat(storage.getText(0, 0)).isEqualTo("degraded");
            assertThat(storage.getText(0, 1)).contains("refuse folder force");
            assertThat(Files.size(wal)).isEqualTo(walBytes);
        } finally {
            StoreFiles.recorder = null;
        }
        final Path powerCut = scratch.resolve("power-cut");
        DiskModel.write(powerCut, recoveryDisk.strictImage());
        for (final Path root : List.of(recovered, powerCut)) {
            try (final Cdb cdb = Cdb.open(root)) {
                final CdbResult rows = cdb.run("SELECT value, note FROM m ORDER BY ts");
                assertThat(rows.rowCount()).isEqualTo(2);
                assertThat(rows.getDouble(0, 0)).isEqualTo(1.0);
                assertThat(rows.getText(0, 1)).isEqualTo("seed");
                assertThat(rows.getDouble(1, 0)).isEqualTo(42.0);
                assertThat(rows.getText(1, 1)).isEqualTo("queued");
            }
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    // the text of the error that answers `sql` with `status`
    private static String httpError(final HttpClient http, final CdbServer server, final int status, final String sql)
            throws IOException, InterruptedException {
        final URI uri = URI.create("http://127.0.0.1:" + server.port() + "/exec?query="
                + URLEncoder.encode(sql, StandardCharsets.UTF_8));
        // Loopback normally takes milliseconds. The deadline bounds a stalled server.
        final HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).build();
        final HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(status);
        final byte[] body = response.body();
        final Json json = new Json();
        final long span = json.find(body, 0, body.length, JsonPath.member("error"));
        assertThat(span).isNotEqualTo(Json.ABSENT);
        final int from = Json.start(span) + 1;
        final int to = Json.end(span) - 1;
        final int length = json.unescape(body, from, to);
        return length == Json.RAW ? new String(body, from, to - from, StandardCharsets.UTF_8)
                : new String(json.buffer(), 0, length, StandardCharsets.UTF_8);
    }

    private static final class Capture extends Handler implements AutoCloseable {

        private final Logger logger;
        private final boolean logFails;
        private final CountDownLatch recorded = new CountDownLatch(1);
        private final AtomicReference<LogRecord> diagnostic = new AtomicReference<>();

        Capture(final Class<?> owner, final boolean logFails) {
            this.logger = Logger.getLogger(owner.getName());
            this.logFails = logFails;
            logger.addHandler(this);
        }

        @Override
        public void publish(final LogRecord record) {
            // an open also logs what it found, which says nothing of a failure
            if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                diagnostic.set(record);
                recorded.countDown();
            }
            if (logFails) {
                throw new IllegalStateException("injected logging failure");
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
            logger.removeHandler(this);
        }
    }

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
                if (fault == Failure.IO) {
                    assertThatThrownBy(() -> w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1}))
                            .isInstanceOf(CdbException.class).hasCauseInstanceOf(IOException.class);
                } else if (poisoned) {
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

    /// An unchecked failure after the rename keeps and publishes the new snapshot. The table folder's force
    /// determines which snapshot a power cut can leave.
    @ParameterizedTest
    @CsvSource({
            "REWRITE, true, false", "REWRITE, false, false", "DETACH, true, false", "DETACH, false, false",
            "RENAME, true, false", "RENAME, false, false", "REWRITE, true, true", "REWRITE, false, true",
            "DETACH, true, true", "DETACH, false, true", "RENAME, true, true", "RENAME, false, true"
    })
    void failureAfterReplaceKeepsTheNewSnapshot(
            final Change change,
            final boolean error,
            final boolean folderForced,
            @TempDir final Path scratch
    ) throws IOException {
        final Path root = Files.createDirectory(scratch.resolve("live"));
        final DiskModel disk = new DiskModel(root);
        final Path txn = root.resolve("m").resolve(TableFiles.TXN);
        final Path wal = txn.resolveSibling(Wal.FILE);
        final IllegalStateException failure = new IllegalStateException("injected failure after txn replacement");
        final AssertionError fatal = new AssertionError("injected error after txn replacement");
        final Runnable fail = () -> {
            if (error) {
                throw fatal;
            }
            throw failure;
        };
        StoreFiles.recorder = disk;
        try (final Store store = Store.open(root)) {
            store.directRows = 0;
            store.create(table(), false);
            try (final TableWriter w = store.writer("m", 1_000L)) {
                row(w, DAY1 + 20L, 2.0, "two");
                w.commit();
                try (final TableReader held = store.reader("m")) {
                    final Runnable commit = switch (change) {
                        case REWRITE -> {
                            row(w, DAY1 + 10L, 1.0, "one");
                            yield w::commit;
                        }
                        case DETACH -> () -> w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1});
                        case RENAME -> {
                            w.renameColumn("note", "memo");
                            w.truncate();
                            row(w, DAY1 + 20L, 2.0, "two");
                            yield w::commit;
                        }
                    };
                    if (folderForced) {
                        // The log cut is the first log force after the new _txn is durable.
                        disk.failForce(path -> {
                            if (path.equals(wal)) {
                                fail.run();
                            }
                            return false;
                        });
                    } else {
                        disk.afterMove(path -> {
                            if (path.equals(txn)) {
                                fail.run();
                            }
                        });
                    }
                    try {
                        if (error) {
                            assertThatThrownBy(commit::run).isSameAs(fatal);
                        } else if (change == Change.DETACH) {
                            assertThatThrownBy(commit::run).isSameAs(failure);
                        } else {
                            assertThatThrownBy(commit::run).isInstanceOf(CdbException.class).hasCause(failure);
                        }
                    } finally {
                        disk.afterMove(_ -> {});
                        disk.failForce(_ -> false);
                    }
                    assertThat(held.rowCount()).isEqualTo(1);
                    assertThat(held.def().columns()).extracting(ColumnDef::name)
                            .containsExactly("value", "note", "ts");
                    assertThat(store.states().iterator().next().poisoned()).isTrue();
                    w.rollback();
                    final Throwable cause = error ? fatal : failure;
                    if (change == Change.DETACH) {
                        assertThatThrownBy(() -> w.newRow(DAY1 + 30L)).isInstanceOf(CdbException.class).hasNoCause();
                    }
                    assertThatThrownBy(() -> w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1}))
                            .isInstanceOf(CdbException.class).hasCause(cause);
                    assertChangedSnapshot(store, change);
                }
            }
        } finally {
            StoreFiles.recorder = null;
        }
        try (final Store store = Store.open(root)) {
            assertChangedSnapshot(store, change);
        }
        final Path powerCut = scratch.resolve("power-cut");
        DiskModel.write(powerCut, disk.strictImage());
        try (final Store store = Store.open(powerCut)) {
            if (folderForced) {
                assertChangedSnapshot(store, change);
            } else {
                assertAttachedRows(store, 1);
                assertThat(store.def("m").columns()).extracting(ColumnDef::name).containsExactly("value", "note", "ts");
            }
        }
    }

    private static void assertChangedSnapshot(final Store store, final Change change) {
        switch (change) {
            case REWRITE -> assertAttachedRows(store, 2);
            case DETACH -> assertDetachedRow(store);
            case RENAME -> {
                assertAttachedRows(store, 1);
                assertThat(store.def("m").columns()).extracting(ColumnDef::name)
                        .containsExactly("value", "memo", "ts");
            }
        }
    }

    /// A logged rewrite survives an unchecked failure at the checkpoint rename, whether applied in the background
    /// or checkpointed on close. If the rename is lost, the previous snapshot and log still recover both rows.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loggedRewriteSurvivesFailedCheckpointAfterReplace(final boolean onClose, @TempDir final Path scratch)
            throws IOException {
        final Path root = Files.createDirectory(scratch.resolve("live"));
        final DiskModel disk = new DiskModel(root);
        final Path txn = root.resolve("m").resolve(TableFiles.TXN);
        StoreFiles.recorder = disk;
        try {
            final TableState state;
            try (final Store store = Store.open(root)) {
                store.applierPaused = true;
                store.directRows = 0;
                store.create(table(), false);
                state = store.states().iterator().next();
                try (final TableWriter w = store.writer("m", 1_000L)) {
                    row(w, DAY1 + 20L, 2.0, "two");
                    w.commit();
                    store.directRows = 2;
                    row(w, DAY1 + 10L, 1.0, "one");
                    w.commit();
                }
                disk.afterMove(path -> {
                    if (path.equals(txn)) {
                        throw new IllegalStateException("injected failure after checkpoint replacement");
                    }
                });
                if (!onClose) {
                    ApplyLocks.lockApply(state);
                    try {
                        store.applier().applyAllHeld(state, false);
                        store.applier().checkpoint(state);
                    } finally {
                        state.applyLock.unlock();
                    }
                    assertAttachedRows(store, 2);
                }
            }
            assertThat(state.poisoned()).isTrue();
        } finally {
            StoreFiles.recorder = null;
        }
        try (final Store store = Store.open(root)) {
            assertAttachedRows(store, 2);
        }
        final Path powerCut = scratch.resolve("power-cut");
        DiskModel.write(powerCut, disk.strictImage());
        try (final Store store = Store.open(powerCut)) {
            assertAttachedRows(store, 2);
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
                                .isInstanceOf(CdbException.class).hasCauseInstanceOf(IOException.class);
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
        return table("m");
    }

    private static TableDef table(final String name) {
        return new TableDef(name, List.of(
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
        try (final Store store = Store.open(root); final TableReader r = store.reader("m")) {
            return StoreRows.rows(r);
        }
    }

    /// Initial rows committed first, then `late` committed with the folder unreadable: the second commit returns,
    /// and after a reopen every row of both reads back.
    private static List<String> commitWithUnreadableFolder(final Path root, final double[] late) {
        final Path table = root.resolve("m");
        try (final Store store = Store.open(root)) {
            store.directRows = 0;
            store.create(table(), false);
            try (final TableWriter w = store.writer("m", 1_000L)) {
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
