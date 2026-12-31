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
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `LIMIT -n` over a scan, filtered or projected, is read from the end, a large share of the scan aside, and answers
/// what the forward plan answers: the same rows in the same order, ties of the timestamp included, at pools of 1, 2 and
/// 11 threads. Seeds in the output; replay with `-Dcdb.tail.seed0=<seed0> -Dcdb.tail.seed1=<seed1>`.
class TailLimitTest {

    private static final long DAY_MICROS = 86_400_000_000L;
    private static final String FROM_THE_END =
            ", read from the end";
    // the rows of the newest day of t: its partition's edge lies among the limits, and within the share of t's rows
    // that is read from the end
    private static final int LAST_DAY_ROWS = 2_000;
    private static final int LONG_TEXT_ROWS = 700;
    private static final long START_MICROS = 1_793_491_200_000_000L;
    private static final long NOW_MICROS = START_MICROS + 10 * DAY_MICROS;
    private static final int PLAIN_ROWS = 5_000;
    private static final int[] POOL_SIZES = {1, 2, 11};
    private static final long WAIT_MILLIS = 1_000L;

    @TempDir
    static Path root;

    private static List<QueryPool> pools;
    private static TwoSeedRandom random;
    private static int rows;
    private static Store store;

    /// Up to a page, or up to the share of the scan's rows, a limit is read from the end; one row more, and it is read
    /// forward. The share is of the rows before the filter, so a filter does not move it.
    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM t", "SELECT * FROM t WHERE n > 0", "SELECT s, n + 1 FROM t"})
    void aLargeShareOfTheScanIsReadForward(final String sql) {
        final long share = rows / Executor.TAIL_SHARE;
        assertThat(share).isGreaterThan(LAST_DAY_ROWS);
        final Plan child = ParallelRows.plan(store, sql, NOW_MICROS);
        for (final long n : new long[] {1, LAST_DAY_ROWS + 1, share, share + 1, rows, Long.MAX_VALUE}) {
            assertCursor(new Plan.Limit(child, -n, 0), n <= share);
            check(new Plan.Limit(child, -n, 0), sql, true);
        }
        assertCursor(new Plan.Limit(child, Long.MIN_VALUE, 0), false);
        final Plan small = ParallelRows.plan(store, "SELECT * FROM plain", NOW_MICROS);
        assertCursor(new Plan.Limit(small, -Page.CAPACITY, 0), true);
        assertCursor(new Plan.Limit(small, -Page.CAPACITY - 1, 0), false);
    }

