package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the readers of [SharedRows] read and what they leave unread: the first runs its own cursor, the others take the
/// rows it kept, and without them read their own. Every cursor given is closed once, and no byte stays counted.
class SharedRowsTest {

    private static final int FRAMES = 3;
    private static final int ROWS = 3000;
    private static final long ROOM_BYTES = 64L << 20;
    private static final List<Field> X = List.of(new Field("x", CdbType.LONG));

    /// The second and the third reader take the first's pages, given or lent, and pull nothing of their own; a page a
    /// reader changes is its own.
    @Test
    void laterReadersTakeTheFirstOnesPages() {
        counted(ROOM_BYTES, () -> {
            final SharedRows shared = new SharedRows(QueryContext.uncancellable());
            final List<Counting> own = own(3);
            final List<FramedCursor> readers = own.stream().map(shared::reader).toList();
            for (final FramedCursor reader : readers) {
                final List<Long> seen = new ArrayList<>();
                Page page;
                while ((page = reader.next()) != null) {
                    for (int r = 0; r < page.size; r++) {
                        seen.add(page.columns[0].getLong(r));
                        page.columns[0].setLong(r, -1L);
                    }
                }
                assertThat(seen).isEqualTo(RowsFakes.range(0, ROWS));
                reader.close();
            }
            assertThat(own).extracting(c -> c.pulled).containsExactly(3, 0, 0);
            closedOnce(own);
        });
    }

    /// A reader that starts while another is in the middle reads its own cursor, and the pages of the first are for the
    /// third, which comes after.
    @Test
    void aReaderThatOvertakesReadsItsOwn() {
        counted(ROOM_BYTES, () -> {
            final SharedRows shared = new SharedRows(QueryContext.uncancellable());
            final List<Counting> own = own(3);
            final List<FramedCursor> readers = own.stream().map(shared::reader).toList();
            final List<Long> first = new ArrayList<>(longs(readers.getFirst().borrow()));
            assertThat(rest(readers.get(1))).isEqualTo(RowsFakes.range(0, ROWS));
            first.addAll(rest(readers.getFirst()));
            assertThat(first).isEqualTo(RowsFakes.range(0, ROWS));
            assertThat(rest(readers.get(2))).isEqualTo(RowsFakes.range(0, ROWS));
            assertThat(own).extracting(c -> c.pulled).containsExactly(3, 3, 0);
            readers.forEach(Cursor::close);
            closedOnce(own);
        });
    }

    /// A first reader that stops early leaves nothing: the next one reads its own, and keeps that for the third.
    @Test
    void aReaderThatStopsEarlyKeepsNothing() {
        counted(ROOM_BYTES, () -> {
            final SharedRows shared = new SharedRows(QueryContext.uncancellable());
            final List<Counting> own = own(3);
            final List<FramedCursor> readers = own.stream().map(shared::reader).toList();
            assertThat(readers.getFirst().next().size).isEqualTo(Page.CAPACITY);
            for (final FramedCursor reader : readers) {
                reader.close();
                reader.close();
                if (reader == readers.getFirst()) {
                    assertThat(rest(readers.get(1))).isEqualTo(RowsFakes.range(0, ROWS));
                    assertThat(rest(readers.get(2))).isEqualTo(RowsFakes.range(0, ROWS));
                }
            }
            assertThat(own).extracting(c -> c.pulled).containsExactly(1, 3, 0);
            closedOnce(own);
        });
    }

    /// Without room every reader reads its own cursor to the end.
    @Test
    void withoutRoomEveryReaderReadsItsOwn() {
        counted(1L, () -> {
            final SharedRows shared = new SharedRows(QueryContext.uncancellable());
            final List<Counting> own = own(2);
            final List<FramedCursor> readers = own.stream().map(shared::reader).toList();
            readers.forEach(reader -> assertThat(rest(reader)).isEqualTo(RowsFakes.range(0, ROWS)));
            assertThat(own).extracting(c -> c.pulled).containsExactly(3, 3);
            readers.forEach(Cursor::close);
            closedOnce(own);
        });
    }

