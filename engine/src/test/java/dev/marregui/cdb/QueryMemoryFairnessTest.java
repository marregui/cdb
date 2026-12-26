package dev.marregui.cdb;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;

/// What the budget must not do: refuse a small statement while a large one fills it, count a page for a row, let one
/// long text repeated in every row run the heap out, or keep counting what is let go.
class QueryMemoryFairnessTest {

    private static final long MIB = 1L << 20;

    @TempDir
    private static Path root;
    private static Cdb cdb;

    @BeforeAll
    static void open() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE w (ts TIMESTAMP, id LONG, g SYMBOL, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO w SELECT timestamp_sequence('2026-01-01', 1000000), x, 'g' || (x % 5), 'text of row ' || x"
                + " FROM long_sequence(400000)");
        cdb.run("CREATE TABLE t (ts TIMESTAMP, c0 LONG, c1 LONG, c2 LONG, c3 LONG, c4 LONG, c5 LONG, c6 LONG,"
                + " c7 LONG, c8 LONG) TIMESTAMP(ts) PARTITION BY DAY");
    }

    @AfterAll
    static void close() {
        cdb.close();
    }

    private static String values(final int rows) {
        return "INSERT INTO t VALUES " + String.join(",", Collections.nCopies(rows,
                "('2026-02-01T00:00:00Z',1,2,3,4,5,6,7,8,9)"));
    }

    // a result being sent fills the budget; sql runs as another query, on a thread of its own, and must be answered
    private static CdbResult whileFull(final String sql) {
        final QueryMemory.Budget budget = new QueryMemory.Budget(64 * MIB);
        final AtomicReference<CdbResult> answer = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final boolean ended = QueryMemory.scoped(budget, () -> {
            QueryMemory.current().add(65 * MIB);
            // a daemon, so a statement that never ends fails the test and not the JVM's exit
            final Thread other = Thread.ofPlatform().daemon().name("test-other").start(() -> {
                try {
                    answer.set(QueryMemory.scoped(budget, () -> cdb.run(sql)));
                } catch (final Throwable t) {
                    failure.set(t);
                }
            });
            try {
                // the statement takes milliseconds: the bound is on a hang, not on speed
                return other.join(Duration.ofSeconds(30L));
            } catch (final InterruptedException _) {
                Thread.currentThread().interrupt();
                return false;
            }
        });
        assertThat(ended).as("the statement ended").isTrue();
        assertThat(failure.get()).isNull();
        return answer.get();
    }

    /// 20 rows of 10 numbers are about 2 KB.
    @Test
    void aSmallInsertRunsWhileAReportFillsTheBudget() {
        assertThat(whileFull(values(20)).updateCount()).isEqualTo(20L);
    }

    /// 20,000 rows of 10 numbers are about 1.6 MB.
    @Test
    void aBulkInsertFitsHalfAGigabyte() {
        QueryMemory.scoped(new QueryMemory.Budget(512 * MIB), () -> cdb.run(values(20_000)));
    }

    /// The pages read ahead find no room, and the query reads its few rows itself.
    @Test
    void aLimitRunsWhileAReportFillsTheBudget() {
        final CdbResult answer = whileFull("SELECT id, g, s FROM w LIMIT 10");
        assertThat(answer.rowCount()).isEqualTo(10);
        for (int row = 0; row < 10; row++) {
            final int id = row + 1;
            assertThat(answer.getLong(row, 0)).isEqualTo(id);
            assertThat(answer.getText(row, 1)).isEqualTo("g" + id % 5);
            assertThat(answer.getText(row, 2)).isEqualTo("text of row " + id);
        }
    }

    /// The budget refuses, or the statement ends; the heap does not run out.
    @Test
    void aWindowOfTextIsHeldToTheBudget() {
        cdb.run("CREATE TABLE big (ts TIMESTAMP, id LONG, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO big SELECT timestamp_sequence('2026-01-01', 1000000), x, '' FROM long_sequence(2500)");
        cdb.run("INSERT INTO big VALUES ('2025-12-31T00:00:00Z', 0, '" + "a".repeat(1 << 20) + "')");
        try {
            QueryMemory.scoped(new QueryMemory.Budget(16 * MIB), () -> cdb.run(
                    "SELECT max(length(v)) FROM (SELECT first_value(s) OVER (ORDER BY id) v FROM big)"));
        } catch (final CdbException e) {
            assertThat(e.isOverMemory()).isTrue();
        }
    }

    /// The threads of one query are refused together, and it counts as one.
    @Test
    void aRefusedQueryCountsOnce() {
        final QueryMemory.Budget budget = new QueryMemory.Budget(2 * MIB);
        try {
            QueryMemory.scoped(budget, () -> cdb.run("SELECT s, count() FROM w GROUP BY s"));
        } catch (final CdbException _) {
            // refused as too large
        }
        assertThat(budget.refused()).isEqualTo(1L);
    }

    /// A cursor gives its memory back when it closes: eight joins run in turn in the room of one.
    @Test
    void joinsOneAfterAnotherFitWhereOneFits() {
        final String join = "SELECT count() c FROM t a JOIN w b ON a.c0 = b.id";
        final QueryMemory.Budget budget = new QueryMemory.Budget(24 * MIB);
        cdb.run(values(10));
        QueryMemory.scoped(budget, () -> cdb.run(join));
        QueryMemory.scoped(budget, () -> cdb.run(String.join(" UNION ALL ", Collections.nCopies(8, join))));
    }
}
