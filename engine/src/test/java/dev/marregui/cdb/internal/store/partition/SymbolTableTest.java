package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.vector.Hashing;

import static org.assertj.core.api.Assertions.assertThat;

/// [SymbolTable] gives each distinct value a key in first-seen order and keeps the synced ones in its file.
class SymbolTableTest {

    /// The hash the dictionary keeps of a key is its text's, asked for before and after the dictionary grew, again, and
    /// by several threads at once.
    @Test
    void hashOfIsTheTextsAcrossGrowth(@TempDir final Path dir) throws Exception {
        try (final SymbolTable table = SymbolTable.open(dir.resolve("s.sym"))) {
            final AtomicInteger wrong = new AtomicInteger();
            for (int size = 0; size < 5_000; size += 500) {
                for (int i = size; i < size + 500; i++) {
                    table.intern("\u00E9 value " + i);
                }
                final int keys = table.size();
                final List<Thread> readers = new ArrayList<>();
                for (int t = 0; t < 4; t++) {
                    readers.add(Thread.ofPlatform().name("symbol-table-test-hash-" + t).start(() -> {
                        for (int key = 0; key < keys; key++) {
                            if (table.hashOf(key) != Hashing.text(table.valueOf(key))) {
                                wrong.incrementAndGet();
                            }
                        }
                    }));
                }
                for (final Thread reader : readers) {
                    assertThat(reader.join(Duration.ofSeconds(20L))).isTrue();
                }
            }
            assertThat(wrong).hasValue(0);
        }
    }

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
        try (final SymbolTable asItIs = SymbolTable.open(file, -1L, new SymbolBudget())) {
            assertThat(asItIs.size()).isEqualTo(5);
            assertThat(asItIs.value(2)).isEmpty();
        }
        Files.write(file, new byte[12], StandardOpenOption.APPEND);
        try (final SymbolTable cut = SymbolTable.open(file, committed, new SymbolBudget())) {
            assertThat(cut.size()).isEqualTo(2);
            assertThat(Files.size(file)).isEqualTo(committed);
            assertThat(cut.syncedBytes()).isEqualTo(committed);
            assertThat(cut.intern("c")).isEqualTo(2);
            cut.sync();
        }
        try (final SymbolTable last = SymbolTable.open(file, -1L, new SymbolBudget())) {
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

    /// `keyOf` answers what `intern` gave, whatever the growth between, for values that share a hash code too, and -1
    /// for one the dictionary lacks and for null.
    @Test
    void keyOfFindsEveryValueAcrossGrowth(@TempDir final Path dir) {
        try (final SymbolTable symbols = SymbolTable.open(dir.resolve("s.sym"))) {
            assertThat(symbols.keyOf("Aa")).isEqualTo(-1);
            // "Aa" and "BB" have one hash code, so every pair of these does
            final String[] values = new String[1 << 10];
            for (int i = 0; i < values.length; i++) {
                final StringBuilder value = new StringBuilder();
                for (int bit = 0; bit < 10; bit++) {
                    value.append((i >> bit & 1) == 0 ? "Aa" : "BB");
                }
                values[i] = value.toString();
                assertThat(symbols.keyOf(values[i])).isEqualTo(-1);
                assertThat(symbols.intern(values[i])).isEqualTo(i);
                assertThat(symbols.keyOf(values[i / 2])).isEqualTo(i / 2);
            }
            for (int i = 0; i < values.length; i++) {
                assertThat(symbols.keyOf(values[i])).isEqualTo(i);
            }
            assertThat(symbols.keyOf("absent")).isEqualTo(-1);
            assertThat(symbols.keyOf(null)).isEqualTo(-1);
        }
    }

    /// A reader that looks up any key below the size it read finds it, while the writer adds keys and grows the
    /// table.
    @Test
    void keyOfIsSafeWhileKeysAreAdded(@TempDir final Path dir) throws Exception {
        final int keys = 200_000;
        final AtomicReference<String> wrong = new AtomicReference<>();
        final CyclicBarrier start = new CyclicBarrier(2);
        final CountDownLatch done = new CountDownLatch(1);
        try (final SymbolTable symbols = SymbolTable.open(dir.resolve("s.sym"))) {
            final Thread reader = Thread.ofPlatform().name("symbol-table-test-reader").start(() -> {
                try {
                    start.await(10L, TimeUnit.SECONDS);
                    int size;
                    int probe = 0;
                    do {
                        size = symbols.size();
                        // the newest key, the one most likely half published, and one among the rest
                        for (final int key : new int[] {size - 1, size == 0 ? -1 : probe++ % size}) {
                            final int found = key < 0 ? key : symbols.keyOf("v" + key);
                            if (found != key) {
                                wrong.compareAndSet(null, "key " + key + " found as " + found + " of " + size);
                            }
                        }
                    } while (size < keys && wrong.get() == null);
                } catch (final Exception e) {
                    wrong.compareAndSet(null, e.toString());
                } finally {
                    done.countDown();
                }
            });
            start.await(10L, TimeUnit.SECONDS);
            for (int i = 0; i < keys; i++) {
                symbols.intern("v" + i);
            }
            assertThat(done.await(30L, TimeUnit.SECONDS)).isTrue();
            assertThat(reader.join(Duration.ofSeconds(10L))).isTrue();
            assertThat(wrong.get()).isNull();
        }
    }

    /// Each key counts once in the budget, at its intern or at the open that reads it, a longer or wider value for
    /// more; close gives it all back, once.
    @Test
    void keysCountInTheBudgetUntilClosed(@TempDir final Path dir) {
        final SymbolBudget budget = new SymbolBudget();
        final Path file = dir.resolve("s.sym");
        final long held;
        try (final SymbolTable symbols = SymbolTable.open(file, -1L, budget)) {
            symbols.intern("a");
            final long one = budget.usedBytes();
            assertThat(one).isGreaterThan(Integer.BYTES + 1L);
            symbols.intern("a");
            symbols.intern(null);
            assertThat(budget.usedBytes()).isEqualTo(one);
            symbols.intern("x".repeat(1_000));
            final long latin = budget.usedBytes() - one;
            assertThat(latin).isGreaterThan(1_000L);
            symbols.intern("東".repeat(1_000));
            held = budget.usedBytes();
            assertThat(held - one - latin).isGreaterThan(2_000L);
            symbols.sync();
        }
        assertThat(budget.usedBytes()).isZero();
        final SymbolTable reopened = SymbolTable.open(file, -1L, budget);
        assertThat(budget.usedBytes()).isEqualTo(held);
        reopened.close();
        reopened.close();
        assertThat(budget.usedBytes()).isZero();
    }
}
