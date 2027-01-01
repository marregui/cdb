package dev.marregui.cdb.internal.store.wal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.FailingForces;
import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/// A cut of the log that fails at its header: what the file then holds decides whether the log goes on, and a log that
/// refuses its commits opens again with those that were durable. Also the logs of the format before the salt, which are
/// read and cut as they lie.
class WalCutFailureTest {

    // over the window the log is read through, 1 MB, so the record's checksum is streamed
    private static final int LARGE_TEXT = (1 << 20) + 100;
    private static final TableDef DEF = new TableDef("t", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("v", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0L);

    private final OpenBlocks blocks = new OpenBlocks();

    @TempDir
    Path dir;

    /// No test's failures or blocks reach the next.
    @AfterEach
    void clear() {
        StoreFiles.recorder = null;
        blocks.close();
    }

    static Stream<Arguments> headerFailures() {
        return Stream.of(
                arguments("unreadable", (HeaderFailure) file -> {
                    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("-w-------"));
                    throw new IOException("no space left");
                }),
                arguments("in part", (HeaderFailure) file -> {
                    Files.write(file, new byte[] {1, 2, 3}, StandardOpenOption.WRITE);
                    throw new IOException("no space left");
                }),
                arguments("runtime", (HeaderFailure) _ -> {
                    throw new IllegalStateException("channel");
                }),
                arguments("error", (HeaderFailure) _ -> {
                    throw new OutOfMemoryError("buffer");
                }));
    }

