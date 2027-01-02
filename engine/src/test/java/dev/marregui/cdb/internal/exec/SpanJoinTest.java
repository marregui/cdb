package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.KeySpan;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A join on keys and a span of time ([SpanJoinCursor]) answers what testing every pair answers: the same rows, in the
/// same order, the same bits, at every pool size. Random values from two seeds printed per run; replay with
/// `-Dcdb.spanjoin.seed0=<n> -Dcdb.spanjoin.seed1=<n>`.
class SpanJoinTest {

    /// 2026-11-16T12:00:00Z.
    private static final long NOW = 1_794_830_400_000_000L;
    /// 2026-11-10T00:00:00Z, the first day partition.
    private static final long BASE = 1_794_268_800_000_000L;
    private static final long SECOND = 1_000_000L;
    /// Enough for more spans than a scan takes as ranges.
    private static final int LEFT_ROWS = 120;
    /// More than are read whole before the left, in three day partitions.
    private static final int RIGHT_ROWS = 70_000;
    /// One row in this many is in the right that is read whole.
    private static final int FEW = 14;
    /// More than the left may have, and more than a small query may hold.
    private static final int MANY_ROWS = 70_000;
    private static final int[] POOLS = {0, 1, 3, 11};
    private static final String SPAN = "b.ts BETWEEN dateadd('m', -10, a.ts) AND a.ts";
    /// Ends in the wrong order for every other left row.
    private static final String TURNED = "b.ts BETWEEN dateadd('m', CASE WHEN a.i % 2 = 0 THEN 10 ELSE -10 END, a.ts)"
            + " AND a.ts";
    private static final String NOTE = "by key and time span";

    @TempDir
    private static Path root;
    private static Store store;

