package dev.marregui.cdb.internal.sql;

import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import dev.marregui.cdb.bench.PackageBenchmark;

/**
 * A text read into its tree, its tokens included: what every statement pays first. Times are per statement. The warm-up
 * is 3 s, as the parser's many methods take up to 2 s to be compiled on GitHub's slowest machines.
 */
@State(Scope.Thread)
@Warmup(iterations = 4, time = 750, timeUnit = TimeUnit.MILLISECONDS)
public class ParserBenchmark extends PackageBenchmark {

    /** The statement that is read. */
    @Param
    public SqlLoad statement;

    /** The tree of the statement. */
    @Benchmark
    public Ast.Statement parse() {
        return Parser.parse(statement.sql);
    }
}
