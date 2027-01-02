package dev.marregui.cdb.internal.store.wal;

import com.sun.management.ThreadMXBean;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.files.StoreFiles;

import static org.assertj.core.api.Assertions.assertThat;

/// What the log and its row blocks do under the loads of the benchmarks, in numbers that the speed of a machine does
/// not change: writes of the file, forces, and bytes of heap.
class WalCountsTest {

    private static final ThreadMXBean THREADS = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private final long liveBytes = RowBlock.liveBytes();

    /// The recorder a test leaves is gone before the next, and so is the memory of its blocks.
    @AfterEach
    void clear() {
        StoreFiles.recorder = null;
        BlockLeaks.assertNoBlockMemoryHeld(liveBytes);
    }

    /// A commit is one write of its record, and one more when it lays space out: 13 times in 10,000 small commits,
    /// never for a large one. None forces.
    @ParameterizedTest
    @CsvSource({"1, 13", "1000, 0"})
    void aCommitIsOneWrite(final int commitRows, final int spaces, @TempDir final Path dir) throws IOException {
        final AtomicInteger forces = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();
        final Wal wal = Wal.open(dir);
        try (final RowBlock block = WalLoad.block(commitRows)) {
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void forcing(final Path path) {
                    forces.incrementAndGet();
                }

                @Override
                public void wrote(final Path path, final long position, final ByteBuffer bytes) {
                    writes.incrementAndGet();
                }
            };
            WalLoad.write(wal, block);
        } finally {
            wal.close();
        }
        assertThat(writes).hasValue(WalLoad.ROWS / commitRows + spaces);
        assertThat(forces).hasValue(0);
    }

    /// A commit takes heap for its record and a fixed rest: one object of 16 bytes more per row would pass the limit of
    /// the large commit. The rest is 1,088 bytes, and about 800 once the compiler leaves short-lived objects out.
    @ParameterizedTest
    @CsvSource({"1, 1300", "1000, 62000"})
    void aCommitTakesHeapForItsRecordAlone(final int commitRows, final long limitBytes, @TempDir final Path dir)
            throws IOException {
        final Wal wal = Wal.open(dir);
        try (final RowBlock block = WalLoad.block(commitRows)) {
            // the first pass loads classes
            WalLoad.write(wal, block);
            wal.reset();
            final long before = THREADS.getCurrentThreadAllocatedBytes();
            WalLoad.write(wal, block);
            final long taken = THREADS.getCurrentThreadAllocatedBytes() - before;
            assertThat(taken / (WalLoad.ROWS / commitRows)).isLessThanOrEqualTo(limitBytes);
        } finally {
            wal.close();
        }
    }

    /// Two copies of 10,000 rows, as a range and picked one by one, take less heap than a byte a row: the rows are
    /// native memory, and no row makes an object.
    @Test
    void aCopyTakesNoHeapPerRow() {
        try (final RowBlock source = WalLoad.block(WalLoad.ROWS)) {
            // the first copies load classes
            copyHeapBytes(source);
            assertThat(copyHeapBytes(source)).isLessThan(WalLoad.ROWS);
        }
    }

    private static long copyHeapBytes(final RowBlock source) {
        final int[] picked = WalLoad.everyOther(WalLoad.ROWS);
        final long before = THREADS.getCurrentThreadAllocatedBytes();
        WalLoad.copyRange(source, WalLoad.ROWS).close();
        WalLoad.copyPicked(source, picked).close();
        return THREADS.getCurrentThreadAllocatedBytes() - before;
    }
}
