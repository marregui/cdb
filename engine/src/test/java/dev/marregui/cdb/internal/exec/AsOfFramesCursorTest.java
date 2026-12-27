package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.ColumnUse;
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

/// [AsOfFramesCursor] answers what [AsOfJoinCursor] answers over the same two inputs: the same rows, in the same order,
/// the same bits, at every pool size. The left table's three day partitions cut into five frames, some inside a
/// partition. Random values from two seeds printed per run; replay with `-Dcdb.asof.seed0=<n> -Dcdb.asof.seed1=<n>`.
class AsOfFramesCursorTest {

    /// 2026-11-16T12:00:00Z.
    private static final long NOW = 1_794_830_400_000_000L;
    /// 2026-11-10T00:00:00Z, the first day partition of both tables.
    private static final long BASE = 1_794_268_800_000_000L;
    private static final long DAY = 86_400_000_000L;
    private static final long SECOND = 1_000_000L;
    private static final int[] DAY_ROWS = {66_000, 5, 65_540};
    private static final int RIGHT_ROWS = 5_000;
    private static final int[] POOLS = {0, 1, 3, 11};
    /// Holds the pages the join itself needs, and not the right side beside them.
    private static final long SMALL_BYTES = 4L << 20;

    @TempDir
    private static Path root;
    private static Store store;

    @BeforeAll
    static void fill() {
        final TwoSeedRandom random = TwoSeedRandom.of("cdb.asof", "AsOfFramesCursorTest");
        store = Store.open(root);
        for (final String table : new String[] {"l", "r"}) {
            ddl("CREATE TABLE " + table + " (ts TIMESTAMP, s SYMBOL, k LONG, v VARCHAR, d DOUBLE, i LONG) "
                    + "TIMESTAMP(ts) PARTITION BY DAY");
        }
        ddl("CREATE TABLE n (ts TIMESTAMP_NS, s SYMBOL, i LONG) TIMESTAMP(ts) PARTITION BY DAY");
        final StringBuilder nanos = new StringBuilder("INSERT INTO n VALUES ");
        try (final CdbAppender appender = store.appender()) {
            long i = 0;
            for (int day = 0; day < DAY_ROWS.length; day++) {
                for (int j = 0; j < DAY_ROWS[day]; j++) {
                    // two rows a second
                    row(appender.table("l"), random, i++, 40).at(BASE + day * DAY + j / 2 * SECOND);
                }
            }
            // on the left's seconds, one in four at the time before it; some before the left's first row, some after
            // its last one
            long at = BASE - 1_000 * SECOND;
            for (int j = 0; j < RIGHT_ROWS; j++) {
                at += random.nextInt(4) * 45 * SECOND;
                row(appender.table("r"), random, j, 50).at(at);
                nanos.append(j == 0 ? "(" : ", (").append(at * 1_000 + random.nextInt(3) * 500 - 500).append(", 's")
                        .append(random.nextInt(9)).append("', ").append(j).append(')');
            }
            appender.flush();
        }
        ddl(nanos.toString());
    }

    @AfterAll
    static void close() {
        if (store != null) {
            store.close();
        }
    }

    /// No key, one key of each type, and several, each with NULL keys and with keys only one side has.
    @Test
    void matchesTheMergeByEveryKey() {
        for (final String on : new String[] {"", "ON (s)", "ON (k)", "ON (v)", "ON (d)", "ON (s, k)", "ON (v, d, s)",
                "ON a.s = b.v", "ON a.v = b.s"}) {
            check("SELECT * FROM l a ASOF JOIN r b " + on);
        }
    }

    /// Projections that read no right column, no text of it, and only text, over a filtered left and right.
    @Test
    void matchesTheMergeWhateverIsRead() {
        for (final String columns : new String[] {"a.i", "a.i, b.i, b.d", "b.k, b.ts", "a.v, b.s", "b.v, a.d"}) {
            check("SELECT " + columns + " FROM l a ASOF JOIN r b ON (s)");
            check("SELECT " + columns + " FROM (SELECT * FROM l WHERE k > 10) a ASOF JOIN (SELECT * FROM r WHERE d > 3)"
                    + " b ON (s)");
        }
        check("SELECT a.i, b.i FROM l a ASOF JOIN (SELECT * FROM r WHERE i < 0) b ON (s)");
    }

