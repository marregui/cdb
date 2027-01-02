package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

import static dev.marregui.cdb.internal.exec.RowsFakes.drain;
import static dev.marregui.cdb.internal.exec.RowsFakes.field;
import static dev.marregui.cdb.internal.exec.RowsFakes.partition;
import static dev.marregui.cdb.internal.exec.RowsFakes.table;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [RuntimeBound] bounds what a frame's scan still reads. Over fakes, which rows [FrameSource#bind] leaves out and
/// where it refuses; over a store, that ORDER BY with a LIMIT, which narrows one as it runs, answers what the serial
/// plan answers, at pools of 1, 2 and 11 threads. Seeds in the output; replay with `-Dcdb.bound.seed0=<seed0>
/// -Dcdb.bound.seed1=<seed1>`.
class RuntimeBoundTest {

    private static final int[] POOL_SIZES = {1, 2, 11};
    private static final long START_MICROS = 1_793_491_200_000_000L;
    private static final long WAIT_MILLIS = 1_000L;
    private static final List<Field> X = List.of(field("x", CdbType.LONG));
    private static final Bound COLUMN_X = new Bound.Column(0, CdbType.LONG);
    private static final Plan.Scan SCAN = new Plan.Scan("t", new int[] {1}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(),
            false, X);

    @TempDir
    static Path root;

    private static Store store;
    private static List<QueryPool> pools;
    private static TwoSeedRandom random;

