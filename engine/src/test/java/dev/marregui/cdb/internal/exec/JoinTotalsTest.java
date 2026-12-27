package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A total above a join is taken per frame of the join's left side: the groups, their order and every
/// value are the serial operators', at every pool size. The doubles are eighths, whose sums are exact in any order. The
/// left table's partitions cut into five frames. Random values from two seeds printed per run; replay with
/// `-Dcdb.jointotals.seed0=<n> -Dcdb.jointotals.seed1=<n>`.
class JoinTotalsTest {

    /// 2026-11-16T12:00:00Z.
    private static final long NOW = 1_794_830_400_000_000L;
    /// 2026-11-10T00:00:00Z, the first day partition of both tables.
    private static final long BASE = 1_794_268_800_000_000L;
    private static final long DAY = 86_400_000_000L;
    private static final long SECOND = 1_000_000L;
    private static final int[] DAY_ROWS = {66_000, 5, 65_540};
    private static final int RIGHT_ROWS = 2_000;
    /// The partitions of the table `days`, one frame each of 200 rows, which between them hold every key.
    private static final int DAYS = 12;
    private static final int[] POOLS = {0, 1, 3, 11};
    /// Holds what the query itself needs, and not a right side of 60,000 rows beside it.
    private static final long SMALL_BYTES = 4L << 20;
    /// The query below takes 15 MiB with one partial at a time, and took 25 to 75 MiB with one for each of 1 to 11
    /// threads (2026-12-27).
    private static final long GROUPS_BYTES = 20L << 20;
    private static final String GROUPS = "SELECT b.i, count(*) AS n, sum(a.d) AS sum_d, max(b.v) AS v, avg(a.k)"
            + " AS avg_k FROM days a JOIN (SELECT i, k, v FROM l LIMIT 60000) b ON a.k = b.k GROUP BY b.i";
    private static final String TOTALS = "count(*) AS n, count(b.i) AS m, sum(a.k) AS ks, min(a.v) AS v, max(b.d) AS d,"
            + " first(a.i) AS f, last(b.i) AS l, sum(a.d) AS sum_d, avg(b.d) AS avg_d";

    @TempDir
    private static Path root;
    private static Store store;

