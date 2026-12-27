package dev.marregui.cdb.internal.store.wal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.LongStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The space a small commit lays out after itself in the log: the commits after it leave the file's length alone, and
/// no scan, cut or failure takes its zeros for a record.
class WalSpaceTest {

    private static final TableDef DEF = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("x", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0L);

    private final OpenBlocks blocks = new OpenBlocks();

    /// The recorder and the blocks a test leaves are gone before the next.
    @AfterEach
    void clear() {
        StoreFiles.recorder = null;
        blocks.close();
    }

    /// The first small commit makes the file longer by the space; those after it, forced each or not, leave its length
    /// alone until one does not fit, which lays out the next. Every commit is there at the scan.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void smallCommitsLandInsideTheFile(final boolean force, @TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        try {
            long txn = 1L;
            commit(wal, txn, 1, force);
            final long length = Files.size(file);
            assertThat(length).isEqualTo(wal.bytes() + Wal.AHEAD);
            final long record = wal.bytes() - Wal.HEADER;
            while (wal.bytes() + record <= length) {
                commit(wal, ++txn, 1, force);
                assertThat(Files.size(file)).as("after commit %d", txn).isEqualTo(length);
            }
            commit(wal, ++txn, 1, force);
            assertThat(Files.size(file)).as("space laid out again").isEqualTo(wal.bytes() + Wal.AHEAD);
            assertThat(wal.bytes()).isEqualTo(LogFrames.end(file)).isEqualTo(Wal.HEADER + txn * record);
            assertThat(scannedTxns(dir)).isEqualTo(LongStream.rangeClosed(1L, txn).boxed().toList());
        } finally {
            wal.close();
        }
    }

    /// A commit longer than the limit lays nothing out: the file ends at its record. One that fits the space a small
    /// commit left goes into it.
    @Test
    void aLargeCommitLaysNothingOut(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final int rows = Wal.AHEAD_FRAME / (2 * Long.BYTES);
        final Wal wal = Wal.open(dir);
        try {
            commit(wal, 1L, rows, true);
            assertThat(wal.bytes() - Wal.HEADER).isGreaterThan(Wal.AHEAD_FRAME);
            assertThat(Files.size(file)).isEqualTo(wal.bytes());
            commit(wal, 2L, 1, true);
            final long length = Files.size(file);
            assertThat(length).isEqualTo(wal.bytes() + Wal.AHEAD);
            commit(wal, 3L, rows, true);
            assertThat(Files.size(file)).isEqualTo(length);
            assertThat(scannedTxns(dir)).containsExactly(1L, 2L, 3L);
        } finally {
            wal.close();
        }
    }

    /// The space a killed process leaves, of any length down to one byte, is cut at the scan without a warning, a copy
    /// or a count: no record is lost with it. The next commit follows the last record.
    @Test
    void theSpaceIsCutInSilence(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal written = Wal.open(dir);
        try {
            commit(written, 1L, 1, true);
        } finally {
            written.close();
        }
        final byte[] image = LogFrames.trim(file);
        final List<String> lines = new ArrayList<>();
        final Handler capture = capture(file, lines);
        final Logger logger = Logger.getLogger(Wal.class.getName());
        logger.addHandler(capture);
        try {
            for (final int space : new int[] {1, 3, 7, 8, 9, 15, 16, 100, Wal.AHEAD}) {
                Files.write(file, Arrays.copyOf(image, image.length + space));
                final Wal wal = Wal.open(dir);
                try {
                    assertThat(blocks.scan(wal, 0L, DEF)).as("space %d", space).hasSize(1);
                    assertThat(wal.cutRecords()).as("space %d", space).isFalse();
                    assertThat(Files.size(file)).as("space %d", space).isEqualTo(image.length);
                    commit(wal, 2L, 1, true);
                } finally {
                    wal.close();
                }
                assertThat(scannedTxns(dir)).as("space %d", space).containsExactly(1L, 2L);
            }
        } finally {
            logger.removeHandler(capture);
        }
        assertThat(lines).isEmpty();
        assertThat(dir.resolve(Wal.CUT_FILE)).doesNotExist();
    }

    /// A tail shorter than a frame's header that is not all zeros is a torn write, not space: cut with the warning.
    @Test
    void aShortTailWithAByteSetIsNoSpace(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal written = Wal.open(dir);
        try {
            commit(written, 1L, 1, true);
        } finally {
            written.close();
        }
        final byte[] image = LogFrames.trim(file);
        final List<String> lines = new ArrayList<>();
        final Handler capture = capture(file, lines);
        final Logger logger = Logger.getLogger(Wal.class.getName());
        logger.addHandler(capture);
        try {
            for (int tail = 1; tail < Wal.FRAME; tail++) {
                for (int set = 0; set < tail; set++) {
                    final byte[] torn = Arrays.copyOf(image, image.length + tail);
                    torn[image.length + set] = 1;
                    Files.write(file, torn);
                    final Wal wal = Wal.open(dir);
                    try {
                        assertThat(blocks.scan(wal, 0L, DEF)).as("tail %d, byte %d", tail, set).hasSize(1);
                    } finally {
                        wal.close();
                    }
                    assertThat(lines).as("tail %d, byte %d", tail, set).hasSize(1);
                    lines.clear();
                }
            }
        } finally {
            logger.removeHandler(capture);
        }
    }

    /// A record torn at any byte inside the space, the bytes that did not land still zero, is cut and what landed of
    /// it, zeros up to the length it gave itself included, kept in the copy without the space after it; the record
    /// before it stays.
    @Test
    void aRecordTornInsideTheSpaceIsCut(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal written = Wal.open(dir);
        final int first;
        final int second;
        try {
            commit(written, 1L, 1, true);
            first = (int) written.bytes();
            commit(written, 2L, 2, true);
            second = (int) written.bytes();
        } finally {
            written.close();
        }
        final byte[] image = Files.readAllBytes(file);
        for (int landed = first; landed < second; landed++) {
            final byte[] torn = image.clone();
            Arrays.fill(torn, landed, second, (byte) 0);
            // a value's high bytes are zeros: with only those missing the record is whole
            final boolean whole = Arrays.equals(torn, image);
            // the first byte is the record's length, so one byte landed tells how long it was to be
            final boolean kept = !whole && landed > first;
            Files.write(file, torn);
            Files.deleteIfExists(dir.resolve(Wal.CUT_FILE));
            final Wal wal = Wal.open(dir);
            try {
                assertThat(blocks.scan(wal, 0L, DEF)).as("landed %d", landed).hasSize(whole ? 2 : 1);
                assertThat(Files.size(file)).as("landed %d", landed).isEqualTo(whole ? second : first);
                assertThat(wal.cutRecords()).as("landed %d", landed).isEqualTo(kept);
                assertThat(Files.exists(dir.resolve(Wal.CUT_FILE))).as("landed %d", landed).isEqualTo(kept);
                if (kept) {
                    assertThat(Files.readAllBytes(dir.resolve(Wal.CUT_FILE))).as("landed %d", landed)
                            .isEqualTo(Arrays.copyOfRange(torn, first, second));
                }
            } finally {
                wal.close();
            }
        }
    }

    /// A write of the space that fails refuses its commit as a failed write of the record does: undone, the file back
    /// at the last record, and the same commit goes through after it.
    @Test
    void aFailedWriteOfTheSpaceIsUndone(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        try {
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void wrote(final Path path, final long position, final ByteBuffer bytes) throws IOException {
                    if (bytes.remaining() == Wal.AHEAD) {
                        throw new IOException("No space left on device");
                    }
                }
            };
            assertThatThrownBy(() -> commit(wal, 1L, 1, true)).isInstanceOf(Wal.Undone.class)
                    .cause().hasMessage("No space left on device");
            assertThat(Files.size(file)).isEqualTo(Wal.HEADER);
            assertThat(wal.records()).isZero();
            StoreFiles.recorder = null;
            commit(wal, 1L, 1, true);
            assertThat(scannedTxns(dir)).containsExactly(1L);
        } finally {
            wal.close();
        }
    }

    /// A record taken back leaves no trace in the space: the next commit takes its number and its place.
    @Test
    void aRetractedRecordLeavesNoTraceInTheSpace(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        try {
            commit(wal, 1L, 1, true);
            final long one = wal.bytes();
            commit(wal, 2L, 40, true);
            assertThat(wal.retract(2L)).isTrue();
            assertThat(Files.size(file)).isEqualTo(one);
            commit(wal, 2L, 1, true);
            final byte[] image = Files.readAllBytes(file);
            for (int at = (int) wal.bytes(); at < image.length; at++) {
                assertThat(image[at]).as("byte %d", at).isZero();
            }
            assertThat(scannedTxns(dir)).containsExactly(1L, 2L);
        } finally {
            wal.close();
        }
    }

    // a handler that adds the message of every record naming file to lines
    private static Handler capture(final Path file, final List<String> lines) {
        return new Handler() {
            @Override
            public void close() {
            }

            @Override
            public void flush() {
            }

            @Override
            public void publish(final LogRecord record) {
                if (record.getMessage().contains(file.toString())) {
                    lines.add(record.getMessage());
                }
            }
        };
    }

    private void commit(final Wal wal, final long txn, final int n, final boolean force) throws IOException {
        final RowBlock rows = blocks.keep(new RowBlock(DEF.columns(), n));
        rows.size = n;
        for (int r = 0; r < n; r++) {
            rows.setLong(0, r, r);
            rows.setLong(1, r, txn);
        }
        if (force) {
            wal.append(txn, false, null, rows);
        } else {
            wal.write(txn, false, null, rows);
        }
    }

    // the numbers of the commits in a copy of the log, as an open after a kill finds them
    private List<Long> scannedTxns(final Path dir) throws IOException {
        final Path copy = Files.createTempDirectory(dir, "copy");
        Files.copy(dir.resolve(Wal.FILE), copy.resolve(Wal.FILE));
        final Wal wal = Wal.open(copy);
        try {
            return blocks.scan(wal, 0L, DEF).stream().map(Wal.Entry::txn).toList();
        } finally {
            wal.close();
        }
    }
}
