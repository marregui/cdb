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

import static org.assertj.core.api.Assertions.assertThat;

/// An ASOF join whose left starts late answers what a merge of the whole right answers, and [AsOfRight] gives it only
/// the right rows from there on and, without a tolerance, the last one of each key before. Random values from two seeds
/// printed per run; replay with `-Dcdb.asofright.seed0=<n> -Dcdb.asofright.seed1=<n>`.
class AsOfRightTest {

    /// 2026-11-16T12:00:00Z.
    private static final long NOW = 1_794_830_400_000_000L;
    /// 2026-11-10T00:00:00Z, the first day partition.
    private static final long BASE = 1_794_268_800_000_000L;
    private static final long SECOND = 1_000_000L;
    /// Partitions of several frames, and more rows before a late start than the look back reads.
    private static final int ROWS = 300_000;
    private static final int KEYS = 9;
    private static final int[] POOLS = {0, 3};
    private static final List<String> KEYED = List.of("", "ON (s)", "ON (k)", "ON (v)", "ON (d)", "ON (s, k)",
            "ON a.s = b.v");

    @TempDir
    private static Path root;
    private static Store store;

    @BeforeAll
    static void fill() {
        final TwoSeedRandom random = TwoSeedRandom.of("cdb.asofright", "AsOfRightTest");
        store = Store.open(root);
        for (final String table : List.of("l", "r")) {
            ddl("CREATE TABLE " + table + " (ts TIMESTAMP, i LONG, s SYMBOL, k LONG, v VARCHAR, d DOUBLE)"
                    + " TIMESTAMP(ts) PARTITION BY DAY");
        }
        try (final CdbAppender appender = store.appender()) {
            for (final String table : List.of("l", "r")) {
                for (int i = 0; i < ROWS; i++) {
                    final CdbAppender row = appender.table(table).longColumn("i", i);
                    // the first key's only row is the right's first, so nothing but the whole table finds it
                    final int key = i == 0 ? 0 : 1 + random.nextInt(KEYS - 1);
                    if (i == 0 || !random.percent(3)) {
                        row.stringColumn("s", "s" + key).longColumn("k", key).stringColumn("v", "s" + key)
                                .doubleColumn("d", key == 1 && random.nextBoolean() ? -0.0 : key - 1);
                    }
                    // two rows a second on the right, one on the left
                    row.at(BASE + ("r".equals(table) ? i / 2 : i) * SECOND);
                }
            }
            appender.flush();
        }
        ddl("INSERT INTO l (ts, i, s, k, v, d) VALUES ('2026-11-12T00:00:00Z', -1, 's0', 0, 's0', -1.0)");
        ddl("CREATE TABLE recent (ts TIMESTAMP, i LONG, s SYMBOL, k LONG) TIMESTAMP(ts) PARTITION BY DAY");
        ddl("INSERT INTO recent SELECT ts, i, s, k FROM r WHERE i > 0");
        ddl("CREATE TABLE old (ts TIMESTAMP, i LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
        ddl("INSERT INTO old SELECT ((x - " + ROWS + ") * 1000000)::TIMESTAMP, x, 's' || x % 7 FROM long_sequence("
                + ROWS + ")");
        ddl("CREATE TABLE edge (ts TIMESTAMP_NS, i LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
        for (final String table : List.of("l", "r", "recent")) {
            ddl("CREATE TABLE " + table + "n (ts TIMESTAMP_NS, i LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
            ddl("INSERT INTO " + table + "n SELECT ts::TIMESTAMP_NS, i, s FROM " + table);
        }
        for (final String table : List.of("edge", "recentn")) {
            ddl("INSERT INTO " + table + " VALUES ('2262-04-11T23:47:16.854775806Z', -1, 's1'),"
                    + " ('2262-04-11T23:47:16.854775807Z', -2, 's1')");
        }
    }

    @AfterAll
    static void close() {
        if (store != null) {
            store.close();
        }
    }

    /// Lefts that start at the first row, late, at an instant of two right rows and after the last one, read by frames
    /// or cut by a LIMIT, for every key and with a tolerance.
    @Test
    void answersAsTheWholeRight() {
        for (final String left : List.of("(SELECT * FROM l LIMIT 50)", "(SELECT * FROM l LIMIT -60)",
                "(SELECT * FROM l WHERE ts >= '2026-11-10T23:59:30Z' LIMIT 90)",
                "(SELECT * FROM l WHERE ts BETWEEN '2026-11-10T20:00:00Z' AND '2026-11-10T20:02:00Z')",
                "(SELECT * FROM l WHERE ts > '2026-11-11T22:00:00Z')", "(SELECT * FROM l WHERE i < 0)")) {
            for (final String on : KEYED) {
                check("SELECT a.i, b.i, b.ts, b.v FROM " + left + " a ASOF JOIN r b " + on);
            }
            for (final String tolerance : List.of("1U", "1s", "10m", "3d", "100000000d")) {
                check("SELECT a.i, b.i FROM " + left + " a ASOF JOIN r b ON (s) TOLERANCE " + tolerance);
            }
        }
    }

    /// A right that is filtered, computed or cut to some ranges of its own.
    @Test
    void answersOverAnySegment() {
        for (final String right : List.of("(SELECT ts, s, i * 2 AS i FROM r)", "(SELECT * FROM r WHERE i % 5 = 0)",
                "(SELECT * FROM r WHERE ts < '2026-11-10T02:00:00Z' OR ts > '2026-11-10T22:00:00Z')",
                "(SELECT * FROM r WHERE ts > '2026-11-10T22:00:00Z')", "(SELECT * FROM r WHERE i < 0)")) {
            for (final String on : List.of("", "ON (s)")) {
                check("SELECT a.i, b.i FROM (SELECT * FROM l WHERE ts > '2026-11-10T21:00:00Z' LIMIT 9000) a ASOF JOIN "
                        + right + " b " + on);
            }
        }
    }

    /// Microseconds on one side and nanoseconds on the other, either way round, and nanoseconds on both.
    @Test
    void answersAcrossTimestampUnits() {
        for (final String tables : List.of("l WHERE i > 80000 LIMIT 70) a ASOF JOIN rn b",
                "ln WHERE i > 80000 LIMIT 70) a ASOF JOIN r b", "ln WHERE i > 80000 LIMIT 70) a ASOF JOIN rn b")) {
            check("SELECT a.i, b.i FROM (SELECT * FROM " + tables + " ON (s)");
            check("SELECT a.i, b.i FROM (SELECT * FROM " + tables + " ON (s) TOLERANCE 5s");
        }
    }

    /// A left that starts at the last instant but one, before a right row at the last: no scan ends between the two.
    @Test
    void theLastInstants() {
        for (final String on : List.of("", "ON (s)")) {
            check("SELECT a.i, b.i FROM edge a ASOF JOIN (SELECT * FROM recentn) b " + on);
            check("SELECT a.i, b.i FROM (SELECT * FROM edge LIMIT 1) a ASOF JOIN recentn b " + on);
        }
    }

    /// A left without a row, and groups by a right SYMBOL, some of whose rows come from the look back.
    @Test
    void whatReadsTheJoin() {
        for (final String on : List.of("", "ON (s)", "ON (k)")) {
            check("SELECT a.i, b.i FROM (SELECT * FROM l WHERE ts > '2026-11-11T20:00:00Z' AND i < 0) a"
                    + " ASOF JOIN recent b " + on);
            check("SELECT b.s, count(), min(b.i) FROM (SELECT * FROM l WHERE ts > '2026-11-10T22:00:00Z') a"
                    + " ASOF JOIN recent b " + on + " GROUP BY b.s ORDER BY b.s");
        }
    }

    /// Times before 1970.
    @Test
    void answersBeforeTheEpoch() {
        for (final String on : List.of("", "ON (s)", "ON (s) TOLERANCE 10s")) {
            check("SELECT a.i, b.i, b.ts FROM (SELECT * FROM old WHERE ts > '1969-12-31T22:00:00Z' LIMIT 500) a"
                    + " ASOF JOIN old b " + on);
        }
    }

    /// The rows read: one a key and those after the start, or those within the tolerance; all when the join has not
    /// said where its left starts, when an old key is not found soon and for other keys than one SYMBOL.
    @Test
    void readsOnlyWhatALeftRowCanReach() {
        final long start = BASE + (ROWS / 2 - 100) * SECOND;
        // 99 seconds after the start, two rows each, and a row for each key and for NULL
        assertThat(rows("recent b ON (s)", start)).isEqualTo(2 * 99 + KEYS);
        assertThat(rows("r b ON (s)", start)).isEqualTo(ROWS);
        assertThat(rows("recent b ON (k)", start)).isEqualTo(ROWS - 1);
        assertThat(rows("recent b ON (s, k)", start)).isEqualTo(ROWS - 1);
        assertThat(rows("r b ", start)).isEqualTo(2 * 99 + 1);
        // the start's second and ten before it
        assertThat(rows("r b ON (s) TOLERANCE 10s", start)).isEqualTo(2 * (100 + 10));
        assertThat(rows("r b ON (s)", BASE - SECOND)).isEqualTo(ROWS);
        assertThat(rows("r b ON (s)", Long.MIN_VALUE)).isEqualTo(ROWS);
    }

    /// The plan says from where the right is read, and nothing for one whose rows can fail.
    @Test
    void explainSaysFromWhere() {
        final String from = "SELECT a.i, b.i FROM l a ASOF JOIN ";
        assertThat(explain(from + "r b ON (s)")).contains("; right read from each key's last row before");
        assertThat(explain(from + "r b ON (k)")).doesNotContain("; right read from");
        assertThat(explain(from + "r b ON (s) TOLERANCE 1m")).contains("; right read from the tolerance before");
        assertThat(explain(from + "(SELECT * FROM r ORDER BY ts LIMIT 5) b ON (s)"))
                .doesNotContain("; right read from");
    }

    private static int rows(final String on, final long startMicros) {
        Plan plan = ParallelRows.plan(store, "SELECT * FROM l a ASOF JOIN " + on, NOW);
        while (plan instanceof final Plan.Project p) {
            plan = p.child();
        }
        final Plan.AsOfJoin join = (Plan.AsOfJoin) plan;
        try (final QueryPool pool = QueryPool.of(3)) {
            final AsOfRight right = new AsOfRight(FrameSource.of(join.right(), store, NOW, ColumnUse.of(join),
                    new QueryContext(null, pool)), join);
            if (startMicros != Long.MIN_VALUE) {
                right.startAt(startMicros);
            }
            return ParallelRows.drain(right).rows();
        }
    }

    private static void ddl(final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    private static void check(final String sql) {
        final Plan plan = ParallelRows.plan(store, sql, NOW);
        final ParallelRows.Answer want = ParallelRows.drain(SerialPlans.open(plan, store, NOW));
        for (final int threads : POOLS) {
            try (final QueryPool pool = QueryPool.of(threads)) {
                assertThat(ParallelRows.drain(Executor.open(plan, store, NOW, new QueryContext(null, pool)))
                        .differenceFrom(want, false)).as("%s pool=%d", sql, threads).isNull();
            }
        }
    }

    private static String explain(final String sql) {
        return Executor.explain(ParallelRows.plan(store, sql, NOW), store, NOW);
    }
}
