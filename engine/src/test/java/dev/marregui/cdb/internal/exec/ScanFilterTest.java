package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Page;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A filter that its scan decides keeps the rows that a filter over the whole scan keeps ([SerialPlans]), in the same
/// order. The table has three days of rows: the first is compressed, the first two lack the columns `late` and
/// `lates`, `many` has more values than a page has rows, and each column but the timestamp has NULLs.
class ScanFilterTest {

    private static final int DAY_ROWS = 6_000;
    private static final int MANY = 2 * Page.CAPACITY + 7;
    private static final long NOW_MICROS = 1_794_830_400_000_000L;

    @TempDir
    static Path root;

    private static List<QueryPool> pools;
    private static Store store;

    /// A row that another term drops still fails the statement when a term cannot read it.
    @Test
    void aTermThatFailsStillSeesEveryRow() {
        final Plan plan = ParallelRows.plan(store, "SELECT n FROM t WHERE sym IN ('absent', 'none') AND ts < s",
                NOW_MICROS);
        assertThatThrownBy(() -> ParallelRows.drain(
                Executor.open(plan, store, NOW_MICROS, new QueryContext(null, pools.getFirst()))))
                .isInstanceOf(CdbException.class);
    }

    /// Closes the pools and the store.
    @AfterAll
    static void close() {
        pools.forEach(QueryPool::close);
        store.close();
    }

    /// Conditions of every kind the scan decides, alone and together, and some it leaves to the filter above it.
    @ParameterizedTest
    @ValueSource(strings = {
            // one symbol column
            "sym IN ('s1', 's3', 'absent')",
            "sym NOT IN ('s1', 's3')",
            "sym = 's1' OR sym = 's4'",
            "sym LIKE 's_' AND sym != 's2'",
            "sym NOT LIKE '%2'",
            "sym < 's3'",
            "sym IS NULL",
            "sym IS NOT NULL AND sym >= 's2'",
            "sym IS NULL OR sym = 's0'",
            "length(sym) = 2",
            "many IN ('m1', 'm2000')",
            "many LIKE '%7' OR many IS NULL",
            "lates LIKE 'l%'",
            "lates IS NULL",
            "lates IS NULL OR lates = 'l1'",
            // several columns
            "sym IN ('s1', 's2') AND many LIKE 'm1%'",
            "sym = many OR sym = 's1'",
            "sym = lates OR n = 3",
            "sym IN ('s1', 's2') AND n > 50",
            "sym NOT IN ('s1', 's2') AND (n > 90 OR d < -10)",
            // numbers and booleans
            "n > 95 OR n < 3",
            "n > 95 OR d < -11 OR flag",
            "n + 1 = 5",
            "n IS NULL",
            "d BETWEEN 2 AND -2",
            "flag IS NULL OR n = 4",
            "late > 90 OR late IS NULL AND n = 1",
            // a column the answer does not hold, and texts, which stay above
            "s LIKE '%9' AND sym IN ('s1', 's2')",
            "s = 'v9' OR n = 7",
            "s IS NULL AND n < 50 AND sym != 's1'",
            // a product out of range for most rows, of which the term before it leaves none
            "s = 'none' AND n * 1000000000000000000 > 0",
            "sym = 'none' AND length(sym) * n * 1000000000000000000 > 0",
            // all rows, and none
            "sym IS NULL OR sym IS NOT NULL",
            "n IS NULL OR n > -1",
            "sym IN ('absent') OR sym = 'none'"
    })
    void keepsTheRowsOfAFilterOverTheWholeScan(final String condition) {
        for (final String query : List.of(
                "SELECT * FROM t WHERE %s",
                "SELECT ts, d, late FROM t WHERE %s",
                "SELECT many, count() c, sum(n) total FROM t WHERE %s GROUP BY many",
                "SELECT * FROM t WHERE %s ORDER BY ts DESC LIMIT 1500",
                "SELECT * FROM t WHERE %s LIMIT -40")) {
            final String sql = query.formatted('(' + condition + ')');
            final Plan plan = ParallelRows.plan(store, sql, NOW_MICROS);
            final ParallelRows.Answer expected = ParallelRows.drain(SerialPlans.open(plan, store, NOW_MICROS));
            for (final QueryPool pool : pools) {
                final ParallelRows.Answer answer = ParallelRows.drain(
                        Executor.open(plan, store, NOW_MICROS, new QueryContext(null, pool)));
                assertThat(answer.differenceFrom(expected, false)).as("pool of %d: %s", pool.threads(), sql).isNull();
            }
        }
    }

