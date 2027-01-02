package dev.marregui.cdb.internal.sql;

import java.util.List;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.State;

import dev.marregui.cdb.bench.PackageBenchmark;

/** A text cut into its tokens, the first half of every parse. Times are per statement. */
@State(Scope.Thread)
public class LexerBenchmark extends PackageBenchmark {

    /** The statement that is read. */
    @Param
    public SqlLoad statement;

    /** All tokens of the statement. */
    @Benchmark
    public List<Lexer.Token> tokenize() {
        return Lexer.tokenize(statement.sql);
    }
}
