package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;

import static org.assertj.core.api.Assertions.assertThat;

/// An inner hash join lets the left's scan leave out keys outside the right's lowest and highest, and still answers
/// what the serial join answers. Random values from two seeds printed per run; replay with
/// `-Dcdb.bound.seed0=<n> -Dcdb.bound.seed1=<n>`.
class JoinKeyBoundTest {

    /// 2026-11-16T12:00:00Z.
    private static final long NOW = 1_794_830_400_000_000L;
    /// 2026-11-10T00:00:00Z.
    private static final long BASE = 1_794_268_800_000_000L;
    private static final int LEFT_ROWS = 70_000;
    private static final int[] POOLS = {0, 1, 3, 11};

    @TempDir
    private static Path root;
    private static Store store;

    @BeforeAll
    static void fill() {
        final TwoSeedRandom random = TwoSeedRandom.of("cdb.bound", "JoinKeyBoundTest");
        store = Store.open(root);
        for (final String table : List.of("l", "r")) {
            Executor.execute((Plan.Change) Planner.plan(Parser.parse("CREATE TABLE " + table
                    + " (ts TIMESTAMP, k LONG, d DOUBLE, i LONG) TIMESTAMP(ts) PARTITION BY DAY"), store::def, NOW),
                    store, NOW);
        }
        try (final CdbAppender appender = store.appender()) {
            for (int i = 0; i < LEFT_ROWS; i++) {
                final CdbAppender row = appender.table("l").longColumn("i", i);
                if (!random.percent(2)) {
                    // rising with the row, so that a chunk holds a narrow range of keys
                    row.longColumn("k", i / 10 - 1_000).doubleColumn("d", i / 10 - 1_000);
                }
                row.at(BASE + i * 1_000L);
            }
            for (int i = 0; i < 200; i++) {
                final CdbAppender row = appender.table("r").longColumn("i", i);
                if (i % 40 != 0) {
                    row.longColumn("k", random.between(-60, 90)).doubleColumn("d", random.between(-60, 90));
                }
                row.at(BASE + random.nextInt(LEFT_ROWS) * 1_000L);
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

    /// Inner and left joins by LONG, timestamp and DOUBLE keys, with NULL keys on both sides, on one side, and only
    /// NULL keys on the right, over a plain, a filtered and a projected left, NULL matching nothing and NULL.
    @Test
    void answersWhatTheSerialJoinAnswers() {
        for (final String sql : List.of(
                "SELECT * FROM l JOIN r ON l.k = r.k",
                "SELECT * FROM l LEFT JOIN r ON l.k = r.k",
                "SELECT * FROM l JOIN r ON l.ts = r.ts",
                "SELECT * FROM l JOIN r ON l.d = r.d",
                "SELECT * FROM l JOIN (SELECT * FROM r WHERE k IS NOT NULL) r ON l.k = r.k",
                "SELECT * FROM l JOIN (SELECT * FROM r WHERE k IS NULL AND i < 80) r ON l.k = r.k",
                "SELECT * FROM (SELECT i, k FROM l WHERE i % 3 = 0) a JOIN r ON a.k = r.k",
                "SELECT * FROM (SELECT i, k + 5 q FROM l) a JOIN r ON a.q = r.k")) {
            final Plan plan = ParallelRows.plan(store, sql, NOW);
            final int rows = check(sql, plan);
            final int rowsWithNull = check(sql + ", NULL matching", JoinTerms.nullMatching(plan));
            if (sql.contains("k IS NULL")) {
                assertThat(rows).as(sql).isZero();
                assertThat(rowsWithNull).as(sql).isPositive();
            } else {
                assertThat(rows).as(sql).isPositive();
                // neither side has a NULL time, and one right has no NULL key
                assertThat(rowsWithNull > rows).as(sql).isNotEqualTo(sql.contains("l.ts") || sql.contains("NOT NULL"));
            }
        }
    }

    /// The rows `plan` gives serially, which it gives at every pool size too.
    private static int check(final String name, final Plan plan) {
        final ParallelRows.Answer want = ParallelRows.drain(SerialPlans.open(plan, store, NOW));
        for (final int threads : POOLS) {
            try (final QueryPool pool = QueryPool.of(threads)) {
                final Cursor got = Executor.open(plan, store, NOW, new QueryContext(null, pool));
                assertThat(ParallelRows.drain(got).differenceFrom(want, false)).as("%s pool=%d", name, threads)
                        .isNull();
            }
        }
        return want.rows();
    }

    /// The inner join reads a small part of the left's rows, the left join all of them.
    @Test
    void leavesOutTheLeftRowsOutsideTheRightKeys() {
        assertThat(leftRowsRead("SELECT * FROM l JOIN r ON l.k = r.k")).isLessThan(LEFT_ROWS / 10);
        assertThat(leftRowsRead("SELECT * FROM l LEFT JOIN r ON l.k = r.k")).isEqualTo(LEFT_ROWS);
    }

    /// The rows the left's frames give after the join ran over them.
    private static int leftRowsRead(final String sql) {
        Plan plan = ParallelRows.plan(store, sql, NOW);
        while (plan instanceof Plan.Project p) {
            plan = p.child();
        }
        final Plan.Join join = (Plan.Join) plan;
        try (final QueryPool pool = QueryPool.of(0)) {
            final FrameSource source = FrameSource.of(join.left(), store, NOW, ColumnUse.of(join),
                    new QueryContext(null, pool));
            try (final Cursor cursor =
                    JoinCursor.parallel(source, SerialPlans.open(join.right(), store, NOW), join.kind(),
                    join.on(), NOW, join.fields())) {
                assertThat(cursor.next()).isNotNull();
                int rows = 0;
                for (int f = 0; f < source.frames(); f++) {
                    try (final Cursor frame = source.open(f)) {
                        for (Page page = frame.next(); page != null; page = frame.next()) {
                            rows += page.size;
                        }
                    }
                }
                return rows;
            }
        }
    }
}
