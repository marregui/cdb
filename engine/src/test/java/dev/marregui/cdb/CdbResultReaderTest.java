package dev.marregui.cdb;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.SplittableRandom;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A result's rows are found in whatever order and by however many threads they are read, over pages of uneven sizes:
/// by its accessors, which guess that a row is in the page of the row read last, and by a reader moved over it. Each
/// row holds its own number. Random orders come from a seed printed and replayed through `cdb.pg.seed`.
class CdbResultReaderTest {

    private static final int[] PAGE_SIZES = {1, Page.CAPACITY, 3, 500, 1, Page.CAPACITY, Page.CAPACITY, 7};
    /// Enough reads for each thread to meet pages the others left as the guess; well under a second.
    private static final int READS = 200_000;
    private static final int THREADS = 4;

    /// Row after row, then backwards, the reader and the accessors answer the row's own number.
    @Test
    void readsEveryRowInOrderAndBackwards() {
        final CdbResult result = numbered(PAGE_SIZES);
        final CdbResult.Reader reader = result.reader();
        for (int row = 0; row < result.rowCount(); row++) {
            assertRow(result, reader, row);
        }
        for (int row = result.rowCount() - 1; row >= 0; row--) {
            assertRow(result, reader, row);
        }
    }

    /// Rows in a random order are found too: the page read last is a guess, not an answer.
    @Test
    void readsRowsInAnyOrder() {
        final SplittableRandom random = random("readsRowsInAnyOrder");
        final CdbResult result = numbered(PAGE_SIZES);
        final CdbResult.Reader reader = result.reader();
        for (int i = 0; i < READS; i++) {
            assertRow(result, reader, random.nextInt(result.rowCount()));
        }
    }

    /// Threads that read one result at once, each in its own order, each find their own rows.
    @Test
    void threadsReadOneResultAtOnce() throws Exception {
        final SplittableRandom random = random("threadsReadOneResultAtOnce");
        final CdbResult result = numbered(PAGE_SIZES);
        final CyclicBarrier start = new CyclicBarrier(THREADS);
        final List<Future<Integer>> wrong = new ArrayList<>();
        try (final ExecutorService threads = Executors.newFixedThreadPool(THREADS,
                Thread.ofPlatform().name("result-reader-", 0).factory())) {
            for (int i = 0; i < THREADS; i++) {
                final SplittableRandom own = random.split();
                wrong.add(threads.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    int count = 0;
                    for (int read = 0; read < READS; read++) {
                        final int row = own.nextInt(result.rowCount());
                        count += result.getLong(row, 0) == row ? 0 : 1;
                    }
                    return count;
                }));
            }
            for (final Future<Integer> count : wrong) {
                assertThat(count.get(60, TimeUnit.SECONDS)).isZero();
            }
        }
    }

    /// With assertions on, a getter of another type than the column's fails instead of giving bits of the wrong type.
    @Test
    void aGetterOfAnotherTypeFails() {
        final CdbResult.Reader reader = numbered(2).reader();
        reader.moveTo(1);
        final List<IntFunction<Object>> others = List.of(reader::getBinaryQuick, reader::getBooleanQuick,
                reader::getDoubleArrayQuick, reader::getDoubleQuick, reader::getLongArrayQuick, reader::getTextQuick,
                reader::getUuidHighQuick, reader::getUuidLowQuick);
        for (final IntFunction<Object> other : others) {
            assertThatThrownBy(() -> other.apply(0)).isInstanceOf(AssertionError.class);
        }
        assertThatThrownBy(() -> reader.getLongQuick(1)).isInstanceOf(AssertionError.class);
    }

    /// A row the result does not have is refused, and the reader stays on the row it was on.
    @Test
    void refusesARowTheResultDoesNotHave() {
        final CdbResult result = numbered(3, 2);
        final CdbResult.Reader reader = result.reader();
        reader.moveTo(4);
        assertThatThrownBy(() -> reader.moveTo(5)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> reader.moveTo(-1)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(reader.getLongQuick(0)).isEqualTo(4L);
        assertThatThrownBy(() -> numbered().reader().moveTo(0)).isInstanceOf(IndexOutOfBoundsException.class);
    }

    private static void assertRow(final CdbResult result, final CdbResult.Reader reader, final int row) {
        reader.moveTo(row);
        // plain comparisons: an assertion object a value would take most of the test's time
        if (result.getLong(row, 0) != row || reader.getLongQuick(0) != row
                || result.isNull(row, 1) != (row % 5 == 0) || reader.isNull(1) != (row % 5 == 0)
                || Double.compare(result.getDouble(row, 1), reader.getDoubleQuick(1)) != 0) {
            throw new AssertionError("wrong value [row=" + row + ", accessor=" + result.getLong(row, 0) + ", reader="
                    + reader.getLongQuick(0) + ']');
        }
    }

    private static SplittableRandom random(final String test) {
        final long seed = Long.getLong("cdb.pg.seed", System.nanoTime());
        System.out.println("CdbResultReaderTest." + test + " seed=" + seed);
        return new SplittableRandom(seed);
    }

    // a LONG column of the rows' numbers and a DOUBLE one of the same, NULL in every fifth row
    private static CdbResult numbered(final int... sizes) {
        final Queue<Page> pages = new ArrayDeque<>();
        int row = 0;
        for (final int size : sizes) {
            final Vector longs = Vector.of(CdbType.LONG, size);
            final Vector doubles = Vector.of(CdbType.DOUBLE, size);
            for (int i = 0; i < size; i++, row++) {
                longs.setLong(i, row);
                doubles.setDouble(i, row % 5 == 0 ? Double.NaN : row);
            }
            pages.add(new Page(new Vector[] {longs, doubles}, size));
        }
        return CdbResult.drain(new Numbered(pages), 0);
    }

    /// The pages it is given.
    private record Numbered(Queue<Page> pages) implements Cursor {

        @Override
        public List<Field> fields() {
            return List.of(new Field("n", CdbType.LONG), new Field("x", CdbType.DOUBLE));
        }

        @Override
        public Page next() {
            return pages.poll();
        }

        @Override
        public void close() {
        }
    }
}
