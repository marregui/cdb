package dev.marregui.cdb.internal.store.wal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

import dev.marregui.cdb.bench.PackageBenchmark;

/** The log's two paths that cost per row: a commit written, and the scan of a start. Times are per row. */
public class WalBenchmark extends PackageBenchmark {

    /** Writes the rows to an empty log and forces none of them: a force costs what the device takes. */
    @Benchmark
    @OperationsPerInvocation(WalLoad.ROWS)
    public void write(final EmptyLog log) throws IOException {
        WalLoad.write(log.wal, log.block);
    }

    /** Reads a log of the rows back into blocks, and closes them. */
    @Benchmark
    @OperationsPerInvocation(WalLoad.ROWS)
    public int scan(final WrittenLog log) throws IOException {
        return log.scan();
    }

    /** A log in a folder of its own, and the block that each of its commits writes. */
    @State(Scope.Thread)
    public static class Log {

        /** The rows of a commit: a client that sends row by row, and one that sends batches. */
        @Param({"1", "1000"})
        public int commitRows;

        RowBlock block;
        Wal wal;
        private Path folder;

        /** Opens the log. The system property {@code java.io.tmpdir} says on which disk. */
        @Setup
        public void open() throws IOException {
            folder = Files.createTempDirectory("cdb-bench-wal");
            wal = Wal.open(folder);
            block = WalLoad.block(commitRows);
        }

        /** Closes the log and deletes its folder. */
        @TearDown
        public void close() throws IOException {
            block.close();
            wal.close();
            Files.delete(folder.resolve(Wal.FILE));
            Files.delete(folder);
        }
    }

    /** A log that is its header alone before each pass. */
    public static class EmptyLog extends Log {

        /** Empties the log, outside the measured time: it forces twice. */
        @Setup(Level.Invocation)
        public void empty() throws IOException {
            wal.reset();
        }
    }

    /** A log that holds the rows. */
    public static class WrittenLog extends Log {

        /** Writes the rows, and scans once: the first scan cuts the space behind the last record, with a force. */
        @Setup
        public void fill() throws IOException {
            WalLoad.write(wal, block);
            scan();
        }

        // the commits read, their blocks closed
        private int scan() throws IOException {
            final List<Wal.Entry> entries = wal.scan(0L, WalLoad.DEF);
            for (final Wal.Entry entry : entries) {
                entry.rows().close();
            }
            return entries.size();
        }
    }
}
