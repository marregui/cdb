package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.LogFrames;
import dev.marregui.cdb.internal.store.wal.RowBlock;
import dev.marregui.cdb.internal.store.wal.Wal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What a store makes of its tables' logs around the space laid out in them: which records an open may bring back, what
/// the space counts for, and a new header that did not reach the file for certain.
class StoreLogSpaceTest {

    private static final TableDef DEF = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("x", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0L);
    // the writers here never meet: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    @TempDir
    Path dir;

    /// The recorder a test leaves is gone before the next.
    @AfterEach
    void clear() {
        StoreFiles.recorder = null;
    }

    /// Records an open cut, or that a cut stopped before its new header left on the disk, stay gone when they show up
    /// again behind the one commit made since: that commit gave the log another salt first.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anOpenLeavesNoFrameToReplayLater(final boolean cutByTheScan) throws Exception {
        final Path root = dir.resolve("store");
        createTable(root);
        final Path log = root.resolve("t").resolve(Wal.FILE);
        final int first;
        final Wal wal = Wal.open(log.getParent());
        try {
            append(wal, 1L, 40);
            first = (int) wal.bytes();
            append(wal, 2L, 40);
            append(wal, 3L, 40);
        } finally {
            wal.close();
        }
        final byte[] old = LogFrames.trim(log);
        final byte[] lost = Arrays.copyOf(old, cutByTheScan ? old.length : Wal.HEADER);
        if (cutByTheScan) {
            Arrays.fill(lost, Wal.HEADER, first, (byte) 0);
        }
        Files.write(log, lost);
        final Path cut = dir.resolve("cut");
        try (final Store store = Store.open(root)) {
            commit(store, 40, 900L);
            copy(root, cut);
        }
        final Path cutLog = cut.resolve("t").resolve(Wal.FILE);
        final byte[] image = Files.readAllBytes(cutLog);
        assertThat(LogFrames.end(cutLog)).as("the new record covers the first old one").isEqualTo(first);
        System.arraycopy(old, first, image, first, old.length - first);
        Files.write(cutLog, image);
        try (final Store store = Store.open(cut); final TableReader reader = store.reader("t")) {
            assertThat(reader.rowCount()).isEqualTo(40L);
        }
    }

    /// The space is no use of the storage limit: a commit that fits goes through after a walk that found the space, and
    /// the listing gives the log's records alone.
    @Test
    void theSpaceCountsForNoLimit() throws Exception {
        final Path root = dir.resolve("store");
        final long limit;
        try (final Store store = Store.open(root)) {
            store.create(DEF, false);
            commit(store, 1, 1L);
            store.checkpoint("t");
            // less than the space, more than the two records
            limit = store.storageUsage().totalBytes() + 40_000L;
        }
        final Path log = root.resolve("t").resolve(Wal.FILE);
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            commit(store, 1, 2L);
            final StorageUsage usage = store.storageUsage();
            assertThat(usage.tables().getFirst().logBytes()).isLessThan(1_000L);
            assertThat(Files.size(log)).as("the space is there").isGreaterThan(60_000L);
            commit(store, 1, 3L);
            try (final TableReader reader = store.reader("t")) {
                assertThat(reader.rowCount()).isEqualTo(3L);
            }
        }
    }

    /// A table that did not open, its log left as it was, reports the log's bytes without the space, in both listings.
    @Test
    void aDegradedTableReportsNoSpace() throws Exception {
        final Path root = dir.resolve("store");
        createTable(root);
        final long records;
        final Wal wal = Wal.open(root.resolve("t"));
        try {
            // a commit that does not follow the checkpoint: refused, not cut
            append(wal, 5L, 1);
            records = wal.bytes();
        } finally {
            wal.close();
        }
        try (final Store store = Store.open(root)) {
            assertThat(store.walStatus().getFirst().suspended()).isTrue();
            // the record ends in zeros of its own
            assertThat(store.walStatus().getFirst().logBytes()).isEqualTo(records);
            assertThat(store.storageUsage().tables().getFirst().logBytes()).isEqualTo(records);
        }
    }

    /// A write of the log's new header that throws is judged by what it left in the file. All of it: commits go on,
    /// and the next open has them. The old header: the commit that needed a new one is refused, and the next goes
    /// through. A part: the table takes no commit until it is opened again, as that open would cut its record.
    @ParameterizedTest
    @EnumSource(Landed.class)
    void aHeaderWriteThatThrewIsReadBack(final Landed landed) throws Exception {
        final Path root = dir.resolve("store");
        final Path kill = dir.resolve("kill");
        createTable(root);
        try (final Store store = Store.open(root)) {
            final byte[] old = Files.readAllBytes(root.resolve("t").resolve(Wal.FILE));
            final AtomicBoolean armed = new AtomicBoolean(true);
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void wrote(final Path path, final long position, final ByteBuffer bytes) throws IOException {
                    if (position == 0L && path.endsWith(Wal.FILE) && armed.getAndSet(false)) {
                        final byte[] file = Files.readAllBytes(path);
                        final int kept = switch (landed) {
                            case ALL -> 0;
                            case NOTHING -> old.length;
                            // half of the salt, other than either's
                            case PART -> {
                                file[file.length - 1] = (byte) ~old[old.length - 1];
                                file[file.length - 2] ^= 1;
                                yield old.length / 2 + Integer.BYTES;
                            }
                        };
                        System.arraycopy(old, 0, file, 0, kept);
                        Files.write(path, file);
                        throw new IOException("Input/output error");
                    }
                }
            };
            if (landed == Landed.ALL) {
                commit(store, 1, 1L);
            } else {
                assertThatThrownBy(() -> commit(store, 1, 1L)).isInstanceOf(CdbException.class);
            }
            assertThat(armed).isFalse();
            StoreFiles.recorder = null;
            if (landed == Landed.PART) {
                assertThatThrownBy(() -> commit(store, 1, 2L)).isInstanceOf(CdbException.class);
            } else {
                commit(store, 1, 2L);
            }
            copy(root, kill);
        }
        try (final Store store = Store.open(kill)) {
            try (final TableReader reader = store.reader("t")) {
                assertThat(reader.rowCount()).isEqualTo(switch (landed) {
                    case ALL -> 2L;
                    case NOTHING -> 1L;
                    case PART -> 0L;
                });
            }
            commit(store, 1, 3L);
        }
    }

    /// A record counts for the limit from before its log's forces: a walk during one, which takes the commit's
    /// admission off, does not let the next commit past it.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRecordBeingForcedCountsForTheLimit(final boolean walked) throws Exception {
        final Path root = dir.resolve("store");
        final int rows = 2_000;
        final long limit;
        try (final Store store = Store.open(root)) {
            store.create(DEF, false);
            commit(store, 1, 1L);
            store.checkpoint("t");
            // room for one commit of 2,000 rows, its record and its files, not for two
            limit = store.storageUsage().totalBytes() + 110_000L;
        }
        try (final Store store = Store.open(root, new CdbOptions(0L, limit))) {
            final AtomicBoolean walk = new AtomicBoolean(walked);
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void forcing(final Path path) {
                    // the first force is the new header's, before the record is written
                    if (path.endsWith(Wal.FILE) && walk.getAndSet(false)) {
                        store.storageUsage();
                    }
                }
            };
            commit(store, rows, 2L);
            StoreFiles.recorder = null;
            assertThat(walk).as("walked while the commit forced the log").isFalse();
            assertThatThrownBy(() -> commit(store, rows, 3L)).isInstanceOf(CdbException.class);
            assertThat(store.health().limitRefusals()).isEqualTo(1L);
        }
    }

    /// A log that cannot be read still has a size in the listing: its file's.
    @Test
    void anUnreadableLogReportsItsLength() throws Exception {
        final Path root = dir.resolve("store");
        createTable(root);
        final Path log = root.resolve("t").resolve(Wal.FILE);
        final Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(log);
        Files.setPosixFilePermissions(log, Set.of());
        try (final Store store = Store.open(root)) {
            assertThat(store.walStatus().getFirst().logBytes()).isEqualTo(Wal.HEADER);
        } finally {
            Files.setPosixFilePermissions(log, permissions);
        }
    }

    /// An open with nothing to replay writes nothing to the log: a full disk leaves an idle table readable.
    @Test
    void anIdleTableOpensWithoutAWrite() {
        final Path root = dir.resolve("store");
        createTable(root);
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void wrote(final Path path, final long position, final ByteBuffer bytes) throws IOException {
                throw new IOException("No space left on device");
            }
        };
        try (final Store store = Store.open(root)) {
            assertThat(store.walStatus().getFirst().suspended()).isFalse();
        }
    }

    /// A checkpoint's cut that held and whose force failed got to no new header: the next commit writes one first, so
    /// the frames the disk may still show behind it are of another salt.
    @Test
    void aCommitAfterACutThatFailedLeavesNoFrameToReplay() throws Exception {
        final Path root = dir.resolve("store");
        final Path kill = dir.resolve("kill");
        final Path log = root.resolve("t").resolve(Wal.FILE);
        final byte[] old;
        try (final Store store = Store.open(root)) {
            store.create(DEF, false);
            for (long x = 1L; x <= 3L; x++) {
                commit(store, 40, x);
            }
            old = Arrays.copyOf(Files.readAllBytes(log), (int) LogFrames.end(log));
            final AtomicBoolean cut = new AtomicBoolean();
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void forcing(final Path path) throws IOException {
                    if (path.endsWith(Wal.FILE) && cut.getAndSet(false)) {
                        throw new IOException("Input/output error");
                    }
                }

                @Override
                public void truncated(final Path path, final long size) {
                    if (path.endsWith(Wal.FILE)) {
                        cut.set(true);
                    }
                }
            };
            store.checkpoint("t");
            StoreFiles.recorder = null;
            assertThat(cut).as("the cut's force failed").isFalse();
            commit(store, 40, 4L);
            copy(root, kill);
        }
        final Path killLog = kill.resolve("t").resolve(Wal.FILE);
        final int end = (int) LogFrames.end(killLog);
        final byte[] image = Files.readAllBytes(killLog);
        System.arraycopy(old, end, image, end, old.length - end);
        Files.write(killLog, image);
        try (final Store store = Store.open(kill)) {
            assertThat(store.walStatus().getFirst().suspended()).isFalse();
            try (final TableReader reader = store.reader("t")) {
                assertThat(reader.rowCount()).isEqualTo(160L);
            }
        }
    }

    private static void createTable(final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(DEF, false);
        }
    }

    private static void commit(final Store store, final int rows, final long x) {
        try (final TableWriter writer = store.writer("t", WAIT_MILLIS)) {
            for (int r = 0; r < rows; r++) {
                writer.newRow(r);
                writer.putLong(1, x);
                writer.endRow();
            }
            writer.commit();
        }
    }

    private static void append(final Wal wal, final long txn, final int n) throws IOException {
        try (final RowBlock rows = new RowBlock(DEF.columns(), n)) {
            rows.size = n;
            for (int r = 0; r < n; r++) {
                rows.setLong(0, r, r);
                rows.setLong(1, r, txn);
            }
            wal.append(txn, false, null, rows);
        }
    }

    // the files as a process killed now leaves them
    private static void copy(final Path from, final Path to) throws IOException {
        try (final Stream<Path> paths = Files.walk(from)) {
            for (final Path path : paths.toList()) {
                Files.copy(path, to.resolve(from.relativize(path).toString()));
            }
        }
    }

    /// What a header write that threw left in the file.
    private enum Landed {
        ALL, NOTHING, PART
    }
}