    /// Writes `r`, over more than one frame: a DOUBLE of few values with both zeros and NULLs, a LONG that rises with
    /// the row but for its NULLs, and a text that is JSON in every row but the last.
    @BeforeAll
    static void writeTable() {
        random = TwoSeedRandom.of("cdb.bound", "RuntimeBoundTest");
        pools = new ArrayList<>();
        for (final int size : POOL_SIZES) {
            pools.add(QueryPool.of(size));
        }
        store = Store.open(root);
        store.create(new TableDef("r", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("z", CdbType.DOUBLE),
                new ColumnDef("up", CdbType.LONG),
                new ColumnDef("s", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0L), false);
        final int rows = random.between(Frames.FRAME_ROWS + 1, 2 * Frames.FRAME_ROWS);
        try (final TableWriter writer = store.writer("r", WAIT_MILLIS)) {
            for (int r = 0; r < rows; r++) {
                writer.newRow(START_MICROS + r);
                if (!random.percent(5)) {
                    final double value = random.between(-3, 3);
                    writer.putDouble(1, value == 0.0 && random.nextBoolean() ? -0.0 : value);
                }
                if (!random.percent(5)) {
                    writer.putLong(2, r);
                }
                writer.putText(3, r == rows - 1 ? "none" : Integer.toString(r % 10));
                writer.endRow();
            }
            writer.commit();
        }
    }

    /// Closes the pools and the store.
    @AfterAll
    static void close() {
        for (final QueryPool pool : pools) {
            pool.close();
        }
        store.close();
    }

    /// A damaged text is refused also when the bounds leave its row out: by a filter that reads it, and when the sort
    /// reads every column.
    @Test
    void aDamagedTextOutsideTheBoundsIsRefused(@TempDir final Path folder) throws IOException {
        final int rows = 2 * Frames.FRAME_ROWS + 5_000;
        final long damaged = Frames.FRAME_ROWS + 40L * Page.CAPACITY + 7L;
        try (final Store written = Store.open(folder)) {
            written.create(new TableDef("bad", List.of(
                    new ColumnDef("ts", CdbType.TIMESTAMP),
                    new ColumnDef("l", CdbType.LONG),
                    new ColumnDef("v", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0L), false);
            try (final TableWriter writer = written.writer("bad", WAIT_MILLIS)) {
                for (int r = 0; r < rows; r++) {
                    writer.newRow(START_MICROS + r);
                    writer.putLong(1, r);
                    writer.putText(2, "ok");
                    writer.endRow();
                }
                writer.commit();
            }
        }
        final Path ends;
        try (final Stream<Path> files = Files.walk(folder.resolve("bad"))) {
            ends = files.filter(file -> file.endsWith("v.i")).findFirst().orElseThrow();
        }
        try (final FileChannel channel = FileChannel.open(ends, StandardOpenOption.WRITE)) {
            // an end before the one of the row above it
            channel.write(ByteBuffer.allocate(Long.BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(0, 1L),
                    damaged * Long.BYTES);
        }
        try (final Store read = Store.open(folder)) {
            for (final String sql : List.of("SELECT * FROM bad WHERE length(v) = 2 ORDER BY l LIMIT 5",
                    "SELECT * FROM bad ORDER BY l LIMIT 10001")) {
                final Plan plan = ParallelRows.plan(read, sql, START_MICROS);
                for (final QueryPool pool : pools) {
                    assertThatThrownBy(() -> ParallelRows.drain(
                            Executor.open(plan, read, START_MICROS, new QueryContext(null, pool))))
                            .as("%s on %d threads", sql, pool.threads()).isInstanceOf(CdbException.class);
                }
            }
        }
    }

    /// Bounds narrowed after a frame opened leave out the rows outside them, and a looser pair changes nothing.
    @Test
    void anOpenFrameLeavesOutTheRowsOutsideTheBounds() {
        final RuntimeBound bound = new RuntimeBound(0, CdbType.LONG);
        try (final FrameSource source = source(SCAN)) {
            assertThat(source.bind(bound)).isTrue();
            assertThat(drain(source.open(0)).longs()).containsExactly(0L, 1L, 2L, 3L, 4L, 5L, 6L);
            final var frame = source.open(0);
            bound.narrow(2L, 4L);
            bound.narrow(1L, 5L);
            assertThat(drain(frame).longs()).containsExactly(2L, 3L, 4L);
            bound.narrow(4L, Long.MAX_VALUE);
            assertThat(drain(source.open(0)).longs()).containsExactly(4L);
        }
    }

    /// Bounds narrowed to the NULLs leave out every value and keep the NULLs: x has none, and d has one in row 0.
    @Test
    void boundsNarrowedToNullsLeaveOutEveryValue() {
        final Plan.Scan both = new Plan.Scan("t", new int[] {1, 2}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), false,
                List.of(field("x", CdbType.LONG), field("d", CdbType.DOUBLE)));
        final RuntimeBound longs = new RuntimeBound(0, CdbType.LONG);
        final RuntimeBound doubles = new RuntimeBound(1, CdbType.DOUBLE);
        longs.narrowToNulls();
        doubles.narrowToNulls();
        try (final FrameSource source = source(both)) {
            assertThat(source.bind(longs)).isTrue();
            assertThat(drain(source.open(0)).longs()).isEmpty();
        }
        try (final FrameSource source = source(both)) {
            assertThat(source.bind(doubles)).isTrue();
            assertThat(drain(source.open(0)).longs()).containsExactly(0L);
        }
    }

    /// The bound follows its column through a projection and a filter that cannot fail.
    @Test
    void theBoundReachesTheScanThroughAProjection() {
        final Bound above = new Bound.Call(">", List.of(COLUMN_X, new Bound.Constant(1L, CdbType.LONG)),
                CdbType.BOOLEAN);
        final RuntimeBound bound = new RuntimeBound(0, CdbType.LONG);
        try (final FrameSource source = source(new Plan.Project(new Plan.Filter(SCAN, above), List.of(COLUMN_X), X))) {
            assertThat(source.bind(bound)).isTrue();
            bound.narrow(Long.MIN_VALUE, 3L);
            assertThat(drain(source.open(0)).longs()).containsExactly(2L, 3L);
        }
    }

    /// A computed column has no scan column to bound: the bind does nothing and every row comes.
    @Test
    void aComputedColumnIsNotBound() {
        final Bound sum = new Bound.Call("+", List.of(COLUMN_X, new Bound.Constant(1L, CdbType.LONG)), CdbType.LONG);
        final RuntimeBound bound = new RuntimeBound(0, CdbType.LONG);
        try (final FrameSource source = source(new Plan.Project(SCAN, List.of(sum), X))) {
            assertThat(source.bind(bound)).isFalse();
            bound.narrow(3L, 3L);
            assertThat(drain(source.open(0)).longs()).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L);
        }
    }

    /// The first key ties across frames, holds NULLs and both zeros, or rises with the rows; all columns are keys or
    /// not, so the sort reads early or late. The answer and the order of equal rows are the serial plan's.
    @Test
    void topRowsMatchTheSerialPlan() {
        for (final String key : List.of("z", "up", "ts")) {
            for (final String direction : List.of("", " DESC")) {
                for (final String then : List.of("", ", up", ", ts DESC, z, s, up")) {
                    for (final String filter : List.of("", " WHERE z >= 0", " WHERE z <= 0", " WHERE z IS NULL")) {
                        final int limit = random.between(1, 3_000);
                        check("SELECT * FROM r" + filter + " ORDER BY " + key + direction + then + " LIMIT " + limit);
                    }
                }
            }
        }
    }

    /// The last row's text is no JSON, so its cast fails though the row is far from the answer: a filter or a
    /// column that can fail still sees every row.
    @Test
    void aFailureInARowOutsideTheAnswerStillComes() {
        for (final String sql : List.of(
                "SELECT * FROM r WHERE CAST(s AS JSON) IS NOT NULL ORDER BY ts LIMIT 5",
                "SELECT ts, CAST(s AS JSON) AS v FROM r ORDER BY ts LIMIT 5")) {
            final Plan plan = ParallelRows.plan(store, sql, START_MICROS);
            assertThatThrownBy(() -> ParallelRows.drain(SerialPlans.open(plan, store, START_MICROS)))
                    .as("serial: %s", sql)
                    .isInstanceOf(CdbException.class);
            for (final QueryPool pool : pools) {
                assertThatThrownBy(() -> ParallelRows.drain(
                        Executor.open(plan, store, START_MICROS, new QueryContext(null, pool))))
                        .as("pool of %d: %s", pool.threads(), sql)
                        .isInstanceOf(CdbException.class);
            }
        }
    }

    private static void check(final String sql) {
        final Plan plan = ParallelRows.plan(store, sql, START_MICROS);
        final ParallelRows.Answer serial = ParallelRows.drain(SerialPlans.open(plan, store, START_MICROS));
        for (final QueryPool pool : pools) {
            final ParallelRows.Answer answer = ParallelRows.drain(
                    Executor.open(plan, store, START_MICROS, new QueryContext(null, pool)));
            assertThat(answer.differenceFrom(serial, false)).as("pool of %d: %s", pool.threads(), sql).isNull();
        }
    }

    // one frame of x 0..6
    private static FrameSource source(final Plan plan) {
        return FrameSource.of(plan, new RowsFakes.FakeReader(table(), List.of(partition(0, 7))), Frames.FRAME_ROWS,
                QueryContext.uncancellable());
    }
}