    /// A limit of at most a page over rows that nothing drops is read by the query's thread, from either end; a filter,
    /// a longer limit or an expression that can fail leaves it to the workers.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "SELECT * FROM t LIMIT 1 | true",
        "SELECT * FROM t LIMIT 1000, 1024 | true",
        "SELECT ts, n + 1 FROM t LIMIT -1024 | true",
        "SELECT * FROM t ORDER BY ts DESC LIMIT 3 | true",
        "SELECT * FROM t LIMIT 1025 | false",
        "SELECT * FROM t LIMIT -1025 | false",
        "SELECT * FROM t WHERE n > 0 LIMIT 1 | false",
        "SELECT * FROM t WHERE sym = 's1' LIMIT -1 | false",
        "SELECT ts < s FROM late LIMIT 1 | false"})
    void aPageOfRowsIsReadByTheQuerysThread(final String sql, final boolean serial) {
        final Plan plan = ParallelRows.plan(store, sql, NOW_MICROS);
        final String explained = Executor.explain(plan, store, NOW_MICROS);
        assertThat(explained.contains("serial, as a page holds its rows")).isEqualTo(serial);
        assertThat(explained.contains("on the pool")).isNotEqualTo(serial);
        if (!sql.contains("late")) {
            check(plan, sql, sql.contains("LIMIT -"));
        }
    }

    /// A filter or a projection that can fail sees every row, so the error of a row far from the end still comes.
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT ts FROM late WHERE ts < s LIMIT -5",
        "SELECT ts < s FROM late LIMIT -5"})
    void anErrorBeforeTheLastRowsStillComes(final String sql) {
        final Plan plan = ParallelRows.plan(store, sql, NOW_MICROS);
        assertThat(Executor.explain(plan, store, NOW_MICROS)).doesNotContain(FROM_THE_END);
        for (final QueryPool pool : pools) {
            assertThatThrownBy(() -> ParallelRows.drain(
                    Executor.open(plan, store, NOW_MICROS, new QueryContext(null, pool))))
                    .as("pool of %d: %s", pool.threads(), sql)
                    .isInstanceOf(CdbException.class)
                    .hasMessageContaining("no time");
        }
    }

    /// Limits around a page, a partition's edge and the table's size, and one that has no positive, over every shape
    /// that is read from the end.
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM t",
        "SELECT * FROM t WHERE n > 0",
        "SELECT * FROM t WHERE sym = 's2' AND d > 0",
        "SELECT * FROM t WHERE n IS NULL",
        "SELECT * FROM t WHERE n > 1000",
        "SELECT s, n + 1, ts, n FROM t",
        "SELECT ts, ts again, d * 2 twice FROM t WHERE flag",
        "SELECT * FROM plain",
        "SELECT s, n FROM plain WHERE n > 0",
        "SELECT * FROM wide",
        "SELECT s FROM wide WHERE n > -150"})
    void answersWhatTheForwardPlanAnswers(final String sql) {
        final Plan child = ParallelRows.plan(store, sql, NOW_MICROS);
        for (final long n : new long[] {1, 1_023, 1_024, 1_025, LAST_DAY_ROWS - 1, LAST_DAY_ROWS, LAST_DAY_ROWS + 1,
            PLAIN_ROWS, rows - 1, rows, rows + 1, Long.MAX_VALUE}) {
            check(new Plan.Limit(child, -n, 0), sql, true);
        }
        check(new Plan.Limit(child, Long.MIN_VALUE, 0), sql, true);
    }

    /// Closes the pools and the store.
    @AfterAll
    static void close() {
        for (final QueryPool pool : pools) {
            pool.close();
        }
        store.close();
    }

    /// The other bounds, a scan that is newest first already and an input that is no scan are read as they are.
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM t LIMIT -0",
        "SELECT * FROM t LIMIT 5",
        "SELECT * FROM t LIMIT -1030, -5",
        "SELECT * FROM t LIMIT 5, -5",
        "SELECT * FROM t ORDER BY ts DESC LIMIT -5",
        "SELECT * FROM (SELECT * FROM t LIMIT 5000) LIMIT -5",
        "SELECT sym, count() c FROM t GROUP BY sym LIMIT -2"})
    void otherLimitsAreReadForward(final String sql) {
        check(ParallelRows.plan(store, sql, NOW_MICROS), sql, false);
    }

    /// The statement as it is written, and random limits over the large table.
    @Test
    void randomLimitsAnswerWhatTheForwardPlanAnswers() {
        check(ParallelRows.plan(store, "SELECT * FROM t LIMIT -5", NOW_MICROS), "LIMIT -5", true);
        for (int i = 0; i < 20; i++) {
            final String filter = random.nextBoolean() ? " WHERE n > " + random.between(-200, 200) : "";
            final String sql = "SELECT * FROM t" + filter + " LIMIT -" + random.between(1, rows + 10);
            check(ParallelRows.plan(store, sql, NOW_MICROS), sql, true);
        }
    }

    /// The share is named only for a limit that it can turn: up to a page is always read from the end.
    @Test
    void theShareIsExplainedOnlyPastAPage() {
        for (final int n : new int[] {Page.CAPACITY, Page.CAPACITY + 1}) {
            final Plan plan = ParallelRows.plan(store, "SELECT * FROM plain WHERE n > 0 LIMIT -" + n, NOW_MICROS);
            assertThat(Executor.explain(plan, store, NOW_MICROS)).contains(n == Page.CAPACITY
                    ? ", read from the end\n" : ", read from the end unless over 1/32 of the scan\n");
        }
    }

    /// Writes `t`, over more than one frame in three days; `plain`, without a designated timestamp; `wide`, of long
    /// texts; and `late`, whose oldest row alone holds a text that is no timestamp.
    @BeforeAll
    static void writeTables() {
        random = TwoSeedRandom.of("cdb.tail", "TailLimitTest");
        pools = new ArrayList<>();
        for (final int size : POOL_SIZES) {
            pools.add(QueryPool.of(size));
        }
        store = Store.open(root);
        rows = random.between(Frames.FRAME_ROWS + LAST_DAY_ROWS + 1, 2 * Frames.FRAME_ROWS);
        final int older = rows - LAST_DAY_ROWS;
        create("t", 0);
        try (final TableWriter writer = store.writer("t", WAIT_MILLIS)) {
            for (int r = 0; r < rows; r++) {
                // three rows to a timestamp
                final long micros = r < older ? (long) ((double) (r / 3) / older * 3 * 2 * DAY_MICROS)
                        : 2 * DAY_MICROS + (r - older) / 3;
                row(writer, START_MICROS + micros, r, 8);
            }
            writer.commit();
        }
        create("plain", -1);
        try (final TableWriter writer = store.writer("plain", WAIT_MILLIS)) {
            for (int r = 0; r < PLAIN_ROWS; r++) {
                row(writer, Long.MIN_VALUE, r, 8);
            }
            writer.commit();
        }
        create("wide", 0);
        try (final TableWriter writer = store.writer("wide", WAIT_MILLIS)) {
            for (int r = 0; r < LONG_TEXT_ROWS; r++) {
                row(writer, START_MICROS + r / 2 * (DAY_MICROS / 200), r, 9_000);
            }
            writer.commit();
        }
        create("late", 0);
        try (final TableWriter writer = store.writer("late", WAIT_MILLIS)) {
            for (int r = 0; r < 3_000; r++) {
                writer.newRow(START_MICROS + r);
                writer.putText(3, r == 0 ? "no time" : "2026-11-15T10:00:00.000000Z");
                writer.endRow();
            }
            writer.commit();
        }
    }

    private static void assertCursor(final Plan plan, final boolean fromTheEnd) {
        try (final Cursor cursor = Executor.open(plan, store, NOW_MICROS, new QueryContext(null, pools.getFirst()))) {
            assertThat(cursor).as("%s", plan).isInstanceOf(fromTheEnd ? ReversedCursor.class : LimitCursor.class);
        }
    }

    private static void check(final Plan plan, final String what, final boolean fromTheEnd) {
        assertThat(Executor.explain(plan, store, NOW_MICROS).contains(FROM_THE_END)).as("read from the end: %s", what)
                .isEqualTo(fromTheEnd);
        final ParallelRows.Answer forward = ParallelRows.drain(SerialPlans.open(plan, store, NOW_MICROS));
        for (final QueryPool pool : pools) {
            final ParallelRows.Answer answer = ParallelRows.drain(
                    Executor.open(plan, store, NOW_MICROS, new QueryContext(null, pool)));
            assertThat(answer.differenceFrom(forward, false))
                    .as("pool of %d: %s, %s", pool.threads(), what, plan instanceof final Plan.Limit l ? l.lo() : "")
                    .isNull();
        }
    }

    private static void create(final String table, final int timestampIndex) {
        store.create(new TableDef(table, List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("sym", CdbType.SYMBOL),
                new ColumnDef("n", CdbType.LONG),
                new ColumnDef("s", CdbType.VARCHAR),
                new ColumnDef("d", CdbType.DOUBLE),
                new ColumnDef("flag", CdbType.BOOLEAN)), timestampIndex,
                timestampIndex < 0 ? PartitionBy.NONE : PartitionBy.DAY, List.of(), 0L), false);
    }

    // each text names its row, so a tie put in another order shows; one value in ten is NULL
    private static void row(final TableWriter writer, final long columnUnitTimestamp, final int r, final int length) {
        writer.newRow(columnUnitTimestamp);
        if (!random.percent(10)) {
            writer.putText(1, "s" + random.nextInt(5));
        }
        if (!random.percent(10)) {
            writer.putLong(2, random.between(-200, 200));
        }
        if (!random.percent(10)) {
            final String name = "v" + r;
            writer.putText(3, name + "x".repeat(Math.max(0, length - name.length())));
        }
        if (!random.percent(10)) {
            writer.putDouble(4, random.between(-400, 400) / 8.0);
        }
        writer.putBoolean(5, random.nextBoolean());
        writer.endRow();
    }
}