    /// A log of the format before the salt reads whole, a record larger than the read window too, and its size is its
    /// records' without the zeros after them.
    @Test
    void aLogWithoutASaltReadsWhole() throws IOException {
        final String large = "x".repeat(LARGE_TEXT);
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, row(large));
        wal.append(2L, false, null, row("small"));
        final long bytes = unsalt(wal);
        final Path file = dir.resolve(Wal.FILE);
        Files.write(file, new byte[100], StandardOpenOption.APPEND);
        assertThat(Wal.writtenBytes(file)).isEqualTo(bytes);
        assertThat(Wal.firstColumns(dir)).isEqualTo(2);
        assertThat(texts(Wal.open(dir), 0L)).containsExactly(large, "small");
        assertThat(Files.size(file)).isEqualTo(bytes);
    }

    /// The cut of a log without a salt whose new header never lands leaves the old header: the cut fails, the next
    /// commit is logged, and the log opens with it.
    @Test
    void aCutThatLeavesTheOldHeaderIsMadeAgain() throws IOException {
        final Wal created = Wal.open(dir);
        created.append(1L, false, null, row("a"));
        unsalt(created);
        final Wal wal = Wal.open(dir);
        assertThat(texts(wal, 0L)).containsExactly("a");
        final byte[] old = Arrays.copyOf(Files.readAllBytes(dir.resolve(Wal.FILE)), LogFrames.FORMAT_1_HEADER);
        final IOException failure = new IOException("no space left");
        failHeader(file -> {
            Files.write(file, old);
            throw failure;
        });
        assertThatThrownBy(wal::reset).isSameAs(failure);
        StoreFiles.recorder = null;
        wal.append(2L, false, null, row("b"));
        wal.close();
        assertThat(texts(Wal.open(dir), 1L)).containsExactly("b");
    }

    /// An interrupt pending when a log is cut, with records or without, neither fails the cut nor is lost.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInterruptPendingWhileALogIsCutIsKept(final boolean records) throws IOException {
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, row("a"));
        if (!records) {
            wal.reset();
        }
        final boolean kept;
        Thread.currentThread().interrupt();
        try {
            wal.reset();
        } finally {
            kept = Thread.interrupted();
        }
        assertThat(kept).isTrue();
        assertThat(texts(Wal.open(dir), 0L)).isEmpty();
        wal.append(2L, false, null, row("b"));
        wal.close();
        assertThat(texts(Wal.open(dir), 1L)).containsExactly("b");
    }

    /// A header that is whole in the file although its write failed is as good as written: the cut holds.
    @Test
    void aHeaderThatLandedDespiteItsFailureIsKept() throws IOException {
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, row("a"));
        failHeader(_ -> {
            throw new IOException("told late");
        });
        wal.reset();
        StoreFiles.recorder = null;
        assertThat(wal.records()).isZero();
        wal.append(2L, false, null, row("b"));
        wal.close();
        assertThat(texts(Wal.open(dir), 1L)).containsExactly("b");
    }

    /// A header that cannot be told from a part of one ends the log's life: the cut's failure is thrown, and every
    /// commit after it is refused with that failure as its cause.
    @ParameterizedTest(name = "{index} {0}")
    @MethodSource("headerFailures")
    void aHeaderInDoubtRefusesTheNextCommit(final String kind, final HeaderFailure failure) throws IOException {
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, row("a"));
        failHeader(failure);
        final Throwable[] thrown = new Throwable[1];
        assertThatThrownBy(wal::reset).as(kind).satisfies(t -> thrown[0] = t);
        StoreFiles.recorder = null;
        Files.setPosixFilePermissions(dir.resolve(Wal.FILE), PosixFilePermissions.fromString("rw-------"));
        final long size = Files.size(dir.resolve(Wal.FILE));
        assertThatThrownBy(() -> wal.append(2L, false, null, row("b"))).isInstanceOf(IOException.class)
                .hasCause(thrown[0]);
        assertThat(wal.inDoubt()).as("a commit refused before its write").isFalse();
        assertThat(Files.size(dir.resolve(Wal.FILE))).isEqualTo(size);
        wal.close();
    }

    /// A log closed while it is cut refuses the force of its header; it opens again, empty, and takes commits.
    @Test
    void aLogClosedDuringItsCutRefusesTheForce() throws IOException {
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, row("a"));
        failHeader(_ -> wal.close());
        assertThatThrownBy(wal::reset).isExactlyInstanceOf(IOException.class);
        StoreFiles.recorder = null;
        final Wal reopened = Wal.open(dir);
        assertThat(texts(reopened, 1L)).isEmpty();
        reopened.append(2L, false, null, row("b"));
        reopened.close();
        assertThat(texts(Wal.open(dir), 1L)).containsExactly("b");
    }

    /// The first failed force stays the cause of every refusal after it, whatever fails later.
    @Test
    void theFirstFailedForceStaysTheCause() throws IOException {
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, null, row("a"));
        final IOException first = new IOException("first");
        final IOException later = new IOException("later");
        final Deque<IOException> failures = new ArrayDeque<>(List.of(first, later));
        StoreFiles.recorder = new SilentRecorder() {
            // the retract's cut, then the reset's new header: the file is its header alone by then, so not truncated
            @Override
            public void forcing(final Path file) throws IOException {
                throw failures.remove();
            }
        };
        assertThatThrownBy(() -> wal.retract(1L)).isSameAs(first);
        assertThatThrownBy(wal::reset).isSameAs(later);
        StoreFiles.recorder = null;
        assertThatThrownBy(() -> wal.append(2L, false, null, row("b"))).isInstanceOf(IOException.class)
                .hasCause(first);
        wal.close();
    }

    /// The cut a commit makes before its write fails at its force: nothing of the commit is in the file, so it is
    /// refused and not in doubt.
    @Test
    void aCutThatFailsBeforeACommitLeavesItOutOfDoubt() throws IOException {
        final Wal created = Wal.open(dir);
        created.append(1L, false, null, row("a"));
        unsalt(created);
        final Wal wal = Wal.open(dir);
        assertThat(texts(wal, 0L)).containsExactly("a");
        final byte[] old = Arrays.copyOf(Files.readAllBytes(dir.resolve(Wal.FILE)), LogFrames.FORMAT_1_HEADER);
        failHeader(file -> {
            Files.write(file, old);
            throw new IOException("no space left");
        });
        assertThatThrownBy(wal::reset).isInstanceOf(IOException.class);
        final IOException force = new IOException("force");
        StoreFiles.recorder = new FailingForces(force);
        assertThatThrownBy(() -> wal.append(2L, false, null, row("b"))).isSameAs(force);
        StoreFiles.recorder = null;
        assertThat(wal.inDoubt()).isFalse();
        wal.close();
    }

    /// A record that never reached a log whose force failed before: the log takes no more commits, and this one is
    /// refused and not in doubt.
    @Test
    void aRecordNeverWrittenAfterAFailedForceIsOutOfDoubt() throws IOException {
        final Wal wal = Wal.open(dir);
        wal.write(1L, false, null, row("a"));
        final IOException force = new IOException("force");
        StoreFiles.recorder = new FailingForces(force);
        assertThatThrownBy(wal::force).isSameAs(force);
        StoreFiles.recorder = null;
        final Path file = dir.resolve(Wal.FILE);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"));
        try {
            assertThatThrownBy(() -> wal.write(2L, false, null, row("b"))).isInstanceOf(IOException.class);
        } finally {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }
        assertThat(wal.inDoubt()).isFalse();
        wal.close();
    }

    /// A write that fails after a failed force is not taken as undone although its bytes are cut, as the cut's force
    /// proves nothing: its commit stays in doubt.
    @Test
    void aFailedWriteAfterAFailedForceStaysInDoubt() throws IOException {
        final Wal wal = Wal.open(dir);
        wal.write(1L, false, null, row("a"));
        final IOException force = new IOException("force");
        StoreFiles.recorder = new FailingForces(force);
        assertThatThrownBy(wal::force).isSameAs(force);
        final IOException write = new IOException("write");
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void wrote(final Path file, final long position, final ByteBuffer bytes) throws IOException {
                throw write;
            }
        };
        assertThatThrownBy(() -> wal.write(2L, false, null, row("b"))).isSameAs(write);
        StoreFiles.recorder = null;
        assertThat(wal.inDoubt()).isTrue();
        wal.close();
        assertThat(texts(Wal.open(dir), 0L)).containsExactly("a");
    }

    /// Only the last record can be taken back: a retract of another commit, or from an empty log, changes nothing.
    @Test
    void onlyTheLastRecordIsRetracted() throws IOException {
        final Wal wal = Wal.open(dir);
        assertThat(wal.retract(0L)).isFalse();
        wal.append(1L, false, null, row("a"));
        wal.append(2L, false, null, row("b"));
        assertThat(wal.retract(1L)).isFalse();
        assertThat(wal.retract(2L)).isTrue();
        wal.close();
        assertThat(texts(Wal.open(dir), 0L)).containsExactly("a");
    }

    /// The column count of the first record is unknown when that record brings a definition of its own.
    @Test
    void aFirstRecordWithADefinitionTellsNoColumns() throws IOException {
        final Wal wal = Wal.open(dir);
        wal.append(1L, false, DEF, row("a"));
        assertThat(Wal.firstColumns(dir)).isEqualTo(-1);
        wal.reset();
        wal.append(2L, false, null, row("b"));
        assertThat(Wal.firstColumns(dir)).isEqualTo(2);
    }

    private static void failHeader(final HeaderFailure failure) {
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void wrote(final Path file, final long position, final ByteBuffer bytes) throws IOException {
                if (position == 0L) {
                    failure.afterTheWrite(file);
                }
            }
        };
    }

    private RowBlock row(final String text) {
        final RowBlock rows = blocks.keep(new RowBlock(DEF.columns(), 1));
        rows.size = 1;
        rows.setLong(0, 0, 1L);
        rows.setText(1, 0, text);
        return rows;
    }

    private List<String> texts(final Wal wal, final long afterTxn) throws IOException {
        return blocks.scan(wal, afterTxn, DEF).stream().map(entry -> entry.rows().textAt(1, 0)).toList();
    }

    // closes wal and writes its records as the format before the salt had them; returns the file's size
    private long unsalt(final Wal wal) throws IOException {
        wal.close();
        final Path file = dir.resolve(Wal.FILE);
        final byte[] unsalted = LogFrames.formatOne(LogFrames.trim(file));
        Files.write(file, unsalted);
        return unsalted.length;
    }

    /// What becomes of the log's file after its new header was written over the old one.
    @FunctionalInterface
    interface HeaderFailure {

        /// Called with the header's bytes in `file`.
        void afterTheWrite(Path file) throws IOException;
    }
}