    @BeforeAll
    static void fill() {
        final TwoSeedRandom random = TwoSeedRandom.of("cdb.jointotals", "JoinTotalsTest");
        store = Store.open(root);
        for (final String table : new String[] {"l", "r", "e", "days"}) {
            ddl("CREATE TABLE " + table + " (ts TIMESTAMP, s SYMBOL, k LONG, v VARCHAR, d DOUBLE, i LONG) "
                    + "TIMESTAMP(ts) PARTITION BY DAY");
        }
        try (final CdbAppender appender = store.appender()) {
            long i = 0;
            for (int day = 0; day < DAY_ROWS.length; day++) {
                for (int j = 0; j < DAY_ROWS[day]; j++) {
                    row(appender.table("l"), random, i++, 40).at(BASE + day * DAY + j / 2 * SECOND);
                }
            }
            long at = BASE - 1_000 * SECOND;
            for (int j = 0; j < RIGHT_ROWS; j++) {
                at += random.nextInt(4) * 100 * SECOND;
                row(appender.table("r"), random, j, 50).at(at);
            }
            for (int j = 0; j < DAYS * 200; j++) {
                row(appender.table("days"), random, j, 40).at(BASE + j / 200 * DAY + j % 200 * SECOND);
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

    /// GROUP BY with a key of the left, of the right, of both and computed, and without a key, over each kind of join.
    @Test
    void matchesTheSerialTotals() {
        for (final String join : new String[] {"ASOF JOIN r b ON (s)", "ASOF JOIN r b", "JOIN r b ON a.i = b.i",
                "LEFT JOIN r b ON a.i = b.i", "JOIN (SELECT * FROM r LIMIT 90) b ON a.k = b.k",
                "LEFT JOIN (SELECT * FROM r LIMIT 90) b ON a.v = b.v", "CROSS JOIN (SELECT * FROM r LIMIT 3) b",
                "JOIN (SELECT * FROM r LIMIT 3) b ON a.k < b.k"}) {
            check("SELECT " + TOTALS + " FROM l a " + join);
            for (final String key : new String[] {"a.s", "b.s", "a.s, b.k", "round(a.d * 2, 0)"}) {
                check("SELECT " + key + ", " + TOTALS + " FROM l a " + join + " GROUP BY " + key);
            }
        }
    }

    /// A filter and a projection between the join and the total, that read both sides.
    @Test
    void matchesTheSerialTotalsUnderFiltersAndProjections() {
        for (final String join : new String[] {"ASOF JOIN r b ON (s)", "LEFT JOIN r b ON a.i = b.i"}) {
            final String joined = "(SELECT a.s AS s, a.k + coalesce(b.k, 0) AS k, b.v AS v FROM l a " + join
                    + " WHERE a.k > 3 OR b.i IS NULL) q";
            check("SELECT s, count(*) AS n, sum(k) AS k, max(v) AS v FROM " + joined + " GROUP BY s");
            check("SELECT count(*) AS n, sum(k) AS k FROM " + joined + " WHERE v IS NOT NULL");
        }
    }

    /// A total and rows over a join whose left side is a join: the wind farm's "energy lost" has this shape.
    @Test
    void matchesTheSerialJoinOverAJoin() {
        final String run = "(SELECT a.k AS k, a.d AS d, b.s AS s FROM l a ASOF JOIN r b ON (s)) q";
        final String curve = "(SELECT k, count(*) AS n FROM (SELECT a.k AS k FROM l a ASOF JOIN r b ON (s)) p"
                + " GROUP BY k)";
        for (final String kind : new String[] {"JOIN", "LEFT JOIN"}) {
            final String joined = run + " " + kind + " " + curve + " c ON q.k = c.k";
            check("SELECT count(*) AS n, sum(c.n) AS m, sum(q.d) AS sum_d FROM " + joined);
            check("SELECT q.k, q.s, c.n FROM " + joined + " WHERE q.d > 2");
        }
    }

    /// No row in the right side, in the left side, or past the filter: a total without keys still answers one row.
    @Test
    void matchesTheSerialTotalsOfNothing() {
        for (final String from : new String[] {"l a ASOF JOIN e b ON (s)", "l a JOIN e b ON a.k = b.k",
                "l a LEFT JOIN e b ON a.k = b.k", "e a ASOF JOIN r b ON (s)", "e a JOIN r b ON a.k = b.k",
                "e a LEFT JOIN r b ON a.k = b.k", "l a CROSS JOIN e b"}) {
            check("SELECT " + TOTALS + " FROM " + from);
            check("SELECT a.s, " + TOTALS + " FROM " + from + " GROUP BY a.s");
        }
    }

    /// An ASOF join that ends as the serial merge, its right side too large or without room, still gives its total, and
    /// so does a join above it.
    @Test
    void matchesTheSerialTotalsOverTheMerge() {
        final String large = "l a ASOF JOIN l b ON (s)";
        check("SELECT a.s, " + TOTALS + " FROM " + large + " GROUP BY a.s");
        for (final String kind : new String[] {"JOIN", "LEFT JOIN"}) {
            check("SELECT count(*) AS n, sum(c.i) AS m FROM (SELECT a.i AS i, b.k AS k FROM " + large + ") q " + kind
                    + " r c ON q.i = c.i");
        }
        QueryMemory.scoped(new QueryMemory.Budget(SMALL_BYTES), () -> {
            check("SELECT count(*) AS n, sum(b.i) AS m FROM l a"
                    + " ASOF JOIN (SELECT ts, s, i FROM l LIMIT 60000) b ON (s)");
            return true;
        });
    }

    /// Every frame of the left reaches every group of the right: with room for two tables and not for one a thread, the
    /// total is still given, and it is the same.
    @Test
    void holdsNoTableForEachThread() {
        QueryMemory.scoped(new QueryMemory.Budget(GROUPS_BYTES), () -> {
            check(GROUPS);
            return true;
        });
    }

    /// What a query may read ahead of a slow reader does not hold its partial tables, which no reader waits for.
    @Test
    void theReadAheadLimitHoldsPagesAndNoPartialTable() {
        QueryMemory.scoped(new QueryMemory.Budget(GROUPS_BYTES), () -> {
            QueryMemory.current().limitAhead(1_000L);
            final AheadPages ahead = new AheadPages();
            assertThat(ahead.add(2_000L)).isFalse();
            assertThat(ahead.addPartial(2_000L)).isTrue();
            assertThat(ahead.add(1L)).isFalse();
            assertThat(ahead.addPartial(GROUPS_BYTES)).isFalse();
            ahead.release();
            assertThat(ahead.add(1_000L)).isTrue();
            ahead.release();
            return true;
        });
    }

    /// A total that fails gives back all it held, the partial the query's thread was making included.
    @Test
    void aFailedTotalHoldsNothing() {
        // the last 50 of a frame's 200 rows fail, once the ones before have given it groups
        final Plan plan = ParallelRows.plan(store,
                GROUPS.replace("avg(a.k)", "max(substring(b.v, 1, 150 - a.i % 200))"), NOW);
        for (final int threads : POOLS) {
            try (final QueryPool pool = QueryPool.of(threads)) {
                QueryMemory.scoped(new QueryMemory.Budget(GROUPS_BYTES), () -> {
                    // as if other queries had taken all that is read ahead: every partial is the query's own
                    assertThat(QueryMemory.current().addAhead(GROUPS_BYTES / 4)).isTrue();
                    assertThatThrownBy(() -> ParallelRows.drain(
                            Executor.open(plan, store, NOW, new QueryContext(null, pool))))
                            .isInstanceOf(CdbException.class);
                    assertThat(QueryMemory.current().heldBytes()).as("pool=%d", threads).isZero();
                    return true;
                });
            }
        }
    }

    /// A failure in a frame of the join is the query's failure.
    @Test
    void aFailingFrameFailsTheTotal() {
        final Plan plan = ParallelRows.plan(store,
                "SELECT max(substring(a.v, 1, a.k - 20)) AS n FROM l a ASOF JOIN r b ON (s)", NOW);
        assertThatThrownBy(() -> ParallelRows.drain(SerialPlans.open(plan, store, NOW)))
                .isInstanceOf(CdbException.class);
        try (final QueryPool pool = QueryPool.of(3)) {
            assertThatThrownBy(() -> ParallelRows.drain(Executor.open(plan, store, NOW, new QueryContext(null, pool))))
                    .isInstanceOf(CdbException.class);
        }
    }

    /// A query cancelled before its first row stops there.
    @Test
    void cancelIsSeen() {
        for (final String join : new String[] {"ASOF JOIN r b ON (s)", "JOIN r b ON a.i = b.i"}) {
            final Plan plan = ParallelRows.plan(store, "SELECT " + TOTALS + " FROM l a " + join, NOW);
            final CdbCancel cancel = new CdbCancel();
            try (final QueryPool pool = QueryPool.of(3);
                 final Cursor cursor = Executor.open(plan, store, NOW, new QueryContext(cancel, pool))) {
                cancel.cancel();
                assertThatThrownBy(cursor::next).isInstanceOf(CdbException.class);
            }
        }
    }

    /// The plan names the way each step runs: per frame above a join over a table, serial above a serial join.
    @Test
    void explainNamesTheWay() {
        assertThat(explain("SELECT q.s, sum(q.k) FROM (SELECT a.s AS s, a.k + b.k AS k FROM l a"
                + " ASOF JOIN r b ON (s)) q WHERE q.k > 3 GROUP BY q.s"))
                .contains("-- parallel over frames\n").contains("-- per frame on the pool").doesNotContain("-- serial");
        assertThat(explain("SELECT sum(c.k) FROM (SELECT a.i AS i FROM l a ASOF JOIN r b ON (s)) q"
                + " JOIN r c ON q.i = c.i"))
                .contains("-- parallel over frames, by hash").doesNotContain("-- serial");
        assertThat(explain("SELECT sum(b.k) FROM (SELECT * FROM l LIMIT 5) a ASOF JOIN r b ON (s)").lines().findFirst())
                .hasValueSatisfying(line -> assertThat(line).endsWith("-- serial"));
        assertThat(explain("SELECT a.k, rnd_double() FROM l a ASOF JOIN r b ON (s)").lines().findFirst())
                .hasValueSatisfying(line -> assertThat(line).endsWith("-- serial"));
    }

    private static CdbAppender row(final CdbAppender row, final TwoSeedRandom random, final long i, final int keys) {
        row.longColumn("i", i);
        if (!random.percent(5)) {
            row.stringColumn("s", "s" + random.nextInt(keys / 5));
        }
        if (!random.percent(5)) {
            row.longColumn("k", random.nextInt(keys));
        }
        if (!random.percent(5)) {
            row.stringColumn("v", "s" + random.nextInt(keys / 4));
        }
        if (!random.percent(5)) {
            row.doubleColumn("d", random.nextInt(1_000) / 8.0);
        }
        return row;
    }

    private static void ddl(final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    /// The query at every pool size against the serial operators, bit by bit.
    private static void check(final String sql) {
        final Plan plan = ParallelRows.plan(store, sql, NOW);
        final ParallelRows.Answer want = ParallelRows.drain(SerialPlans.open(plan, store, NOW));
        for (final int threads : POOLS) {
            try (final QueryPool pool = QueryPool.of(threads)) {
                final ParallelRows.Answer got = ParallelRows.drain(
                        Executor.open(plan, store, NOW, new QueryContext(null, pool)));
                assertThat(got.differenceFrom(want, false)).as("%s pool=%d", sql, threads).isNull();
            }
        }
    }

    private static String explain(final String sql) {
        return Executor.explain(ParallelRows.plan(store, sql, NOW), store, NOW);
    }
}
