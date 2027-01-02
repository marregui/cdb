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
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;

import static org.assertj.core.api.Assertions.assertThat;

/// A join on one `=` or `not_distinct_from` between an expression of each side finds its pairs by hash, and answers
/// what testing every pair answers: the same rows in the same order, a NULL key matching nothing or NULL as the
/// operator says, and `-0.0` matching `0.0`. Random values from two seeds printed per run; replay with
/// `-Dcdb.joinkey.seed0=<n> -Dcdb.joinkey.seed1=<n>`.
class JoinComputedKeyTest {

    /// 2026-11-16T12:00:00Z.
    private static final long NOW = 1_794_830_400_000_000L;
    /// 2026-11-10T00:00:00Z.
    private static final long BASE = 1_794_268_800_000_000L;
    private static final long MINUTE = 60_000_000L;
    /// Two frames of the left, the second short.
    private static final int LEFT_ROWS = 66_000;
    /// Two pages of the right, the second short.
    private static final int RIGHT_ROWS = 1_100;
    private static final int[] POOLS = {0, 3};
    /// One left row in this many is joined: a loop over every pair is slow.
    private static final int SAMPLE = 11;
    /// True for no row, and more than one `=`: a condition with it beside is tested on every pair.
    private static final String NEVER = " OR l.i < 0";

    @TempDir
    private static Path root;
    private static Store store;

    @BeforeAll
    static void fill() {
        final TwoSeedRandom random = TwoSeedRandom.of("cdb.joinkey", "JoinComputedKeyTest");
        store = Store.open(root);
        for (final String table : List.of("l", "r", "e")) {
            Executor.execute((Plan.Change) Planner.plan(Parser.parse("CREATE TABLE " + table
                    + " (ts TIMESTAMP, i LONG, k LONG, d DOUBLE, s SYMBOL, x VARCHAR) TIMESTAMP(ts) PARTITION BY DAY"),
                    store::def, NOW), store, NOW);
        }
        try (final CdbAppender appender = store.appender()) {
            for (final String table : List.of("l", "r")) {
                final int rows = "l".equals(table) ? LEFT_ROWS : RIGHT_ROWS;
                for (int i = 0; i < rows; i++) {
                    final CdbAppender row = appender.table(table).longColumn("i", i);
                    if (!random.percent(3)) {
                        row.longColumn("k", random.between(-900, 900));
                    }
                    if (i == 0) {
                        // the one value of the right that 700 times over still rounds to one of the left: 3 seeds in
                        // 100 draw no other
                        row.doubleColumn("d", 0.0);
                    } else if (!random.percent(3)) {
                        // a third of the values round to 0.0 or -0.0
                        row.doubleColumn("d", random.between(-150, 150) / 100.0);
                    }
                    if (!random.percent(3)) {
                        row.stringColumn("s", "S" + random.nextInt(700)).stringColumn("x", "s" + random.nextInt(700));
                    }
                    row.at(BASE + i * MINUTE / 60);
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

    /// Keys computed on the left, on the right and on both, of every type a key can have, either way round, inner and
    /// left, over a table and over the output of another join, NULL matching nothing and NULL, serially and on a pool.
    @Test
    void answersWhatTestingEveryPairAnswers() {
        for (final String on : List.of(
                "l.k + 7 = r.k",
                "r.k * 3 = l.k",
                "l.k - 1 = r.k + 1",
                "round(l.d, 0) = round(r.d * 700, 0)",
                "dateadd('m', 5, l.ts) = r.ts",
                "lower(l.s) = r.x",
                "l.s = upper(r.x)")) {
            check("l", on, "JOIN", 1);
            check("l", on, "LEFT JOIN", LEFT_ROWS / SAMPLE);
        }
        check("(SELECT a.ts ts, a.i i, a.k k, c.i ci FROM l a JOIN r c ON a.i = c.i)", "l.k + 7 = r.k", "JOIN", 1);
    }

    /// An empty right gives no row for an inner join and every left row, padded, for a left join.
    @Test
    void anEmptyRight() {
        assertThat(rows("SELECT l.i, e.i FROM l JOIN e ON l.k + 1 = e.k")).isZero();
        assertThat(rows("SELECT l.i, e.i FROM l LEFT JOIN e ON l.k = e.k + 1")).isEqualTo(LEFT_ROWS);
    }

    private static int rows(final String sql) {
        final Plan plan = ParallelRows.plan(store, sql, NOW);
        assertThat(JoinCursor.byHash(join(plan))).as(sql).isTrue();
        return ParallelRows.drain(SerialPlans.open(plan, store, NOW)).rows();
    }

    private static void check(final String left, final String on, final String kind, final int atLeast) {
        final String where = " WHERE l.i % " + SAMPLE + " = 0";
        final String select = "SELECT l.i, r.i, r.x FROM " + left + " l " + kind + " r ON ";
        final Plan loop = ParallelRows.plan(store, select + "(" + on + ")" + NEVER + where, NOW);
        final String sql = select + on + where;
        final Plan plan = ParallelRows.plan(store, sql, NOW);
        final int rows = checkPlan(sql, plan, loop);
        assertThat(rows).as(sql).isGreaterThanOrEqualTo(atLeast);
        final int rowsWithNull = checkPlan(sql + ", NULL matching", JoinTerms.nullMatching(plan),
                JoinTerms.nullMatching(loop));
        if (on.contains(".ts")) {
            assertThat(rowsWithNull).as(sql).isEqualTo(rows);
        } else if ("l".equals(left)) {
            assertThat(rowsWithNull).as(sql).isGreaterThan(rows);
        } else {
            // the few rows of the other join may have no NULL key
            assertThat(rowsWithNull).as(sql).isGreaterThanOrEqualTo(rows);
        }
    }

    /// The rows of `plan`, a join by hash, which are those of `loop`, a join over every pair.
    private static int checkPlan(final String sql, final Plan plan, final Plan loop) {
        final Plan pairs = JoinTerms.spelledOut(loop);
        assertThat(JoinCursor.byHash(join(pairs))).as(sql).isFalse();
        assertThat(JoinCursor.byHash(join(plan))).as(sql).isTrue();
        final ParallelRows.Answer want = ParallelRows.drain(Executor.open(pairs, store, NOW));
        assertThat(ParallelRows.drain(SerialPlans.open(plan, store, NOW)).differenceFrom(want, false)).as(sql).isNull();
        for (final int threads : POOLS) {
            try (final QueryPool pool = QueryPool.of(threads)) {
                final Cursor got = Executor.open(plan, store, NOW, new QueryContext(null, pool));
                assertThat(ParallelRows.drain(got).differenceFrom(want, false)).as("%s pool=%d", sql, threads)
                        .isNull();
            }
        }
        return want.rows();
    }

    /// The topmost join of `plan`.
    private static Plan.Join join(final Plan plan) {
        return switch (plan) {
            case Plan.Join j -> j;
            case Plan.Project p -> join(p.child());
            case Plan.Filter f -> join(f.child());
            default -> throw new AssertionError("no join [plan=" + plan + ']');
        };
    }
}
