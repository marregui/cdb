package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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

    /// The join that runs in little memory gives no frames over a left without them, and the same rows through `next`.
    @Test
    void anotherJoinOverALeftWithoutFramesHasNone() {
        final Plan.Join join = join(" JOIN ", "held", "b.ts <= a.ts");
        int instead = 0;
        for (long bytes = 1L << 16; bytes <= 1L << 24; bytes += bytes / 4) {
            final QueryMemory.Budget budget = new QueryMemory.Budget(bytes);
            instead += QueryMemory.scoped(budget, () -> {
                try (final SpanJoinCursor cursor = open(few(join), join, null)) {
                    assertThat(cursor.frames()).isNull();
                    assertThat(pairs(cursor, join)).isEqualTo(fewPairs(" JOIN "));
                    return cursor.ranInstead() ? 1 : 0;
                } catch (final CdbException e) {
                    assertThat(e.isOverMemory()).isTrue();
                    return 0;
                }
            });
        }
        assertThat(instead).isPositive();
    }

    /// Memory that an older query holds is as little as a small budget: another join runs instead and gives the same
    /// rows, or the query is told that the memory is in use.
    @Test
    void anotherJoinRunsWhileAnOlderQueryHoldsTheMemory() throws InterruptedException {
        final Plan.Join join = join(" JOIN ", "held", "b.ts <= a.ts");
        final long limitBytes = 1L << 26;
        final QueryMemory.Budget budget = new QueryMemory.Budget(limitBytes);
        final AtomicInteger instead = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        for (long bytes = 1L << 16; bytes <= 1L << 24; bytes += bytes / 4) {
            final long leftBytes = bytes;
            QueryMemory.scoped(budget, () -> {
                // part of it is free of the budget: the second call fills what that left
                QueryMemory.current().add(limitBytes);
                QueryMemory.current().add(limitBytes - leftBytes - budget.usedBytes());
                final Thread younger = Thread.ofPlatform().name("test-younger-query").start(() -> QueryMemory.scoped(
                        budget, () -> {
                            try (final SpanJoinCursor cursor = open(few(join), join, null)) {
                                assertThat(pairs(cursor, join)).isEqualTo(fewPairs(" JOIN "));
                                instead.addAndGet(cursor.ranInstead() ? 1 : 0);
                            } catch (final CdbException e) {
                                if (!e.isMemoryBusy()) {
                                    failure.set(e);
                                }
                            } catch (final Throwable t) {
                                failure.set(t);
                            }
                            return null;
                        }));
                assertThat(younger.join(Duration.ofSeconds(30))).isTrue();
                return null;
            });
        }
        assertThat(failure.get()).isNull();
        assertThat(instead.get()).isPositive();
        assertThat(budget.usedBytes()).isZero();
    }

    /// A large left whose filter keeps few rows is read before the right also when it computes its key, which no bound
    /// of its scan can narrow: each row meets the right row of the computed key.
    @Test
    void aLeftWithAComputedKeyIsReadFirst() {
        final Plan.Join join = joinOf("SELECT a.i, b.i FROM (SELECT ts, i + 1 AS i, s FROM big WHERE i < 10) a "
                + "JOIN big b ON a.i = b.i AND b.ts >= a.ts");
        final QueryContext ctx = new QueryContext(null, QueryPool.of(0));
        final Cursor left = new ExchangeCursor(FrameSource.of(join.left(), store, NOW, ColumnUse.of(join), ctx));
        try (final SpanJoinCursor cursor = open(left, join, null)) {
            assertThat(pairs(cursor, join)).containsExactly("1-1", "2-2", "3-3", "4-4", "5-5", "6-6", "7-7", "8-8",
                    "9-9", "10-10");
            assertThat(cursor.readLeftFirst()).isTrue();
        }
    }

    /// A right of two spans, asked for more by the left, gives the rows of both up to the left's time: the row between
    /// them, which the left's span holds, is in no pair.
    @Test
    void aRightOfTwoSpansGivesTheRowsOfBoth() {
        final Plan.Join join = join(" JOIN ", "(SELECT * FROM big WHERE ts BETWEEN '2026-11-10T00:00:00Z' AND "
                + "'2026-11-10T00:00:05Z' OR ts BETWEEN '2026-11-10T00:00:18Z' AND '2026-11-12T00:00:00Z')",
                "b.ts <= a.ts");
        try (final SpanJoinCursor cursor = open(few(join), join, null)) {
            assertThat(pairs(cursor, join)).containsExactly("0-1", "0-21");
            assertThat(cursor.readLeftFirst()).isTrue();
        }
    }

    /// A frame of the left with more rows than are held is not read to its end to find that out, and loses no row: the
    /// join then reads it from its start.
    @Test
    void aLongFrameIsLeftEarly() {
        final int rows = 2 * SpanJoinCursor.MOST_ROWS_HELD;
        final Plan.Join join = join(" JOIN ", "big", "b.ts <= a.ts");
        final List<Field> fields = join.left().fields();
        final List<RowsFakes.ListCursor> opened = new ArrayList<>();
        final Left left = new Left(fields, () -> new FrameInput() {
            @Override
            public QueryContext context() {
                return QueryContext.uncancellable();
            }

            @Override
            public int frames() {
                return 1;
            }

            @Override
            public Cursor open(final int frame) {
                opened.add(RowsFakes.cursor(fields, rows, Page.CAPACITY,
                        r -> row(fields, BASE + 21 * SECOND, r, r == rows - 1 ? "s1" : "other")));
                return opened.getLast();
            }
        });
        try (final SpanJoinCursor cursor = open(left, join, null)) {
            final int last = rows - 1;
            assertThat(pairs(cursor, join)).containsExactly(last + "-1", last + "-11", last + "-21");
            assertThat(cursor.readLeftFirst()).isFalse();
        }
        assertThat(opened).hasSize(2);
        assertThat(opened.getFirst().pulled()).isEqualTo(SpanJoinCursor.MOST_ROWS_HELD / Page.CAPACITY + 1);
    }

    /// A right with more keys than can be numbered is not held: another join gives the pairs, that of the last key too.
    @Test
    void anotherJoinRunsOverARightOfTooManyKeys() {
        final int keys = AggKeys.MAX_GROUPS + 1;
        ddl("CREATE TABLE many (ts TIMESTAMP, i LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
        try (final CdbAppender appender = store.appender()) {
            for (int i = 0; i < keys; i++) {
                appender.table("many").longColumn("i", i).at(BASE + i);
            }
            appender.flush();
        }
        final Plan.Join join = joinOf("SELECT a.i, b.i FROM l a JOIN many b ON a.i = b.i AND b.ts <= a.ts");
        final List<Field> fields = join.left().fields();
        // more rows than are held, so all of the right is asked for and not only the rows of the left's keys
        final int rows = SpanJoinCursor.MOST_ROWS_HELD + 1;
        final Cursor left = RowsFakes.cursor(fields, rows, Page.CAPACITY,
                r -> row(fields, BASE + keys, r == 0 ? 0L : r == rows - 1 ? keys - 1L : -1L, "other"));
        try (final SpanJoinCursor cursor = open(left, join, null)) {
            assertThat(pairs(cursor, join)).containsExactly("0-0", (keys - 1) + "-" + (keys - 1));
            assertThat(cursor.ranInstead()).isTrue();
        }
    }

    /// A left with too many rows to hold is let go of before it is read again: the join then holds no more than one
    /// that held no row of it.
    @Test
    void aLeftLetGoOfIsNotCounted() {
        final Plan.Join join = join(" JOIN ", "big", "b.ts <= a.ts");
        final long held = usedWhenReadAgain(join, 2 * SpanJoinCursor.MOST_ROWS_HELD);
        assertThat(held).isPositive().isEqualTo(usedWhenReadAgain(join, 0));
    }

    // what a join counts against its budget as it opens its left's one frame for the second time: the first had rows,
    // or failed when there are none
    private static long usedWhenReadAgain(final Plan.Join join, final int rows) {
        final List<Field> fields = join.left().fields();
        final QueryMemory.Budget budget = new QueryMemory.Budget(1L << 28);
        final List<Long> used = new ArrayList<>();
        final Left left = new Left(fields, () -> new FrameInput() {
            @Override
            public QueryContext context() {
                return QueryContext.uncancellable();
            }

            @Override
            public int frames() {
                return 1;
            }

            @Override
            public Cursor open(final int frame) {
                used.add(budget.usedBytes());
                if (used.size() == 1 && rows == 0) {
                    throw new CdbException("cannot read the frame", -1);
                }
                return RowsFakes.cursor(fields, used.size() == 1 ? rows : 1, Page.CAPACITY,
                        r -> row(fields, BASE + 21 * SECOND, r, "s1"));
            }
        });
        QueryMemory.scoped(budget, () -> {
            try (final SpanJoinCursor cursor = open(left, join, null)) {
                assertThat(pairs(cursor, join)).containsExactly("0-1", "0-11", "0-21");
            }
            return null;
        });
        assertThat(used).hasSize(2);
        assertThat(budget.usedBytes()).isZero();
        return used.getLast();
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
