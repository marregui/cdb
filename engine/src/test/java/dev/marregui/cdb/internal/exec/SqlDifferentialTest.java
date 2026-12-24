package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;

/// Whole random queries over small random tables answer the same rows as a reference engine, DuckDB. Seeds
/// `cdb.sql.seed0` and `cdb.sql.seed1`; `cdb.sql.statements` statements (4,000 by default), every statement kind in
/// turn. A failure prints both statements, the smallest tables found that still show it, and both answers. An exception
/// of either engine counts as `refused`.
class SqlDifferentialTest {

    // some 13 s on a quiet machine, two thirds of what the class may take in the ordinary test run
    private static final int STATEMENTS = Integer.getInteger("cdb.sql.statements", 4_000);
    // enough statements for one set of tables to meet every kind many times, few enough that many sets are tried
    private static final int STATEMENTS_PER_TABLES = 250;
    // enough to name the operator that failed
    private static final int SHOWN_FRAMES = 6;
    // each reproduction reloads both engines hundreds of times: a broken operator fails every other statement
    private static final int SHOWN_FAILURES = 3;

    @TempDir
    static Path root;

    /// Every generated statement is accepted by cdb and answered as by the reference engine.
    @Test
    void everyStatementAnswersAsTheReferenceEngine() throws SQLException {
        final TwoSeedRandom random = TwoSeedRandom.of("cdb.sql", "SqlDifferentialTest");
        final SqlStatement.Kind[] kinds = SqlStatement.Kind.values();
        final int[] run = new int[kinds.length];
        final int[] refused = new int[kinds.length];
        final int[] different = new int[kinds.length];
        final List<String> failures = new ArrayList<>();
        try (final SqlEngines engines = SqlEngines.open(root)) {
            final SqlStatements statements = new SqlStatements(random);
            SqlTables tables = null;
            for (int i = 0; i < STATEMENTS; i++) {
                if (i % STATEMENTS_PER_TABLES == 0) {
                    tables = SqlTables.random(random);
                    engines.load(tables);
                    statements.over(tables);
                }
                final int kind = i % kinds.length;
                final SqlStatement statement = statements.next(kinds[kind]);
                String difference;
                try {
                    difference = engines.difference(statement);
                    different[kind] += difference == null ? 0 : 1;
                } catch (final CdbException e) {
                    difference = "cdb refuses the statement: " + e.getMessage();
                    refused[kind]++;
                } catch (final RuntimeException | Error e) {
                    difference = "the statement fails: " + e + Arrays.stream(e.getStackTrace()).limit(SHOWN_FRAMES)
                            .map(frame -> "\n    at " + frame).collect(Collectors.joining());
                    refused[kind]++;
                }
                run[kind]++;
                if (difference != null && failures.size() < SHOWN_FAILURES) {
                    final String shown = "statement " + i + ", " + kinds[kind] + ": "
                            + engines.reproduction(statement, difference);
                    // now, not with the counts: a failure may leave an engine that ends the run at its next statement
                    System.out.println(shown);
                    failures.add(shown);
                    engines.load(tables);
                }
            }
        }
        final StringBuilder counts = new StringBuilder("SqlDifferentialTest statements/refused/different:");
        for (int i = 0; i < kinds.length; i++) {
            counts.append(' ').append(kinds[i]).append('=').append(run[i]).append('/').append(refused[i]).append('/')
                    .append(different[i]);
        }
        System.out.println(counts);
        assertThat(failures)
                .as("%s; %d refused, %d different", counts, Arrays.stream(refused).sum(),
                        Arrays.stream(different).sum())
                .isEmpty();
        assertThat(run).as("statements per kind").doesNotContain(0);
    }
}