    @BeforeAll
    static void fill() {
        final TwoSeedRandom random = TwoSeedRandom.of("cdb.spanjoin", "SpanJoinTest");
        store = Store.open(root);
        final String columns = " (ts TIMESTAMP, i LONG, s SYMBOL, k LONG, v VARCHAR, d DOUBLE, f BOOLEAN)";
        for (final String table : List.of("l", "r", "few", "none", "many", "high")) {
            ddl("CREATE TABLE " + table + columns + " TIMESTAMP(ts) PARTITION BY DAY");
        }
        ddl("CREATE TABLE loose" + columns);
        try (final CdbAppender appender = store.appender()) {
            long at = BASE;
            for (int i = 0; i < RIGHT_ROWS; i++) {
                // some rows share an instant
                at += random.nextInt(8) * SECOND;
                row(appender.table("r"), random, i).at(at);
            }
            at = BASE - 3_600 * SECOND;
            for (int i = 0; i < LEFT_ROWS; i++) {
                // on the right's seconds, some before its first row and some after its last
                at += random.nextInt(170) * 25 * SECOND;
                row(appender.table("l"), random, i).at(at);
            }
            for (int i = 0; i < MANY_ROWS; i++) {
                row(appender.table("many"), random, i).at(BASE + i * SECOND);
            }
            appender.flush();
        }
        ddl("INSERT INTO few SELECT * FROM r WHERE i % " + FEW + " = 0");
        ddl("INSERT INTO high SELECT ts, i + " + (MANY_ROWS - 5_000) + ", s, k, v, d, f FROM r");
        ddl("INSERT INTO loose SELECT CASE WHEN i % 7 = 0 THEN NULL ELSE ts END, i, s, k, v, d, f FROM l");
        for (final String table : List.of("l", "r")) {
            ddl("CREATE TABLE " + table + "n (ts TIMESTAMP_NS, i LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
            ddl("INSERT INTO " + table + "n SELECT ts::TIMESTAMP_NS, i, s FROM " + table);
        }
    }

    @AfterAll
    static void close() {
        if (store != null) {
            store.close();
        }
    }

    /// One key of each type, a SYMBOL against a VARCHAR, and several, each with NULL keys and keys only one side has.
    @Test
    void everyKey() {
        for (final String on : List.of("a.s = b.s", "b.k = a.k", "a.v = b.v", "a.d = b.d", "a.s = b.v", "b.s = a.v",
                "a.f = b.f", "a.f = b.f AND a.k = b.k", "a.s = b.s AND a.k = b.k",
                "a.v = b.s AND b.d = a.d AND a.k = b.k")) {
            checkBoth("a.i, b.i, b.ts", "l a", "r b ON " + on + " AND " + SPAN);
        }
    }

    /// Each key by its own rule for NULL, alone and beside others, and ends that may come in either order: for the
    /// left read first and the right, on the calling thread and on a pool.
    @ParameterizedTest
    @ValueSource(strings = {" JOIN ", " LEFT JOIN "})
    void everyKeyByItsRuleForNull(final String word) {
        for (final String keys : List.of("a.s = b.s", "b.k = a.k", "a.v = b.v", "a.d = b.d", "a.s = b.v", "a.f = b.f",
                "a.s = b.s AND a.k = b.k")) {
            for (final String right : List.of("r", "few")) {
                final Plan.Join join = join("SELECT a.i, b.i FROM (SELECT * FROM l WHERE i % 3 < 2) a"
                        + word + right + " b ON " + keys + " AND " + TURNED);
                final int terms = keys.contains(" AND ") ? 2 : 1;
                for (int nullMatches = 1; nullMatches < 1 << terms; nullMatches++) {
                    final Plan.Join named = named(join, nullMatches, (nullMatches & 1) != 0);
                    final ParallelRows.Answer want =
                            ParallelRows.drain(SerialPlans.open(JoinTerms.spelledOut(named), store, NOW));
                    assertThat(want.rows() > 0 || "few".equals(right)).isTrue();
                    for (final int threads : new int[] {0, 3}) {
                        assertThat(byKeyAndSpan(named, threads, "r".equals(right)).differenceFrom(want, false))
                                .as("%s %s pool=%d", right, named.on(), threads).isNull();
                    }
                }
            }
        }
    }

    /// A right with NULL keys only bounds the scan of the left to its NULL keys: they pair when NULL matches NULL, and
    /// when it matches nothing no row does.
    @Test
    void aRightOfNullKeys() {
        final Plan.Join join = join("SELECT a.i, b.i FROM (SELECT * FROM many WHERE d IS NOT NULL) a JOIN"
                + " (SELECT * FROM r WHERE k IS NULL) b ON a.k = b.k AND b.ts BETWEEN dateadd('m', -1, a.ts) AND a.ts");
        assertThat(byKeyAndSpan(join, 3, false).rows()).isZero();
        final Plan.Join named = named(join, 1, false);
        final ParallelRows.Answer want = byKeyAndSpan(named, 0, false);
        assertThat(want.rows()).isPositive();
        // the left's NULL keys alone, paired by their times
        final Plan.Join byTime = join("SELECT a.i, b.i FROM (SELECT * FROM many WHERE d IS NOT NULL AND k IS NULL) a"
                + " JOIN (SELECT * FROM r WHERE k IS NULL) b ON b.ts BETWEEN dateadd('m', -1, a.ts) AND a.ts");
        assertThat(want.differenceFrom(ParallelRows.drain(SerialPlans.open(byTime, store, NOW)), false)).isNull();
    }

    /// `join` by another name for each equality whose bit in `nullMatches` is set, by which NULL matches NULL, and for
    /// its `between` when `symmetric`, by which its ends come in either order.
    private static Plan.Join named(final Plan.Join join, final int nullMatches, final boolean symmetric) {
        final List<Bound> terms = new ArrayList<>();
        Bound.conjuncts(join.on(), terms);
        int key = 0;
        for (int t = 0; t < terms.size(); t++) {
            final Bound.Call term = (Bound.Call) terms.get(t);
            if ("=".equals(term.function()) && (nullMatches >> key++ & 1) != 0) {
                terms.set(t, JoinTerms.nullMatching(term));
            } else if (symmetric && "between".equals(term.function())) {
                terms.set(t, new Bound.Call("between_symmetric", term.args(), CdbType.BOOLEAN));
            }
        }
        return new Plan.Join(join.left(), join.right(), join.kind(), Bound.and(terms), join.rightTimestamp(),
                join.fields());
    }

    /// The rows of `join` run by key and span, its left read first when `leftFirst`.
    private static ParallelRows.Answer byKeyAndSpan(final Plan.Join join, final int threads, final boolean leftFirst) {
        try (final QueryPool pool = QueryPool.of(threads)) {
            final QueryContext ctx = new QueryContext(null, pool);
            final FrameSource left = FrameSource.of(join.left(), store, NOW, ColumnUse.of(join), ctx);
            final FrameSource right = FrameSource.of(join.right(), store, NOW, ColumnUse.of(join), ctx);
            final SpanJoinCursor cursor =
                    new SpanJoinCursor(new ExchangeCursor(left), right, join, KeySpan.of(join), NOW, ctx);
            final ParallelRows.Answer answer = ParallelRows.drain(cursor);
            assertThat(cursor.ranInstead()).isFalse();
            assertThat(cursor.readLeftFirst()).isEqualTo(leftFirst);
            return answer;
        }
    }

    /// Every way to bound the right's time: both ends, in the wrong order for all left rows or for some, one end,
    /// an instant, the sides turned round, several terms together, constants, and conditions beside the span.
    @Test
    void everySpan() {
        for (final String span : List.of(
                "b.ts BETWEEN a.ts AND dateadd('m', -10, a.ts)",
                TURNED,
                "b.ts >= dateadd('h', -1, a.ts) AND b.ts <= a.ts",
                "b.ts > dateadd('h', -1, a.ts) AND b.ts < a.ts",
                "dateadd('h', -1, a.ts) < b.ts AND a.ts >= b.ts",
                "dateadd('h', -1, a.ts) <= b.ts AND a.ts > b.ts",
                "b.ts <= a.ts",
                "a.ts < b.ts",
                "b.ts = a.ts",
                "dateadd('s', -25, a.ts) = b.ts",
                "b.ts > a.ts AND b.ts < a.ts",
                "b.ts BETWEEN dateadd('d', -1, a.ts) AND a.ts AND b.ts > dateadd('h', -2, a.ts)",
                "b.ts BETWEEN '2026-11-10T06:00:00Z' AND '2026-11-10T09:00:00Z'",
                "b.ts BETWEEN dateadd('m', CASE WHEN a.k > 20 THEN NULL ELSE -60 END, a.ts) AND a.ts",
                "b.ts BETWEEN dateadd('M', -1, a.ts) AND dateadd('d', -1, a.ts)",
                SPAN + " AND b.d > a.d",
                SPAN + " AND a.k > 10 AND b.k < 30",
                SPAN + " AND (a.i % 2 = 0 OR b.i % 3 = 0)")) {
            checkBoth("a.i, b.i", "l a", "r b ON a.s = b.s AND " + span);
        }
    }

    /// The span in the `WHERE` of an inner join, alone, beside other terms, and with the key there too.
    @Test
    void aSpanInTheWhere() {
        for (final String where : List.of(SPAN, SPAN + " AND b.d > a.d", "a.k > 10 AND b.k < 30 AND " + SPAN,
                "b.ts > a.ts AND b.ts < dateadd('m', 30, a.ts)", SPAN + " AND a.k = b.k")) {
            final String sql = "SELECT a.i, b.i, b.v FROM l a JOIN r b ON a.s = b.s WHERE " + where;
            assertThat(explain(sql)).as(sql).contains(NOTE).contains("decided with the join's condition");
            check(sql);
        }
        final String split = "SELECT a.i, b.i FROM l a JOIN r b ON a.s = b.s AND b.ts <= a.ts"
                + " WHERE b.ts >= dateadd('m', -10, a.ts)";
        assertThat(explain(split)).contains(NOTE);
        check(split);
        // above a left join the term drops the padded rows, so it stays there
        check("SELECT a.i, b.i FROM l a LEFT JOIN r b ON a.s = b.s WHERE " + SPAN);
    }

    /// Whatever is read above the join: nothing, texts, every column, groups, a LIMIT, another join.
    @Test
    void whateverReadsIt() {
        final String from = " FROM l a JOIN r b ON a.s = b.s AND " + SPAN;
        for (final String sql : List.of("SELECT count()" + from, "SELECT *" + from, "SELECT b.v, a.v" + from,
                "SELECT a.i, max(b.d), min(b.ts), count()" + from + " GROUP BY a.i ORDER BY a.i",
                "SELECT a.i, b.i" + from + " LIMIT 7", "SELECT a.i, b.i" + from + " LIMIT -7",
                "SELECT a.i, b.i, c.i" + from + " JOIN r c ON c.s = a.s AND c.ts BETWEEN b.ts AND a.ts",
                "SELECT a.i, b.i FROM (SELECT * FROM l WHERE k > 20) a LEFT JOIN (SELECT ts, s, i FROM r WHERE d > 3) b"
                        + " ON a.s = b.s AND " + SPAN)) {
            assertThat(explain(sql)).as(sql).contains(NOTE);
            check(sql);
        }
    }

    /// A left that is no table read by frames: cut by a LIMIT, sorted the other way, grouped.
    @Test
    void aLeftOfAnyKind() {
        for (final String left : List.of("(SELECT * FROM l LIMIT 40) a", "(SELECT * FROM l ORDER BY ts DESC) a",
                "(SELECT s, max(ts) AS ts, count() AS i FROM l GROUP BY s ORDER BY s) a", "none a")) {
            checkBoth("a.i, b.i", left, "r b ON a.s = b.s AND " + SPAN);
        }
    }

    /// A left row without a time asks for no right row: none in an inner join, a padded one in a left join.
    @Test
    void aTimeThatIsNull() {
        checkBoth("a.i, b.i", "loose a", "r b ON a.s = b.s AND " + SPAN);
        checkBoth("a.i, b.i", "loose a", "r b ON a.s = b.s AND b.ts >= a.ts");
        checkBoth("a.i, b.i", "loose a", "r b ON a.s = b.s AND b.ts = a.ts");
    }

    /// An empty right, or one no row of which is in a span.
    @Test
    void nothingToPair() {
        checkBoth("a.i, b.i", "l a", "none b ON a.s = b.s AND " + SPAN);
        checkBoth("a.i, b.i", "l a", "r b ON a.s = b.s AND b.ts > dateadd('d', 300, a.ts)");
        checkBoth("a.i, b.i", "l a", "(SELECT * FROM r WHERE i < 0) b ON a.s = b.s AND " + SPAN);
    }

    /// Nanoseconds on both sides; a span across the two units is not taken, and answers the same.
    @Test
    void nanoseconds() {
        checkBoth("a.i, b.i, b.ts", "ln a", "rn b ON a.s = b.s AND b.ts BETWEEN a.ts - 600000000000 AND a.ts");
        final String mixed = "SELECT a.i, b.i FROM ln a JOIN r b ON a.s = b.s AND b.ts >= a.ts AND b.ts <= a.ts";
        assertThat(explain(mixed)).doesNotContain(NOTE);
        check(mixed);
    }

    /// Ranges of the right's own, which the spans then do not replace.
    @Test
    void aRightOfSeveralRanges() {
        checkBoth("a.i, b.i", "l a", "(SELECT * FROM r WHERE ts < '2026-11-10T05:00:00Z'"
                + " OR ts > '2026-11-11T05:00:00Z') b ON a.s = b.s AND b.ts BETWEEN dateadd('h', -5, a.ts) AND a.ts");
    }

    /// A left of more rows than the join holds, all of a table or what a filter and a LIMIT keep: the right is read
    /// first, and the left streams.
    @Test
    void aLeftOfTooManyRows() {
        for (final String left : List.of("many a", "(SELECT * FROM many WHERE i >= 0) a",
                "(SELECT * FROM many LIMIT 69000) a")) {
            final String right = "(SELECT * FROM r WHERE i % 1000 = 3) b ON a.s = b.s AND " + SPAN;
            assertThat(way("SELECT count() FROM " + left + " JOIN " + right)).as(left).isEqualTo("right first");
            check("SELECT a.i, b.i, b.v FROM " + left + " JOIN " + right);
            check("SELECT count(), sum(b.i) FROM " + left + " JOIN " + right);
            check("SELECT a.i, b.i FROM " + left + " LEFT JOIN " + right);
        }
    }

    /// The left is read first when the right is much larger; a small right, or one not much larger, comes first.
    @Test
    void theSmallerSideComesFirst() {
        for (final String left : List.of("l a", "(SELECT * FROM l LIMIT 90) a")) {
            assertThat(way("SELECT count() FROM " + left + " JOIN r b ON a.s = b.s AND " + SPAN))
                    .isEqualTo("left first");
            assertThat(way("SELECT count() FROM " + left + " JOIN few b ON a.s = b.s AND " + SPAN))
                    .isEqualTo("right first");
        }
        for (final String left : List.of("(SELECT * FROM many WHERE i < 30000) a",
                "(SELECT * FROM many LIMIT 30000) a")) {
            final String sql = "SELECT count(), sum(b.i) FROM " + left + " JOIN r b ON a.s = b.s AND b.ts = a.ts";
            assertThat(way(sql)).isEqualTo("right first");
            checkAgainst(sql, "SELECT count(), sum(b.i) FROM " + left + " JOIN r b ON a.ts = b.ts WHERE a.s = b.s");
        }
    }

    /// The keys of the right bound the scan of a filtered left that is read before it, in an inner join only, and NULL
    /// keys and a right without a key still pair as they should.
    @Test
    void theRightKeysBoundAFilteredLeft() {
        final String left = "SELECT a.i, b.i FROM (SELECT * FROM many WHERE d IS NOT NULL) a";
        final String on = " b ON a.i = b.i AND b.ts >= a.ts";
        final String right = " JOIN (SELECT * FROM r WHERE i < 500)";
        assertThat(leftRowsRead(left + right + on)).isPositive().isLessThan(MANY_ROWS / 10);
        assertThat(leftRowsRead(left + " LEFT" + right + on)).isGreaterThan(MANY_ROWS / 2);
        // a right without a filter: unless its keys come first, the left has too many rows to be held
        final String paired = left + " JOIN high b ON a.i = b.i";
        // about half of the pairs of a key are in it
        final String cut = "b.ts BETWEEN dateadd('h', -16, a.ts) AND a.ts";
        final String high = paired + " AND " + cut;
        assertThat(leftRowsRead(high)).isPositive().isLessThan(MANY_ROWS / 10);
        assertThat(way(high)).isEqualTo("left first");
        // paired by the key alone and filtered: testing every pair of the two would take minutes
        checkAgainst(high, paired + " WHERE " + cut);
        for (final String sql : List.of(left + right + on, left + " LEFT" + right + on,
                left + " JOIN (SELECT * FROM r WHERE i < 0)" + on,
                left + " JOIN (SELECT * FROM r WHERE k IS NULL AND i % 100 < 9) b ON a.k = b.k AND b.ts = a.ts")) {
            assertThat(explain(sql)).as(sql).contains(NOTE);
            checkAgainst(sql, sql);
        }
    }

    /// An error while the left is read comes again when the join is asked for more, and no row does.
    @Test
    void anErrorStays() {
        final Plan.Join join = join("SELECT a.i, b.i FROM l a LEFT JOIN r b ON a.s = b.s AND " + SPAN);
        final Error error = new StackOverflowError("a test");
        final Cursor left = new Cursor() {
            private boolean failed;

            @Override
            public List<Field> fields() {
                return join.left().fields();
            }

            @Override
            public Page next() {
                if (!failed) {
                    failed = true;
                    throw error;
                }
                return null;
            }

            @Override
            public void close() {
                // it holds nothing
            }
        };
        try (final QueryPool pool = QueryPool.of(0)) {
            final QueryContext ctx = new QueryContext(null, pool);
            final FrameSource right = FrameSource.of(join.right(), store, NOW, ColumnUse.of(join), ctx);
            try (final Cursor cursor = new SpanJoinCursor(left, right, join, SpanJoinCursor.spanOf(join), NOW, ctx)) {
                for (int i = 0; i < 3; i++) {
                    assertThatThrownBy(cursor::next).isSameAs(error);
                }
            }
        }
    }

    /// A right ordered newest first is not searched as if it rose, whatever gives it that order.
    @Test
    void aRightThatFalls() {
        for (final String right : List.of("(SELECT * FROM r ORDER BY ts DESC)",
                "(SELECT * FROM r ORDER BY ts DESC LIMIT 900)", "(SELECT * FROM r ORDER BY d)",
                "(SELECT ts, i, s FROM (SELECT * FROM r ORDER BY ts DESC))")) {
            for (final String word : List.of(" JOIN ", " LEFT JOIN ")) {
                final String sql = "SELECT a.i, b.i FROM l a" + word + right + " b ON a.s = b.s AND " + SPAN;
                assertThat(explain(sql)).as(sql).doesNotContain(NOTE);
                check(sql);
            }
        }
    }

    /// However little memory a query has, it answers where the join of before did, and gives all back.
    @Test
    void answersWhereverTheJoinBeforeDid() {
        for (final String sql : List.of(
                "SELECT count() FROM l a LEFT JOIN many b ON a.s = b.s AND b.ts <= a.ts",
                "SELECT count() FROM l a JOIN many b ON a.s = b.s WHERE b.ts <= a.ts",
                "SELECT count() FROM many a JOIN (SELECT * FROM r WHERE i % 50 = 0) b ON a.s = b.s"
                        + " WHERE b.ts = a.ts")) {
            final Plan plan = ParallelRows.plan(store, sql, NOW);
            int before = 0;
            for (long bytes = 1L << 19; bytes <= 1L << 24; bytes += bytes / 2) {
                final QueryMemory.Budget budget = new QueryMemory.Budget(bytes);
                if (fits(budget, () -> ParallelRows.drain(SerialPlans.open(plan, store, NOW)))) {
                    before++;
                    assertThat(fits(budget, () -> answer(plan, 3))).as("%s bytes=%d", sql, bytes).isTrue();
                }
            }
            assertThat(before).as(sql).isPositive();
        }
    }

    /// A query that failed for memory fails again when it is asked for more, and gives no row.
    @Test
    void aFailureStays() {
        final Plan plan = ParallelRows.plan(store, "SELECT a.i, b.v FROM l a LEFT JOIN many b ON a.s = b.s AND "
                + "b.ts <= a.ts", NOW);
        QueryMemory.scoped(new QueryMemory.Budget(1L << 16), () -> {
            try (final QueryPool pool = QueryPool.of(3);
                    final Cursor cursor = Executor.open(plan, store, NOW, new QueryContext(null, pool))) {
                for (int i = 0; i < 3; i++) {
                    assertThatThrownBy(cursor::next).isInstanceOf(CdbException.class);
                }
            }
            return null;
        });
    }

    /// A right that a small query cannot hold whole is answered from the rows in the spans; all it held is given back.
    @Test
    void holdsOnlyTheRowsInTheSpans() {
        final String sql = "SELECT a.i, b.i, b.v FROM (SELECT * FROM l WHERE i < 20) a JOIN many b ON a.s = b.s AND "
                + SPAN;
        final Plan plan = ParallelRows.plan(store, sql, NOW);
        final ParallelRows.Answer want =
                ParallelRows.drain(SerialPlans.open(JoinTerms.spelledOut(plan), store, NOW));
        QueryMemory.scoped(new QueryMemory.Budget(1L << 20), () -> {
            assertThat(answer(plan, 3).differenceFrom(want, false)).isNull();
            assertThat(QueryMemory.current().heldBytes()).isZero();
            assertThatThrownBy(() -> ParallelRows.drain(SerialPlans.open(plan, store, NOW)))
                    .isInstanceOf(CdbException.class);
            return null;
        });
    }

    /// A left that fails is the query's failure, unless an inner join's right has no row: it then reads no left one.
    @Test
    void aLeftThatFails() {
        for (final String cut : List.of("", " LIMIT 1000")) {
            // a text read as an instant fails where it is none
            final String from = "SELECT a.i, a.u, b.i FROM (SELECT i, s, ts, v = ts AS u FROM l" + cut + ") a ";
            final String on = " b ON a.s = b.s AND " + SPAN;
            check(from + "JOIN none" + on);
            for (final String join : List.of("JOIN r", "LEFT JOIN r", "LEFT JOIN none")) {
                final Plan plan = ParallelRows.plan(store, from + join + on, NOW);
                assertThat(Executor.explain(plan, store, NOW)).contains(NOTE);
                for (final int threads : POOLS) {
                    assertThatThrownBy(() -> answer(plan, threads)).as(join).isInstanceOf(CdbException.class);
                }
            }
        }
    }

    /// A query cancelled between two pages stops at the next one.
    @Test
    void cancelIsSeen() {
        final Plan plan = ParallelRows.plan(store, "SELECT * FROM l a JOIN r b ON a.s = b.s AND b.ts < a.ts", NOW);
        try (final QueryPool pool = QueryPool.of(3)) {
            final CdbCancel cancel = new CdbCancel();
            try (final Cursor cursor = Executor.open(plan, store, NOW, new QueryContext(cancel, pool))) {
                assertThat(cursor.next()).isNotNull();
                cancel.cancel();
                assertThatThrownBy(cursor::next).isInstanceOf(CdbException.class);
            }
        }
    }

    /// The plan says when a join is run so, and keeps its words for those that are not: no key, no span, a key whose
    /// types differ, a right that is no table.
    @Test
    void explainNamesTheWay() {
        final String inner = explain("SELECT count() FROM l a JOIN r b ON a.s = b.s AND " + SPAN);
        assertThat(inner).contains("parallel over frames, " + NOTE).contains("any other right read whole first");
        assertThat(explain("SELECT count() FROM l a LEFT JOIN r b ON a.s = b.s AND " + SPAN))
                .contains(NOTE);
        for (final String join : List.of("r b ON " + SPAN, "r b ON a.s = b.s AND b.d > a.d",
                "r b ON a.k = b.d AND " + SPAN, "loose b ON a.s = b.s AND " + SPAN,
                "(SELECT s, max(ts) AS ts FROM r GROUP BY s) b ON a.s = b.s AND " + SPAN)) {
            final String sql = "SELECT count() FROM l a JOIN " + join;
            assertThat(explain(sql)).as(sql).doesNotContain(NOTE);
            check(sql);
        }
    }

    private static CdbAppender row(final CdbAppender row, final TwoSeedRandom random, final long i) {
        row.longColumn("i", i);
        if (!random.percent(5)) {
            row.stringColumn("s", "s" + random.nextInt(8));
        }
        if (!random.percent(5)) {
            row.longColumn("k", random.nextInt(40));
        }
        if (!random.percent(5)) {
            row.stringColumn("v", "s" + random.nextInt(10));
        }
        if (!random.percent(5)) {
            final double d = random.nextInt(8);
            row.doubleColumn("d", d == 0.0 && random.nextBoolean() ? -0.0 : d);
        }
        if (!random.percent(5)) {
            row.booleanColumn("f", random.nextBoolean());
        }
        return row;
    }

    private static void ddl(final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    /// The inner and the left join of `left` and `right`, both run by key and span.
    private static void checkBoth(final String columns, final String left, final String right) {
        for (final String word : List.of(" JOIN ", " LEFT JOIN ")) {
            final String sql = "SELECT " + columns + " FROM " + left + word + right;
            assertThat(explain(sql)).as(sql).contains(NOTE);
            check(sql);
        }
    }

    /// The query, with the large right and with the small one, at every pool size against every pair tested on one
    /// thread.
    private static void check(final String sql) {
        checkOne(sql);
        final String few = sql.replaceAll("\\br\\b", "few");
        if (!few.equals(sql)) {
            checkOne(few);
        }
    }

    private static void checkOne(final String sql) {
        checkAgainst(sql, sql);
    }

    /// The query at every pool size against what `reference` answers on one thread, without the join under test: with
    /// its conditions spelled out when the query runs by key and span, whose answer for a NULL is its own.
    private static void checkAgainst(final String sql, final String reference) {
        final Plan plan = ParallelRows.plan(store, sql, NOW);
        final Plan asked = ParallelRows.plan(store, reference, NOW);
        final ParallelRows.Answer want = ParallelRows.drain(SerialPlans.open(
                Executor.explain(plan, store, NOW).contains(NOTE) ? JoinTerms.spelledOut(asked) : asked, store, NOW));
        for (final int threads : POOLS) {
            assertThat(answer(plan, threads).differenceFrom(want, false)).as("%s pool=%d", sql, threads).isNull();
        }
    }

    private static ParallelRows.Answer answer(final Plan plan, final int threads) {
        try (final QueryPool pool = QueryPool.of(threads)) {
            return ParallelRows.drain(Executor.open(plan, store, NOW, new QueryContext(null, pool)));
        }
    }

    /// The query's one join.
    private static Plan.Join join(final String sql) {
        Plan plan = ParallelRows.plan(store, sql, NOW);
        while (!(plan instanceof Plan.Join)) {
            plan = plan instanceof final Plan.Project p ? p.child() : ((Plan.Aggregate) plan).child();
        }
        return (Plan.Join) plan;
    }

    /// The rows the left's frames give after the query's one join ran over them.
    private static int leftRowsRead(final String sql) {
        final Plan.Join join = join(sql);
        try (final QueryPool pool = QueryPool.of(0)) {
            final QueryContext ctx = new QueryContext(null, pool);
            final FrameSource left = FrameSource.of(join.left(), store, NOW, ColumnUse.of(join), ctx);
            final FrameSource right = FrameSource.of(join.right(), store, NOW, ColumnUse.of(join), ctx);
            try (final Cursor cursor = new SpanJoinCursor(new ExchangeCursor(left), right, join,
                    SpanJoinCursor.spanOf(join), NOW, ctx)) {
                assertThat(cursor.next()).isNotNull();
                int rows = 0;
                for (int f = 0; f < left.frames(); f++) {
                    try (final Cursor frame = left.open(f)) {
                        for (Page page = frame.next(); page != null; page = frame.next()) {
                            rows += page.size;
                        }
                    }
                }
                return rows;
            }
        }
    }

    /// How the query's one join ran.
    private static String way(final String sql) {
        final Plan plan = join(sql);
        try (final QueryPool pool = QueryPool.of(3);
                final Cursor cursor = Executor.open(plan, store, NOW, new QueryContext(null, pool))) {
            cursor.next();
            final SpanJoinCursor join = (SpanJoinCursor) cursor;
            return join.ranInstead() ? "instead" : join.readLeftFirst() ? "left first" : "right first";
        }
    }

    private static boolean fits(final QueryMemory.Budget budget, final Runnable query) {
        return QueryMemory.scoped(budget, () -> {
            try {
                query.run();
                return true;
            } catch (final CdbException e) {
                if (!e.isOverMemory() && !e.isMemoryBusy()) {
                    throw e;
                }
                return false;
            }
        });
    }

    private static String explain(final String sql) {
        return Executor.explain(ParallelRows.plan(store, sql, NOW), store, NOW);
    }
}
