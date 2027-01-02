package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;

/// The first rows of an `ORDER BY` whose scans stop reading rows that cannot be among them, with NULL first and NULL
/// last, for each type a scan is bounded by and for NULLs in some of the frames: the answer is that of a list sorted
/// here, at pools of 1 and 11 threads.
class SortNullBoundTest {

    /// The rows from one NULL to the next in a frame that has some.
    private static final int EVERY = 1_000;
    private static final int ROWS = 3 * Frames.FRAME_ROWS;
    private static final long START_MICROS = 1_793_491_200_000_000L;
    private static final long WAIT_MILLIS = 1_000L;
    private static final List<CdbType> TYPES = List.of(CdbType.LONG, CdbType.DOUBLE, CdbType.TIMESTAMP,
            CdbType.TIMESTAMP_NS);

    @TempDir
    static Path root;

    private static Store store;
    private static List<QueryPool> pools;

    /// The frames that hold NULLs, one of them nothing else in `FIRST_FRAME_WHOLE`: where NULL goes last, the rows kept
    /// of that frame are NULLs, which every value of a later one still comes before.
    enum Nulls {
        FIRST_FRAME, FIRST_FRAME_WHOLE, LAST_FRAME, ALL_FRAMES, NO_FRAME;

        private boolean at(final int row) {
            final int frame = row / Frames.FRAME_ROWS;
            return (row % EVERY == 0 || this == FIRST_FRAME_WHOLE) && switch (this) {
                case FIRST_FRAME, FIRST_FRAME_WHOLE -> frame == 0;
                case LAST_FRAME -> frame == 2;
                case ALL_FRAMES -> true;
                case NO_FRAME -> false;
            };
        }
    }

    /// Writes `t`: a row number and, for each type and each choice of frames, a column of shuffled values.
    @BeforeAll
    static void write() {
        pools = List.of(QueryPool.of(1), QueryPool.of(11));
        store = Store.open(root);
        final List<ColumnDef> columns = new ArrayList<>();
        columns.add(new ColumnDef("ts", CdbType.TIMESTAMP));
        columns.add(new ColumnDef("i", CdbType.LONG));
        for (final CdbType type : TYPES) {
            for (final Nulls nulls : Nulls.values()) {
                columns.add(new ColumnDef(name(type, nulls), type));
            }
        }
        store.create(new TableDef("t", columns, 0, PartitionBy.DAY, List.of(), 0L), false);
        try (final TableWriter writer = store.writer("t", WAIT_MILLIS)) {
            for (int row = 0; row < ROWS; row++) {
                writer.newRow(START_MICROS + row);
                writer.putLong(1, row);
                int column = 2;
                for (final CdbType type : TYPES) {
                    for (final Nulls nulls : Nulls.values()) {
                        if (!nulls.at(row)) {
                            if (type == CdbType.DOUBLE) {
                                writer.putDouble(column, value(row));
                            } else {
                                writer.putLong(column, value(row));
                            }
                        }
                        column++;
                    }
                }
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

    /// Three rows, which NULLs fill where they come first, and more than all the NULLs there are.
    @ParameterizedTest
    @EnumSource(Nulls.class)
    void theFirstRowsAreThoseOfTheWholeOrder(final Nulls nulls) {
        for (final boolean descending : new boolean[] {false, true}) {
            for (final boolean nullsFirst : new boolean[] {false, true}) {
                final Comparator<Integer> values = Comparator.comparingLong(SortNullBoundTest::value);
                final List<Long> expected = IntStream.range(0, ROWS).boxed()
                        .sorted(Comparator.<Integer>comparingInt(row -> nulls.at(row) == nullsFirst ? 0 : 1)
                                .thenComparing((a, b) -> nulls.at(a) ? 0 : (descending ? values.reversed() : values)
                                        .compare(a, b)))
                        .limit(300).map(Integer::longValue).toList();
                for (final CdbType type : TYPES) {
                    for (final int limit : new int[] {3, 300}) {
                        check("SELECT i FROM t ORDER BY " + name(type, nulls) + (descending ? " DESC" : "")
                                + (nullsFirst ? " NULLS FIRST" : " NULLS LAST") + " LIMIT " + limit,
                                expected.subList(0, limit));
                    }
                }
            }
        }
    }

    private static void check(final String sql, final List<Long> expected) {
        final Plan plan = ParallelRows.plan(store, sql, START_MICROS);
        for (final QueryPool pool : pools) {
            final ParallelRows.Answer answer = ParallelRows.drain(
                    Executor.open(plan, store, START_MICROS, new QueryContext(null, pool)));
            assertThat(answer.bits()[0]).as("pool of %d: %s", pool.threads(), sql)
                    .containsExactly(expected.toArray(Long[]::new));
        }
    }

    private static String name(final CdbType type, final Nulls nulls) {
        return type + "_" + nulls;
    }

    // some values come twice, and both signs: 7_919 is a prime, 150_000 is less than the rows
    private static long value(final int row) {
        return row * 7_919L % 150_000L - 75_000L;
    }
}
