package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.RowsFakes.FakeReader;
import dev.marregui.cdb.internal.exec.RowsFakes.ListCursor;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Field;

import static dev.marregui.cdb.internal.exec.RowsFakes.cursor;
import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static dev.marregui.cdb.internal.exec.RowsFakes.partition;
import static dev.marregui.cdb.internal.exec.RowsFakes.range;
import static dev.marregui.cdb.internal.exec.RowsFakes.rows;
import static dev.marregui.cdb.internal.exec.RowsFakes.table;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// An ASOF join at the ends of what it can be given: times and tolerances at the ends of their range, rows with no
/// time or no key, more keys than are remembered or allowed, and reads after the end or the close.
class AsOfEdgesTest {

    private static final List<Field> MICROS = List.of(field("ts", CdbType.TIMESTAMP), field("x", CdbType.LONG));
    private static final List<Field> NANOS = List.of(field("ts", CdbType.TIMESTAMP_NS), field("x", CdbType.LONG));
    private static final int MANY_KEYS = 70_000;

    @TempDir
    private static Path root;
    private static Db db;

    @BeforeAll
    static void fill() {
        db = new Db(root);
        db.run("CREATE TABLE l (ts TIMESTAMP, k LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO l VALUES ('2026-11-10T00:00:10Z', 1, 'a'), ('2026-11-10T00:00:20Z', NULL, NULL)");
        db.run("CREATE TABLE r (ts TIMESTAMP_NS, k LONG, s SYMBOL, i LONG) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO r VALUES ('2026-11-10T00:00:05Z', 1, 'a', 7), ('2026-11-10T00:00:15Z', NULL, NULL, 8)");
        db.run("CREATE TABLE early (ts TIMESTAMP_NS, i LONG) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO early VALUES ('1969-12-30T00:00:00Z', 1), ('1969-12-31T00:00:00Z', 2)");
        db.run("CREATE TABLE many (ts TIMESTAMP, k LONG) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO many SELECT x::TIMESTAMP, x FROM long_sequence(" + MANY_KEYS + ")");
        db.run("CREATE TABLE words (ts TIMESTAMP, s SYMBOL, x LONG) TIMESTAMP(ts) PARTITION BY DAY");
        db.run("INSERT INTO words SELECT x::TIMESTAMP, x::VARCHAR, x FROM long_sequence(" + MANY_KEYS + ")");
    }

    @AfterAll
    static void close() {
        if (db != null) {
            db.close();
        }
    }

    /// An age past the range of a LONG is older than any tolerance, and no age is older than one without an end.
    @Test
    void anAgeOutOfRangeIsPastTheTolerance() {
        assertThat(new AsOfTimes(MICROS, MICROS, join(1L)).pastTolerance(Long.MAX_VALUE, -2L)).isTrue();
        assertThat(new AsOfTimes(NANOS, NANOS, join(Long.MAX_VALUE)).pastTolerance(Long.MAX_VALUE, 0L)).isFalse();
    }

    /// The right is looked through backwards only where the age of a match has no limit.
    @Test
    void aToleranceIsNotLookedForBackwards() {
        assertThat(AsOfRight.looksBack(join(-1L))).isTrue();
        assertThat(AsOfRight.looksBack(join(5L))).isFalse();
    }

    /// A start told after the first page was read, or for rows that come newest first, leaves out no row.
    @Test
    void aStartThatCannotBeUsedLeavesOutNoRow() {
        final Plan.AsOfJoin join = join(-1L);
        try (final AsOfRight right = new AsOfRight(source(scan(false), new FakeReader(table(),
                List.of(partition(0L, 20)))), join)) {
            final var first = right.next();
            right.startAt(15L);

            assertThat(first.size).isEqualTo(20);
            assertThat(right.next()).isNull();
        }
        try (final AsOfRight right = new AsOfRight(source(scan(true), new FakeReader(table(),
                List.of(partition(0L, 20)))), join)) {
            right.startAt(15L);

            assertThat(drain(right).rows()).hasSize(20);
        }
    }

    /// A right that was closed gives no more rows, and its reader is released once however often it is closed.
    @Test
    void aClosedRightGivesNoRows() {
        final FakeReader reader = new FakeReader(table(), List.of(partition(0L, 20)));
        final AsOfRight right = new AsOfRight(source(scan(false), reader), join(-1L));
        right.close();
        right.close();

        assertThat(right.next()).isNull();
        assertThat(reader.closes()).isEqualTo(1);
    }

    /// A join by frames that was closed gives no more rows.
    @Test
    void aClosedJoinGivesNoRows() {
        final ListCursor right = cursor(MICROS, 2, 2, r -> new Object[] {(long) r, (long) r});
        final FakeReader reader = new FakeReader(table(), List.of(partition(0L, 20)));
        final AsOfFramesCursor join = new AsOfFramesCursor(source(scan(false), reader), right, join(-1L),
                new boolean[] {true, true, true, true});
        join.close();

        assertThat(join.next()).isNull();
        assertThat(reader.closes()).isEqualTo(1);
    }

    /// A left row with no time matches nothing, and a right row with none is matched by nothing.
    @Test
    void aRowWithNoTimeMatchesNothing() {
        final Long[] left = {null, 10L, 20L};
        final Long[] right = {null, 5L};
        try (final AsOfJoinCursor join = new AsOfJoinCursor(
                cursor(MICROS, 3, 2, r -> new Object[] {left[r], (long) r}),
                cursor(MICROS, 2, 1, r -> new Object[] {right[r], 100L + r}), join(-1L),
                new boolean[] {true, true, true, true}, QueryContext.uncancellable())) {
            assertThat(drain(join).rows()).isEqualTo(rows(
                    new Object[] {null, 0L, null, null},
                    new Object[] {10L, 1L, 5L, 101L},
                    new Object[] {20L, 2L, 5L, 101L}));
        }
    }

