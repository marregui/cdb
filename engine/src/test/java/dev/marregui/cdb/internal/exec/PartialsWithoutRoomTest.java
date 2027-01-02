package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;

/// GROUP BY and SAMPLE BY over a table whose every frame holds every group: with memory for the groups and one partial
/// table beside them, and not for one a thread, they answer as with memory for all, at every pool size.
class PartialsWithoutRoomTest {

    /// 2026-11-16T12:00:00Z.
    private static final long NOW = 1_794_830_400_000_000L;
    /// 2026-01-01T00:00:00Z, so that the table lies in one year.
    private static final long BASE = 1_767_225_600_000_000L;
    private static final long DAY = 86_400_000_000L;
    /// The partitions, a frame each.
    private static final int DAYS = 16;
    /// The rows of a partition, each of another group.
    private static final int GROUPS = 20_000;
    private static final int[] POOLS = {0, 1, 3, 11};
    /// The queries below take 2 and 3 MiB at every pool size. With partials the query itself held they took 5 and 6 MiB
    /// on a pool of 1 and 16 and 24 on one of 11 (2027-01-02).
    private static final long BUDGET_BYTES = 4L << 20;

    @TempDir
    private static Path root;
    private static Store store;

    @BeforeAll
    static void fill() {
        store = Store.open(root);
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(
                "CREATE TABLE t (ts TIMESTAMP, k LONG, d DOUBLE) TIMESTAMP(ts) PARTITION BY DAY"), store::def, NOW),
                store, NOW);
        try (final CdbAppender appender = store.appender()) {
            for (int day = 0; day < DAYS; day++) {
                for (int i = 0; i < GROUPS; i++) {
                    appender.table("t").longColumn("k", i).doubleColumn("d", (day + i) / 8.0).at(BASE + day * DAY + i);
                }
            }
            appender.flush();
        }
    }

    @AfterAll
    static void close() {
        if (store != null) {
            store.close();
        }
    }

    /// The partials that find no room are made one at a time, by the query's thread, and the answer has the same bits.
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT k, count(*) AS n, sum(d) AS s, avg(d) AS a FROM t GROUP BY k",
        "SELECT ts, k, count(*) AS n, sum(d) AS s, avg(d) AS a FROM t SAMPLE BY 1y"
    })
    void aPartialWithoutRoomIsMadeInItsTurn(final String sql) {
        final Plan plan = ParallelRows.plan(store, sql, NOW);
        final ParallelRows.Answer want = ParallelRows.drain(SerialPlans.open(plan, store, NOW));
        for (final int threads : POOLS) {
            try (final QueryPool pool = QueryPool.of(threads)) {
                final ParallelRows.Answer got = QueryMemory.scoped(new QueryMemory.Budget(BUDGET_BYTES),
                        () -> ParallelRows.drain(Executor.open(plan, store, NOW, new QueryContext(null, pool))));
                assertThat(got.differenceFrom(want, false)).as("%s pool=%d", sql, threads).isNull();
            }
        }
    }
}
