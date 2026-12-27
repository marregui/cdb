package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbServe;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.BlockLeaks;
import dev.marregui.cdb.internal.store.wal.LogFrames;
import dev.marregui.cdb.internal.store.wal.RowBlock;
import dev.marregui.cdb.internal.store.wal.Wal;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// A small commit is durable once its record is forced in the table's log, and visible only then; a checkpoint names
/// the logged commits in `_txn` and empties the log; opening the store replays what the log holds.
///
/// - a commit is not visible while its record is forced, and is once `commit` returns
/// - a store that logs reads the same rows as one that checkpoints every commit, live, after a close and after a
///   reopen of its files copied while it was open
/// - a folder outlives its last reader only while the checkpointed `_txn` names it
/// - a checkpoint cuts the log back to its header
/// - a failed log force fails the commit, leaves the snapshot, refuses the table's commits until it reopens, and the
///   commit is not there after
class StoreWalTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long HOUR_MICROS = Retention.DAY_MICROS / 24L;
    // the log's header: magic and format version
    private static final long HEADER_BYTES = Wal.HEADER;
    // commits of the differential, a few checkpoints at three records each and the scheduled changes among them
    private static final int STEPS = 60;
    private static final String[] SENSORS = {"a", "b", "c", null};

    private enum ReplayFault {
        CHECKPOINT, COLUMN, DICTIONARY, CLEANUP
    }

    /// An unresolvable link outside the catalog is ignored and left in place.
    @Test
    void unresolvableRootLinkLeavesTheStoreAvailable(@TempDir final Path root) throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("INSERT INTO healthy VALUES (1)");
        }
        final Path target = Path.of("unresolvable");
        final Path link = Files.createSymbolicLink(root.resolve(target), target);
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM healthy").getLong(0, 0)).isEqualTo(1L);
        }
        assertThat(Files.readSymbolicLink(link)).isEqualTo(target);
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// Restore checks the backup's tables before it removes an existing empty root.
    @Test
    void degradedBackupLeavesAnEmptyRootInPlace(@TempDir final Path scratch) throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        final Path backup = scratch.resolve("backup");
        try (final Cdb cdb = Cdb.open(backup)) {
            cdb.run("CREATE TABLE metrics (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO metrics VALUES ('2026-11-01T10:00:00Z', 1)");
            cdb.run("ALTER TABLE metrics DETACH PARTITION LIST '2026-11-01' TO PARQUET");
        }
        try (final Stream<Path> entries = Files.walk(backup)) {
            final Path archive = entries.filter(path -> path.getFileName().toString().equals(TableFiles.PARQUET_FILE))
                    .findFirst().orElseThrow();
            Files.delete(archive);
        }
        final Path data = Files.createDirectory(scratch.resolve("data"));
        assertThatThrownBy(() -> CdbServe.main(new String[] {"--restore", backup.toString(), data.toString()}))
                .isInstanceOf(CdbException.class).hasMessageContaining("table=metrics")
                .hasMessageContaining(TableFiles.PARQUET_FILE);
        assertThat(data).isEmptyDirectory();
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// Cleanup of an unlisted entry leaves the directory a symbolic link points to intact.
    @Test
    void recoveryDoesNotFollowUnlistedDirectoryLinks(@TempDir final Path scratch) throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        final Path root = scratch.resolve("root");
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("INSERT INTO healthy VALUES (1)");
        }
        final Path other = Files.createDirectory(scratch.resolve("other"));
        final Path original = Files.writeString(other.resolve("keep.txt"), "keep");
        Files.createSymbolicLink(root.resolve("healthy").resolve("unlisted"), other);
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM healthy").getLong(0, 0)).isEqualTo(1L);
        }
        assertThat(Files.readString(original)).isEqualTo("keep");
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// A checkpointed directory link is refused before cleanup touches its target.
    @Test
    void recoveryPreservesTheTargetOfACheckpointedDirectoryLink(@TempDir final Path root) throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("CREATE TABLE damaged (x LONG)");
            cdb.run("INSERT INTO healthy VALUES (1)");
            cdb.run("INSERT INTO damaged VALUES (2)");
        }
        final Path table = root.resolve("damaged");
        final Path partition;
        try (final Stream<Path> entries = Files.list(table)) {
            partition = entries.filter(Files::isDirectory).findFirst().orElseThrow();
        }
        final Path relocated = Files.move(partition, table.resolve("relocated"));
        Files.createSymbolicLink(partition, relocated.getFileName());
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(relocated.resolve("x.d")).isRegularFile();
            assertThat(cdb.run("SELECT x FROM healthy").getLong(0, 0)).isEqualTo(1L);
            assertThat(cdb.run("SELECT state FROM storage() WHERE table_name='damaged'").getText(0, 0))
                    .isEqualTo("degraded");
        } finally {
            Files.delete(partition);
            if (Files.isDirectory(relocated)) {
                Files.move(relocated, partition);
            }
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM damaged").getLong(0, 0)).isEqualTo(2L);
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// A lost+found directory that can be listed but not searched is skipped when it has no table files.
    @Test
    void inaccessibleLostAndFoundLeavesTheStoreAvailable(@TempDir final Path root) throws IOException {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        final long liveBefore = RowBlock.liveBytes();
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("INSERT INTO healthy VALUES (1)");
        }
        final Path lost = Files.createDirectory(root.resolve("lost+found"));
        final Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(lost);
        Files.setPosixFilePermissions(lost, Set.of(PosixFilePermission.OWNER_READ));
        try {
            assumeTrue(!Files.isExecutable(lost));
            try (final Cdb cdb = Cdb.open(root)) {
                assertThat(cdb.run("SELECT x FROM healthy").getLong(0, 0)).isEqualTo(1L);
                cdb.run("INSERT INTO healthy VALUES (2)");
            }
        } finally {
            Files.setPosixFilePermissions(lost, permissions);
        }
        assertThat(lost).isDirectory();
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// A database table named lost+found is never omitted when discovery cannot access it.
    @Test
    void inaccessibleLostAndFoundTableFailsDiscovery(@TempDir final Path root) throws IOException {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        final long liveBefore = RowBlock.liveBytes();
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE \"lost+found\" (x LONG)");
            cdb.run("INSERT INTO \"lost+found\" VALUES (1)");
        }
        final Path table = root.resolve("lost+found");
        final Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(table);
        Files.setPosixFilePermissions(table, Set.of(PosixFilePermission.OWNER_READ));
        try {
            assumeTrue(!Files.isExecutable(table));
            assertThatThrownBy(() -> Cdb.open(root).close()).isInstanceOf(CdbException.class)
                    .hasStackTraceContaining(table.toString());
        } finally {
            Files.setPosixFilePermissions(table, permissions);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM \"lost+found\"").getLong(0, 0)).isEqualTo(1L);
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// Startup refuses a linked column before trimming its target or cleaning the table directory.
    @Test
    void recoveryRefusesLinkedColumnBeforeChangingFiles(@TempDir final Path scratch) throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        final Path root = scratch.resolve("root");
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("CREATE TABLE damaged (x LONG)");
            cdb.run("INSERT INTO healthy VALUES (1)");
            cdb.run("INSERT INTO damaged VALUES (2)");
        }
        final Path table = root.resolve("damaged");
        final Path column;
        try (final Stream<Path> entries = Files.list(table)) {
            column = entries.filter(Files::isDirectory).findFirst().orElseThrow().resolve("x.d");
        }
        final Path target = Files.move(column, scratch.resolve("column"));
        final byte[] original = Files.readAllBytes(target);
        final Path staged = Files.writeString(table.resolve("pending.tmp"), "pending");
        Files.createSymbolicLink(column, target);
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM healthy").getLong(0, 0)).isEqualTo(1L);
            assertThat(cdb.run("SELECT state FROM storage() WHERE table_name='damaged'").getText(0, 0))
                    .isEqualTo("degraded");
            assertThat(Files.readAllBytes(target)).isEqualTo(original);
            assertThat(staged).isRegularFile();
        } finally {
            Files.delete(column);
            Files.move(target, column);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM damaged").getLong(0, 0)).isEqualTo(2L);
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// An unreadable drop marker degrades the named table until the marker can be resolved.
    @Test
    void danglingDropMarkerLeavesHealthyTablesAvailable(@TempDir final Path root) throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("CREATE TABLE damaged (x LONG)");
            cdb.run("INSERT INTO healthy VALUES (1)");
            cdb.run("INSERT INTO damaged VALUES (2)");
        }
        final Path marker = Files.createSymbolicLink(root.resolve("damaged").resolve(TableFiles.DROPPED),
                Path.of("absent"));
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM healthy").getLong(0, 0)).isEqualTo(1L);
            cdb.run("INSERT INTO healthy VALUES (3)");
            final CdbResult status = cdb.run("SELECT state, error FROM storage() WHERE table_name='damaged'");
            assertThat(status.getText(0, 0)).isEqualTo("degraded");
            assertThat(status.getText(0, 1)).contains(TableFiles.DROPPED);
        } finally {
            Files.delete(marker);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT count() FROM healthy").getLong(0, 0)).isEqualTo(2L);
            assertThat(cdb.run("SELECT x FROM damaged").getLong(0, 0)).isEqualTo(2L);
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// A missing or short committed column degrades one table until the file is restored.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void incompleteCommittedColumnLeavesHealthyTablesAvailable(final boolean shortFile, @TempDir final Path root)
            throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("CREATE TABLE damaged (x LONG)");
            cdb.run("INSERT INTO healthy VALUES (1)");
            cdb.run("INSERT INTO damaged VALUES (2), (3)");
        }
        final Path table = root.resolve("damaged");
        final Path column;
        try (final Stream<Path> entries = Files.list(table)) {
            column = entries.filter(Files::isDirectory).findFirst().orElseThrow().resolve("x.d");
        }
        final byte[] original = Files.readAllBytes(column);
        if (shortFile) {
            Files.write(column, new byte[Long.BYTES]);
        } else {
            Files.delete(column);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM healthy").getLong(0, 0)).isEqualTo(1L);
            cdb.run("INSERT INTO healthy VALUES (4)");
            final CdbResult status = cdb.run("SELECT state, error FROM storage() WHERE table_name='damaged'");
            assertThat(status.getText(0, 0)).isEqualTo("degraded");
            assertThat(status.getText(0, 1)).contains("x.d");
            assertThatThrownBy(() -> cdb.run("SELECT x FROM damaged")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("table=damaged");
            assertThatThrownBy(() -> cdb.run("INSERT INTO damaged VALUES (5)")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("table=damaged");
        } finally {
            Files.write(column, original);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult healthy = cdb.run("SELECT x FROM healthy ORDER BY x");
            assertThat(healthy.rowCount()).isEqualTo(2);
            assertThat(healthy.getLong(0, 0)).isEqualTo(1L);
            assertThat(healthy.getLong(1, 0)).isEqualTo(4L);
            final CdbResult damaged = cdb.run("SELECT x FROM damaged ORDER BY x");
            assertThat(damaged.rowCount()).isEqualTo(2);
            assertThat(damaged.getLong(0, 0)).isEqualTo(2L);
            assertThat(damaged.getLong(1, 0)).isEqualTo(3L);
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// An inaccessible checkpoint or previous definition leaves the table's acknowledged data in place.
    @ParameterizedTest
    @ValueSource(strings = {TableFiles.TXN, TableFiles.META_PREV})
    void inaccessibleCheckpointKeepsItsAcknowledgedRows(final String file, @TempDir final Path scratch)
            throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        final Path root = scratch.resolve("root");
        assumeTrue(Files.getFileStore(scratch).supportsFileAttributeView("posix"));
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("CREATE TABLE damaged (x LONG)");
            cdb.run("INSERT INTO healthy VALUES (1)");
            cdb.run("INSERT INTO damaged VALUES (2)");
        }
        final Path damaged = root.resolve("damaged");
        final Path partition;
        try (final Stream<Path> entries = Files.list(damaged)) {
            partition = entries.filter(Files::isDirectory).findFirst().orElseThrow();
        }
        final Path hidden = Files.createDirectory(scratch.resolve("hidden"));
        final Path checkpoint = damaged.resolve(file);
        if (file.equals(TableFiles.META_PREV)) {
            final Path txn = damaged.resolve(TableFiles.TXN);
            final long number = TableFiles.decodeTxn(StoreFiles.readText(txn), txn.toString()).number();
            final String meta = StoreFiles.readText(damaged.resolve(TableFiles.META));
            Files.writeString(checkpoint, TableFiles.encodePrev(new TableFiles.Prev(number + 1L, meta)));
        }
        final Path target = Files.move(checkpoint, hidden.resolve(file));
        Files.createSymbolicLink(checkpoint, target);
        final Set<PosixFilePermission> original = Files.getPosixFilePermissions(hidden);
        Files.setPosixFilePermissions(hidden, Set.of());
        try {
            assumeTrue(!Files.isReadable(hidden));
            for (int attempt = 0; attempt < 2; attempt++) {
                try (final Cdb cdb = Cdb.open(root)) {
                    assertThat(cdb.run("SELECT x FROM healthy").getLong(0, 0)).isEqualTo(1L);
                    assertThat(partition).isDirectory();
                    final CdbResult status = cdb.run(
                            "SELECT state, error, version_bytes FROM storage() WHERE table_name='damaged'");
                    assertThat(status.getText(0, 0)).isEqualTo("degraded");
                    assertThat(status.getText(0, 1)).contains(file);
                    assertThat(status.isNull(0, 2)).isTrue();
                    final CdbResult usage = cdb.run(
                            "SELECT version_bytes, total_bytes FROM storage() WHERE table_name IS NULL");
                    assertThat(usage.isNull(0, 0)).isTrue();
                    assertThat(usage.getLong(0, 1)).isPositive();
                }
            }
        } finally {
            Files.setPosixFilePermissions(hidden, original);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM damaged").getLong(0, 0)).isEqualTo(2L);
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// Recovery can reopen a checkpoint whose column file is already near the filesystem's name limit.
    @Test
    void reopensWithALongColumnFilename(@TempDir final Path root) {
        final long liveBefore = RowBlock.liveBytes();
        final String column = "\"" + "é".repeat(126) + "\"";
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE m (" + column + " LONG)");
            cdb.run("INSERT INTO m VALUES (42)");
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT " + column + " FROM m").getLong(0, 0)).isEqualTo(42L);
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// Startup refuses an unreadable catalog directory before recovering any table.
    @Test
    void unreadableCatalogDirectoryFailsPreflight(@TempDir final Path root) throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("CREATE TABLE damaged (x LONG)");
            cdb.run("INSERT INTO damaged VALUES (2)");
        }
        final Path directory = root.resolve("damaged");
        final Set<PosixFilePermission> original = Files.getPosixFilePermissions(directory);
        Files.setPosixFilePermissions(directory, Set.of(PosixFilePermission.OWNER_READ));
        try {
            assumeTrue(!Files.isExecutable(directory));
            assertThatThrownBy(() -> {
                try (final Cdb cdb = Cdb.open(root)) {
                    cdb.run("SHOW TABLES");
                }
            }).isInstanceOf(CdbException.class).hasCauseInstanceOf(IOException.class);
        } finally {
            Files.setPosixFilePermissions(directory, original);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM damaged").getLong(0, 0)).isEqualTo(2L);
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// Malformed checkpoint text leaves the affected table degraded, with its files untouched.
    @ParameterizedTest
    @CsvSource({
            TableFiles.TXN + ", invalid",
            TableFiles.TXN + ", ''",
            TableFiles.TXN + ", invalid partition name",
            TableFiles.TXN + ", missing partition",
            TableFiles.TXN + ", case alias",
            TableFiles.TXN + ", duplicate partition",
            TableFiles.TXN + ", oversized column count",
            TableFiles.TXN + ", contradictory column count",
            TableFiles.TXN + ", overflowing row count",
            TableFiles.META_PREV + ", invalid",
            TableFiles.META_PREV + ", empty previous definition"
    })
    void malformedCheckpointLeavesHealthyTablesAvailable(
            final String file,
            final String header,
            @TempDir final Path root
    ) throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("CREATE TABLE damaged (x LONG, y LONG)");
            cdb.run("INSERT INTO healthy VALUES (1)");
            cdb.run("INSERT INTO damaged VALUES (2, 20), (3, 30)");
        }
        final Path checkpoint = root.resolve("damaged").resolve(file);
        final boolean transaction = file.equals(TableFiles.TXN);
        final String original = transaction ? Files.readString(checkpoint) : null;
        final Path txnFile = root.resolve("damaged").resolve(TableFiles.TXN);
        final TableFiles.Txn txn = TableFiles.decodeTxn(StoreFiles.readText(txnFile), txnFile.toString());
        final TableFiles.Entry entry = txn.partitions().getFirst();
        final String folder = entry.folder();
        final String upper = folder.toUpperCase(Locale.ROOT);
        if (header.equals("case alias")) {
            assumeTrue(!folder.equals(upper) && Files.isDirectory(checkpoint.resolveSibling(upper)));
        }
        final String malformed = switch (header) {
            case "invalid partition name" -> original.replace(folder + '\t', "." + folder + '\t');
            case "missing partition" -> original.replace(folder + '\t', "absent.1\t");
            case "case alias" -> original.replace(folder + '\t', upper + '\t');
            case "duplicate partition" -> TableFiles.encodeTxn(txn.number(),
                    List.of(new TableFiles.Entry(folder, 1L, entry.columns()), entry));
            case "oversized column count" -> original.replace("@columns=2", "@columns=" + Integer.MAX_VALUE);
            case "contradictory column count" -> original.replace("@columns=2", "@columns=1");
            // Multiplying 2^61 + 1 by the eight-byte LONG width wraps to one row's bytes.
            case "overflowing row count" -> TableFiles.encodeTxn(txn.number(),
                    List.of(new TableFiles.Entry(folder, 2_305_843_009_213_693_953L, entry.columns())));
            case "empty previous definition" -> TableFiles.encodePrev(new TableFiles.Prev(txn.number() + 1L, ""));
            default -> header + '\n';
        };
        Files.writeString(checkpoint, malformed);
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM healthy").getLong(0, 0)).isEqualTo(1L);
            final CdbResult status = cdb.run("SELECT state, error FROM storage() WHERE table_name='damaged'");
            assertThat(status.getText(0, 0)).isEqualTo("degraded");
            assertThat(status.getText(0, 1)).contains(file);
            assertThat(Files.readString(checkpoint)).isEqualTo(malformed);
        } finally {
            if (transaction) {
                Files.writeString(checkpoint, original);
            } else {
                Files.delete(checkpoint);
            }
            assertThat(checkpoint.resolveSibling(folder)).isDirectory();
        }
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult rows = cdb.run("SELECT x, y FROM damaged ORDER BY x");
            assertThat(rows.rowCount()).isEqualTo(2);
            assertThat(rows.getLong(0, 0)).isEqualTo(2L);
            assertThat(rows.getLong(0, 1)).isEqualTo(20L);
            assertThat(rows.getLong(1, 0)).isEqualTo(3L);
            assertThat(rows.getLong(1, 1)).isEqualTo(30L);
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// Validate the prior definition before it can change which dictionaries are kept.
    @Test
    void malformedPreviousDefinitionKeepsSymbolDictionary(@TempDir final Path root) throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE healthy (x LONG)");
            cdb.run("CREATE TABLE damaged (s SYMBOL)");
            cdb.run("INSERT INTO healthy VALUES (1)");
            cdb.run("INSERT INTO damaged VALUES ('kept')");
        }
        final Path dir = root.resolve("damaged");
        final Path meta = dir.resolve(TableFiles.META);
        final Path previous = dir.resolve(TableFiles.META_PREV);
        final Path txnFile = dir.resolve(TableFiles.TXN);
        final String original = StoreFiles.readText(meta);
        final TableFiles.Txn txn = TableFiles.decodeTxn(StoreFiles.readText(txnFile), txnFile.toString());
        final String malformed = original.replace("col=s:", "col=bad/name:");
        Files.writeString(previous, TableFiles.encodePrev(new TableFiles.Prev(txn.number() + 1L, malformed)));
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM healthy").getLong(0, 0)).isEqualTo(1L);
            final CdbResult status = cdb.run("SELECT state, error FROM storage() WHERE table_name='damaged'");
            assertThat(status.getText(0, 0)).isEqualTo("degraded");
            assertThat(status.getText(0, 1)).contains(TableFiles.META_PREV);
            assertThat(Files.readString(meta)).isEqualTo(original);
        } finally {
            Files.writeString(meta, original);
            Files.deleteIfExists(previous);
            assertThat(dir.resolve("s.sym")).isRegularFile();
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT s FROM damaged").getText(0, 0)).isEqualTo("kept");
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// A log damaged before its last records is cut on open and the table opens without them, not degraded: the bytes
    /// cut are beside the log, counted once in the health, as log in the storage measure, in no backup, kept by the
    /// opens after it and gone with the table.
    @Test
    void aCutLogLeavesWhatItDroppedBesideIt(@TempDir final Path scratch) throws IOException {
        final Path live = scratch.resolve("live");
        final Path root = scratch.resolve("copy");
        try (final Cdb cdb = Cdb.open(live)) {
            cdb.run("CREATE TABLE m (ts TIMESTAMP, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
            for (int i = 0; i < 3; i++) {
                cdb.run("INSERT INTO m VALUES ('2026-11-01', " + i + ')');
            }
            copyTree(live, root);
        }
        final Path table = root.resolve("m");
        final Path log = table.resolve(Wal.FILE);
        final Path cut = table.resolve(Wal.CUT_FILE);
        final byte[] image = LogFrames.trim(log);
        // three records of one shape: the damage is in the second
        final int record = (image.length - Wal.HEADER) / 3;
        final int second = Wal.HEADER + record;
        image[second + record - 1] ^= 1;
        Files.write(log, image);
        final byte[] dropped = Arrays.copyOfRange(image, second, image.length);

        try (final Store store = Store.open(root)) {
            assertThat(read(store, "m")).hasSize(1);
            assertThat(store.health().cutLogs()).isEqualTo(1L);
            assertThat(store.health().degraded()).isFalse();
            assertThat(Files.readAllBytes(cut)).isEqualTo(dropped);
            assertThat(store.storageUsage().tables().getFirst().logBytes())
                    .isEqualTo(Files.size(log) + dropped.length);
        }
        final Path backup = scratch.resolve("backup");
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.health().cutLogs()).isZero();
            assertThat(Files.readAllBytes(cut)).isEqualTo(dropped);
            cdb.run("BACKUP TO '" + backup.toString().replace("'", "''") + '\'');
            try (final Stream<Path> files = Files.walk(backup)) {
                assertThat(files).noneMatch(path -> path.endsWith(Wal.CUT_FILE));
            }
            cdb.run("DROP TABLE m");
        }
        assertThat(table).doesNotExist();
    }

    /// One table's replay can fail while another recovers and accepts writes. The next open replays all acknowledged
    /// rows of the failed table once its checkpoint can be forced again.
    @ParameterizedTest
    @EnumSource(ReplayFault.class)
    void aFailedWalReplayLeavesOtherTablesAvailable(final ReplayFault fault, @TempDir final Path scratch)
            throws IOException {
        final boolean appendInPlace = fault == ReplayFault.COLUMN || fault == ReplayFault.DICTIONARY;
        final long liveBefore = RowBlock.liveBytes();
        final Path live = Files.createDirectory(scratch.resolve("live"));
        final Path recovered = scratch.resolve("recovered");
        final DiskModel disk = new DiskModel(live);
        final DiskModel recoveryDisk;
        final Path column;
        StoreFiles.recorder = disk;
        try (final Store store = Store.open(live)) {
            store.create(table("healthy", List.of()), false);
            store.create(table("damaged", List.of()), false);
            store.directRows = 0;
            commit(store, "healthy", List.of(row(DAY1, "a")));
            commit(store, "damaged", List.of(row(DAY1, "a")));
            final Path partition = StreamSupport.stream(store.states().spliterator(), false)
                    .filter(state -> state.key.equals("damaged"))
                    .findFirst().orElseThrow().current().partitions().getFirst().dir;
            column = recovered.resolve(live.relativize(partition.resolve("ts.d")));
            store.directRows = Integer.MAX_VALUE;
            store.applierPaused = appendInPlace;
            store.applyOnCommit = !appendInPlace;
            commit(store, "healthy", List.of(row(DAY1 + 1L, "b")));
            commit(store, "damaged", List.of(row(DAY1 + (appendInPlace ? 1L : Retention.DAY_MICROS), "b")));
            synchronized (disk) {
                DiskModel.write(recovered, disk.killImage());
                recoveryDisk = disk.afterKill(recovered);
            }
        } finally {
            StoreFiles.recorder = null;
        }
        final Path wal = recovered.resolve("damaged").resolve(Wal.FILE);
        final long walBytes = LogFrames.end(wal);
        assertThat(walBytes).isGreaterThan(HEADER_BYTES);
        final Path txnTemp = wal.resolveSibling(TableFiles.TXN + ".tmp");
        final Path failedFile = switch (fault) {
            case CHECKPOINT, CLEANUP -> txnTemp;
            case COLUMN -> column;
            case DICTIONARY -> wal.resolveSibling("sensor.sym");
        };
        recoveryDisk.failForce(failedFile::equals);
        if (fault == ReplayFault.CLEANUP) {
            recoveryDisk.failDelete(path -> path.equals(txnTemp) && Files.exists(path));
        }
        StoreFiles.recorder = recoveryDisk;
        try (final Cdb cdb = Cdb.open(recovered)) {
            assertThat(cdb.run("SELECT count() FROM healthy").getLong(0, 0)).isEqualTo(2L);
            cdb.run("INSERT INTO healthy (ts, n) VALUES ('2026-11-02', 9)");
            assertThat(cdb.run("SELECT count() FROM healthy").getLong(0, 0)).isEqualTo(3L);
            assertThatThrownBy(() -> cdb.run("SELECT * FROM damaged")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("table=damaged").hasMessageContaining("refuse force");
            assertThatThrownBy(() -> cdb.run("INSERT INTO damaged (ts, n) VALUES ('2026-11-02', 9)"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("table=damaged")
                    .hasMessageContaining("refuse force");
            assertThatThrownBy(() -> cdb.run("CREATE TABLE IF NOT EXISTS DAMAGED (x LONG)"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("table=damaged")
                    .hasRootCauseInstanceOf(IOException.class);
            assertThatThrownBy(() -> cdb.run("DROP TABLE IF EXISTS DAMAGED"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("table=damaged")
                    .hasRootCauseInstanceOf(IOException.class);
            final Path backup = scratch.resolve("backup");
            final String backupPath = backup.toString().replace("'", "''");
            assertThatThrownBy(() -> cdb.run("BACKUP TO '" + backupPath + "'"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("table=damaged")
                    .hasRootCauseInstanceOf(IOException.class);
            assertThat(backup).doesNotExist();
            final CdbResult tables = cdb.run("SELECT table_suspended FROM tables() WHERE table_name = 'damaged'");
            assertThat(tables.rowCount()).isEqualTo(1);
            assertThat(tables.getBoolean(0, 0)).isTrue();
            final CdbResult show = cdb.run("SHOW STORAGE");
            assertThat(show.rowCount()).isEqualTo(3);
            assertThat(show.getText(0, 0)).isEqualTo("damaged");
            assertThat(show.getText(0, 7)).isEqualTo("degraded");
            assertThat(show.getText(0, 8)).contains("refuse force");
            assertThat(show.getText(1, 0)).isEqualTo("healthy");
            assertThat(show.getText(1, 7)).isEqualTo("available");
            assertThat(show.isNull(1, 8)).isTrue();
            final CdbResult storage = cdb.run(
                    "SELECT state, error, log_bytes, version_bytes FROM storage() WHERE table_name = 'damaged'");
            assertThat(storage.rowCount()).isEqualTo(1);
            assertThat(storage.getText(0, 0)).isEqualTo("degraded");
            assertThat(storage.getText(0, 1)).contains("refuse force");
            assertThat(storage.getLong(0, 2)).isEqualTo(walBytes);
            assertThat(storage.getLong(0, 3)).isZero();
            assertAll(
                    () -> assertReplayFailure(cdb.run(
                            "SELECT suspended, errorMessage FROM wal_tables() WHERE name = 'damaged'")),
                    () -> assertReplayFailure(cdb.run(
                            "SELECT suspended, last_error FROM wal_apply_stats() WHERE table_name = 'damaged'")),
                    () -> assertReplayFailure(cdb.run("SELECT suspended, errorMessage FROM show_wal('DAMAGED')")),
                    () -> {
                        final CdbResult walStatus = cdb.run("SHOW WAL");
                        assertThat(walStatus.rowCount()).isEqualTo(2);
                        assertThat(walStatus.getText(0, 0)).isEqualTo("damaged");
                        assertThat(walStatus.getBoolean(0, 1)).isTrue();
                        assertThat(walStatus.getText(0, 6)).contains("refuse force");
                    },
                    () -> {
                        final CdbResult walStatus = cdb.run("SHOW WAL FROM DAMAGED");
                        assertThat(walStatus.rowCount()).isEqualTo(1);
                        assertThat(walStatus.getText(0, 0)).isEqualTo("damaged");
                        assertThat(walStatus.getBoolean(0, 1)).isTrue();
                        assertThat(walStatus.getText(0, 6)).contains("refuse force");
                    },
                    () -> assertThat(cdb.describe("SHOW WAL FROM DAMAGED").columnCount())
                            .isEqualTo(cdb.describe("SHOW WAL").columnCount()),
                    () -> assertThat(cdb.explain("SHOW WAL FROM DAMAGED")).contains("show_wal", "damaged"));
            final CdbResult stats = cdb.run(
                    "SELECT pending_txns, checkpoint_txn, log_bytes FROM wal_apply_stats() WHERE table_name='damaged'");
            assertThat(stats.rowCount()).isEqualTo(1);
            assertThat(stats.isNull(0, 0)).isTrue();
            assertThat(stats.getLong(0, 1)).isEqualTo(1L);
            assertThat(stats.getLong(0, 2)).isEqualTo(walBytes);
        } finally {
            StoreFiles.recorder = null;
        }
        if (appendInPlace) {
            assertThat(Files.size(column)).isEqualTo(2L * Long.BYTES);
        }
        StoreFiles.recorder = recoveryDisk;
        try (final Cdb cdb = Cdb.open(recovered)) {
            final CdbResult status = cdb.run(
                    "SELECT suspended, errorMessage FROM wal_tables() WHERE name='damaged'");
            assertThat(status.getBoolean(0, 0)).isTrue();
            assertThat(status.getText(0, 1)).contains(fault == ReplayFault.CLEANUP ? "refuse delete" : "refuse force");
            assertThat(cdb.run("SELECT count() FROM healthy").getLong(0, 0)).isEqualTo(3L);
        } finally {
            StoreFiles.recorder = null;
        }
        assertThat(Files.size(wal)).isEqualTo(walBytes);
        try (final Cdb cdb = Cdb.open(recovered)) {
            final CdbResult damaged = cdb.run("SELECT sensor FROM damaged ORDER BY ts");
            assertThat(damaged.rowCount()).isEqualTo(2);
            assertThat(damaged.getText(0, 0)).isEqualTo("a");
            assertThat(damaged.getText(1, 0)).isEqualTo("b");
            final CdbResult healthy = cdb.run("SELECT sensor, n FROM healthy ORDER BY ts");
            assertThat(healthy.rowCount()).isEqualTo(3);
            assertThat(healthy.getText(0, 0)).isEqualTo("a");
            assertThat(healthy.getText(1, 0)).isEqualTo("b");
            assertThat(healthy.getLong(2, 1)).isEqualTo(9L);
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// Once replayed data is durable, a failed force of either the WAL truncate or new header degrades the table.
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aFailedReplayWalResetDegradesTheTable(final int forceToFail, @TempDir final Path scratch) throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        final Path live = Files.createDirectory(scratch.resolve("live"));
        final Path recovered = scratch.resolve("recovered");
        final DiskModel disk = new DiskModel(live);
        final DiskModel recoveryDisk;
        StoreFiles.recorder = disk;
        try (final Store store = Store.open(live)) {
            store.applierPaused = true;
            store.directRows = Integer.MAX_VALUE;
            store.create(table("damaged", List.of()), false);
            commit(store, "damaged", List.of(row(DAY1, "acknowledged")));
            synchronized (disk) {
                DiskModel.write(recovered, disk.killImage());
                recoveryDisk = disk.afterKill(recovered);
            }
        } finally {
            StoreFiles.recorder = null;
        }
        final Path wal = recovered.resolve("damaged").resolve(Wal.FILE);
        final AtomicInteger walForces = new AtomicInteger();
        recoveryDisk.failForce(path -> wal.equals(path) && walForces.incrementAndGet() == forceToFail);
        StoreFiles.recorder = recoveryDisk;
        try (final Cdb cdb = Cdb.open(recovered)) {
            assertThat(walForces.get()).isEqualTo(forceToFail);
            final CdbResult status = cdb.run("SELECT state, error FROM storage() WHERE table_name = 'damaged'");
            assertThat(status.getText(0, 0)).isEqualTo("degraded");
            assertThat(status.getText(0, 1)).contains("refuse force");
            final CdbResult walStatus = cdb.run("SELECT log_bytes FROM wal_apply_stats() WHERE table_name='damaged'");
            assertThat(walStatus.getLong(0, 0)).isEqualTo(Files.size(wal));
            assertThatThrownBy(() -> cdb.run("SELECT * FROM damaged"))
                    .isInstanceOf(CdbException.class).hasCauseInstanceOf(IOException.class);
        } finally {
            StoreFiles.recorder = null;
        }
        recoveryDisk.failForce(wal::equals);
        StoreFiles.recorder = recoveryDisk;
        try (final Cdb cdb = Cdb.open(recovered)) {
            assertReplayFailure(cdb.run(
                    "SELECT suspended, errorMessage FROM wal_tables() WHERE name='damaged'"));
        } finally {
            StoreFiles.recorder = null;
        }
        final Path powerCut = scratch.resolve("power-cut");
        DiskModel.write(powerCut, recoveryDisk.strictImage());
        for (final Path root : List.of(recovered, powerCut)) {
            try (final Cdb cdb = Cdb.open(root)) {
                final CdbResult rows = cdb.run("SELECT sensor FROM damaged");
                assertThat(rows.rowCount()).isEqualTo(1);
                assertThat(rows.getText(0, 0)).isEqualTo("acknowledged");
            }
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// A failed checkpoint-tail trim closes the WAL force channel even though the table was never registered.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailedCheckpointTrimClosesTheWalChannel(final boolean dictionary, @TempDir final Path root)
            throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        final DiskModel disk = new DiskModel(root);
        final Path directory = root.resolve("damaged");
        final Path wal = directory.resolve(Wal.FILE);
        final Path data;
        StoreFiles.recorder = disk;
        try {
            try (final Store store = Store.open(root)) {
                store.create(table("damaged", List.of()), false);
                store.directRows = 0;
                commit(store, "damaged", List.of(row(DAY1, "kept")));
                final TableState state = store.states().iterator().next();
                data = dictionary ? directory.resolve("sensor.sym")
                        : state.current().partitions().getFirst().dir.resolve("ts.d");
            }
            StoreFiles.append(data, ByteBuffer.allocate(Long.BYTES), true);
            disk.failForce(data::equals);
            disk.watchForceOpen(wal);
            try (final Cdb cdb = Cdb.open(root); final FileChannel opened = disk.watchedForceChannel()) {
                assertReplayFailure(cdb.run(
                        "SELECT suspended, errorMessage FROM wal_tables() WHERE name='damaged'"));
                assertThat(opened).isNotNull();
                assertThat(opened.isOpen()).isFalse();
            }
            try (final Cdb cdb = Cdb.open(root)) {
                assertReplayFailure(cdb.run(
                        "SELECT suspended, errorMessage FROM wal_tables() WHERE name='damaged'"));
            }
        } finally {
            StoreFiles.recorder = null;
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT sensor FROM damaged").getText(0, 0)).isEqualTo("kept");
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    private static void assertReplayFailure(final CdbResult status) {
        assertThat(status.rowCount()).isEqualTo(1);
        assertThat(status.getBoolean(0, 0)).isTrue();
        assertThat(status.getText(0, 1)).contains("refuse force");
    }

    /// Right before a commit's record is appended and forced, a reader on another thread reads the rows before it;
    /// once `commit` returns, a reader reads them.
    @Test
    void aCommitIsVisibleOnlyOnceItsRecordIsForced(@TempDir final Path root) throws InterruptedException {
        try (final Store store = Store.open(root)) {
            store.create(table("m", List.of()), false);
            commit(store, "m", List.of(row(DAY1, "a")));
            final AtomicInteger seenInForce = new AtomicInteger(-1);
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final AtomicBoolean joined = new AtomicBoolean();
            store.beforeWalAppend = () -> {
                final CountDownLatch read = new CountDownLatch(1);
                Thread.ofVirtual().name("cdb-wal-test-reader").start(() -> {
                    try (final TableReader reader = store.reader("m")) {
                        seenInForce.set(rows(reader).size());
                    } catch (final Throwable t) {
                        failure.set(t);
                    } finally {
                        read.countDown();
                    }
                });
                try {
                    joined.set(read.await(10L, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            commit(store, "m", List.of(row(DAY1 + 1L, "b")));
            assertThat(joined).isTrue();
            assertThat(failure.get()).isNull();
            assertThat(seenInForce.get()).isEqualTo(1);
            final AtomicInteger seenAfter = new AtomicInteger(-1);
            final CountDownLatch read = new CountDownLatch(1);
            Thread.ofVirtual().name("cdb-wal-test-reader").start(() -> {
                try (final TableReader reader = store.reader("m")) {
                    seenAfter.set(rows(reader).size());
                } finally {
                    read.countDown();
                }
            });
            assertThat(read.await(10L, TimeUnit.SECONDS)).isTrue();
            assertThat(seenAfter.get()).isEqualTo(2);
        }
    }

    /// Sixty seeded commits to a table without dedup keys and to one with them, each table's writer held open across
    /// them: in-order and out-of-order rows across days, symbols, NULLs, an added column, a TTL and a truncate. A
    /// store that logs and checkpoints every three records reads the same rows as a reference that checkpoints every
    /// commit and always rewrites: after each commit, after both close and open again, and when the logging store's
    /// files, copied while its writers were open after their last commit, are opened, which replays their log.
    /// Replay with `CDB_WAL_SEED=<seed>` in the environment of the Gradle run.
    @Test
    void aLoggingStoreReadsAsOneThatCheckpointsEveryCommit(@TempDir final Path root) throws IOException {
        final long seed = Long.getLong("cdb.wal.seed", System.nanoTime());
        System.out.println("aLoggingStoreReadsAsOneThatCheckpointsEveryCommit seed=" + seed);
        final Random random = new Random(seed);
        final List<String> tables = List.of("m", "k");
        final Path copy = root.resolve("copy");
        Store subject = logging(root.resolve("subject"));
        Store reference = checkpointing(root.resolve("reference"));
        try {
            subject.create(table("m", List.of()), false);
            reference.create(table("m", List.of()), false);
            subject.create(table("k", List.of("ts", "sensor")), false);
            reference.create(table("k", List.of("ts", "sensor")), false);
            final List<TableWriter> writers = new ArrayList<>();
            try {
                for (final String t : tables) {
                    writers.add(subject.writer(t, 1_000L));
                    writers.add(reference.writer(t, 1_000L));
                }
                long clock = DAY1;
                for (int step = 0; step < STEPS; step++) {
                    clock += random.nextInt(4) * HOUR_MICROS + 1L;
                    final List<Row> rows = randomRows(random, clock, 1 + random.nextInt(6));
                    for (int i = 0; i < writers.size(); i++) {
                        final TableWriter w = writers.get(i);
                        if (step == 15) {
                            w.addColumn(new ColumnDef("extra", CdbType.LONG));
                        } else if (step == 30) {
                            w.setTtl(2L * Retention.DAY_MICROS);
                        } else if (step == 40) {
                            w.truncate();
                        }
                        write(w, rows);
                        w.commit();
                        if (i % 2 == 1) {
                            assertSameRows(subject, reference, tables.get(i / 2), "seed=" + seed + " step=" + step);
                        }
                    }
                }
                // two last commits left in the log, so the copy has records to replay
                subject.checkpointRecords = Integer.MAX_VALUE;
                for (int last = 0; last < 2; last++) {
                    clock += HOUR_MICROS;
                    final List<Row> rows = randomRows(random, clock, 3);
                    for (final TableWriter w : writers) {
                        write(w, rows);
                        w.commit();
                    }
                }
                for (final String t : tables) {
                    assertThat(Files.size(root.resolve("subject").resolve(t).resolve(Wal.FILE)))
                            .as("seed=%d", seed).isGreaterThan(HEADER_BYTES);
                }
                // every table's apply lock held for the copy, so no apply replaces a folder under it: a crash's files
                // are one instant's
                final List<TableState> held = new ArrayList<>();
                try {
                    for (final TableState state : subject.states()) {
                        state.applyLock.lock();
                        held.add(state);
                    }
                    copyTree(root.resolve("subject"), copy);
                } finally {
                    for (final TableState state : held) {
                        state.applyLock.unlock();
                    }
                }
            } finally {
                for (final TableWriter w : writers) {
                    w.close();
                }
            }
            // a writer's close keeps the log; the store's close checkpoints each table
            for (final String t : tables) {
                assertThat(Files.size(root.resolve("subject").resolve(t).resolve(Wal.FILE)))
                        .as("seed=%d", seed).isGreaterThan(HEADER_BYTES);
            }
            subject.close();
            reference.close();
            for (final String t : tables) {
                assertThat(Files.size(root.resolve("subject").resolve(t).resolve(Wal.FILE)))
                        .as("seed=%d", seed).isEqualTo(HEADER_BYTES);
            }
            subject = logging(root.resolve("subject"));
            reference = checkpointing(root.resolve("reference"));
            for (final String t : tables) {
                assertSameRows(subject, reference, t, "seed=" + seed + " reopened");
            }
            subject.close();
            subject = logging(copy);
            for (final String t : tables) {
                assertSameRows(subject, reference, t, "seed=" + seed + " copied open");
                assertThat(Files.size(copy.resolve(t).resolve(Wal.FILE))).as("seed=%d", seed)
                        .isEqualTo(HEADER_BYTES);
            }
        } finally {
            // Store.close is idempotent: the stores closed above close again as a no-op
            final Store lastReference = reference;
            try (lastReference) {
                subject.close();
            }
        }
    }

    /// A folder no reader holds stays while the checkpointed `_txn` names it, though the published snapshot does not;
    /// the next checkpoint deletes it, and keeps one a reader holds until that reader closes. Each earlier row rewrites
    /// the partition as a new folder; a checkpoint every two records.
    @Test
    void aFolderGoesOnlyWhenUnheldAndNotCheckpointed(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.applyOnCommit = true;
            store.checkpointRecords = 2;
            store.create(table("m", List.of()), false);
            final Path dir = root.resolve("m");
            try (final TableWriter w = store.writer("m", 1_000L)) {
                write(w, List.of(row(DAY1 + 10L, "a")));
                w.commit();
                write(w, List.of(row(DAY1 + 5L, "b")));
                w.commit();
                assertThat(folders(dir)).containsExactly(folder(2L));
                write(w, List.of(row(DAY1 + 2L, "c")));
                w.commit();
                assertThat(folders(dir)).containsExactlyInAnyOrder(folder(2L), folder(3L));
                try (final TableReader held = store.reader("m")) {
                    write(w, List.of(row(DAY1 + 1L, "d")));
                    w.commit();
                    assertThat(folders(dir)).containsExactlyInAnyOrder(folder(3L), folder(4L));
                    assertThat(rows(held)).hasSize(3);
                }
                assertThat(folders(dir)).containsExactly(folder(4L));
            }
        }
    }

    /// The log grows by a record per commit until a checkpoint cuts it back to its header: at three records, and by
    /// `Store.checkpoint` after one that failed kept the log; a writer's close keeps it.
    @Test
    void aCheckpointCutsTheLogToItsHeader(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.applyOnCommit = true;
            store.checkpointRecords = 3;
            store.create(table("m", List.of()), false);
            final Path wal = root.resolve("m").resolve(Wal.FILE);
            assertThat(Files.size(wal)).isEqualTo(HEADER_BYTES);
            try (final TableWriter w = store.writer("m", 1_000L)) {
                write(w, List.of(row(DAY1, "a")));
                w.commit();
                final long one = LogFrames.end(wal);
                write(w, List.of(row(DAY1 + 1L, "a")));
                w.commit();
                assertThat(LogFrames.end(wal)).isGreaterThan(one).isGreaterThan(HEADER_BYTES);
                write(w, List.of(row(DAY1 + 2L, "a")));
                w.commit();
                assertThat(Files.size(wal)).isEqualTo(HEADER_BYTES);
                write(w, List.of(row(DAY1 + 3L, "a")));
                w.commit();
                assertThat(Files.size(wal)).isGreaterThan(HEADER_BYTES);
            }
            final long four = Files.size(wal);
            assertThat(four).isGreaterThan(HEADER_BYTES);
            final AtomicBoolean armed = new AtomicBoolean(true);
            StoreFiles.recorder = new Quiet() {
                @Override
                public void forcing(final Path file) throws IOException {
                    if (file.getFileName().toString().endsWith(".d") && armed.getAndSet(false)) {
                        throw new IOException("injected force failure");
                    }
                }
            };
            try {
                assertThatThrownBy(() -> store.checkpoint("m")).isInstanceOf(CdbException.class);
            } finally {
                StoreFiles.recorder = null;
            }
            assertThat(armed).isFalse();
            assertThat(Files.size(wal)).isEqualTo(four);
            store.checkpoint("m");
            assertThat(Files.size(wal)).isEqualTo(HEADER_BYTES);
            assertThat(read(store, "m")).hasSize(4);
        }
    }

    /// Small commits each through a writer of its own, opened and closed around the commit as a group commit or a
    /// statement does, leave a record each in the log and `_txn` as the table's creation wrote it: no commit pays a
    /// checkpoint. The store's close checkpoints them.
    @Test
    void aWriterPerCommitLeavesEveryCommitInTheLog(@TempDir final Path scratch) throws IOException {
        final long liveBefore = RowBlock.liveBytes();
        final Path root = scratch.resolve("live");
        final Path dir = root.resolve("m");
        final Path copy = scratch.resolve("copy");
        try (final Store store = Store.open(root)) {
            store.create(table("m", List.of()), false);
            final byte[] created = Files.readAllBytes(dir.resolve(TableFiles.TXN));
            for (int c = 0; c < 5; c++) {
                commit(store, "m", List.of(row(DAY1 + c, "a")));
            }
            assertThat(Files.readAllBytes(dir.resolve(TableFiles.TXN))).isEqualTo(created);
            copyTree(dir, copy);
        }
        final Wal copiedWal = Wal.open(copy);
        try {
            final List<Wal.Entry> entries = copiedWal.scan(0L, table("m", List.of()));
            try {
                assertThat(entries).extracting(Wal.Entry::txn).containsExactly(1L, 2L, 3L, 4L, 5L);
            } finally {
                for (final Wal.Entry entry : entries) {
                    if (entry.rows() != null) {
                        entry.rows().close();
                    }
                }
            }
        } finally {
            copiedWal.close();
        }
        assertThat(Files.size(dir.resolve(Wal.FILE))).isEqualTo(HEADER_BYTES);
        try (final Store store = Store.open(root)) {
            assertThat(read(store, "m")).hasSize(5);
        }
        BlockLeaks.assertNoBlockMemoryHeld(liveBefore);
    }

    /// A commit whose log force fails throws and publishes nothing; the table refuses every later commit, of that
    /// writer or the next, until the store opens again, when the logged commit before it is replayed and it is not
    /// there.
    @Test
    void aFailedLogForceRefusesTheTableUntilReopen(@TempDir final Path root) throws IOException {
        final List<String> before;
        try (final Store store = Store.open(root)) {
            store.create(table("m", List.of()), false);
            final AtomicBoolean armed = new AtomicBoolean(true);
            try (final TableWriter w = store.writer("m", 1_000L)) {
                write(w, List.of(row(DAY1, "a")));
                w.commit();
                before = read(store, "m");
                StoreFiles.recorder = new Quiet() {
                    @Override
                    public void forcing(final Path file) throws IOException {
                        if (file.getFileName().toString().equals(Wal.FILE) && armed.getAndSet(false)) {
                            throw new IOException("injected force failure");
                        }
                    }
                };
                write(w, List.of(row(DAY1 + 1L, "b")));
                try {
                    assertThatThrownBy(w::commit).isInstanceOf(CdbException.class);
                } finally {
                    StoreFiles.recorder = null;
                }
                assertThat(armed).isFalse();
                assertThat(read(store, "m")).isEqualTo(before);
                assertThatThrownBy(w::commit).isInstanceOf(CdbException.class);
            }
            assertThat(Files.size(root.resolve("m").resolve(Wal.FILE))).isGreaterThan(HEADER_BYTES);
            try (final TableWriter w = store.writer("m", 1_000L)) {
                write(w, List.of(row(DAY1 + 2L, "c")));
                assertThatThrownBy(w::commit).isInstanceOf(CdbException.class);
            }
            assertThat(read(store, "m")).isEqualTo(before);
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store, "m")).isEqualTo(before);
            commit(store, "m", List.of(row(DAY1 + 3L, "d")));
            assertThat(read(store, "m")).hasSize(2);
        }
    }

    /// A commit whose log write fails, the log cut back, throws and publishes nothing, and refuses that commit only:
    /// the writer's next commit lands, and so do the next writer's, as the store opens again.
    @Test
    void aFailedLogWriteRefusesOnlyItsCommit(@TempDir final Path root) throws IOException {
        final List<String> after;
        try (final Store store = Store.open(root)) {
            store.create(table("m", List.of()), false);
            final AtomicBoolean armed = new AtomicBoolean(true);
            try (final TableWriter w = store.writer("m", 1_000L)) {
                write(w, List.of(row(DAY1, "a")));
                w.commit();
                final List<String> before = read(store, "m");
                StoreFiles.recorder = new Quiet() {
                    @Override
                    public void wrote(final Path file, final long position, final ByteBuffer bytes)
                            throws IOException {
                        if (file.getFileName().toString().equals(Wal.FILE) && armed.getAndSet(false)) {
                            throw new IOException("injected write failure");
                        }
                    }
                };
                write(w, List.of(row(DAY1 + 1L, "b")));
                try {
                    assertThatThrownBy(w::commit).isInstanceOf(CdbException.class)
                            .hasMessageContaining("injected write failure");
                } finally {
                    StoreFiles.recorder = null;
                }
                assertThat(armed).isFalse();
                assertThat(read(store, "m")).isEqualTo(before);
                w.commit();
            }
            try (final TableWriter w = store.writer("m", 1_000L)) {
                write(w, List.of(row(DAY1 + 2L, "c")));
                w.commit();
            }
            after = read(store, "m");
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store, "m")).isEqualTo(after);
        }
        assertThat(after).hasSize(3);
    }

    /// An interrupt that closes the log's channel during its force fails the commit, and the log is cut back all the
    /// same: the cut runs with the interrupt cleared, so the commit does not come back when the store opens again.
    @Test
    void anInterruptDuringTheLogForceLeavesNoRecord(@TempDir final Path root) throws IOException {
        final List<String> before;
        try (final Store store = Store.open(root)) {
            store.create(table("m", List.of()), false);
            final AtomicBoolean armed = new AtomicBoolean(true);
            try (final TableWriter w = store.writer("m", 1_000L)) {
                write(w, List.of(row(DAY1, "a")));
                w.commit();
                before = read(store, "m");
                StoreFiles.recorder = new Quiet() {
                    @Override
                    public void forcing(final Path file) throws IOException {
                        if (file.getFileName().toString().equals(Wal.FILE) && armed.getAndSet(false)) {
                            Thread.currentThread().interrupt();
                            throw new ClosedByInterruptException();
                        }
                    }
                };
                write(w, List.of(row(DAY1 + 1L, "b")));
                try {
                    assertThatThrownBy(w::commit).isInstanceOf(CdbException.class);
                } finally {
                    StoreFiles.recorder = null;
                    assertThat(Thread.interrupted()).isTrue();
                }
            }
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store, "m")).isEqualTo(before);
        }
    }

    /// A checkpoint whose force fails leaves the commit that ran it answered and in the log, and refuses the table's
    /// later commits until the store opens again, which replays the log: a retry could take a force for good after a
    /// failed one lost the data, and cut the log that holds it.
    @Test
    void aFailedCheckpointRefusesTheTableAndKeepsTheLog(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.applyOnCommit = true;
            store.checkpointRecords = 2;
            store.create(table("m", List.of()), false);
            final AtomicBoolean armed = new AtomicBoolean(true);
            try (final TableWriter w = store.writer("m", 1_000L)) {
                write(w, List.of(row(DAY1, "a")));
                w.commit();
                StoreFiles.recorder = new Quiet() {
                    @Override
                    public void forcing(final Path file) throws IOException {
                        if (file.getFileName().toString().endsWith(".d") && armed.getAndSet(false)) {
                            throw new IOException("injected force failure");
                        }
                    }
                };
                write(w, List.of(row(DAY1 + 1L, "b")));
                try {
                    w.commit();
                } finally {
                    StoreFiles.recorder = null;
                }
                assertThat(armed).isFalse();
                assertThat(read(store, "m")).hasSize(2);
                write(w, List.of(row(DAY1 + 2L, "c")));
                assertThatThrownBy(w::commit).isInstanceOf(CdbException.class);
            }
            assertThat(Files.size(root.resolve("m").resolve(Wal.FILE))).isGreaterThan(HEADER_BYTES);
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store, "m")).hasSize(2);
        }
    }

    /// A commit of fewer rows than `directRows` whose log record would still take `checkpointBytes` or more, counting
    /// three bytes per text char, is written as a checkpoint: its text is not copied twice more into a record.
    @Test
    void aCommitWhoseRecordWouldPassTheByteLimitIsCheckpointed(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.checkpointBytes = 1_000L;
            store.create(table("m", List.of()), false);
            try (final TableWriter w = store.writer("m", 1_000L)) {
                write(w, List.of(new Row(DAY1, "a", 1.0, "x".repeat(400), 1L, true, 7L)));
                w.commit();
            }
            assertThat(Files.size(root.resolve("m").resolve(Wal.FILE))).isEqualTo(HEADER_BYTES);
            assertThat(TableFiles.decodeTxn(StoreFiles.readText(root.resolve("m").resolve(TableFiles.TXN)), "_txn")
                    .number()).isEqualTo(1L);
        }
    }

    /// A kill right after a direct commit moved `_txn` into place, before its checkpoint cut the log, leaves records
    /// at or before `_txn`'s transaction: the open cuts them, so the next logged commit follows `_txn` and a second
    /// kill opens with every commit.
    @Test
    void recordsBeforeADirectCommitDoNotGapTheLog(@TempDir final Path root) throws IOException {
        final Path image = root.resolve("image");
        final Path again = root.resolve("again");
        try (final Store store = Store.open(root.resolve("store"))) {
            store.create(table("m", List.of()), false);
            commit(store, "m", List.of(row(DAY1, "a")));
            commit(store, "m", List.of(row(DAY1 + 1L, "b")));
            final AtomicBoolean armed = new AtomicBoolean(true);
            StoreFiles.recorder = new Quiet() {
                @Override
                public void moved(final Path from, final Path to) {
                    if (to.getFileName().toString().equals(TableFiles.TXN) && armed.getAndSet(false)) {
                        try {
                            copyTree(root.resolve("store"), image);
                        } catch (final IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }
                }
            };
            store.directRows = 1;
            try {
                commit(store, "m", List.of(row(DAY1 + 2L, "c")));
            } finally {
                StoreFiles.recorder = null;
            }
            assertThat(armed).isFalse();
        }
        try (final Store store = Store.open(image)) {
            assertThat(read(store, "m")).hasSize(3);
            commit(store, "m", List.of(row(DAY1 + 3L, "d")));
            copyTree(image, again);
        }
        try (final Store store = Store.open(again)) {
            assertThat(read(store, "m")).hasSize(4);
        }
    }

    /// A direct commit whose checkpoint fails throws and refuses the table's later commits until the store opens
    /// again: a retry could take a failed force for good.
    @Test
    void aFailedDirectCheckpointRefusesTheTable(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.directRows = 1;
            store.create(table("m", List.of()), false);
            final AtomicBoolean armed = new AtomicBoolean(true);
            try (final TableWriter w = store.writer("m", 1_000L)) {
                StoreFiles.recorder = new Quiet() {
                    @Override
                    public void forcing(final Path file) throws IOException {
                        if (file.getFileName().toString().endsWith(".d") && armed.getAndSet(false)) {
                            throw new IOException("injected force failure");
                        }
                    }
                };
                write(w, List.of(row(DAY1, "a")));
                try {
                    assertThatThrownBy(w::commit).isInstanceOf(CdbException.class);
                } finally {
                    StoreFiles.recorder = null;
                }
                assertThat(armed).isFalse();
                write(w, List.of(row(DAY1 + 1L, "b")));
                assertThatThrownBy(w::commit).isInstanceOf(CdbException.class)
                        .hasMessageStartingWith("refuse commit to failed table");
            }
        }
    }

    /// A symbol dictionary's first keys, appended to a partition that already holds rows, create its file at the
    /// checkpoint: the table folder is forced before `_txn` names them, so a power cut that keeps `_txn` keeps the
    /// file, and the rows read their values, not NULL.
    @Test
    void aDictionaryCreatedByACheckpointSurvivesAPowerCut(@TempDir final Path root) throws IOException {
        final Path store = root.resolve("store");
        Files.createDirectories(store);
        final DiskModel model = new DiskModel(store);
        StoreFiles.recorder = model;
        try (final Store s = Store.open(store)) {
            s.create(table("m", List.of()), false);
            commit(s, "m", List.of(row(DAY1, null)));
            s.checkpoint("m");
            commit(s, "m", List.of(row(DAY1 + 1L, "a")));
            s.checkpoint("m");
        } finally {
            StoreFiles.recorder = null;
        }
        // the last checkpoint's move of _txn: cut right after it, before the folder force that follows
        int moved = -1;
        for (int k = 0; k < model.operations(); k++) {
            if (model.describe(k).startsWith("moved ") && model.describe(k).endsWith(TableFiles.TXN)) {
                moved = k;
            }
        }
        assertThat(moved).isNotNegative();
        final DiskModel cut = model.at(moved + 1);
        for (int seed = 0; seed < 64; seed++) {
            final Path image = root.resolve("image-" + seed);
            DiskModel.write(image, cut.adversarialImage(0x9E3779B97F4A7C15L * (seed + 1)));
            try (final Store s = Store.open(image)) {
                final List<String> rows = read(s, "m");
                if (rows.size() == 2) {
                    assertThat(rows).as("seed " + seed).anyMatch(r -> r.startsWith("\"a\"|"));
                }
            }
        }
    }

    /// A thread interrupted right before its commit's log append commits all the same, and is still interrupted after:
    /// the log's force does not run with the interrupt set, which would close its channel.
    @Test
    void anInterruptBeforeTheLogAppendNeitherFailsTheCommitNorIsLost(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(table("m", List.of()), false);
            store.beforeWalAppend = () -> Thread.currentThread().interrupt();
            final boolean interrupted;
            try (final TableWriter w = store.writer("m", 1_000L)) {
                write(w, List.of(row(DAY1, "a")));
                try {
                    w.commit();
                } finally {
                    interrupted = Thread.interrupted();
                }
                assertThat(read(store, "m")).hasSize(1);
            }
            assertThat(interrupted).isTrue();
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store, "m")).hasSize(1);
        }
    }

    /// Creating a table forces the root folder, so the table's entry survives a power cut.
    @Test
    void creatingATableForcesTheRoot(@TempDir final Path root) {
        final List<Path> forced = new ArrayList<>();
        try (final Store store = Store.open(root)) {
            StoreFiles.recorder = new Quiet() {
                @Override
                public void folderForcing(final Path folder) {
                    forced.add(folder);
                }
            };
            try {
                store.create(table("m", List.of()), false);
            } finally {
                StoreFiles.recorder = null;
            }
        }
        assertThat(forced).contains(root);
    }

    /// A checkpoint whose `_txn` names a new partition folder forces the table folder before it moves `_txn` into
    /// place: entries of one folder reach the device in any order unless forced, so `_txn` could otherwise survive a
    /// power cut that loses the folder it names.
    @Test
    void aCheckpointForcesTheNewFoldersEntriesBeforeItsTxn(@TempDir final Path root) {
        final List<String> events = new ArrayList<>();
        final Path dir = root.resolve("m");
        try (final Store store = Store.open(root)) {
            store.create(table("m", List.of()), false);
            commit(store, "m", List.of(row(DAY1, "a")));
            StoreFiles.recorder = new Quiet() {
                @Override
                public void folderForcing(final Path folder) {
                    events.add("force " + folder);
                }

                @Override
                public void moved(final Path from, final Path to) {
                    events.add("move " + to);
                }
            };
            try {
                store.checkpoint("m");
            } finally {
                StoreFiles.recorder = null;
            }
        }
        assertThat(events).containsSubsequence("force " + dir, "move " + dir.resolve(TableFiles.TXN));
    }

    private static Store logging(final Path root) {
        final Store store = Store.open(root);
        store.checkpointRecords = 3;
        return store;
    }

    private static Store checkpointing(final Path root) {
        final Store store = Store.open(root);
        store.directRows = 0;
        store.appendInPlace = false;
        return store;
    }

    private static TableDef table(final String name, final List<String> dedupKeys) {
        return new TableDef(name, List.of(
                new ColumnDef("sensor", CdbType.SYMBOL),
                new ColumnDef("value", CdbType.DOUBLE),
                new ColumnDef("note", CdbType.VARCHAR),
                new ColumnDef("n", CdbType.LONG),
                new ColumnDef("flag", CdbType.BOOLEAN),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 5, PartitionBy.DAY, dedupKeys, 0L);
    }

    private static String folder(final long txn) {
        return TableFiles.folder(DAY1, PartitionBy.DAY, txn);
    }

    private static Row row(final long ts, final String sensor) {
        return new Row(ts, sensor, 1.0, "note", 1L, true, 7L);
    }

    /// `count` rows around `clock`: most after it, a quarter up to half a day before it, NULLs in every nullable
    /// column.
    private static List<Row> randomRows(final Random random, final long clock, final int count) {
        final List<Row> rows = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final long ts = random.nextInt(4) == 0
                    ? Math.max(DAY1, clock - random.nextLong(12L * HOUR_MICROS))
                    : clock + random.nextInt(1_000);
            rows.add(new Row(ts, SENSORS[random.nextInt(SENSORS.length)],
                    random.nextInt(5) == 0 ? Double.NaN : random.nextInt(100) * 0.5,
                    random.nextInt(5) == 0 ? null : "n" + random.nextInt(50),
                    random.nextInt(5) == 0 ? Long.MIN_VALUE : random.nextInt(1_000),
                    random.nextBoolean(),
                    random.nextInt(5) == 0 ? Long.MIN_VALUE : random.nextInt(1_000)));
        }
        return rows;
    }

    private static void write(final TableWriter w, final List<Row> rows) {
        final int extra = w.def().columnIndex("extra");
        for (final Row r : rows) {
            w.newRow(r.ts);
            w.putText(0, r.sensor);
            w.putDouble(1, r.value);
            w.putText(2, r.note);
            w.putLong(3, r.n);
            w.putBoolean(4, r.flag);
            if (extra >= 0) {
                w.putLong(extra, r.extra);
            }
            w.endRow();
        }
    }

    private static void commit(final Store store, final String table, final List<Row> rows) {
        try (final TableWriter w = store.writer(table, 1_000L)) {
            write(w, rows);
            w.commit();
        }
    }

    private static List<String> read(final Store store, final String table) {
        try (final TableReader reader = store.reader(table)) {
            return rows(reader);
        }
    }

    private static void assertSameRows(final Store subject, final Store reference, final String table,
            final String context) {
        assertThat(subject.def(table)).as("%s table=%s", context, table).isEqualTo(reference.def(table));
        assertThat(read(subject, table)).as("%s table=%s", context, table).isEqualTo(read(reference, table));
    }

    private static List<String> folders(final Path table) {
        try (final Stream<Path> entries = Files.list(table)) {
            return entries.filter(Files::isDirectory).map(p -> p.getFileName().toString()).toList();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // a store's files as a crash leaves them in the page cache: the open store's lock file left out
    private static void copyTree(final Path from, final Path to) throws IOException {
        try (final Stream<Path> paths = Files.walk(from)) {
            for (final Path path : paths.toList()) {
                if (path.getFileName().toString().equals("_lock")) {
                    continue;
                }
                final Path target = to.resolve(from.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(path, target);
                }
            }
        }
    }

    /// One row of the tests' tables; `extra` goes to the column the differential adds.
    private record Row(long ts, String sensor, double value, String note, long n, boolean flag, long extra) {
    }

    /// A recorder that sees nothing; a test overrides the operation it fails or watches.
    private static class Quiet implements StoreFiles.Recorder {

        @Override
        public void created(final Path path) {
        }

        @Override
        public void wrote(final Path file, final long position, final ByteBuffer bytes) throws IOException {
        }

        @Override
        public void truncated(final Path file, final long size) {
        }

        @Override
        public void forcing(final Path file) throws IOException {
        }

        @Override
        public void folderForcing(final Path folder) throws IOException {
        }

        @Override
        public void moved(final Path from, final Path to) {
        }

        @Override
        public void deleted(final Path path) {
        }
    }
}