    /// The frames of the first are every reader's: one read to its end is not opened again, one left early is, and the
    /// first's cursor, which they read, closes with the last reader.
    @Test
    void framesAreKeptOneByOne() {
        counted(ROOM_BYTES, () -> {
            final SharedRows shared = new SharedRows(QueryContext.uncancellable());
            final Framed lender = new Framed();
            final Framed other = new Framed();
            final FramedCursor first = shared.reader(lender);
            final FramedCursor second = shared.reader(other);
            final FrameInput frames = first.frames();
            assertThat(frames.frames()).isEqualTo(FRAMES);
            try (final Cursor rows = frames.open(0)) {
                Page page;
                while ((page = rows.next()) != null) {
                    // a page given is the reader's to change
                    page.columns[0].setLong(0, -1L);
                }
            }
            try (final Cursor left = frames.open(1)) {
                assertThat(left.next()).isNotNull();
            }
            assertThat(frame(frames, 2)).isEqualTo(RowsFakes.range(0, ROWS));
            first.close();
            assertThat(lender.closes).isZero();
            final FrameInput again = second.frames();
            for (int f = 0; f < FRAMES; f++) {
                assertThat(frame(again, f)).isEqualTo(RowsFakes.range(0, ROWS));
            }
            second.close();
            assertThat(lender.opened).containsExactly(0, 1, 2, 1);
            assertThat(other.opened).isEmpty();
            assertThat(List.of(lender.closes, other.closes)).containsOnly(1);
        });
    }

    /// Pages all kept are given in frames, in order, to a reader that takes frames, and one that fill a single frame
    /// one after the other; its own cursor computes nothing.
    @Test
    void keptPagesAreReadAsFrames() {
        counted(ROOM_BYTES, () -> {
            final int many = 100 * Page.CAPACITY;
            for (final int rows : new int[] {many, ROWS}) {
                final SharedRows shared = new SharedRows(QueryContext.uncancellable());
                final Framed other = new Framed();
                final FramedCursor first = shared.reader(RowsFakes.longs(rows, Page.CAPACITY));
                final FramedCursor second = shared.reader(other);
                assertThat(rest(first)).hasSize(rows);
                first.close();
                final FrameInput frames = second.frames();
                final List<Long> seen = new ArrayList<>();
                if (rows == many) {
                    assertThat(frames.frames()).isEqualTo(2);
                    for (int f = 0; f < frames.frames(); f++) {
                        seen.addAll(frame(frames, f));
                    }
                } else {
                    assertThat(frames).isNull();
                    seen.addAll(rest(second));
                }
                assertThat(seen).isEqualTo(RowsFakes.range(0, rows));
                second.close();
                assertThat(other.opened).isEmpty();
                assertThat(other.closes).isEqualTo(1);
            }
        });
    }

    /// Frames all kept are read in frame order by a reader that takes pages.
    @Test
    void keptFramesAreReadAsPages() {
        counted(ROOM_BYTES, () -> {
            final SharedRows shared = new SharedRows(QueryContext.uncancellable());
            final Framed lender = new Framed();
            final FramedCursor first = shared.reader(lender);
            final FramedCursor second = shared.reader(new Framed());
            final FrameInput frames = first.frames();
            for (int f = FRAMES - 1; f >= 0; f--) {
                frame(frames, f);
            }
            assertThat(rest(second)).hasSize(FRAMES * ROWS).startsWith(0L, 1L, 2L).endsWith(ROWS - 1L);
            assertThat(lender.opened).containsExactly(2, 1, 0);
            first.close();
            second.close();
        });
    }

    /// Nothing is kept once no reader is left to start: not the frames opened from then on, and not the pages an
    /// unfinished reader kept so far.
    @Test
    void nothingIsKeptForNobody() {
        final QueryMemory.Budget budget = new QueryMemory.Budget(ROOM_BYTES);
        QueryMemory.scoped(budget, () -> {
            final SharedRows framed = new SharedRows(QueryContext.uncancellable());
            final List<FramedCursor> takers = List.of(framed.reader(new Framed()), framed.reader(new Framed()));
            final FrameInput frames = takers.getFirst().frames();
            takers.getLast().frames();
            frame(frames, 0);
            assertThat(budget.usedBytes()).isZero();
            takers.forEach(Cursor::close);
            final SharedRows paged = new SharedRows(QueryContext.uncancellable());
            final List<FramedCursor> readers = own(2).stream().map(paged::reader).toList();
            readers.getFirst().borrow();
            assertThat(budget.usedBytes()).isPositive();
            readers.getLast().borrow();
            assertThat(budget.usedBytes()).isZero();
            readers.forEach(Cursor::close);
            return null;
        });
    }

