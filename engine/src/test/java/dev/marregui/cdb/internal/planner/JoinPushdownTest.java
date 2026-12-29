package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.catalog.Catalog;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A WHERE over a join runs each top-level AND term that reads one side only on that side, as that side's scan bounds,
/// terms or filter, and a join reads from each side only the columns its parent and its condition read. Seeded
/// differential: seed in the output; replay with `-Dcdb.join_pushdown.seed=<seed>`.
class JoinPushdownTest {

    private static final long NOW = Times.parse("2026-12-15T12:00:00", 0);
    private static final long BASE = Times.parse("2026-12-15T00:00:00", 0);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
            .withZone(ZoneOffset.UTC);
    private static final String[] OPS = {"=", "!=", "<", "<=", ">", ">="};
    private static final int ROUNDS = 4;
    private static final int QUERIES = 60;
    // a LIMIT no table here reaches: the subquery keeps every row in order and the WHERE above it stays above
    private static final String UNPUSHED = " LIMIT 1000000000";

    private static final Map<String, TableDef> TABLES = Map.of(
            "l", new TableDef("l", List.of(
                    new ColumnDef("ts", CdbType.TIMESTAMP),
                    new ColumnDef("k", CdbType.SYMBOL),
                    new ColumnDef("v", CdbType.LONG),
                    new ColumnDef("extra", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0),
            "r", new TableDef("r", List.of(
                    new ColumnDef("ts", CdbType.TIMESTAMP),
                    new ColumnDef("k", CdbType.SYMBOL),
                    new ColumnDef("v", CdbType.LONG),
                    new ColumnDef("extra", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0)
    );

    @TempDir
    private Path root;

    /// An inner join's WHERE in three parts: the left's time bound becomes the left scan's range (and a filter on it),
    /// the right's text comparison the right scan's term (exact, so no filter there), and only the term that reads
    /// both sides stays in a filter above the join. The scans read the columns the select list, the condition and the
    /// filters read, and not `extra` nor the right's `ts`.
    @Test
    void innerJoinTermsRunOnTheirSide() {
        final Plan explain = plan("EXPLAIN SELECT l.ts, r.k FROM l JOIN r ON l.k = r.k"
                + " WHERE l.ts >= '2026-12-14' AND r.k = 'a' AND l.v > r.v");
        final Plan plan = ((Plan.Explain) explain).plan();
        assertThat(PlanText.of(plan)).isEqualTo("""
                Project [ts:TIMESTAMP=$0, k:SYMBOL=$5]
                  Filter >($2, $6)
                    Join inner on =($1, $5)
                      Filter >=($0, 2026-12-14T00:00:00Z)
                        Scan l [0, 1, 2, 3] [2026-12-14T00:00:00Z, +inf)
                      Scan r [0, 1, 2, 3] [-inf, +inf) terms [$1 = 'a']
                """);
        final Plan.Join join = (Plan.Join) ((Plan.Filter) ((Plan.Project) plan).child()).child();
        final Plan.Scan left = (Plan.Scan) ((Plan.Filter) join.left()).child();
        final Plan.Scan right = (Plan.Scan) join.right();
        final Map<Plan.Scan, boolean[]> reads = ColumnUse.of(plan);
        assertThat(reads.get(left)).containsExactly(true, true, true, false);
        assertThat(reads.get(right)).containsExactly(false, true, true, false);
    }

    /// With scan shortcuts off the terms still move below the join, and the time bound still bounds the scan, but no
    /// scan gets a term, so the right keeps its filter.
    @Test
    void withoutShortcutsTermsMoveAsFilters() {
        final String sql = "SELECT * FROM l JOIN r ON l.k = r.k WHERE l.ts >= '2026-12-14' AND r.k = 'a'";
        final Plan plan = Planner.plan(Parser.parse(sql), JoinPushdownTest::def, NOW, Catalog::fields, false);
        assertThat(PlanText.of(plan)).isEqualTo("""
                Join inner on =($1, $5)
                  Filter >=($0, 2026-12-14T00:00:00Z)
                    Scan l [0, 1, 2, 3] [2026-12-14T00:00:00Z, +inf)
                  Filter =($1, 'a')
                    Scan r [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// Above a left join, a term on the left moves down and one on the right stays: below the join it would keep the
    /// padded rows its filter drops. Beside a random value or an IN subquery no term moves, not even one on the left:
    /// the whole WHERE stays above the join, as the terms left above would otherwise see fewer rows.
    @Test
    void leftJoinKeepsRightTermsAbove() {
        final Plan left = plan("SELECT * FROM l LEFT JOIN r ON l.k = r.k WHERE r.v > 1 AND l.v > 0");
        assertThat(PlanText.of(left)).isEqualTo("""
                Filter >($6, 1)
                  Join left on =($1, $5)
                    Filter >($2, 0)
                      Scan l [0, 1, 2, 3] [-inf, +inf) terms [$2 > 0]
                    Scan r [0, 1, 2, 3] [-inf, +inf)
                """);
        final Plan kept = plan("SELECT * FROM l JOIN r ON l.k = r.k"
                + " WHERE rnd_double() < 2 AND l.v IN (SELECT v FROM r) AND 1 = 1 AND l.v > 0");
        assertThat(kept).isInstanceOfSatisfying(Plan.Filter.class, f -> assertThat(f.child())
                .isInstanceOfSatisfying(Plan.Join.class, j -> {
                    assertThat(j.left()).isInstanceOf(Plan.Scan.class);
                    assertThat(j.right()).isInstanceOf(Plan.Scan.class);
                }));
    }

    /// The left join's answer with the right-side term above it equals the answer of the same query whose WHERE cannot
    /// move, and drops the padded rows: a left row with no match is not in it.
    @Test
    void leftJoinAnswersAsUnpushed() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE a (ats TIMESTAMP, ak SYMBOL, av LONG) TIMESTAMP(ats) PARTITION BY HOUR");
            run(store, "CREATE TABLE b (bts TIMESTAMP, bk SYMBOL, bv LONG) TIMESTAMP(bts) PARTITION BY HOUR");
            run(store, "INSERT INTO a VALUES ('2026-12-15T01:00:00Z', 'x', 1), ('2026-12-15T02:00:00Z', 'y', 2),"
                    + " ('2026-12-15T03:00:00Z', 'z', 3)");
            run(store, "INSERT INTO b VALUES ('2026-12-15T01:00:00Z', 'x', 10), ('2026-12-15T02:00:00Z', 'y', 0),"
                    + " ('2026-12-15T03:00:00Z', 'x', 20)");
            final String from = "a LEFT JOIN b ON ak = bk";
            final String where = " WHERE bv > 5 AND av < 3";
            final Plan pushed = Planner.plan(Parser.parse("SELECT * FROM " + from + where), store::def, NOW);
            final Plan unpushed = Planner.plan(Parser.parse("SELECT * FROM (SELECT * FROM " + from + UNPUSHED + ')'
                    + where), store::def, NOW);
            assertThat(pushed).isInstanceOf(Plan.Filter.class);
            assertThat(((Plan.Filter) pushed).child()).isInstanceOf(Plan.Join.class);
            assertThat(((Plan.Filter) unpushed).child()).isInstanceOf(Plan.Limit.class);
            final List<List<Object>> want = rows(unpushed, store);
            assertThat(want).hasSize(2);
            assertThat(rows(pushed, store)).isEqualTo(want);
        }
    }

    /// A right-side ON comparison pads left rows when it rejects a small or NULL value. A passing match can
    /// still carry a NULL payload. Both cases hold when the left time bound moves through the join.
    @Test
    void leftJoinKeepsRowsRejectedByItsOnPredicate() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE a (ats TIMESTAMP, ak SYMBOL, av LONG) TIMESTAMP(ats) PARTITION BY HOUR");
            run(store, "CREATE TABLE b (bts TIMESTAMP, bk SYMBOL, bv LONG, score LONG)"
                    + " TIMESTAMP(bts) PARTITION BY HOUR");
            run(store, """
                    INSERT INTO a VALUES ('2026-12-15T00:00:00Z', 'x', 0), ('2026-12-15T01:00:00Z', 'x', 1),
                        ('2026-12-15T02:00:00Z', 'y', 2), ('2026-12-15T03:00:00Z', 'z', 3),
                        ('2026-12-15T04:00:00Z', 'w', 4), ('2026-12-15T05:00:00Z', 'missing', 5)
                    """);
            run(store, """
                    INSERT INTO b VALUES ('2026-12-15T01:00:00Z', 'x', 10, 10), ('2026-12-15T02:00:00Z', 'y', 20, 0),
                        ('2026-12-15T03:00:00Z', 'z', 30, NULL), ('2026-12-15T04:00:00Z', 'w', NULL, 10)
                    """);
            final String select = "SELECT av, bv, bk IS NULL AS unmatched FROM ";
            final String from = "a LEFT JOIN b ON ak = bk AND score > 5";
            final String tail = " WHERE ats >= '2026-12-15T01:00:00Z' ORDER BY av";
            final String reference = select + "(SELECT * FROM " + from + UNPUSHED + ')' + tail;
            final List<List<Object>> expected = List.of(List.of(1L, 10L, false), List.of(2L, Vector.NULL_LONG, true),
                    List.of(3L, Vector.NULL_LONG, true), List.of(4L, Vector.NULL_LONG, false),
                    List.of(5L, Vector.NULL_LONG, true));
            final Plan unpushed = Planner.plan(Parser.parse(reference), store::def, NOW, Catalog::fields, false);
            final Plan.Project referenceProject = (Plan.Project) ((Plan.Sort) unpushed).child();
            assertThat(referenceProject.child()).isInstanceOfSatisfying(Plan.Filter.class,
                    filter -> assertThat(filter.child()).isInstanceOf(Plan.Limit.class));
            assertThat(rows(unpushed, store)).isEqualTo(expected);

            final Plan pushed = Planner.plan(Parser.parse(select + from + tail), store::def, NOW);
            final Plan.Project pushedProject = (Plan.Project) ((Plan.Sort) pushed).child();
            final Plan left = ((Plan.Join) pushedProject.child()).left();
            final Plan scan = left instanceof Plan.Filter(final Plan child, final Bound _) ? child : left;
            assertThat(scan).isInstanceOfSatisfying(Plan.Scan.class, leftScan -> {
                assertThat(leftScan.table()).isEqualTo("a");
                assertThat(leftScan.fromColumnUnit()).isEqualTo(Times.parse("2026-12-15T01:00:00Z", 0));
                assertThat(leftScan.toColumnUnit()).isEqualTo(Long.MAX_VALUE);
            });
            assertThat(rows(pushed, store)).isEqualTo(expected);
        }
    }

    /// A microsecond key matches the exact nanosecond instant and pads the next key in that same microsecond.
    @Test
    void leftJoinKeepsNanosecondKeysDistinct() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE a (ats TIMESTAMP_NS, av LONG) TIMESTAMP(ats) PARTITION BY HOUR");
            run(store, "CREATE TABLE b (bts TIMESTAMP, bv LONG) TIMESTAMP(bts) PARTITION BY HOUR");
            run(store, """
                    INSERT INTO a VALUES ('2026-12-15T00:00:00.123455999Z', 0),
                        ('2026-12-15T00:00:00.123456000Z', 1), ('2026-12-15T00:00:00.123456789Z', 2)
                    """);
            run(store, "INSERT INTO b VALUES ('2026-12-15T00:00:00.123456Z', 10)");
            final String sql = "SELECT av, bv, bts IS NULL AS unmatched FROM a LEFT JOIN b ON ats = bts"
                    + " WHERE ats >= '2026-12-15T00:00:00.123456000Z' ORDER BY av";
            final Plan query = Planner.plan(Parser.parse(sql), store::def, NOW);
            assertThat(rows(query, store)).containsExactly(List.of(1L, 10L, false),
                    List.of(2L, Vector.NULL_LONG, true));
        }
    }

    /// With the microsecond key on the left, a row matches the exact nanosecond instant and pads the next microsecond.
    @Test
    void leftJoinMatchesNanosecondKeysFromTheMicrosecondSide() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE a (ats TIMESTAMP_NS, av LONG) TIMESTAMP(ats) PARTITION BY HOUR");
            run(store, "CREATE TABLE b (bts TIMESTAMP, bv LONG) TIMESTAMP(bts) PARTITION BY HOUR");
            run(store, "INSERT INTO a VALUES ('2026-12-15T00:00:00.123456000Z', 1),"
                    + " ('2026-12-15T00:00:00.123456789Z', 2)");
            run(store, "INSERT INTO b VALUES ('2026-12-15T00:00:00.123456Z', 10),"
                    + " ('2026-12-15T00:00:00.123457Z', 11)");
            final String sql = "SELECT bv, av FROM b LEFT JOIN a ON bts = ats ORDER BY bv";
            assertThat(rows(Planner.plan(Parser.parse(sql), store::def, NOW), store))
                    .containsExactly(List.of(10L, 1L), List.of(11L, Vector.NULL_LONG));
        }
    }

    /// A LONG key against a TIMESTAMP_NS key compares raw values, the LONG read as nanoseconds.
    @Test
    void joinReadsALongKeyAsNanosecondsAgainstATimestampNsKey() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE a (ats TIMESTAMP_NS, av LONG) TIMESTAMP(ats) PARTITION BY HOUR");
            run(store, "CREATE TABLE c (cts TIMESTAMP, cl LONG) TIMESTAMP(cts) PARTITION BY HOUR");
            run(store, "INSERT INTO a VALUES ('2026-12-15T00:00:00.123456789Z', 2)");
            run(store, "INSERT INTO c VALUES ('2026-12-15T00:00:00Z', 1797292800123456789),"
                    + " ('2026-12-15T00:00:01Z', 1797292800123456)");
            final String sql = "SELECT av, cl FROM a JOIN c ON ats = cl";
            assertThat(rows(Planner.plan(Parser.parse(sql), store::def, NOW), store))
                    .containsExactly(List.of(2L, 1797292800123456789L));
        }
    }

    /// A key equality in the join's condition cannot fail, so the left's time bound still narrows the left scan; a
    /// condition that reads a text as a TIMESTAMP can fail on a pair, so the whole WHERE stays above that join, and
    /// above a cross join over it too: a right term below the cross join could empty its right, and then the failing
    /// join on its left would not run at all.
    @Test
    void failingJoinConditionKeepsTheWhereAbove() {
        assertThat(PlanText.of(plan("SELECT count() FROM l JOIN r ON l.k = r.k WHERE l.ts >= '2026-12-14'")))
                .isEqualTo("""
                        Aggregate keys=[] aggs=[count():LONG=count()]
                          Join inner on =($1, $5)
                            Filter >=($0, 2026-12-14T00:00:00Z)
                              Scan l [0, 1, 2, 3] [2026-12-14T00:00:00Z, +inf)
                            Scan r [0, 1, 2, 3] [-inf, +inf)
                        """);
        assertThat(PlanText.of(plan("SELECT * FROM l JOIN r ON l.extra > r.ts WHERE l.ts >= '2026-12-14'")))
                .isEqualTo("""
                        Filter >=($0, 2026-12-14T00:00:00Z)
                          Join inner on >($3, $4)
                            Scan l [0, 1, 2, 3] [-inf, +inf)
                            Scan r [0, 1, 2, 3] [-inf, +inf)
                        """);
        assertThat(PlanText.of(plan("SELECT * FROM l JOIN r ON l.extra > r.ts CROSS JOIN r AS s"
                + " WHERE l.ts >= '2026-12-14' AND s.v > 0")))
                .isEqualTo("""
                        Filter and(>=($0, 2026-12-14T00:00:00Z), >($10, 0))
                          Join cross
                            Join inner on >($3, $4)
                              Scan l [0, 1, 2, 3] [-inf, +inf)
                              Scan r [0, 1, 2, 3] [-inf, +inf)
                            Scan r [0, 1, 2, 3] [-inf, +inf)
                        """);
    }

    /// A cross join whose right a WHERE term would empty, over a join whose condition fails on a pair, fails as it did
    /// with the WHERE above it: with an empty right the cross join would not read its left, so the term stays above.
    @Test
    void emptiedSideStillLetsTheOtherFail() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE e1 (ets TIMESTAMP, ek SYMBOL) TIMESTAMP(ets) PARTITION BY HOUR");
            run(store, "CREATE TABLE e2 (fts TIMESTAMP, fv VARCHAR) TIMESTAMP(fts) PARTITION BY HOUR");
            run(store, "INSERT INTO e1 VALUES ('2026-12-15T01:00:00Z', 'x')");
            run(store, "INSERT INTO e2 VALUES ('2026-12-15T02:00:00Z', 'garbage')");
            final String sql = "SELECT * FROM e2 JOIN e1 ON fv > ets CROSS JOIN e1 AS z WHERE z.ek = 'none'";
            assertThatThrownBy(() -> rows(Planner.plan(Parser.parse(sql), store::def, NOW), store))
                    .isInstanceOf(CdbException.class).hasMessageContaining("cannot read text as timestamp");
        }
    }

    /// A time window between two instants or back from `now()`, by arithmetic or by `dateadd` in a fixed unit, cannot
    /// fail, so it narrows the left scan; `dateadd` by months stays above the join, as the plan's calendar can refuse
    /// an instant the run time accepts.
    @Test
    void relativeTimeWindowsNarrowTheirSide() {
        final String join = "SELECT * FROM l JOIN r ON l.k = r.k WHERE ";
        assertThat(leftScan(plan(join + "l.ts BETWEEN '2026-12-14' AND '2026-12-15'")))
                .isEqualTo("Scan l [0, 1, 2, 3] [2026-12-14T00:00:00Z, 2026-12-15T00:00:00.000001Z)");
        assertThat(leftScan(plan(join + "l.ts >= now() - 86400000000")))
                .isEqualTo("Scan l [0, 1, 2, 3] [2026-12-14T12:00:00Z, +inf)");
        assertThat(leftScan(plan(join + "l.ts >= dateadd('d', -1, now())")))
                .isEqualTo("Scan l [0, 1, 2, 3] [2026-12-14T12:00:00Z, +inf)");
        assertThat(plan(join + "l.ts >= dateadd('M', -1, now())")).isInstanceOfSatisfying(Plan.Filter.class,
                f -> assertThat(f.child()).isInstanceOf(Plan.Join.class));
    }

    /// An aggregate side whose keys and aggregates cannot fail on a row lets the other side's term move: with keys on
    /// the right of an inner join, or without keys on the left of a cross join. With keys on the left of an inner join
    /// it keeps the WHERE above, as it fails past its group limit and an emptied right would leave it unread; so does
    /// an aggregate over a value that can fail, and a sum of LONGs on the left, whose total may fit none.
    @Test
    void safeAggregateSideLetsTheOtherSideMove() {
        assertThat(leftScan(plan("SELECT * FROM l JOIN (SELECT k, sum(v) AS v, max(ts) AS ts FROM r GROUP BY k) g"
                + " ON l.k = g.k WHERE l.ts >= '2026-12-14'")))
                .isEqualTo("Scan l [0, 1, 2, 3] [2026-12-14T00:00:00Z, +inf)");
        assertThat(moved(plan("SELECT * FROM (SELECT sum(v) AS v FROM l) g CROSS JOIN r"
                + " WHERE r.ts >= '2026-12-14'"))).isFalse();
        assertThat(moved(plan("SELECT * FROM (SELECT max(ts) AS ts, count() AS n, avg(v) AS a FROM l) g CROSS JOIN r"
                + " WHERE r.ts >= '2026-12-14'"))).isTrue();
        assertThat(moved(plan("SELECT * FROM (SELECT k, max(ts) AS ts FROM l GROUP BY k) g JOIN r ON g.k = r.k"
                + " WHERE r.ts >= '2026-12-14'"))).isFalse();
        assertThat(moved(plan("SELECT * FROM l JOIN (SELECT k, max(substring(extra, 1, v)) AS e FROM r GROUP BY k) g"
                + " ON l.k = g.k WHERE l.ts >= '2026-12-14'"))).isFalse();
    }

    /// A sum past the range of a LONG on the left of a cross join is refused whatever the WHERE leaves of the right: a
    /// term moved to the right would leave the sum unread and hide it.
    @Test
    void aSumPastItsRangeIsRefusedWhateverTheOtherSideKeeps() {
        try (final Store store = Store.open(root)) {
            run(store, "CREATE TABLE big (ts TIMESTAMP, v LONG) TIMESTAMP(ts)");
            run(store, "INSERT INTO big VALUES ('2026-12-14', 9223372036854775807), ('2026-12-15', 1)");
            for (final String instant : new String[] {"2026-12-14", "2030-01-01"}) {
                for (final String sides : new String[] {"(SELECT sum(v) AS s FROM big) g CROSS JOIN big AS r",
                        "big AS r CROSS JOIN (SELECT sum(v) AS s FROM big) g"}) {
                    final String sql = "SELECT * FROM " + sides + " WHERE r.ts >= '" + instant + "'";
                    assertThatThrownBy(() -> rows(Planner.plan(Parser.parse(sql), store::def, NOW), store)).as(sql)
                            .isInstanceOf(CdbException.class).hasMessageContaining("past the range of a LONG");
                }
            }
        }
    }

    /// Random tables and random AND terms over inner, left and cross joins, two and three tables deep, under a select
    /// list of every column, a few columns, aggregates, or every column ordered by a right-side column: the outcome
    /// with the terms pushed (scan shortcuts on and off), rows and order or the error, is the outcome of the same query
    /// whose join sits under a LIMIT no table reaches, where the WHERE stays above it. Some terms and some join
    /// conditions fail on some rows (a text read as a TIMESTAMP, a negative substring length), so errors are compared
    /// too, and some queries fail in the join's condition; terms include time windows (`BETWEEN`, back from `now()`),
    /// LIKE, arithmetic, `abs` and casts, and some joins have an aggregate side; most queries push a term.
    @Test
    void pushdownNeverChangesAnAnswer() {
        final long seed = Long.getLong("cdb.join_pushdown.seed", System.nanoTime());
        System.out.println("pushdownNeverChangesAnAnswer seed=" + seed);
        final Random random = new Random(seed);
        int queries = 0;
        int moved = 0;
        int answered = 0;
        int failed = 0;
        int failedInOn = 0;
        try (final Store store = Store.open(root)) {
            for (int round = 0; round < ROUNDS; round++) {
                final long last = Math.max(Math.max(table(store, "a" + round, "a", 1 + random.nextInt(200), random),
                        table(store, "b" + round, "b", 1 + random.nextInt(60), random)),
                        table(store, "c" + round, "c", 1 + random.nextInt(20), random));
                for (int q = 0; q < QUERIES; q++) {
                    final String from = from(random, round);
                    final StringBuilder where = new StringBuilder();
                    final int terms = 1 + random.nextInt(4);
                    for (int i = 0; i < terms; i++) {
                        where.append(i == 0 ? " WHERE " : " AND ").append(term(random, from.contains(" JOIN c"), last));
                    }
                    final String select = pick(random, "*", "ats, bk, bx", "count()", "count(), sum(ax), max(bts)",
                            "*");
                    final String order = select.equals("*") && random.nextBoolean() ? " ORDER BY bx" : "";
                    final String sql = "SELECT " + select + " FROM " + from + where + order;
                    final String reference = "SELECT " + select + " FROM (SELECT * FROM " + from + UNPUSHED + ')'
                            + where + order;
                    final Object want = outcome(store, reference, false);
                    assertThat(outcome(store, sql, true)).as("seed=%d %s", seed, sql).isEqualTo(want);
                    assertThat(outcome(store, sql, false)).as("seed=%d shortcuts off %s", seed, sql).isEqualTo(want);
                    queries++;
                    moved += moved(Planner.plan(Parser.parse(sql), store::def, NOW)) ? 1 : 0;
                    answered += want instanceof final List<?> rows && !rows.isEmpty() ? 1 : 0;
                    failed += want instanceof String ? 1 : 0;
                    // the join alone fails as the query does: its condition failed on a pair
                    failedInOn += want instanceof String
                            && want.equals(outcome(store, "SELECT count() FROM " + from, false)) ? 1 : 0;
                }
            }
        }
        System.out.println("pushdownNeverChangesAnAnswer queries=" + queries + " moved=" + moved + " answered="
                + answered + " failed=" + failed + " failedInOn=" + failedInOn);
        assertThat(queries).isEqualTo(ROUNDS * QUERIES);
        assertThat(moved).isGreaterThan(queries / 5);
        assertThat(answered).isGreaterThan(queries / 4);
        assertThat(failed).isGreaterThan(queries / 50);
        assertThat(failedInOn).isPositive();
    }

    private static TableDef def(final String name) {
        return TABLES.get(name.toLowerCase(Locale.ROOT));
    }

    private static Plan plan(final String sql) {
        return Planner.plan(Parser.parse(sql), JoinPushdownTest::def, NOW);
    }

    /// The text of the scan under the left side of the join at the top of `plan`, a filter on that side skipped.
    private static String leftScan(final Plan plan) {
        final Plan left = ((Plan.Join) plan).left();
        return PlanText.of(left instanceof Plan.Filter(final Plan child, final Bound _) ? child : left).strip();
    }

    private static void run(final Store store, final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    private static String iso(final long micros) {
        return '\'' + ISO.format(Instant.EPOCH.plusNanos(micros * 1_000)) + '\'';
    }

    private static String pick(final Random random, final String... options) {
        return options[random.nextInt(options.length)];
    }

    /// Every row of `plan` run on `store`, each cell as its raw value (NULL as its sentinel).
    private static List<List<Object>> rows(final Plan plan, final Store store) {
        final List<List<Object>> out = new ArrayList<>();
        try (final Cursor cursor = Executor.open(plan, store, NOW)) {
            Page page;
            while ((page = cursor.next()) != null) {
                for (int r = 0; r < page.size; r++) {
                    final List<Object> row = new ArrayList<>(page.columns.length);
                    for (final Vector v : page.columns) {
                        row.add(switch (v.type) {
                            case LONG, TIMESTAMP, TIMESTAMP_NS -> v.getLong(r);
                            case DOUBLE -> v.getDouble(r);
                            case BOOLEAN -> v.getBoolean(r);
                            case SYMBOL, VARCHAR, JSON -> String.valueOf(v.textAt(r));
                            case UUID -> UuidSamples.at(v, r);
                            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.at(v, r);
                        });
                    }
                    out.add(row);
                }
            }
        }
        return out;
    }

    /// What `sql` gives on `store`, planned with or without scan shortcuts: its rows, or its error's class and message
    /// as one string, so two runs that fail alike compare equal.
    private static Object outcome(final Store store, final String sql, final boolean shortcuts) {
        try {
            return rows(Planner.plan(Parser.parse(sql), store::def, NOW, Catalog::fields, shortcuts), store);
        } catch (final CdbException e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /// A table of `rows` random rows over a few hours, its columns named after `p` so no two tables share a name; one
    /// table in three holds a text that is no timestamp. Returns its last timestamp.
    private static long table(final Store store, final String name, final String p, final int rows,
                              final Random random) {
        run(store, "CREATE TABLE " + name + " (" + p + "ts TIMESTAMP, " + p + "k SYMBOL, " + p + "x LONG, " + p
                + "d DOUBLE, " + p + "v VARCHAR) TIMESTAMP(" + p + "ts) PARTITION BY HOUR");
        final long step = 1 + random.nextInt(100_000_000);
        long ts = BASE + random.nextInt(1_000_000);
        final StringBuilder sql = new StringBuilder();
        final String text = random.nextInt(3) == 0 ? "'p'" : "'2026-12-15T05:00:00Z'";
        for (int i = 0; i < rows; i++) {
            ts += random.nextInt(4) == 0 ? 0 : random.nextLong(step);
            sql.append(sql.isEmpty() ? "INSERT INTO " + name + " VALUES " : ", ").append('(').append(iso(ts))
                    .append(", ").append(pick(random, "NULL", "'a'", "'b'", "'c'"))
                    .append(", ").append(random.nextInt(6) == 0 ? "NULL" : String.valueOf(random.nextInt(11) - 5))
                    .append(", ").append(pick(random, "NULL", "0.0", "-0.0", "1.5", "-2.5", "3.0"))
                    .append(", ").append(random.nextInt(8) == 0 ? text : pick(random, "NULL", "'2026-12-15T01:00:00Z'"))
                    .append(')');
        }
        run(store, sql.toString());
        return ts;
    }

    /// Two or three of the round's tables joined: inner by key or by a comparison, left, or cross; some conditions fail
    /// on some pairs (a text read as a TIMESTAMP, a negative substring length). One side may be an aggregate, with keys
    /// on either side or without keys, whose columns keep their table's names.
    private static String from(final Random random, final int round) {
        final String ab = switch (random.nextInt(10)) {
            case 7 -> "a" + round + " JOIN (SELECT bk, max(bts) AS bts, sum(bx) AS bx, avg(bd) AS bd, first(bv) AS bv"
                    + " FROM b" + round + " GROUP BY bk) g ON ak = bk";
            case 8 -> "(SELECT ak, max(ats) AS ats, count() AS ax, sum(ad) AS ad, last(av) AS av FROM a" + round
                    + " GROUP BY ak) g JOIN b" + round + " ON ak = bk";
            case 9 -> "a" + round + " CROSS JOIN (SELECT min(bts) AS bts, min(bk) AS bk, count() AS bx, sum(bd) AS bd,"
                    + " last(bv) AS bv FROM b" + round + ") g";
            case 0 -> "a" + round + " JOIN b" + round + " ON ak = bk";
            case 1 -> "a" + round + " JOIN b" + round + " ON ax < bx";
            case 2 -> "a" + round + " LEFT JOIN b" + round + " ON ak = bk";
            case 3 -> "a" + round + " JOIN b" + round + " ON av > bts";
            case 4 -> "a" + round + " LEFT JOIN b" + round + " ON substring(bv, 1, ax + 4) = av";
            case 5 -> "a" + round + " JOIN b" + round + " ON ak = bk AND bv < ats";
            default -> "a" + round + " CROSS JOIN b" + round;
        };
        if (random.nextInt(3) > 0) {
            return ab;
        }
        return ab + pick(random, " JOIN c" + round + " ON ck = ak", " LEFT JOIN c" + round + " ON cx = bx",
                " CROSS JOIN c" + round, " JOIN c" + round + " ON cv > ats");
    }

    /// One AND term: on one table's column, on two tables' columns, one that may not move, one that fails on some
    /// rows, a time window between two instants or back from `now()`, or a LIKE, arithmetic, `abs`, a cast or a text
    /// function over one table's columns.
    private static String term(final Random random, final boolean three, final long last) {
        final String p = three ? pick(random, "a", "b", "c") : pick(random, "a", "b");
        final String q = p.equals("a") ? "b" : "a";
        final String op = pick(random, OPS);
        final long at = BASE + random.nextLong(Math.max(1, last - BASE + 2));
        final long to = BASE + random.nextLong(Math.max(1, last - BASE + 2));
        final int hours = random.nextInt(14);
        return switch (random.nextInt(40)) {
            case 27 -> p + pick(random, "v", "k") + pick(random, " LIKE ", " ILIKE ", " NOT LIKE ")
                    + pick(random, "'2026%'", "'A'", "'%p'", "'_'", "'p\\'");
            case 28 -> p + "x " + pick(random, "*", "+", "-") + ' ' + (random.nextInt(5) - 2) + ' ' + op + " 1";
            case 29 -> p + "x " + pick(random, "/", "%") + ' ' + (random.nextInt(5) - 2) + ' ' + op + " 1";
            case 30 -> p + "d / " + pick(random, "0.0", "2", p + "x") + ' ' + op + " 0.5";
            case 31 -> "abs(" + p + pick(random, "x", "d") + ") " + op + " 2";
            case 32 -> "cast(" + p + "d AS LONG) " + op + ' ' + (random.nextInt(5) - 2);
            case 33 -> "cast(" + p + "ts AS LONG) " + op + ' ' + at;
            case 34 -> "cast(" + p + "v AS LONG) IS NULL";
            case 35 -> "round(" + p + "d) " + op + " 1";
            case 36 -> "coalesce(" + p + "x, 0) " + op + " 1";
            case 37 -> "length(" + p + "v) " + op + ' ' + random.nextInt(25);
            case 38 -> "upper(" + p + "k) " + pick(random, "=", "!=") + " 'A'";
            case 39 -> p + "k || " + p + "v " + pick(random, "=", "!=") + " 'ap'";
            case 22 -> p + "ts BETWEEN " + iso(at) + " AND " + iso(to);
            case 23 -> p + "ts " + op + " now() - " + hours * 3_600_000_000L;
            case 24 -> p + "ts " + op + " dateadd('h', -" + hours + ", now())";
            case 25 -> p + "ts BETWEEN dateadd('m', -" + hours * 60 + ", now()) AND " + iso(at);
            case 26 -> p + "ts " + op + " dateadd('M', -1, now())";
            case 0, 1, 2 -> p + "x " + op + ' ' + (random.nextInt(9) - 4);
            case 3 -> p + "d " + op + ' ' + pick(random, "1.5", "-2.5", "0.0", "-0.0", "3");
            case 4, 5, 6 -> p + "k " + pick(random, "=", "!=") + ' ' + pick(random, "'a'", "'b'", "NULL");
            case 7 -> p + "v " + pick(random, "=", "!=") + ' ' + pick(random, "'p'", "'2026-12-15T01:00:00Z'");
            case 8, 9, 10 -> p + "ts " + op + ' ' + iso(at);
            case 11 -> p + "x " + op + ' ' + q + "x";
            case 12 -> '(' + p + "x " + op + " 1 OR " + q + "k = 'a')";
            case 13 -> p + "k IS NULL";
            case 14 -> p + "x IN (1, 2, NULL)";
            case 15 -> "NOT " + p + "d > " + q + "x";
            case 16 -> "rnd_double() < 2";
            case 17 -> p + "x IN (SELECT " + q + "x FROM " + q + "0)";
            case 18 -> p + "x BETWEEN " + (random.nextInt(9) - 4) + " AND " + (random.nextInt(9) - 4);
            case 19 -> p + "v " + op + ' ' + pick(random, p, q) + "ts";
            case 20 -> "substring(" + p + "v, 1, " + p + "x + 4) != 'z'";
            default -> "substring(" + p + "v, 1, " + q + "x + 4) != 'z'";
        };
    }

    /// True when a filter, a term or a time bound sits below some join of `plan`.
    private static boolean moved(final Plan plan) {
        return switch (plan) {
            case Plan.Filter(final Plan child, final Bound _) -> moved(child);
            case Plan.Project(final Plan child, final List<?> _, final List<?> _) -> moved(child);
            case Plan.Aggregate(final Plan child, final List<?> _, final List<?> _, final List<?> _) -> moved(child);
            case Plan.Sort(final Plan child, final List<?> _, final long _) -> moved(child);
            case Plan.Shared(final String _, final Plan child) -> moved(child);
            case Plan.ViewScan view -> moved(view.stored()) || moved(view.query());
            case Plan.Join(final Plan left, final Plan right, final String _, final Bound _, final List<?> _) ->
                    narrowed(left) || narrowed(right) || moved(left) || moved(right);
            case Plan.Scan _, Plan.Source _, Plan.SampleBy _, Plan.LatestOn _, Plan.Distinct _, Plan.Limit _,
                 Plan.SetOp _, Plan.JsonEach _, Plan.Window _, Plan.Explain _, Plan.AsOfJoin _, Plan.Change _,
                 Plan.FileScan _ -> false;
        };
    }

    private static boolean narrowed(final Plan side) {
        return side instanceof Plan.Filter
                || side instanceof Plan.Scan s && (!s.terms().isEmpty() || s.fromColumnUnit() != Long.MIN_VALUE
                || s.toColumnUnit() != Long.MAX_VALUE);
    }
}