    /// A match exactly as old as the tolerance counts, an older one does not.
    @Test
    void matchesTheMergeWithinATolerance() {
        for (final String tolerance : new String[] {"1U", "45s", "10m", "1d"}) {
            check("SELECT a.i, b.i, b.ts FROM l a ASOF JOIN r b TOLERANCE " + tolerance);
            check("SELECT a.i, b.i, b.v FROM l a ASOF JOIN r b ON (s) TOLERANCE " + tolerance);
        }
    }

    /// Microseconds on one side and nanoseconds on the other, either way round, and nanoseconds on both.
    @Test
    void matchesTheMergeAcrossTimestampUnits() {
        for (final String tables : new String[] {"l a ASOF JOIN n b", "n a ASOF JOIN r b", "n a ASOF JOIN n b"}) {
            check("SELECT a.ts, a.i, b.ts, b.i FROM " + tables + " ON (s)");
            check("SELECT a.i, b.i FROM " + tables + " TOLERANCE 45s");
        }
    }

    /// The frames run unless the right side has too many rows, or no room: then the merge answers, over the rows read
    /// and the rest.
    @Test
    void mergesWhenTheRightIsTooLarge() {
        assertThat(joined("SELECT * FROM l a ASOF JOIN r b ON (s)")).isFalse();
        assertThat(joined("SELECT * FROM (SELECT * FROM l WHERE ts < '2026-11-10T00:01') a ASOF JOIN l b ON (s)"))
                .isTrue();
        assertThat(QueryMemory.scoped(new QueryMemory.Budget(SMALL_BYTES),
                () -> joined("SELECT * FROM l a ASOF JOIN (SELECT * FROM l LIMIT 60000) b ON (s)"))).isTrue();
    }

    /// A query cancelled between two pages stops at the next one.
    @Test
    void cancelIsSeenBetweenPages() {
        final Plan.AsOfJoin join = join("SELECT * FROM l a ASOF JOIN r b ON (s)");
        try (final QueryPool pool = QueryPool.of(3)) {
            final CdbCancel cancel = new CdbCancel();
            try (final Cursor cursor = frames(join, SerialPlans.open(join.right(), store, NOW),
                    new QueryContext(cancel, pool))) {
                assertThat(cursor.next()).isNotNull();
                cancel.cancel();
                assertThatThrownBy(cursor::next).isInstanceOf(CdbException.class);
            }
        }
    }

    /// A failure of the right side behind the left's last time is never met, as the merge does not read that far; one
    /// before it is the query's.
    @Test
    void rightFailsOnlyWhereALeftRowNeedsIt() {
        final Plan.AsOfJoin join = join("SELECT * FROM l a ASOF JOIN r b ON (s)");
        final Plan.AsOfJoin early = join("SELECT * FROM (SELECT * FROM l WHERE ts < '2026-11-10T00:01') a "
                + "ASOF JOIN r b ON (s)");
        try (final QueryPool pool = QueryPool.of(3)) {
            final QueryContext context = new QueryContext(null, pool);
            final FailingAfterAPage behind = new FailingAfterAPage(SerialPlans.open(early.right(), store, NOW));
            final AsOfFramesCursor cursor = frames(early, behind, context);
            assertThat(ParallelRows.drain(cursor).differenceFrom(serial(early), false)).isNull();
            assertThat(cursor.merged()).isTrue();
            assertThat(behind.closed).isTrue();

            final FailingAfterAPage needed = new FailingAfterAPage(SerialPlans.open(join.right(), store, NOW));
            assertThatThrownBy(() -> ParallelRows.drain(frames(join, needed, context)))
                    .isInstanceOf(CdbException.class).hasMessageContaining("right side failed");
            assertThat(needed.closed).isTrue();
        }
    }