    /// The same through the frames of the left, whose match is found in a table of the right's rows, and where
    /// a NULL key matches a NULL key.
    @Test
    void aTableOfTheRightFindsWhatTheMergeFinds() {
        assertThat(db.query("SELECT a.k, b.i FROM l a ASOF JOIN r b ON (k)"))
                .containsExactlyInAnyOrder("1|7", Long.MIN_VALUE + "|8");
        assertThat(db.query("SELECT a.k, b.i FROM l a ASOF JOIN r b"))
                .containsExactlyInAnyOrder("1|7", Long.MIN_VALUE + "|8");
    }

    /// A tolerance that reaches past the first instant a nanosecond time can hold keeps every older row.
    @Test
    void aToleranceLongerThanTimeKeepsEveryRow() {
        assertThat(db.query("SELECT a.i, b.i FROM (SELECT * FROM early WHERE i = 2) a ASOF JOIN"
                + " (SELECT * FROM early WHERE i = 1) b TOLERANCE 106751d")).containsExactly("2|1");
        assertThat(db.query("SELECT a.k, b.i FROM (SELECT * FROM l WHERE k = 1) a ASOF JOIN r b ON (k)"
                + " TOLERANCE 100000000d")).containsExactly("1|7");
    }

    /// More keys than a side remembers the rows of: each left row still finds its own.
    @Test
    void moreKeysThanAreRememberedFindTheirRows() {
        assertThat(db.query("SELECT count(*), sum(b.k), sum(a.k - b.k) FROM many a ASOF JOIN many b ON (k)"))
                .containsExactly(MANY_KEYS + "|" + (long) MANY_KEYS * (MANY_KEYS + 1) / 2 + "|0");
        assertThat(db.query("SELECT count(*), sum(b.k), sum(a.k - b.k) FROM many a ASOF JOIN"
                + " (SELECT * FROM many WHERE k <= 5000) b ON (k)"))
                .containsExactly(MANY_KEYS + "|" + 5_000L * 5_001L / 2 + "|0");
    }

    /// As many SYMBOL keys: a key past those whose place is remembered is looked up each time, and found.
    @Test
    void moreSymbolsThanAreRememberedFindTheirRows() {
        assertThat(db.query("SELECT count(*), sum(b.x), sum(a.x - b.x) FROM words a ASOF JOIN"
                + " (SELECT * FROM words WHERE x > 69000) b ON (s)"))
                .containsExactly(MANY_KEYS + "|" + 1_000L * (69_001L + MANY_KEYS) / 2 + "|0");
    }

    /// A match by key as old as the tolerance is one, and an older one is none.
    @Test
    void aMatchByKeyIsNoOlderThanTheTolerance() {
        assertThat(db.query("SELECT a.k, b.i FROM l a ASOF JOIN r b ON (k) TOLERANCE 5s"))
                .containsExactlyInAnyOrder("1|7", Long.MIN_VALUE + "|8");
        assertThat(db.query("SELECT a.k, b.i FROM l a ASOF JOIN r b ON (k) TOLERANCE 4s"))
                .containsExactlyInAnyOrder("1|" + Long.MIN_VALUE, Long.MIN_VALUE + "|" + Long.MIN_VALUE);
    }

    /// One key more than a join keeps is refused with the limit, and both inputs are closed.
    @Test
    void oneKeyTooManyIsRefused() {
        final int limit = AggKeys.MAX_GROUPS;
        final ListCursor left = cursor(MICROS, 1, 1, _ -> new Object[] {Long.MAX_VALUE, 1L});
        final ListCursor right = cursor(MICROS, limit + 1, 1_024, r -> new Object[] {(long) r, (long) r});
        final Plan.AsOfJoin keyed = new Plan.AsOfJoin(scan(false), scan(false), 0, 0,
                List.of(new Plan.AsOfKey(1, 1)), -1L, fields());
        try (final AsOfJoinCursor join = new AsOfJoinCursor(left, right, keyed,
                new boolean[] {true, true, true, true}, QueryContext.uncancellable())) {
            assertThatThrownBy(join::next).isInstanceOf(CdbException.class)
                    .hasMessage("ASOF join key limit reached [limit=" + limit + ']');
        }
        assertThat(left.closed()).isTrue();
        assertThat(right.closed()).isTrue();
    }

    /// The rows a fake partition holds are read whole when no start is told.
    @Test
    void aRightWithNoStartIsReadWhole() {
        try (final AsOfRight right = new AsOfRight(source(scan(false), new FakeReader(table(),
                List.of(partition(0L, 7), partition(7L, 3)))), join(-1L))) {
            assertThat(drain(right).longs()).isEqualTo(range(0L, 10L));
        }
    }

    private static List<Field> fields() {
        return List.of(field("ts", CdbType.TIMESTAMP), field("x", CdbType.LONG), field("ts1", CdbType.TIMESTAMP),
                field("x1", CdbType.LONG));
    }

    private static Plan.AsOfJoin join(final long toleranceMicros) {
        return new Plan.AsOfJoin(scan(false), scan(false), 0, 0, List.of(), toleranceMicros, fields());
    }

    private static Plan.Scan scan(final boolean newestFirst) {
        return new Plan.Scan("t", new int[] {0, 1}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), newestFirst, MICROS);
    }

    private static FrameSource source(final Plan plan, final FakeReader reader) {
        return FrameSource.of(plan, reader, Frames.FRAME_ROWS, QueryContext.uncancellable());
    }
}