    /// The last reader closes its own cursor and the one the frames read; when both fail, neither failure is lost.
    @Test
    void theLastCloseLosesNoFailure() {
        counted(ROOM_BYTES, () -> {
            final SharedRows shared = new SharedRows(QueryContext.uncancellable());
            final Framed lender = new Framed();
            final Framed other = new Framed();
            lender.failure = new IllegalStateException("lender");
            other.failure = new IllegalStateException("other");
            final FramedCursor first = shared.reader(lender);
            final FramedCursor second = shared.reader(other);
            assertThat(first.frames()).isNotNull();
            first.close();
            assertThatThrownBy(second::close).isSameAs(other.failure).hasSuppressedException(lender.failure);
            assertThat(List.of(lender.closes, other.closes)).containsOnly(1);
        });
    }

    /// A query whose reader may be slow keeps less: rows with room in a query's share have none in a stream's.
    @Test
    void aStreamKeepsLess() {
        // a page of 1,024 longs is 8 KiB; an eighth of the budget holds the three, a thirty-second not
        final long bytes = 512L << 10;
        for (final boolean streamed : new boolean[] {false, true}) {
            counted(bytes, () -> {
                if (streamed) {
                    QueryMemory.current().limitAhead(1L);
                }
                final SharedRows shared = new SharedRows(QueryContext.uncancellable());
                final List<Counting> own = own(2);
                final List<FramedCursor> readers = own.stream().map(shared::reader).toList();
                readers.forEach(reader -> assertThat(rest(reader)).isEqualTo(RowsFakes.range(0, ROWS)));
                assertThat(own).extracting(c -> c.pulled).containsExactly(3, streamed ? 3 : 0);
                readers.forEach(Cursor::close);
            });
        }
    }

    private static void closedOnce(final List<Counting> own) {
        assertThat(own).allSatisfy(c -> assertThat(c.closes).isEqualTo(1));
    }

    private static void counted(final long bytes, final Runnable test) {
        final QueryMemory.Budget budget = new QueryMemory.Budget(bytes);
        QueryMemory.scoped(budget, () -> {
            test.run();
            // before the scope settles what is left
            assertThat(budget.usedBytes()).isZero();
            return null;
        });
    }

    private static List<Long> frame(final FrameInput frames, final int frame) {
        try (final Cursor rows = frames.open(frame)) {
            return rest(rows);
        }
    }

    private static List<Long> longs(final Page page) {
        return IntStream.range(0, page.size).mapToObj(r -> page.columns[0].getLong(r)).toList();
    }

    private static List<Counting> own(final int count) {
        return IntStream.range(0, count).mapToObj(_ -> new Counting()).toList();
    }

    private static List<Long> rest(final Cursor cursor) {
        final List<Long> out = new ArrayList<>();
        Page page;
        while ((page = cursor.borrow()) != null) {
            out.addAll(longs(page));
        }
        return out;
    }

    /// [#ROWS] rows from 0 in pages, the pages asked for and the closes counted.
    private static final class Counting implements Cursor {

        private final Cursor rows = RowsFakes.longs(ROWS, Page.CAPACITY);
        private int closes;
        private int pulled;

        @Override
        public List<Field> fields() {
            return X;
        }

        @Override
        public Page next() {
            final Page page = rows.next();
            if (page != null) {
                pulled++;
            }
            return page;
        }

        @Override
        public void close() {
            closes++;
        }
    }

    /// Frames of [#ROWS] rows each, the ones opened listed.
    private static final class Framed implements FramedCursor {

        private final List<Integer> opened = new ArrayList<>();
        private int closes;
        // thrown by close, null for none
        private RuntimeException failure;

        @Override
        public List<Field> fields() {
            return X;
        }

        @Override
        public QueryContext context() {
            return QueryContext.uncancellable();
        }

        @Override
        public FrameInput frames() {
            return new FrameInput() {
                @Override
                public QueryContext context() {
                    return QueryContext.uncancellable();
                }

                @Override
                public int frames() {
                    return FRAMES;
                }

                @Override
                public Cursor open(final int frame) {
                    opened.add(frame);
                    return RowsFakes.longs(ROWS, Page.CAPACITY);
                }
            };
        }

        @Override
        public Page next() {
            throw new AssertionError("read as frames only");
        }

        @Override
        public void close() {
            closes++;
            if (failure != null) {
                throw failure;
            }
        }
    }
}
