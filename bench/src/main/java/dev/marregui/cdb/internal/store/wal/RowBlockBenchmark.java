package dev.marregui.cdb.internal.store.wal;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

import dev.marregui.cdb.bench.PackageBenchmark;

/** Rows in memory: set one by one, and copied from block to block in the two ways a writer does. Times are per row. */
@State(Scope.Thread)
public class RowBlockBenchmark extends PackageBenchmark {

    // a large commit: a block and its copy, about 120 KB, fit the cache of a core; with ten times the rows the same
    // copy took 5 or 10 ns a row, by the JVM it ran in
    private static final int ROWS = 1_000;

    private int[] everyOther;
    private RowBlock source;

    /** Makes the rows that are copied. */
    @Setup
    public void open() {
        source = WalLoad.block(ROWS);
        everyOther = WalLoad.everyOther(ROWS);
    }

    /** Closes the rows that are copied. */
    @TearDown
    public void close() {
        source.close();
    }

    /** A new block, every value of it set. */
    @Benchmark
    @OperationsPerInvocation(ROWS)
    public void fill() {
        WalLoad.block(ROWS).close();
    }

    /** A new block that takes all rows of another as one range. */
    @Benchmark
    @OperationsPerInvocation(ROWS)
    public void copyRange() {
        WalLoad.copyRange(source, ROWS).close();
    }

    /** A new block that takes every other row of another, by its number. */
    @Benchmark
    @OperationsPerInvocation(ROWS / 2)
    public void copyPicked() {
        WalLoad.copyPicked(source, everyOther).close();
    }
}