    /// What the scan takes of a filter: all of it, a part, or nothing, when no term is its own or one can fail.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "sym IN ('s1', 's2') | ALL",
            "n > 95 OR n < 3 | ALL",
            "sym LIKE 's%' AND n + 1 = 5 AND flag | ALL",
            "s LIKE '%9' AND sym IN ('s1', 's2') | PART",
            "s LIKE '%9' | NONE",
            "s LIKE '%9' AND n * 2 > 0 | NONE",
            "n * 2 > 0 AND s LIKE '%9' | PART",
            "s = 'v9' OR n = 7 | NONE",
            "sym IN ('s1', 's2') AND ts < s | NONE"
    })
    void takesTheTermsItsColumnsDecide(final String condition, final Share share) {
        final Plan plan = ParallelRows.plan(store, "SELECT * FROM t WHERE " + condition, NOW_MICROS);
        final Plan.Filter filter = filter(plan);
        final ScanFilter split = ScanFilter.of(filter.predicate(), (Plan.Scan) filter.child(), NOW_MICROS);
        assertThat(split == null ? Share.NONE : split.above() == null ? Share.ALL : Share.PART).isEqualTo(share);
    }

    /// Writes the table; every test only reads it.
    @BeforeAll
    static void writeTable() {
        store = Store.open(root);
        pools = List.of(QueryPool.of(0), QueryPool.of(3));
        run("CREATE TABLE t (ts TIMESTAMP, sym SYMBOL, many SYMBOL, n LONG, d DOUBLE, flag BOOLEAN, s VARCHAR)"
                + " TIMESTAMP(ts) PARTITION BY DAY");
        insert(0, false);
        insert(1, false);
        run("ALTER TABLE t COMPRESS PARTITION LIST '2026-11-16'");
        run("ALTER TABLE t ADD COLUMN late LONG");
        run("ALTER TABLE t ADD COLUMN lates SYMBOL");
        insert(2, true);
        final Plan formats = ParallelRows.plan(store, "SELECT format FROM table_partitions('t') ORDER BY name",
                NOW_MICROS);
        assertThat(ParallelRows.drain(Executor.open(formats, store, NOW_MICROS)).texts()[0])
                .containsExactly("compressed", "native", "native");
    }

    private static Plan.Filter filter(final Plan plan) {
        return switch (plan) {
            case Plan.Filter filter -> filter;
            case Plan.Project project -> filter(project.child());
            default -> throw new AssertionError("no filter under " + plan);
        };
    }

    // the rows of a day: runs of one symbol and rows of mixed ones, so that chunks are kept whole, in part and not
    private static void insert(final int day, final boolean late) {
        final List<String> rows = new ArrayList<>(DAY_ROWS);
        for (int i = 0; i < DAY_ROWS; i++) {
            final int symbol = i < DAY_ROWS / 2 ? i / 1_100 : i * 31 % 6;
            final long micros = NOW_MICROS + (day * 86_400L - 43_200L) * 1_000_000L + i / 3 * 1_000L;
            rows.add("(" + micros + ", " + (symbol == 5 ? "NULL" : "'s" + symbol + '\'')
                    + ", " + (i % 11 == 0 ? "NULL" : "'m" + i * 7 % MANY + '\'')
                    + ", " + (i % 13 == 0 ? "NULL" : String.valueOf(i * 17 % 100))
                    + ", " + (i % 9 == 0 ? "NULL" : String.valueOf(i * 23 % 97 / 4.0 - 12))
                    + ", " + (i % 7 == 0 ? "NULL" : String.valueOf(i % 5 == 0))
                    + ", " + (i % 8 == 0 ? "NULL" : "'v" + i % 40 + '\'')
                    + (late ? ", " + (i % 10 == 0 ? "NULL" : String.valueOf(i % 100)) + ", "
                            + (i % 6 == 0 ? "NULL" : "'l" + i % 4 + '\'') : "") + ')');
        }
        run("INSERT INTO t VALUES " + String.join(", ", rows));
    }

    private static void run(final String sql) {
        Executor.execute((Plan.Change) ParallelRows.plan(store, sql, NOW_MICROS), store, NOW_MICROS);
    }

    /// How much of a filter the scan takes.
    private enum Share {
        ALL, PART, NONE
    }
}
