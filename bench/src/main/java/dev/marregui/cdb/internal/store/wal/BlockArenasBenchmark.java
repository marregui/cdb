package dev.marregui.cdb.internal.store.wal;

import java.lang.foreign.MemorySegment;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Threads;

import dev.marregui.cdb.bench.PackageBenchmark;

/**
 * What a block of one small commit asks of the shared arenas: join, one segment, give it back, leave. Times are per
 * block and thread.
 */
@State(Scope.Benchmark)
public class BlockArenasBenchmark extends PackageBenchmark {

    private static final long SEGMENT_BYTES = 64L;

    private final BlockArenas arenas = BlockArenas.shared();

    /** One thread, so no lock is waited for. */
    @Benchmark
    public long alone() {
        return borrow();
    }

    /** Four threads, as four connections that commit at once. */
    @Benchmark
    @Threads(4)
    public long contended() {
        return borrow();
    }

    private long borrow() {
        final BlockArenas.Epoch epoch = arenas.join();
        final MemorySegment segment = epoch.allocate(SEGMENT_BYTES, Long.BYTES);
        final long address = segment.address();
        epoch.free(segment);
        arenas.leave(epoch);
        return address;
    }
}
