package dev.marregui.cdb;

import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;

/// Statements whose memory is not in their number of rows: a few rows a page of a wide table, and one long text
/// repeated in many rows. The budget refuses, or the statement ends; the heap of the test JVM does not run out.
class QueryMemoryShapesTest {

    private static final long MIB = 1L << 20;

    @TempDir
    private Path root;

    /// Two rows a day, 200 days, 100 numbers computed for each: 320 KB of values, a page of 800 KB for each day.
    @Test
    void anAnswerOfAFewRowsADay() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE y (ts TIMESTAMP, id LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO y SELECT timestamp_sequence('2026-01-01', 43200000000), x FROM long_sequence(400)");
            final StringBuilder sql = new StringBuilder("SELECT ts");
            for (int c = 0; c < 100; c++) {
                sql.append(", id + ").append(c).append(" k").append(c);
            }
            assertThat(answer(cdb, new QueryMemory.Budget(16 * MIB), sql + " FROM y").rowCount()).isEqualTo(400);
        }
    }

    /// The first row of each 1,024 is new: a page for a row.
    @Test
    void aDistinctOfAFewRowsAPage() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE k (ts TIMESTAMP, id LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO k SELECT timestamp_sequence('2026-01-01', 100000), x - 1 FROM long_sequence(800000)");
            final StringBuilder sql = new StringBuilder("SELECT DISTINCT id / 1024 k");
            for (int c = 0; c < 100; c++) {
                sql.append(", id / 1024 + ").append(c).append(" k").append(c);
            }
            held(cdb, 64 * MIB, sql + " FROM k");
        }
    }

    /// 100 rows, one of 8 MiB of text that a window repeats in each.
    @Test
    void aWindowOfFewLongTexts() {
        try (final Cdb cdb = Cdb.open(root)) {
            big(cdb);
            held(cdb, 32 * MIB, "SELECT max(length(v)) FROM (SELECT first_value(s) OVER (ORDER BY id) v FROM big)");
        }
    }

    /// The same text a join repeats.
    @Test
    void aJoinOfFewLongTexts() {
        try (final Cdb cdb = Cdb.open(root)) {
            big(cdb);
            held(cdb, 32 * MIB, "SELECT max(length(v)) FROM (SELECT a.s v, b.id FROM big a CROSS JOIN big b"
                    + " WHERE a.id = 0)");
        }
    }

    /// The same text FILL(PREV) repeats in 1,000 buckets.
    @Test
    void aFillOfALongText() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE two (ts TIMESTAMP, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO two VALUES ('2026-01-01T00:00:00Z', '" + "a".repeat(1 << 20) + "')");
            cdb.run("INSERT INTO two VALUES ('2026-01-01T00:16:40Z', 'b')");
            held(cdb, 32 * MIB, "SELECT max(length(v)) FROM (SELECT ts, first(s) v FROM two SAMPLE BY 1s FILL(PREV))");
        }
    }

    /// Ten rows of 1,100 characters while another query holds the budget: the page they are read in is not kept.
    @Test
    void aSmallQueryOverTextsRunsWhileTheBudgetIsHeld() throws InterruptedException {
        try (final Cdb cdb = Cdb.open(root)) {
            texts(cdb, 1_100, 5_000, 1);
            final QueryMemory.Budget budget = new QueryMemory.Budget(64 * MIB);
            final int[] rows = new int[1];
            QueryMemory.<Void, InterruptedException>scoped(budget, () -> {
                QueryMemory.current().add(65 * MIB);
                final Thread small = Thread.ofPlatform().name("test-small").start(() -> rows[0] = QueryMemory.scoped(
                        budget, () -> cdb.run("SELECT id, s FROM p LIMIT 10").rowCount()));
                assertThat(small.join(Duration.ofSeconds(30))).isTrue();
                return null;
            });
            assertThat(rows[0]).isEqualTo(10);
        }
    }

    /// Frames read ahead with long texts, on a budget that holds the texts of a few: every run answers every row.
    @Test
    void aProjectionOfLongTextsAnswersEachTime() {
        try (final Cdb cdb = Cdb.open(root)) {
            texts(cdb, 10_000, 13_000, 86);
            final QueryMemory.Budget budget = new QueryMemory.Budget(100 * MIB);
            for (int round = 0; round < 20; round++) {
                assertThat(answer(cdb, budget, "SELECT id, length(s) FROM p").rowCount()).isEqualTo(13_000);
            }
        }
    }

    /// Six texts of 20 KB in each of 1,000 rows, 120 MB in one page: under the budget, so it answers.
    @Test
    void severalLongTextsInARowAnswer() {
        try (final Cdb cdb = Cdb.open(root)) {
            texts(cdb, 20_000, 1_000, 1);
            final StringBuilder inner = new StringBuilder("SELECT id");
            final StringBuilder outer = new StringBuilder("SELECT max(id)");
            for (int c = 0; c < 6; c++) {
                inner.append(", s || '").append(c).append("' a").append(c);
                outer.append(", max(length(a").append(c).append("))");
            }
            assertThat(answer(cdb, new QueryMemory.Budget(256 * MIB), outer + " FROM (" + inner + " FROM p)")
                    .getLong(0, 1)).isEqualTo(20_001L);
        }
    }

    /// 1,024 texts of 40,000 characters and a number, 41 MB in one page: under the budget of 64 MiB, though the array
    /// that holds them, with its room to grow, is over it.
    @Test
    void aPageUnderTheBudgetIsRead() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE p (ts TIMESTAMP, id LONG, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
            for (int at = 0; at < 1024; at += 128) {
                cdb.run("INSERT INTO p SELECT timestamp_sequence('2026-01-01', 1000) + " + at * 1000 + ", " + at
                        + " + x, '" + "a".repeat(40_000) + "' || x FROM long_sequence(128)");
            }
            final QueryMemory.Budget budget = new QueryMemory.Budget(64 * MIB);
            assertThat(answer(cdb, budget, "SELECT id, s FROM p LIMIT 10").rowCount()).isEqualTo(10);
            assertThat(answer(cdb, budget, "SELECT count() FROM p WHERE s LIKE '%zz'").getLong(0, 0)).isZero();
        }
    }

    private static CdbResult answer(final Cdb cdb, final QueryMemory.Budget budget, final String sql) {
        final CdbResult result = QueryMemory.scoped(budget, () -> cdb.run(sql));
        assertThat(budget.usedBytes()).isZero();
        return result;
    }

    private static void big(final Cdb cdb) {
        cdb.run("CREATE TABLE big (ts TIMESTAMP, id LONG, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO big SELECT timestamp_sequence('2026-01-01', 1000000), x, '' FROM long_sequence(100)");
        cdb.run("INSERT INTO big VALUES ('2025-12-31T00:00:00Z', 0, '" + "a".repeat(8 << 20) + "')");
    }

    private static void held(final Cdb cdb, final long bytes, final String sql) {
        final QueryMemory.Budget budget = new QueryMemory.Budget(bytes);
        try {
            assertThat(QueryMemory.scoped(budget, () -> cdb.run(sql)).rowCount()).isPositive();
        } catch (final CdbException e) {
            assertThat(e.isOverMemory()).as(e.toString()).isTrue();
        }
        assertThat(budget.usedBytes()).isZero();
    }

    private static void texts(final Cdb cdb, final int length, final int rows, final int stepSeconds) {
        cdb.run("CREATE TABLE p (ts TIMESTAMP, id LONG, s VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        for (int at = 0; at < rows; at += 1000) {
            cdb.run("INSERT INTO p SELECT timestamp_sequence('2026-01-01', " + stepSeconds * 1_000_000L + ") + "
                    + (long) at * stepSeconds * 1_000_000L + ", " + at + " + x, '" + "a".repeat(length)
                    + "' FROM long_sequence(1000)");
        }
    }
}
