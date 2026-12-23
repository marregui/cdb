package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.files.StoreFiles;

import static org.assertj.core.api.Assertions.assertThat;

/// [SymbolTable] gives each distinct value a key in first-seen order and keeps the synced ones in its file.
class SymbolTableTest {

    /// A value keeps its key; null is -1; keys survive a reopen once synced, and keys not synced do not.
    @Test
    void keysSurviveAReopenOnceSynced(@TempDir final Path dir) {
        final Path file = dir.resolve("s.sym");
        try (final SymbolTable symbols = SymbolTable.open(file)) {
            for (int i = 0; i < 100; i++) {
                assertThat(symbols.intern("v" + i)).isEqualTo(i);
            }
            assertThat(symbols.intern("v7")).isEqualTo(7);
            assertThat(symbols.intern(null)).isEqualTo(-1);
            assertThat(symbols.value(-1)).isNull();
            symbols.sync();
            symbols.intern("unsynced");
        }
        try (final SymbolTable reopened = SymbolTable.open(file)) {
            assertThat(reopened.size()).isEqualTo(100);
            assertThat(reopened.value(42)).isEqualTo("v42");
            assertThat(reopened.intern("v99")).isEqualTo(99);
            assertThat(reopened.intern("new")).isEqualTo(100);
        }
    }

    /// A torn last entry, left by a crash during sync, is cut on open, and the next sync appends after the cut.
    @Test
    void aTornLastEntryIsCut(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("s.sym");
        try (final SymbolTable symbols = SymbolTable.open(file)) {
            symbols.intern("a");
            symbols.intern("bb");
            symbols.sync();
        }
        final long synced = Files.size(file);
        Files.write(file, new byte[] {9, 0, 0, 0, 'x'}, StandardOpenOption.APPEND);
        try (final SymbolTable reopened = SymbolTable.open(file)) {
            assertThat(reopened.size()).isEqualTo(2);
            assertThat(Files.size(file)).isEqualTo(synced);
            reopened.intern("c");
            reopened.sync();
        }
        try (final SymbolTable last = SymbolTable.open(file)) {
            assertThat(last.value(2)).isEqualTo("c");
        }
    }

    /// Bytes appended after the last checkpoint may read back as zeros after a power cut, which parse as empty-string
    /// keys; open with the checkpoint's length cuts them first, and the next sync appends after the cut.
    @Test
    void openCutsAZeroFilledTailToTheCommittedBytes(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("s.sym");
        final long committed;
        try (final SymbolTable symbols = SymbolTable.open(file)) {
            symbols.intern("a");
            symbols.intern("bb");
            symbols.sync();
            committed = symbols.syncedBytes();
        }
        Files.write(file, new byte[12], StandardOpenOption.APPEND);
        try (final SymbolTable asItIs = SymbolTable.open(file, -1L)) {
            assertThat(asItIs.size()).isEqualTo(5);
            assertThat(asItIs.value(2)).isEmpty();
        }
        Files.write(file, new byte[12], StandardOpenOption.APPEND);
        try (final SymbolTable cut = SymbolTable.open(file, committed)) {
            assertThat(cut.size()).isEqualTo(2);
            assertThat(Files.size(file)).isEqualTo(committed);
            assertThat(cut.syncedBytes()).isEqualTo(committed);
            assertThat(cut.intern("c")).isEqualTo(2);
            cut.sync();
        }
        try (final SymbolTable last = SymbolTable.open(file, -1L)) {
            assertThat(last.size()).isEqualTo(3);
            assertThat(last.value(2)).isEqualTo("c");
        }
    }

    /// A sync larger than one chunk is written in several, each ending at a key, and a reopen finds every key.
    @Test
    void aLargeSyncIsWrittenInChunks(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("s.sym");
        final int keys = 10;
        final int entryBytes = Integer.BYTES + 2;
        final AtomicInteger appends = new AtomicInteger();
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void wrote(final Path written, final long position, final ByteBuffer bytes) {
                appends.incrementAndGet();
            }
        };
        try (final SymbolTable symbols = SymbolTable.open(file)) {
            for (int i = 0; i < keys; i++) {
                symbols.intern("k" + i);
            }
            symbols.sync(2 * entryBytes);
            assertThat(appends.get()).isEqualTo(keys / 2);
            assertThat(symbols.syncedBytes()).isEqualTo((long) keys * entryBytes).isEqualTo(Files.size(file));
        } finally {
            StoreFiles.recorder = null;
        }
        try (final SymbolTable reopened = SymbolTable.open(file)) {
            assertThat(reopened.size()).isEqualTo(keys);
            assertThat(reopened.value(keys - 1)).isEqualTo("k" + (keys - 1));
        }
    }

    /// The synced length starts at the file's, grows by each sync's entries (a 4-byte length and the UTF-8 bytes),
    /// stays put on a sync with nothing new, and ignores keys not yet synced.
    @Test
    void syncedBytesFollowTheSyncs(@TempDir final Path dir) throws IOException {
        final Path file = dir.resolve("s.sym");
        try (final SymbolTable symbols = SymbolTable.open(file)) {
            assertThat(symbols.syncedBytes()).isZero();
            symbols.intern("a");
            symbols.sync();
            assertThat(symbols.syncedBytes()).isEqualTo(5L);
            symbols.intern("bb");
            symbols.intern("é");
            symbols.sync();
            assertThat(symbols.syncedBytes()).isEqualTo(5L + 6L + 6L);
            symbols.sync();
            symbols.intern("unsynced");
            assertThat(symbols.syncedBytes()).isEqualTo(17L).isEqualTo(Files.size(file));
        }
        try (final SymbolTable reopened = SymbolTable.open(file)) {
            assertThat(reopened.syncedBytes()).isEqualTo(17L);
        }
    }
}
