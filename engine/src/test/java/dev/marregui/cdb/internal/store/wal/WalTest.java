package dev.marregui.cdb.internal.store.wal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [Wal] keeps each commit's rows, definition and truncation in a frame of its own: a torn or damaged tail is cut,
/// a frame whose CRC holds but which does not fit is refused, and a failed append leaves the log as it was.
class WalTest {

    // a NaN with a payload: the log keeps a double's raw bits, not only its NaN-ness
    private static final long NAN_BITS = 0x7FF8_0000_0000_0123L;
    private static final TableDef DEF = new TableDef("t", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("l", CdbType.LONG),
            new ColumnDef("d", CdbType.DOUBLE),
            new ColumnDef("b", CdbType.BOOLEAN),
            new ColumnDef("s", CdbType.SYMBOL),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("u", CdbType.UUID),
            new ColumnDef("da", CdbType.DOUBLE_ARRAY),
            new ColumnDef("la", CdbType.LONG_ARRAY),
            new ColumnDef("bin", CdbType.BINARY)
    ), 0, PartitionBy.DAY, List.of(), 0L);
    private static final TableDef WIDER = DEF.withColumn(new ColumnDef("extra", CdbType.LONG));

    private final OpenBlocks blocks = new OpenBlocks();

    /// The recorder and the blocks a test leaves are gone before the next.
    @AfterEach
    void clear() {
        StoreFiles.recorder = null;
        blocks.close();
    }

    /// A missing log is created with its header, the file forced and then its folder; an existing one opens empty.
    @Test
    void openCreatesTheHeaderForcedWithItsFolder(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final List<String> forced = new ArrayList<>();
        StoreFiles.recorder = new Recording() {
            @Override
            public void forcing(final Path path) {
                forced.add("file " + path.getFileName());
            }

            @Override
            public void folderForcing(final Path folder) {
                forced.add("folder " + folder.equals(dir));
            }
        };
        final Wal wal = Wal.open(dir);
        assertThat(forced).containsExactly("file " + Wal.FILE, "folder true");
        assertThat(Files.size(file)).isEqualTo(Wal.HEADER);
        assertThat(wal.bytes()).isEqualTo(Wal.HEADER);
        assertThat(wal.records()).isZero();
        assertThat(blocks.scan(Wal.open(dir), 0L, DEF)).isEmpty();
    }

    /// Every type reads back as written: NULLs (a NaN with its payload bits), empty and non-ASCII text, a logged
    /// definition that the next entry's rows follow, a truncation, and a commit of no rows.
    @Test
    void everyTypeAndEntryKindRoundTrips(@TempDir final Path dir) throws IOException {
        final Wal wal = Wal.open(dir);
        final RowBlock first = sample(DEF, 4);
        final RowBlock widened = sample(WIDER, 2);
        final RowBlock empty = blocks.keep(new RowBlock(WIDER.columns(), 0));
        wal.append(1L, false, null, first);
        wal.append(2L, false, WIDER, widened);
        wal.append(3L, true, null, empty);
        wal.append(4L, false, null, sample(WIDER, 1));
        assertThat(wal.records()).isEqualTo(4);
        assertThat(wal.bytes()).isEqualTo(LogFrames.end(dir.resolve(Wal.FILE)));

        final Wal reopened = Wal.open(dir);
        final List<Wal.Entry> entries = blocks.scan(reopened, 0L, DEF);
        assertThat(entries).extracting(Wal.Entry::txn).containsExactly(1L, 2L, 3L, 4L);
        assertThat(entries).extracting(Wal.Entry::truncate).containsExactly(false, false, true, false);
        assertThat(entries).extracting(Wal.Entry::def).containsExactly(null, WIDER, null, null);
        assertSameRows(entries.get(0).rows(), first);
        assertSameRows(entries.get(1).rows(), widened);
        assertSameRows(entries.get(2).rows(), empty);
        assertSameRows(entries.get(3).rows(), sample(WIDER, 1));
        assertThat(Double.doubleToRawLongBits(entries.get(0).rows().getDouble(2, 1))).isEqualTo(NAN_BITS);
        assertThat(texts(entries.get(0).rows(), 5, 3)).containsExactly("", null, "Grüße, 東京 ✓");
        assertThat(reopened.records()).isEqualTo(4);
        assertThat(reopened.bytes()).isEqualTo(wal.bytes());
    }

    /// The last frame cut at every byte, as a crash during its write leaves it: the earlier entries come back and the
    /// file is cut to them, so the next append follows the last whole frame.
    @Test
    void aTornLastFrameIsCutAtEveryByte(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, sample(DEF, 3));
        final long whole = wal.bytes();
        wal.append(2L, false, WIDER, sample(WIDER, 3));
        final byte[] image = LogFrames.trim(file);
        for (int cut = (int) whole; cut < image.length; cut++) {
            Files.write(file, Arrays.copyOf(image, cut));
            final Wal torn = Wal.open(dir);
            final List<Wal.Entry> entries = blocks.scan(torn, 0L, DEF);
            assertThat(entries).as("cut at %d", cut).extracting(Wal.Entry::txn).containsExactly(1L);
            assertSameRows(entries.getFirst().rows(), sample(DEF, 3));
            assertThat(Files.size(file)).as("cut at %d", cut).isEqualTo(whole);
            assertThat(torn.records()).isEqualTo(1);
            assertThat(torn.bytes()).isEqualTo(whole);
        }
        final Wal afterCut = Wal.open(dir);
        blocks.scan(afterCut, 0L, DEF);
        afterCut.append(2L, false, null, sample(DEF, 1));
        assertThat(blocks.scan(Wal.open(dir), 0L, DEF)).extracting(Wal.Entry::txn).containsExactly(1L, 2L);
    }

    /// Damage in a record that others follow cuts them all, as the scan cannot tell it from a write a crash cut
    /// short; the cut is logged with its size, and a whole log says nothing.
    @Test
    void aCutIsLoggedWithItsSize(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, sample(DEF, 1));
        final long whole = wal.bytes();
        wal.append(2L, false, null, sample(DEF, 1));
        wal.append(3L, false, null, sample(DEF, 1));
        final byte[] image = Files.readAllBytes(file);
        final List<String> lines = new CopyOnWriteArrayList<>();
        final Logger logger = Logger.getLogger(Wal.class.getName());
        final Handler capture = new Handler() {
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
        logger.addHandler(capture);
        try {
            assertThat(blocks.scan(Wal.open(dir), 0L, DEF)).hasSize(3);
            assertThat(lines).isEmpty();
            image[(int) whole + Wal.FRAME] ^= 1;
            Files.write(file, image);
            assertThat(blocks.scan(Wal.open(dir), 0L, DEF)).extracting(Wal.Entry::txn).containsExactly(1L);
        } finally {
            logger.removeHandler(capture);
        }
        assertThat(lines).containsExactly("cut log after its last whole record [file=" + file + ", keptBytes=" + whole
                + ", cutBytes=" + (wal.bytes() - whole) + ", records=1, copy=" + dir.resolve(Wal.CUT_FILE)
                + ']');
    }

    /// The records a cut drops are in a file beside the log, byte for byte and without the space after them, and a
    /// later cut's take their place.
    @Test
    void whatACutDropsIsKeptBesideTheLog(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Path copy = dir.resolve(Wal.CUT_FILE);
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, sample(DEF, 1));
        final int whole = (int) wal.bytes();
        wal.append(2L, false, null, sample(DEF, 1));
        wal.append(3L, false, null, sample(DEF, 1));
        final int written = (int) wal.bytes();
        final byte[] image = Files.readAllBytes(file);
        // the first record ends whole, the frame after it is damaged; then the damage is in the first record
        for (final int kept : new int[] {whole, Wal.HEADER}) {
            final byte[] damaged = image.clone();
            damaged[kept + Wal.FRAME] ^= 1;
            Files.write(file, damaged);
            final Wal cut = Wal.open(dir);
            assertThat(cut.cutRecords()).isFalse();
            blocks.scan(cut, 0L, DEF);
            assertThat(cut.cutRecords()).isTrue();
            assertThat(Files.size(file)).isEqualTo(kept);
            assertThat(Files.readAllBytes(copy)).isEqualTo(Arrays.copyOfRange(damaged, kept, written));
        }
        try (final Stream<Path> files = Files.list(dir)) {
            assertThat(files).containsExactlyInAnyOrder(file, copy);
        }
        final Wal clean = Wal.open(dir);
        blocks.scan(clean, 0L, DEF);
        assertThat(clean.cutRecords()).isFalse();
    }

    /// A tail of zeros, which a file grown but not written leaves, and one shorter than a frame's header hold no
    /// record: they are cut and not kept.
    @Test
    void aTailThatHoldsNoRecordIsNotKept(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, sample(DEF, 1));
        final byte[] image = LogFrames.trim(file);
        final byte[] shortTail = Arrays.copyOf(image, image.length + Wal.FRAME - 1);
        Arrays.fill(shortTail, image.length, shortTail.length, (byte) 1);
        for (final byte[] log : List.of(Arrays.copyOf(image, image.length + 100_000), shortTail)) {
            Files.write(file, log);
            final Wal cut = Wal.open(dir);
            assertThat(blocks.scan(cut, 0L, DEF)).hasSize(1);
            assertThat(Files.size(file)).isEqualTo(image.length);
            assertThat(cut.cutRecords()).isFalse();
            assertThat(dir.resolve(Wal.CUT_FILE)).doesNotExist();
        }
    }

    /// A copy that cannot be written stops nothing: the log is cut and opens, and the cut is told.
    @Test
    void aCopyThatFailsStopsNoCut(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, sample(DEF, 1));
        final long whole = wal.bytes();
        wal.append(2L, false, null, sample(DEF, 1));
        final byte[] image = Files.readAllBytes(file);
        image[(int) whole + Wal.FRAME] ^= 1;
        Files.write(file, image);
        StoreFiles.recorder = new Recording() {
            @Override
            public void wrote(final Path path, final long position, final ByteBuffer bytes) throws IOException {
                if (path.getFileName().toString().startsWith(Wal.CUT_FILE)) {
                    throw new IOException("No space left on device");
                }
            }
        };
        final Wal cut = Wal.open(dir);
        assertThat(blocks.scan(cut, 0L, DEF)).hasSize(1);
        assertThat(cut.cutRecords()).isTrue();
        assertThat(Files.size(file)).isEqualTo(whole);
        try (final Stream<Path> files = Files.list(dir)) {
            assertThat(files).containsExactly(file);
        }
    }

    /// One bit flipped anywhere in the last frame, length and CRC included, never yields a wrong entry: CRC32C
    /// catches every single-bit error, so the frame is dropped as a torn tail and the earlier entry kept. The last
    /// frame logs no definition, to keep the frame, and the cuts this forces, small; a definition is bytes under the
    /// same CRC.
    @Test
    void aFlippedBitInTheLastFrameNeverYieldsAWrongEntry(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, sample(DEF, 2));
        final long whole = wal.bytes();
        wal.append(2L, true, null, sample(DEF, 3));
        final byte[] image = LogFrames.trim(file);
        for (int at = (int) whole; at < image.length; at++) {
            for (int bit = 0; bit < Byte.SIZE; bit++) {
                final byte[] damaged = image.clone();
                damaged[at] ^= (byte) (1 << bit);
                Files.write(file, damaged);
                final List<Wal.Entry> entries = blocks.scan(Wal.open(dir), 0L, DEF);
                assertThat(entries).as("byte %d, bit %d", at, bit).extracting(Wal.Entry::txn).containsExactly(1L);
                assertSameRows(entries.getFirst().rows(), sample(DEF, 2));
                assertThat(Files.size(file)).as("byte %d, bit %d", at, bit).isEqualTo(whole);
            }
        }
    }

    /// A transaction that does not follow the previous frame's is corruption, not a torn tail: refused, nothing cut.
    @Test
    void aTransactionGapIsRefused(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        wal.append(7L, false, null, sample(DEF, 1));
        final long whole = wal.bytes();
        // a log opened without its scan knows no last record, so it appends 9 after 7 as given, at the file's end
        LogFrames.trim(file);
        Wal.open(dir).append(9L, false, null, sample(DEF, 1));
        final long size = Files.size(file);
        assertThatThrownBy(() -> blocks.scan(Wal.open(dir), 6L, DEF))
                .isInstanceOf(CdbException.class)
                .hasMessage("refuse log record out of order [file=" + file + ", offset=" + whole
                        + ", txn=9, previous=7]");
        assertThat(Files.size(file)).isEqualTo(size);
    }

    /// A frame whose CRC holds but whose columns are not the definition's is corruption: refused, nothing cut.
    @Test
    void aWholeFrameOfAnotherDefinitionIsRefused(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        Wal.open(dir).append(1L, false, null, sample(WIDER, 1));
        final long size = Files.size(file);
        assertThatThrownBy(() -> blocks.scan(Wal.open(dir), 0L, DEF))
                .isInstanceOf(CdbException.class)
                .hasMessage("refuse log record of another definition [file=" + file + ", offset=" + Wal.HEADER
                        + ", txn=1, columns=11, expected=10]");
        assertThat(Files.size(file)).isEqualTo(size);
    }

    /// A frame whose CRC holds but whose array ends inside an element is corruption: refused by name, nothing cut.
    @Test
    void anArrayOfABrokenElementIsRefused(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        // the columns da and la
        for (final int column : new int[] {7, 8}) {
            Files.deleteIfExists(file);
            final RowBlock rows = sample(DEF, 1);
            rows.setArray(column, 0, new byte[Long.BYTES + Integer.BYTES]);
            Wal.open(dir).append(1L, false, null, rows);
            final long size = Files.size(file);
            assertThatThrownBy(() -> blocks.scan(Wal.open(dir), 0L, DEF)).as("column %d", column)
                    .isInstanceOf(CdbException.class)
                    .hasMessage("refuse log record that does not decode [file=" + file + ", offset=" + Wal.HEADER
                            + ", txn=1, problem=array of a broken element, value=12]");
            assertThat(Files.size(file)).isEqualTo(size);
        }
    }

    /// Frames at or below the checkpointed transaction, left by a checkpoint that crashed before its reset, are
    /// skipped, though their columns are fewer than the definition's, and still counted as records.
    @Test
    void framesUpToTheCheckpointAreSkipped(@TempDir final Path dir) throws IOException {
        final Wal wal = Wal.open(dir);
        wal.append(5L, false, null, sample(DEF, 2));
        wal.append(6L, false, WIDER, sample(WIDER, 2));
        wal.append(7L, false, null, sample(WIDER, 3));
        final Wal reopened = Wal.open(dir);
        final List<Wal.Entry> entries = blocks.scan(reopened, 6L, WIDER);
        assertThat(entries).extracting(Wal.Entry::txn).containsExactly(7L);
        assertSameRows(entries.getFirst().rows(), sample(WIDER, 3));
        assertThat(reopened.records()).isEqualTo(3);
        assertThat(blocks.scan(Wal.open(dir), 7L, WIDER)).isEmpty();
    }

    /// A reset cuts the log back to its header; what is appended after it is all a scan returns.
    @Test
    void resetThenAppendThenScan(@TempDir final Path dir) throws IOException {
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, sample(DEF, 2));
        wal.append(2L, false, null, sample(DEF, 2));
        wal.reset();
        assertThat(wal.records()).isZero();
        assertThat(wal.bytes()).isEqualTo(Wal.HEADER);
        assertThat(Files.size(dir.resolve(Wal.FILE))).isEqualTo(Wal.HEADER);
        wal.append(3L, false, null, sample(DEF, 1));
        assertThat(wal.records()).isEqualTo(1);
        final List<Wal.Entry> entries = blocks.scan(Wal.open(dir), 2L, DEF);
        assertThat(entries).extracting(Wal.Entry::txn).containsExactly(3L);
        assertSameRows(entries.getFirst().rows(), sample(DEF, 1));
    }

    /// An append whose force fails throws, and the log is cut back to its length before it: the next append and a
    /// scan see only the frames before the failure.
    @Test
    void aFailedForceLeavesTheLogAtItsOldLength(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, sample(DEF, 2));
        final long before = wal.bytes();
        final int[] failures = {1};
        StoreFiles.recorder = new Recording() {
            @Override
            public void forcing(final Path path) throws IOException {
                if (path.equals(file) && failures[0]-- > 0) {
                    throw new IOException("injected force failure");
                }
            }
        };
        assertThatThrownBy(() -> wal.append(2L, false, null, sample(DEF, 2)))
                .isInstanceOf(IOException.class)
                .satisfies(e -> assertThat(e.getSuppressed()).isEmpty());
        assertThat(Files.size(file)).isEqualTo(before);
        assertThat(wal.bytes()).isEqualTo(before);
        assertThat(wal.records()).isEqualTo(1);
        wal.append(2L, false, null, sample(DEF, 1));
        assertThat(blocks.scan(Wal.open(dir), 0L, DEF)).extracting(Wal.Entry::txn).containsExactly(1L, 2L);
    }

    /// When the cut after a failed force fails too, at its own force, the cut's failure travels suppressed on the
    /// append's, and the file is still back at its old length.
    @Test
    void aFailedCutIsSuppressedOnTheAppendFailure(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, sample(DEF, 2));
        final long before = wal.bytes();
        StoreFiles.recorder = new Recording() {
            @Override
            public void forcing(final Path path) throws IOException {
                throw new IOException("injected force failure");
            }
        };
        assertThatThrownBy(() -> wal.append(2L, false, null, sample(DEF, 2)))
                .isInstanceOf(IOException.class)
                .satisfies(e -> assertThat(e.getSuppressed()).hasSize(1).hasOnlyElementsOfType(IOException.class));
        assertThat(Files.size(file)).isEqualTo(before);
    }

    /// A write that fails before any force is cut back and thrown as `Wal.Undone`, its cause the write's failure, the
    /// log as it was, so the next append follows the last whole record; a failed force is thrown as it came, not
    /// undone.
    @Test
    void aFailedWriteIsUndoneAndAFailedForceIsNot(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        try (RowBlock first = sample(DEF, 2);
             RowBlock second = sample(DEF, 2);
             RowBlock third = sample(DEF, 2)) {
            wal.append(1L, false, null, first);
            final long before = wal.bytes();
            final IOException writeFailure = new IOException("injected write failure");
            final AtomicBoolean armed = new AtomicBoolean(true);
            StoreFiles.recorder = new Recording() {
                @Override
                public void wrote(final Path path, final long position, final ByteBuffer bytes) throws IOException {
                    if (path.equals(file) && armed.getAndSet(false)) {
                        throw writeFailure;
                    }
                }
            };
            assertThatThrownBy(() -> wal.append(2L, false, null, second)).isInstanceOf(Wal.Undone.class)
                    .hasCause(writeFailure).hasNoSuppressedExceptions();
            assertThat(Files.size(file)).isEqualTo(before);
            wal.append(2L, false, null, second);
            final IOException forceFailure = new IOException("injected force failure");
            final AtomicBoolean forceArmed = new AtomicBoolean(true);
            StoreFiles.recorder = new Recording() {
                @Override
                public void forcing(final Path path) throws IOException {
                    if (path.equals(file) && forceArmed.getAndSet(false)) {
                        throw forceFailure;
                    }
                }
            };
            assertThatThrownBy(() -> wal.append(3L, false, null, third)).isSameAs(forceFailure);
            StoreFiles.recorder = null;
        } finally {
            wal.close();
        }
        final Wal reopened = Wal.open(dir);
        try {
            final List<Wal.Entry> entries = blocks.scan(reopened, 0L, DEF);
            try {
                assertThat(entries).extracting(Wal.Entry::txn).containsExactly(1L, 2L);
            } finally {
                entries.forEach(entry -> entry.rows().close());
            }
        } finally {
            reopened.close();
        }
    }

    /// A reset whose truncate holds and whose force fails leaves the file shorter than the log's own count; a record
    /// whose write fails after it is cut back to the file's real end, so it is not on the disk to be replayed.
    @Test
    void aFailedWriteAfterAFailedResetIsCutToTheFileEnd(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        final Wal wal = Wal.open(dir);
        try (RowBlock first = sample(DEF, 2);
             RowBlock second = sample(DEF, 2)) {
            wal.append(1L, false, null, first);
            final AtomicBoolean forceArmed = new AtomicBoolean(true);
            final AtomicBoolean writeArmed = new AtomicBoolean(true);
            StoreFiles.recorder = new Recording() {
                @Override
                public void forcing(final Path path) throws IOException {
                    if (path.equals(file) && forceArmed.getAndSet(false)) {
                        throw new IOException("injected truncate force failure");
                    }
                }

                @Override
                public void wrote(final Path path, final long position, final ByteBuffer bytes) throws IOException {
                    if (path.equals(file) && position > 0L && writeArmed.getAndSet(false)) {
                        throw new IOException("injected write failure");
                    }
                }
            };
            final long before = Files.size(file);
            assertThatThrownBy(wal::reset).isInstanceOf(IOException.class);
            final long cutTo = Files.size(file);
            assertThat(cutTo).as("the failed reset's truncate held").isLessThan(before);
            assertThatThrownBy(() -> wal.append(2L, false, null, second)).isInstanceOf(Wal.Undone.class)
                    .cause().hasMessage("injected write failure");
            StoreFiles.recorder = null;
            assertThat(Files.size(file)).isEqualTo(cutTo);
        } finally {
            wal.close();
        }
    }

    /// A log shorter than its header, left by a crash during its creation, is created again; an unknown magic and an
    /// unknown version are refused on open.
    @Test
    void anUnknownHeaderIsRefused(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        Files.write(file, new byte[] {0x43, 0x57, 0x41});
        final Wal wal = Wal.open(dir);
        assertThat(Files.size(file)).isEqualTo(Wal.HEADER);
        assertThat(blocks.scan(wal, 0L, DEF)).isEmpty();
        Files.write(file, header(0x4C415744, 1));
        assertThatThrownBy(() -> Wal.open(dir))
                .isInstanceOf(CdbException.class)
                .hasMessage("refuse log of unknown format [file=" + file + ", magic=0x4c415744, version=1]");
        Files.write(file, header(0x4C415743, 3));
        assertThatThrownBy(() -> Wal.open(dir))
                .isInstanceOf(CdbException.class)
                .hasMessage("refuse log of unknown format [file=" + file + ", magic=0x4c415743, version=3]");
    }

    /// A header a power cut tore in the log's creation, its size reached and only a prefix of its bytes landed (the
    /// rest reading zero), holds no commit: the log is created again. A whole header of a known format opens as it is.
    @Test
    void aTornHeaderIsCreatedAgain(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve(Wal.FILE);
        // a salt of no zero byte, so a whole header kept as it is tells from one written anew
        final byte[] whole = ByteBuffer.wrap(header(0x4C415743, 2)).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(Long.BYTES, 0x0102030405060708L).array();
        for (int landed = 0; landed <= Wal.HEADER; landed++) {
            final byte[] torn = new byte[Wal.HEADER];
            System.arraycopy(whole, 0, torn, 0, landed);
            Files.write(file, torn);
            final Wal wal = Wal.open(dir);
            if (landed == Wal.HEADER) {
                assertThat(Files.readAllBytes(file)).as("a whole header").isEqualTo(whole);
            }
            assertThat(blocks.scan(wal, 0L, DEF)).as("landed %d", landed).isEmpty();
            final long head = ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN).getLong();
            assertThat(head).as("landed %d", landed).isEqualTo(2L << Integer.SIZE | 0x4C415743L);
            wal.append(1L, false, null, sample(DEF, 2));
            assertThat(blocks.scan(Wal.open(dir), 0L, DEF)).as("landed %d", landed).extracting(Wal.Entry::txn)
                    .containsExactly(1L);
        }
    }

    private static byte[] header(final int magic, final int version) {
        return ByteBuffer.allocate(Wal.HEADER).order(ByteOrder.LITTLE_ENDIAN).putInt(magic).putInt(version).array();
    }

    /// `n` rows in the columns of `def`, the same for the same arguments: row 1 holds every NULL, row 0 the
    /// smallest non-NULL values, an empty text and empty arrays, row 2 non-ASCII text and a NULL element.
    private RowBlock sample(final TableDef def, final int n) {
        final RowBlock rows = blocks.keep(new RowBlock(def.columns(), n));
        rows.size = n;
        for (int c = 0; c < rows.types.length; c++) {
            for (int r = 0; r < n; r++) {
                final boolean isNull = r == 1;
                switch (rows.types[c]) {
                    case LONG, TIMESTAMP, TIMESTAMP_NS ->
                            rows.setLong(c, r, isNull ? Long.MIN_VALUE : Long.MIN_VALUE + 1L + c * r);
                    case DOUBLE -> rows.setDouble(c, r, isNull ? Double.longBitsToDouble(NAN_BITS) : -0.5 * r);
                    case BOOLEAN -> rows.setBoolean(c, r, !isNull && r % 2 == 0);
                    case UUID -> rows.setUuid(c, r, Uuids.NULL_HALF, isNull ? Uuids.NULL_HALF : r);
                    case DOUBLE_ARRAY -> rows.setDoubleArray(c, r, switch (r) {
                        case 0 -> new double[0];
                        case 1 -> null;
                        default -> new double[] {-0.0, Double.longBitsToDouble(NAN_BITS), r};
                    });
                    case LONG_ARRAY -> rows.setLongArray(c, r, switch (r) {
                        case 0 -> new long[0];
                        case 1 -> null;
                        default -> new long[] {Long.MIN_VALUE, Long.MAX_VALUE, r};
                    });
                    case BINARY -> rows.setArray(c, r, switch (r) {
                        case 0 -> new byte[0];
                        case 1 -> null;
                        default -> new byte[] {0, -1, (byte) 0xC3, (byte) r};
                    });
                    case SYMBOL, VARCHAR, JSON -> rows.setText(c, r, switch (r) {
                        case 0 -> "";
                        case 1 -> null;
                        case 2 -> "Grüße, 東京 ✓";
                        default -> "v" + c + '.' + r;
                    });
                }
            }
        }
        return rows;
    }

    private static void assertSameRows(final RowBlock actual, final RowBlock expected) {
        assertThat(actual.types).containsExactly(expected.types);
        assertThat(actual.size).isEqualTo(expected.size);
        final int n = expected.size;
        for (int c = 0; c < expected.types.length; c++) {
            switch (expected.types[c]) {
                case LONG, TIMESTAMP, TIMESTAMP_NS ->
                        assertThat(longs(actual, c, n)).containsExactly(longs(expected, c, n));
                case DOUBLE -> assertThat(rawBits(actual, c, n)).containsExactly(rawBits(expected, c, n));
                case BOOLEAN -> assertThat(booleans(actual, c, n)).containsExactly(booleans(expected, c, n));
                case UUID -> assertThat(uuids(actual, c, n)).containsExactly(uuids(expected, c, n));
                case DOUBLE_ARRAY -> assertThat(doubleArrays(actual, c, n)).isEqualTo(doubleArrays(expected, c, n));
                case LONG_ARRAY -> assertThat(longArrays(actual, c, n)).isEqualTo(longArrays(expected, c, n));
                case BINARY -> assertThat(binaries(actual, c, n)).isEqualTo(binaries(expected, c, n));
                case SYMBOL, VARCHAR, JSON -> assertThat(texts(actual, c, n)).containsExactly(texts(expected, c, n));
            }
        }
    }

    private static long[] longs(final RowBlock rows, final int column, final int n) {
        final long[] values = new long[n];
        for (int r = 0; r < n; r++) {
            values[r] = rows.getLong(column, r);
        }
        return values;
    }

    private static boolean[] booleans(final RowBlock rows, final int column, final int n) {
        final boolean[] values = new boolean[n];
        for (int r = 0; r < n; r++) {
            values[r] = rows.getBoolean(column, r);
        }
        return values;
    }

    private static byte[][] binaries(final RowBlock rows, final int column, final int n) {
        final byte[][] values = new byte[n][];
        for (int r = 0; r < n; r++) {
            values[r] = rows.binaryAt(column, r);
        }
        return values;
    }

    private static String[] texts(final RowBlock rows, final int column, final int n) {
        final String[] values = new String[n];
        for (int r = 0; r < n; r++) {
            values[r] = rows.textAt(column, r);
        }
        return values;
    }

    private static UUID[] uuids(final RowBlock rows, final int column, final int n) {
        final UUID[] values = new UUID[n];
        for (int r = 0; r < n; r++) {
            values[r] = new UUID(rows.uuidHigh(column, r), rows.uuidLow(column, r));
        }
        return values;
    }

    // the raw bits of each array's elements, a NaN's payload included
    private static String doubleArrays(final RowBlock rows, final int column, final int n) {
        final long[][] values = new long[n][];
        for (int r = 0; r < n; r++) {
            final double[] value = rows.doubleArrayAt(column, r);
            values[r] = value == null ? null : Arrays.stream(value).mapToLong(Double::doubleToRawLongBits).toArray();
        }
        return Arrays.deepToString(values);
    }

    private static String longArrays(final RowBlock rows, final int column, final int n) {
        final long[][] values = new long[n][];
        for (int r = 0; r < n; r++) {
            values[r] = rows.longArrayAt(column, r);
        }
        return Arrays.deepToString(values);
    }

    private static long[] rawBits(final RowBlock rows, final int column, final int n) {
        final long[] bits = new long[n];
        for (int r = 0; r < n; r++) {
            bits[r] = Double.doubleToRawLongBits(rows.getDouble(column, r));
        }
        return bits;
    }

    /// A log whose first commit after the checkpoint is not the checkpoint's txn + 1 lost commits: refused.
    @Test
    void aLogThatSkipsCommitsAfterTheCheckpointIsRefused(@TempDir final Path dir) throws IOException {
        final Wal wal = Wal.open(dir);
        wal.append(8L, false, null, sample(DEF, 2));
        assertThatThrownBy(() -> blocks.scan(Wal.open(dir), 5L, DEF))
                .isInstanceOf(CdbException.class)
                .hasMessageStartingWith("refuse log that skips commits after the checkpoint");
        assertThat(blocks.scan(Wal.open(dir), 7L, DEF)).hasSize(1);
    }

    /// An append whose transaction does not follow the log's last record comes after a direct commit's checkpoint
    /// that could not cut the log: the records before it are cut first, so the log never holds a gap.
    @Test
    void anAppendAfterADirectCommitCutsTheRecordsBeforeIt(@TempDir final Path dir) throws IOException {
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, sample(DEF, 1));
        wal.append(2L, false, null, sample(DEF, 1));
        wal.append(4L, false, null, sample(DEF, 1));
        assertThat(wal.records()).isEqualTo(1);
        assertThat(blocks.scan(Wal.open(dir), 3L, DEF)).extracting(Wal.Entry::txn).containsExactly(4L);
    }

    /// A recorder that records nothing; a test overrides the operations it fails or watches.
    private static class Recording implements StoreFiles.Recorder {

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
