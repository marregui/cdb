package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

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
import static org.assertj.core.api.Assertions.catchThrowable;

/// The join on keys and a span of time ([SpanJoinCursor]) over a left given row by row: one that fails, one without
/// frames, one without rows, and one at the end of time.
class SpanJoinEdgeTest {

    /// 2026-11-16T12:00:00Z.
    private static final long NOW = 1_794_830_400_000_000L;
    /// 2026-11-10T00:00:00Z.
    private static final long BASE = 1_794_268_800_000_000L;
    private static final long SECOND = 1_000_000L;
    private static final int SMALL_ROWS = 50;
    private static final int BIG_ROWS = SpanJoinCursor.MOST_ROWS_HELD + 4_000;
    /// As many as are held whatever the left: enough for a budget to hold them for one join and not for the other.
    private static final int HELD_ROWS = SpanJoinCursor.MOST_ROWS_HELD - 4_000;
    private static final int KEYS = 10;
    private static final List<String> RIGHTS = List.of("small", "big");

    @TempDir
    private static Path root;
    private static Store store;

    /// Writes the left `l`, whose rows each test gives itself, and the rights `small`, `held` and `big`, a row a
    /// second with ten keys in turn; `big` has more rows than are held before the left is read.
    @BeforeAll
    static void fill() {
        store = Store.open(root);
        for (final String table : List.of("l", "small", "big")) {
            ddl("CREATE TABLE " + table + " (ts TIMESTAMP, i LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
        }
        try (final CdbAppender appender = store.appender()) {
            for (int i = 0; i < BIG_ROWS; i++) {
                if (i < SMALL_ROWS) {
                    appender.table("small").longColumn("i", i).stringColumn("s", key(i)).at(BASE + i * SECOND);
                }
                appender.table("big").longColumn("i", i).stringColumn("s", key(i)).at(BASE + i * SECOND);
            }
            appender.flush();
        }
        ddl("CREATE TABLE held (ts TIMESTAMP, i LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
        ddl("INSERT INTO held SELECT * FROM big WHERE i < " + HELD_ROWS);
    }

    @AfterAll
    static void close() {
        if (store != null) {
            store.close();
        }
    }

    /// A left whose frames cannot be had fails the join with its own failure, an exception or an Error, and again at
    /// every later `next`.
    @Test
    void aFailedLeftFailsEveryNext() {
        for (final String right : RIGHTS) {
            for (final Throwable failure : List.of(new CdbException("cannot read frames", -1),
                    new AssertionError("frames"))) {
                final Plan.Join join = join(" JOIN ", right, "b.ts <= a.ts");
                final Left left = new Left(join.left().fields(), () -> {
                    if (failure instanceof final Error e) {
                        throw e;
                    }
                    throw (RuntimeException) failure;
                });
                try (final Cursor cursor = open(left, join, null)) {
                    for (int i = 0; i < 3; i++) {
                        assertThat(catchThrowable(cursor::next)).as("%s, next %d", right, i).isSameAs(failure);
                    }
                }
                assertThat(left.closes).isOne();
            }
        }
    }

    /// A query cancelled before the right is read says so: it is no lack of memory, which another join would answer.
    @Test
    void aCancelledRightIsNoLackOfMemory() {
        final CdbCancel cancel = new CdbCancel();
        final Plan.Join join = join(" JOIN ", "small", "b.ts <= a.ts");
        final Left left = new Left(join.left().fields(), () -> {
            cancel.cancel();
            return null;
        });
        try (final SpanJoinCursor cursor = open(left, join, cancel)) {
            final Throwable thrown = catchThrowable(cursor::next);
            assertThat(thrown).isInstanceOf(CdbException.class);
            assertThat(((CdbException) thrown).isOverMemory()).isFalse();
            assertThat(catchThrowable(cursor::next)).isSameAs(thrown);
            assertThat(cursor.ranInstead()).isFalse();
        }
    }

    /// A left without frames gives the join none either, and its rows through `next`: the pairs of each left row in
    /// time order, a left join's unpaired row with NULL.
    @Test
    void aLeftWithoutFramesIsReadByRow() {
        for (final String word : List.of(" JOIN ", " LEFT JOIN ")) {
            final Plan.Join join = join(word, "small", "b.ts <= a.ts");
            try (final SpanJoinCursor cursor = open(few(join), join, null)) {
                assertThat(cursor.frames()).isNull();
                assertThat(pairs(cursor, join)).isEqualTo(fewPairs(word));
            }
        }
    }

    /// With too little memory for the right's rows another join runs instead, which gives the same rows; with less
    /// still, the query fails for memory, and never with fewer rows.
    @Test
    void anotherJoinRunsInLittleMemory() {
        for (final String word : List.of(" JOIN ", " LEFT JOIN ")) {
            final Plan.Join join = join(word, "held", "b.ts <= a.ts");
            int instead = 0;
            for (long bytes = 1L << 16; bytes <= 1L << 24; bytes += bytes / 8) {
                final QueryMemory.Budget budget = new QueryMemory.Budget(bytes);
                instead += QueryMemory.scoped(budget, () -> {
                    try (final SpanJoinCursor cursor = open(few(join), join, null)) {
                        assertThat(pairs(cursor, join)).isEqualTo(fewPairs(word));
                        return cursor.ranInstead() ? 1 : 0;
                    } catch (final CdbException e) {
                        assertThat(e.isOverMemory()).isTrue();
                        return 0;
                    }
                });
            }
            assertThat(instead).as(word).isPositive();
        }
    }

    /// Nothing is later than the last instant there is: a span that starts after it is empty, not wrapped round.
    @Test
    void nothingFollowsTheLastInstant() {
        for (final String right : RIGHTS) {
            final Plan.Join join = join(" LEFT JOIN ", right, "b.ts > a.ts");
            final Cursor left = RowsFakes.cursor(join.left().fields(), 1, 1,
                    _ -> row(join.left().fields(), Long.MAX_VALUE, 7L, "s1"));
            try (final SpanJoinCursor cursor = open(left, join, null)) {
                assertThat(pairs(cursor, join)).as(right).containsExactly("7-null");
            }
        }
    }

    /// A left held before the right's rows, of which ten ask for all of them: with too little memory for either another
    /// join gives the same rows, and with less still the query fails for memory.
    @Test
    void anotherJoinRunsAfterTheLeftWasHeld() {
        final int rows = 16;
        for (final String word : List.of(" JOIN ", " LEFT JOIN ")) {
            final Plan.Join join = join(word, "big", "b.ts <= a.ts AND b.ts >= dateadd('s', -a.i, a.ts)");
            final List<Field> fields = join.left().fields();
            final Supplier<Cursor> left = () -> RowsFakes.cursor(fields, rows, 4,
                    r -> row(fields, BASE + BIG_ROWS * SECOND, r < KEYS ? BIG_ROWS : 0L, r < KEYS ? key(r) : "other"));
            final List<String> expected;
            try (final SpanJoinCursor cursor = open(left.get(), join, null)) {
                expected = pairs(cursor, join);
                assertThat(cursor.ranInstead()).isFalse();
            }
            assertThat(expected).hasSize(BIG_ROWS + (" JOIN ".equals(word) ? 0 : rows - KEYS));
            int instead = 0;
            for (long bytes = 1L << 16; bytes <= 1L << 24; bytes += bytes / 8) {
                final QueryMemory.Budget budget = new QueryMemory.Budget(bytes);
                instead += QueryMemory.scoped(budget, () -> {
                    try (final SpanJoinCursor cursor = open(left.get(), join, null)) {
                        assertThat(pairs(cursor, join)).isEqualTo(expected);
                        return cursor.ranInstead() ? 1 : 0;
                    } catch (final CdbException e) {
                        assertThat(e.isOverMemory()).isTrue();
                        return 0;
                    }
                });
            }
            assertThat(instead).as(word).isPositive();
        }
    }

    /// A join closed before it is read has no rows and no frames, and reads neither side.
    @Test
    void aClosedJoinGivesNothing() {
        final Plan.Join join = join(" JOIN ", "small", "b.ts <= a.ts");
        final Left left = new Left(join.left().fields(), () -> {
            throw new AssertionError("read after the close");
        });
        final SpanJoinCursor cursor = open(left, join, null);
        cursor.close();
        assertThat(cursor.frames()).isNull();
        assertThat(cursor.next()).isNull();
        cursor.close();
        assertThat(left.closes).isOne();
    }

    /// Only a join on a condition of the two rows' own values over a right read as it is stored has a span.
    @Test
    void whichJoinsHaveASpan() {
        final String from = "SELECT a.i, b.i FROM l a ";
        final String on = " b ON a.s = b.s AND b.ts <= a.ts";
        assertThat(SpanJoinCursor.spanOf(joinOf(from + "JOIN small" + on))).isNotNull();
        assertThat(SpanJoinCursor.spanOf(joinOf(from + "CROSS JOIN small b"))).isNull();
        assertThat(SpanJoinCursor.spanOf(joinOf(from + "JOIN (SELECT DISTINCT ts, i, s FROM small)" + on))).isNull();
        assertThat(SpanJoinCursor.spanOf(joinOf(from + "JOIN small" + on + " AND rnd_double() < 0.5"))).isNull();
    }

    /// A left without rows gives no row, in frames or through `next`, whatever the right holds.
    @Test
    void anEmptyLeftGivesNothing() {
        for (final String word : List.of(" JOIN ", " LEFT JOIN ")) {
            for (final String right : RIGHTS) {
                final Plan.Join join = join(word, right, "b.ts <= a.ts");
                try (final SpanJoinCursor cursor = open(RowsFakes.cursor(join.left().fields(), 0, 1, _ -> null), join,
                        null)) {
                    final FrameInput frames = cursor.frames();
                    for (int f = 0; frames != null && f < frames.frames(); f++) {
                        assertThat(RowsFakes.drain(frames.open(f)).rows()).isEmpty();
                    }
                }
                try (final SpanJoinCursor cursor = open(RowsFakes.cursor(join.left().fields(), 0, 1, _ -> null), join,
                        null)) {
                    assertThat(cursor.next()).isNull();
                }
            }
        }
    }

    /// A page that fills with unpaired left rows is handed out and the pair after them is not lost: every left row
    /// once, in order, the one that has a pair with it.
    @Test
    void aPageFillsWithUnpairedRows() {
        final int rows = 1_200;
        final int paired = 1_100;
        for (final String right : RIGHTS) {
            final Plan.Join join = join(" LEFT JOIN ", right, "b.ts <= a.ts AND b.ts >= dateadd('s', -1, a.ts)");
            final List<Field> fields = join.left().fields();
            final Cursor left = RowsFakes.cursor(fields, rows, 1_000,
                    r -> row(fields, BASE + 3 * SECOND, (long) r, r == paired ? "s3" : "other"));
            final List<String> expected = new ArrayList<>();
            for (int r = 0; r < rows; r++) {
                expected.add(r + (r == paired ? "-3" : "-null"));
            }
            try (final SpanJoinCursor cursor = open(left, join, null)) {
                assertThat(pairs(cursor, join)).as(right).isEqualTo(expected);
            }
        }
    }

    private static void ddl(final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }

    private static String key(final int i) {
        return "s" + i % KEYS;
    }

    private static Plan.Join join(final String word, final String right, final String span) {
        return joinOf("SELECT a.i, b.i FROM l a" + word + right + " b ON a.s = b.s AND " + span);
    }

    private static Plan.Join joinOf(final String sql) {
        Plan plan = ParallelRows.plan(store, sql, NOW);
        while (!(plan instanceof Plan.Join)) {
            plan = ((Plan.Project) plan).child();
        }
        return (Plan.Join) plan;
    }

    private static SpanJoinCursor open(final Cursor left, final Plan.Join join, final CdbCancel cancel) {
        final QueryContext ctx = new QueryContext(cancel, QueryPool.of(0));
        return new SpanJoinCursor(left, FrameSource.of(join.right(), store, NOW, ColumnUse.of(join), ctx), join,
                SpanJoinCursor.spanOf(join), NOW, ctx);
    }

    /// Three left rows: 21 s after the first right row with the key of its rows 1, 11 and 21; one of a key the right
    /// has not; and one before every right row.
    private static Cursor few(final Plan.Join join) {
        final List<Field> fields = join.left().fields();
        final List<Object[]> rows = List.of(row(fields, BASE + 21 * SECOND, 0L, "s1"),
                row(fields, BASE + 21 * SECOND, 1L, "other"), row(fields, BASE - SECOND, 2L, "s1"));
        return RowsFakes.cursor(fields, rows.size(), 2, rows::get);
    }

    private static List<String> fewPairs(final String word) {
        return " JOIN ".equals(word) ? List.of("0-1", "0-11", "0-21")
                : List.of("0-1", "0-11", "0-21", "1-null", "2-null");
    }

    private static Object[] row(final List<Field> fields, final long tsMicros, final long i, final String s) {
        final Object[] row = new Object[fields.size()];
        for (int c = 0; c < row.length; c++) {
            row[c] = switch (fields.get(c).name()) {
                case "ts" -> tsMicros;
                case "i" -> i;
                default -> s;
            };
        }
        return row;
    }

    /// Each row of `cursor` as its left `i`, a dash and its right `i`.
    private static List<String> pairs(final SpanJoinCursor cursor, final Plan.Join join) {
        final int left = indexOfI(join.left());
        final int right = join.left().fields().size() + indexOfI(join.right());
        final List<String> out = new ArrayList<>();
        for (Page page = cursor.next(); page != null; page = cursor.next()) {
            for (int r = 0; r < page.size; r++) {
                out.add(RowsFakes.value(page.columns[left], r) + "-" + RowsFakes.value(page.columns[right], r));
            }
        }
        return out;
    }

    private static int indexOfI(final Plan side) {
        return side.fields().stream().map(Field::name).toList().indexOf("i");
    }

    /// A left that gives its frames as the test says and has no rows of its own.
    private static final class Left implements FramedCursor {

        private final List<Field> fields;
        private final Supplier<FrameInput> frames;
        private int closes;

        Left(final List<Field> fields, final Supplier<FrameInput> frames) {
            this.fields = fields;
            this.frames = frames;
        }

        @Override
        public List<Field> fields() {
            return fields;
        }

        @Override
        public QueryContext context() {
            return QueryContext.uncancellable();
        }

        @Override
        public FrameInput frames() {
            return frames.get();
        }

        @Override
        public Page next() {
            return null;
        }

        @Override
        public void close() {
            closes++;
        }
    }
}