    /// A query cancelled before its first row stops there, and gives back both sides.
    @Test
    void cancelIsSeenWhileTheRightIsRead() {
        final Plan.AsOfJoin join = join("SELECT * FROM l a ASOF JOIN r b ON (s)");
        try (final QueryPool pool = QueryPool.of(1)) {
            final CdbCancel cancel = new CdbCancel();
            final FailingAfterAPage right = new FailingAfterAPage(SerialPlans.open(join.right(), store, NOW));
            try (final Cursor cursor = frames(join, right, new QueryContext(cancel, pool))) {
                cancel.cancel();
                assertThatThrownBy(cursor::next).isInstanceOf(CdbException.class);
            }
            assertThat(right.closed).isTrue();
        }
    }

    /// The plan names the way the join runs.
    @Test
    void explainNamesTheWay() {
        assertThat(explain("SELECT * FROM l a ASOF JOIN r b")).contains("parallel over frames, right read first");
        assertThat(explain("SELECT * FROM (SELECT * FROM l LIMIT 5) a ASOF JOIN r b"))
                .contains("-- serial timestamp merge");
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
            final double d = random.nextInt(keys / 5);
            row.doubleColumn("d", d == 0.0 && random.nextBoolean() ? -0.0 : d);
        }
        return row;
    }

    private static void ddl(final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    /// The query at every pool size against the merge.
    private static void check(final String sql) {
        final Plan plan = ParallelRows.plan(store, sql, NOW);
        final ParallelRows.Answer want = serial(plan);
        for (final int threads : POOLS) {
            try (final QueryPool pool = QueryPool.of(threads)) {
                final Cursor got = Executor.open(plan, store, NOW, new QueryContext(null, pool));
                assertThat(ParallelRows.drain(got).differenceFrom(want, false)).as("%s pool=%d", sql, threads).isNull();
            }
        }
    }

    /// Whether the query's join ended as the merge, its rows checked against it.
    private static boolean joined(final String sql) {
        final Plan.AsOfJoin join = join(sql);
        try (final QueryPool pool = QueryPool.of(3)) {
            final AsOfFramesCursor cursor = frames(join, SerialPlans.open(join.right(), store, NOW),
                    new QueryContext(null, pool));
            assertThat(ParallelRows.drain(cursor).differenceFrom(serial(join), false)).as(sql).isNull();
            return cursor.merged();
        }
    }

    private static ParallelRows.Answer serial(final Plan plan) {
        return ParallelRows.drain(SerialPlans.open(plan, store, NOW));
    }

    private static AsOfFramesCursor frames(
            final Plan.AsOfJoin join,
            final Cursor right,
            final QueryContext context
    ) {
        final boolean[] used = new boolean[join.fields().size()];
        Arrays.fill(used, true);
        return new AsOfFramesCursor(FrameSource.of(join.left(), store, NOW, ColumnUse.of(join), context), right, join,
                used);
    }

    private static Plan.AsOfJoin join(final String sql) {
        Plan plan = ParallelRows.plan(store, sql, NOW);
        while (plan instanceof Plan.Project p) {
            plan = p.child();
        }
        return (Plan.AsOfJoin) plan;
    }

    private static String explain(final String sql) {
        final ParallelRows.Answer answer = serialExplain("EXPLAIN " + sql);
        return String.join("\n", answer.texts()[0]);
    }

    private static ParallelRows.Answer serialExplain(final String sql) {
        try (final QueryPool pool = QueryPool.of(0)) {
            return ParallelRows.drain(Executor.open(ParallelRows.plan(store, sql, NOW), store, NOW,
                    new QueryContext(null, pool)));
        }
    }

    /// The first page of a cursor, then a failure.
    private static final class FailingAfterAPage implements Cursor {

        private final Cursor rows;
        private boolean closed;
        private boolean read;

        FailingAfterAPage(final Cursor rows) {
            this.rows = rows;
        }

        @Override
        public List<Field> fields() {
            return rows.fields();
        }

        @Override
        public Page next() {
            if (read) {
                throw new CdbException("right side failed", -1);
            }
            read = true;
            return rows.next();
        }

        @Override
        public void close() {
            closed = true;
            rows.close();
        }
    }
}
