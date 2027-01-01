package dev.marregui.cdb.internal.exec;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.IntFunction;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/// A cursor that cannot be built or read closes what it was given, answers the failure that stopped it, and carries
/// the failures of the closes as suppressed ones: the reader of the message learns the cause, not its consequence.
class CursorFailureTest {

    private static final List<Field> X = List.of(new Field("x", CdbType.LONG));
    private static final List<Field> TWO = List.of(new Field("x", CdbType.LONG), new Field("y", CdbType.LONG));
    private static final Plan.Scan SCAN = new Plan.Scan("t", new int[] {1}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(),
            false, X);
    private static final Bound UNKNOWN = new Bound.Call("no_such_function", List.of(), CdbType.BOOLEAN);

    /// The builder's failure comes out of `Executor.over`, the child's close failure inside it.
    @Test
    void aBuildFailureCarriesTheChildsCloseFailure() {
        final Broken child = new Broken("child");
        final RuntimeException refused = new CdbException("cannot build", -1);
        assertCauseWithCloses(() -> Executor.over(child, _ -> {
            throw refused;
        }), refused, child);
    }

    /// A reader whose partitions cannot be read is closed, and its own close failure does not replace the reason.
    @Test
    void aSourceKeepsTheFailureOfItsReader() {
        final BrokenReader reader = new BrokenReader();
        final Throwable thrown = catchThrowable(
                () -> FrameSource.of(SCAN, reader, 10, QueryContext.uncancellable()));
        assertThat(thrown).isSameAs(reader.unread);
        assertThat(thrown.getSuppressed()).containsExactly(reader.unclosed);
        assertThat(reader.closes).isOne();
    }

    /// A plan that is no scan under filters and projections has no frames: refused, its reader closed.
    @Test
    void aSourceOfAnythingButASegmentIsRefused() {
        final RowsFakes.FakeReader reader = new RowsFakes.FakeReader(RowsFakes.table(), List.of());
        final Plan distinct = new Plan.Distinct(SCAN);
        assertThatThrownBy(() -> FrameSource.of(distinct, reader, 10, QueryContext.uncancellable()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("not a segment [plan=" + distinct + ']');
        assertThat(reader.closes()).isOne();
    }

    /// The sort read late closes the reader it owns when the snapshot cannot be cut into frames.
    @Test
    void aLateReadSortKeepsTheFailureOfItsReader() {
        final BrokenReader reader = new BrokenReader();
        final Plan.Sort sort = new Plan.Sort(new Plan.Scan("t", new int[] {1, 2}, Long.MIN_VALUE, Long.MAX_VALUE,
                List.of(), false, List.of(new Field("x", CdbType.LONG), new Field("d", CdbType.DOUBLE))),
                List.of(new Plan.SortKey(0, false)), 5);
        final Throwable thrown = catchThrowable(
                () -> LateReadCursor.open(sort, reader, 0L, ColumnUse.of(sort), QueryContext.uncancellable()));
        assertThat(thrown).isSameAs(reader.unread);
        assertThat(thrown.getSuppressed()).containsExactly(reader.unclosed);
        assertThat(reader.closes).isOne();
    }

    /// A sort read late whose reader fails to close says so; a second close does nothing, and no row follows.
    @Test
    void aLateReadSortReportsItsReadersCloseFailure() {
        final List<PartitionReader> partitions = List.of(RowsFakes.partition(0, 20));
        final BrokenReader reader = new BrokenReader(partitions);
        final Plan.Sort sort = new Plan.Sort(new Plan.Scan("t", new int[] {1, 2}, Long.MIN_VALUE, Long.MAX_VALUE,
                List.of(), false, List.of(new Field("x", CdbType.LONG), new Field("d", CdbType.DOUBLE))),
                List.of(new Plan.SortKey(0, true)), 3);
        final Cursor late = LateReadCursor.open(sort, reader, 0L, ColumnUse.of(sort), QueryContext.uncancellable());
        assertThat(late.next().size).isEqualTo(3);
        assertThatThrownBy(late::close).isSameAs(reader.unclosed);
        late.close();
        assertThat(reader.closes).isOne();
        assertThat(late.next()).isNull();
    }

    /// Operators refused at construction close their input and keep the reason.
    @Test
    void aRefusedOperatorKeepsItsReason() {
        final Broken rows = new Broken("rows");
        final Plan.SampleBy mixed = new Plan.SampleBy(null, 0, 1, "h", List.of(),
                List.of(new Bound.Agg("count", List.of(), false, CdbType.LONG),
                        new Bound.Agg("count", List.of(), false, CdbType.LONG)),
                List.of("NONE", "PREV"),
                List.of(new Field("ts", CdbType.TIMESTAMP), new Field("a", CdbType.LONG),
                        new Field("b", CdbType.LONG)));
        assertRefused(() -> new SampleByCursor(rows, mixed, 0L),
                "cannot mix FILL(NONE) with other fills [fill=[NONE, PREV]]", rows);
    }

    /// A join refused for its kind, its width or a condition that cannot be compiled closes both sides, the right one
    /// last in the serial join and first over frames, and keeps the reason.
    @Test
    void aRefusedJoinKeepsItsReason() {
        final QueryContext ctx = QueryContext.uncancellable();
        joinRefused(sides -> JoinCursor.open(sides.left, sides.right, "sideways", null, 0L, TWO, ctx),
                "cannot run an unknown join [kind=sideways]");
        joinRefused(sides -> JoinCursor.open(sides.left, sides.right, "cross", null, 0L, X, ctx),
                "cannot join into a different number of columns [fields=1, left=1, right=1]");
        final Sides sides = new Sides(new Broken("left"), new Broken("right"));
        final Throwable thrown = catchThrowable(
                () -> JoinCursor.open(sides.left, sides.right, "inner", UNKNOWN, 0L, TWO, ctx));
        assertThat(thrown).isInstanceOf(CdbException.class).hasMessageContaining("no_such_function");
        assertClosed(thrown, sides.left, sides.right);
    }

    /// A join over frames refused for its kind closes the right side and the frames' reader, and keeps the reason.
    @Test
    void aRefusedJoinOverFramesKeepsItsReason() {
        final BrokenReader reader = new BrokenReader(List.of());
        final Broken right = new Broken("right");
        final FrameSource source = FrameSource.of(SCAN, reader, 10, QueryContext.uncancellable());
        final Throwable thrown = catchThrowable(
                () -> JoinCursor.parallel(source, right, "sideways", null, 0L, TWO));
        assertThat(thrown).hasMessage("cannot run an unknown join [kind=sideways]");
        assertThat(suppressedBelow(thrown)).containsExactlyInAnyOrder(right.unclosed, reader.unclosed);
        assertThat(right.closes).isOne();
        assertThat(reader.closes).isOne();
    }

    /// Both helpers that close several cursors close every one and throw the first failure with the others inside.
    @Test
    void aFailedCloseSkipsNoOtherClose() {
        final Broken a = new Broken("a");
        final Broken b = new Broken("b");
        final Broken c = new Broken("c");
        final Throwable two = catchThrowable(() -> Rows.close(a, b));
        assertThat(two).isSameAs(a.unclosed);
        assertThat(two.getSuppressed()).containsExactly(b.unclosed);
        final RowsFakes.ListCursor whole = RowsFakes.longs(1, 1);
        assertThatThrownBy(() -> Rows.close(whole, c)).isSameAs(c.unclosed);
        assertThat(whole.closed()).isTrue();

        final Broken first = new Broken("first");
        final Broken right = new Broken("right");
        final Broken left = new Broken("left");
        final Throwable three = catchThrowable(() -> JoinCursor.FrameJoin.close(first, right, left));
        assertThat(three).isSameAs(first.unclosed);
        assertThat(three.getSuppressed()).containsExactly(right.unclosed, left.unclosed);
        final Broken only = new Broken("only");
        assertThatThrownBy(() -> JoinCursor.FrameJoin.close(null, RowsFakes.longs(1, 1), only))
                .isSameAs(only.unclosed);
    }

    /// An exchange that failed, with an exception or an Error, fails the same way at every later `next`, and has closed
    /// its source once.
    @Test
    void anExchangeRepeatsItsFailure() {
        for (final Throwable failure : List.of(new CdbException("cannot read rows", -1), new AssertionError("rows"))) {
            final BrokenReader reader = new BrokenReader(List.of(new UnreadablePartition(failure)));
            try (final QueryPool pool = QueryPool.of(0)) {
                final Cursor exchange = new ExchangeCursor(
                        FrameSource.of(SCAN, reader, 10, new QueryContext(null, pool)));
                assertThat(catchThrowable(exchange::next)).isSameAs(failure);
                assertThat(catchThrowable(exchange::next)).isSameAs(failure);
                assertThat(failure.getSuppressed()).containsExactly(reader.unclosed);
                exchange.close();
                assertThat(reader.closes).isOne();
            }
        }
    }

    /// The sort over frames fails the same way at every later `next`; the failures of closing the job and the source
    /// are kept, both, inside it.
    @Test
    void aSortOverFramesRepeatsItsFailure() {
        for (final Throwable failure : List.of(new CdbException("cannot sort rows", -1), new AssertionError("rows"))) {
            final RuntimeException job = new CdbException("cannot close job", -1);
            final RuntimeException source = new CdbException("cannot close source", -1);
            final Cursor sort = merged(work -> new BrokenJob(work, failure, job), source);
            assertThat(catchThrowable(sort::next)).isSameAs(failure);
            assertThat(catchThrowable(sort::next)).isSameAs(failure);
            assertThat(failure.getSuppressed()).containsExactly(job);
            assertThat(job.getSuppressed()).containsExactly(source);
            sort.close();
        }
    }

    /// A frame whose rows cannot be sorted closes its input, whose close failure is inside the frame's.
    @Test
    void aSortedFrameKeepsTheFailureOfItsRows() {
        final Broken frame = new Broken("frame");
        try (final QueryPool pool = QueryPool.of(0)) {
            final Cursor sort = SortCursor.merged(X, List.of(new Plan.SortKey(0, false)), -1, 1, _ -> frame,
                    work -> pool.submit(1, work, new QueryContext(null, pool)), () -> { });
            final Throwable thrown = catchThrowable(sort::next);
            assertThat(thrown).isSameAs(frame.unread);
            assertThat(thrown.getSuppressed()).containsExactly(frame.unclosed);
        }
    }

    /// The operators that keep rows by key close a child that cannot name its columns, and keep the reason.
    @Test
    void aKeyedOperatorKeepsTheFailureOfItsChild() {
        final Nameless distinct = new Nameless(new CdbException("cannot name columns", -1));
        assertThat(catchThrowable(() -> new DistinctCursor(distinct))).isSameAs(distinct.nameless);
        assertThat(distinct.nameless.getSuppressed()).containsExactly(distinct.unclosed);
        final Nameless latest = new Nameless(new CdbException("cannot name columns", -1));
        final Plan.LatestOn spec = new Plan.LatestOn(null, 0, new int[] {0}, false);
        assertThat(catchThrowable(() -> new LatestOnCursor(latest, spec))).isSameAs(latest.nameless);
        assertThat(latest.nameless.getSuppressed()).containsExactly(latest.unclosed);
    }

    /// An `Error` while an operator is built closes its inputs as an exception does, and is the one thrown.
    @Test
    void anErrorWhileBuildingClosesTheInputs() {
        final OutOfMemoryError failure = new OutOfMemoryError("injected");
        final List<Field> unreadable = new FailingList<>(failure);
        final List<Bound> keys = new FailingList<>(failure);
        final QueryContext ctx = QueryContext.uncancellable();
        final List<Function<Broken, Cursor>> builds = List.of(
                input -> new GroupByCursor(input, new Plan.Aggregate(null, keys, List.of(), X), 0L),
                input -> new SampleByCursor(input, new Plan.SampleBy(null, 0, 1, "h", keys, List.of(), List.of(),
                        List.of(new Field("ts", CdbType.TIMESTAMP))), 0L));
        for (final Function<Broken, Cursor> build : builds) {
            final Broken input = new Broken("input");
            assertThat(catchThrowable(() -> build.apply(input))).isSameAs(failure);
            assertThat(input.closes).isOne();
        }
        final List<Function<Sides, Cursor>> joins = List.of(
                sides -> JoinCursor.open(sides.left, sides.right, "cross", null, 0L, unreadable, ctx),
                sides -> JoinCursor.open(sides.left, sides.right, "inner",
                        new Bound.Call("upper", keys, CdbType.BOOLEAN), 0L, TWO, ctx));
        for (final Function<Sides, Cursor> join : joins) {
            final Sides sides = new Sides(new Broken("left"), new Broken("right"));
            assertThat(catchThrowable(() -> join.apply(sides))).isSameAs(failure);
            assertThat(sides.left.closes).isOne();
            assertThat(sides.right.closes).isOne();
        }
        final BrokenReader reader = new BrokenReader(List.of());
        final Broken right = new Broken("right");
        final FrameSource source = FrameSource.of(SCAN, reader, 10, ctx);
        assertThat(catchThrowable(() -> JoinCursor.parallel(source, right, "cross", null, 0L, unreadable)))
                .isSameAs(failure);
        assertThat(right.closes).isOne();
        assertThat(reader.closes).isOne();
        final Plan.LatestOn latest = new Plan.LatestOn(null, 0, new int[] {0}, false);
        final List<Function<Cursor, Cursor>> named = List.of(DistinctCursor::new,
                input -> new LatestOnCursor(input, latest), input -> new SetOpCursor("union", input, new Broken("b")));
        for (final Function<Cursor, Cursor> build : named) {
            final Nameless input = new Nameless(failure);
            final int before = failure.getSuppressed().length;
            assertThat(catchThrowable(() -> build.apply(input))).isSameAs(failure);
            assertThat(failure.getSuppressed()).hasSize(before + 1).endsWith(input.unclosed);
        }
    }

    /// Partials closed before they are read start no job and have no page.
    @Test
    void closedPartialsStartNothing() {
        final int[] released = new int[1];
        final DistinctCursor.FramePartials partials = new DistinctCursor.FramePartials(X, () -> {
            throw new AssertionError("started after the close");
        }, () -> released[0]++);
        partials.close();
        partials.close();
        assertThat(partials.next()).isNull();
        assertThat(released).containsExactly(1);
    }

    /// The newest row of each key read newest first closes its frames when a partition cannot say whether it holds a
    /// NULL key, and keeps the reason.
    @Test
    void latestOnKeepsTheFailureOfAPartition() {
        final Plan.Scan scan = new Plan.Scan("t", new int[] {3}, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), true,
                List.of(new Field("s", CdbType.SYMBOL)));
        final Plan.LatestOn spec = new Plan.LatestOn(scan, 0, new int[] {0}, true);
        final List<Function<FrameSource, Cursor>> builds = List.of(
                source -> LatestOnCursor.newestFirst(source, spec),
                source -> LatestOnCursor.newestFrames(source, spec));
        for (final Function<FrameSource, Cursor> build : builds) {
            final RuntimeException failure = new CdbException("cannot read nulls", -1);
            final BrokenReader reader = new BrokenReader(List.of(new UnreadablePartition(failure)));
            final FrameSource source = FrameSource.of(scan, reader, 10, QueryContext.uncancellable());
            assertThat(catchThrowable(() -> build.apply(source))).isSameAs(failure);
            assertThat(failure.getSuppressed()).containsExactly(reader.unclosed);
            assertThat(reader.closes).isOne();
        }
    }

    /// Whichever read of the snapshot's partitions fails, a sort read late closes the snapshot once, its close failure
    /// inside the reason.
    @Test
    void aLateReadSortClosesItsReaderWhereverItFails() {
        final Plan.Sort sort = new Plan.Sort(new Plan.Scan("t", new int[] {1, 2}, Long.MIN_VALUE, Long.MAX_VALUE,
                List.of(), false, List.of(new Field("x", CdbType.LONG), new Field("d", CdbType.DOUBLE))),
                List.of(new Plan.SortKey(0, true)), 3);
        int failed = 0;
        while (true) {
            final BrokenReader reader = new BrokenReader(List.of(RowsFakes.partition(0, 20)), failed);
            final Cursor[] opened = new Cursor[1];
            final Throwable thrown = catchThrowable(() -> opened[0] = LateReadCursor.open(sort, reader, 0L,
                    ColumnUse.of(sort), QueryContext.uncancellable()));
            if (thrown == null) {
                assertThatThrownBy(opened[0]::close).isSameAs(reader.unclosed);
                break;
            }
            assertThat(thrown).isSameAs(reader.unread);
            assertThat(thrown.getSuppressed()).containsExactly(reader.unclosed);
            assertThat(reader.closes).isOne();
            failed++;
        }
        assertThat(failed).as("reads of the partitions while opening").isGreaterThan(1);
    }

    /// Sorted frames whose source fails to close fail the sort the same way at every later `next`, never with an end
    /// that hides the rows; a sort of no frames ends at once.
    @Test
    void aSortWhoseSourceFailsToCloseRepeatsIt() {
        final RuntimeException source = new CdbException("cannot close source", -1);
        try (final QueryPool pool = QueryPool.of(0)) {
            final QueryContext ctx = new QueryContext(null, pool);
            final Cursor sort = merged(work -> pool.submit(1, work, ctx), source);
            assertThat(catchThrowable(sort::next)).isSameAs(source);
            assertThat(catchThrowable(sort::next)).isSameAs(source);
            sort.close();
            final Cursor empty = SortCursor.merged(X, List.of(new Plan.SortKey(0, false)), -1, 0,
                    _ -> RowsFakes.longs(3, 3), work -> pool.submit(0, work, ctx), () -> { });
            assertThat(RowsFakes.drain(empty).rows()).isEmpty();
        }
    }

    private static void assertRefused(final ThrowingBuild build, final String message, final Broken... inputs) {
        final Throwable thrown = catchThrowable(build::run);
        assertThat(thrown).isInstanceOf(CdbException.class).hasMessage(message);
        assertClosed(thrown, inputs);
    }

    private static void assertCauseWithCloses(
            final ThrowingBuild build,
            final Throwable cause,
            final Broken... inputs
    ) {
        final Throwable thrown = catchThrowable(build::run);
        assertThat(thrown).isSameAs(cause);
        assertClosed(thrown, inputs);
    }

    private static void assertClosed(final Throwable thrown, final Broken... inputs) {
        final List<Throwable> expected = new ArrayList<>();
        for (final Broken input : inputs) {
            assertThat(input.closes).as("%s closed once", input.name).isOne();
            expected.add(input.unclosed);
        }
        assertThat(suppressedBelow(thrown)).containsExactlyInAnyOrderElementsOf(expected);
    }

    private static void joinRefused(final Function<Sides, Cursor> join, final String message) {
        final Sides sides = new Sides(new Broken("left"), new Broken("right"));
        assertRefused(() -> join.apply(sides), message, sides.left, sides.right);
    }

    private static Cursor merged(
            final Function<IntFunction<SortCursor>, Job<SortCursor>> submit,
            final RuntimeException source
    ) {
        return SortCursor.merged(X, List.of(new Plan.SortKey(0, false)), -1, 1, _ -> RowsFakes.longs(3, 3), submit,
                () -> {
                    throw source;
                });
    }

    /// Every failure suppressed into `thrown`, and into those.
    private static List<Throwable> suppressedBelow(final Throwable thrown) {
        final List<Throwable> all = new ArrayList<>();
        for (final Throwable suppressed : thrown.getSuppressed()) {
            all.add(suppressed);
            all.addAll(suppressedBelow(suppressed));
        }
        return all;
    }

    /// Throws `failure`, an unchecked one.
    private static RuntimeException raise(final Throwable failure) {
        if (failure instanceof final Error e) {
            throw e;
        }
        throw (RuntimeException) failure;
    }

    /// What builds a cursor and fails.
    private interface ThrowingBuild {

        void run();
    }

    private record Sides(Broken left, Broken right) {
    }

    /// A cursor of one LONG column whose rows cannot be read and whose close fails.
    private static final class Broken implements Cursor {

        private final String name;
        private final RuntimeException unclosed;
        private final RuntimeException unread;
        private int closes;

        Broken(final String name) {
            this.name = name;
            unclosed = new CdbException("cannot close [name=" + name + ']', -1);
            unread = new CdbException("cannot read [name=" + name + ']', -1);
        }

        @Override
        public List<Field> fields() {
            return X;
        }

        @Override
        public Page next() {
            throw unread;
        }

        @Override
        public void close() {
            closes++;
            throw unclosed;
        }
    }

    /// A list whose every read throws `failure`, as one that finds no memory.
    private static final class FailingList<T> extends AbstractList<T> {

        private final Error failure;

        FailingList(final Error failure) {
            this.failure = failure;
        }

        @Override
        public T get(final int index) {
            throw failure;
        }

        @Override
        public int size() {
            throw failure;
        }
    }

    /// A cursor that cannot name its columns and whose close fails.
    private static final class Nameless implements Cursor {

        private final Throwable nameless;
        private final RuntimeException unclosed = new CdbException("cannot close", -1);

        Nameless(final Throwable nameless) {
            this.nameless = nameless;
        }

        @Override
        public List<Field> fields() {
            throw raise(nameless);
        }

        @Override
        public Page next() {
            throw new AssertionError("read without columns");
        }

        @Override
        public void close() {
            throw unclosed;
        }
    }

    /// A job whose frame fails and whose close fails after.
    private record BrokenJob(
            IntFunction<SortCursor> work,
            Throwable failure,
            RuntimeException unclosed
    ) implements Job<SortCursor> {

        @Override
        public int frames() {
            return 1;
        }

        @Override
        public SortCursor await(final int frame) {
            throw raise(failure);
        }

        @Override
        public void close() {
            throw unclosed;
        }
    }

    /// A snapshot whose close fails, and whose partitions cannot be read unless given, nor after `reads` reads.
    private static final class BrokenReader implements TableReader {

        private final List<PartitionReader> partitions;
        private final RuntimeException unclosed = new CdbException("cannot close snapshot", -1);
        private final RuntimeException unread = new CdbException("cannot read partitions", -1);
        private int closes;
        private int reads;

        BrokenReader() {
            this(null, 0);
        }

        BrokenReader(final List<PartitionReader> partitions) {
            this(partitions, Integer.MAX_VALUE);
        }

        BrokenReader(final List<PartitionReader> partitions, final int reads) {
            this.partitions = partitions;
            this.reads = reads;
        }

        @Override
        public TableDef def() {
            return RowsFakes.table();
        }

        @Override
        public List<PartitionReader> partitions() {
            if (reads == 0) {
                throw unread;
            }
            reads--;
            return partitions;
        }

        @Override
        public List<PartitionReader> detachedPartitions() {
            return List.of();
        }

        @Override
        public List<ParquetPartition> parquetPartitions() {
            return List.of();
        }

        @Override
        public long rowCount() {
            return 0;
        }

        @Override
        public void close() {
            closes++;
            throw unclosed;
        }
    }

    /// A partition of five rows none of whose values can be read.
    private record UnreadablePartition(Throwable failure) implements PartitionReader {

        @Override
        public long lowerBound() {
            return 0;
        }

        @Override
        public long minTimestamp() {
            return 0;
        }

        @Override
        public long maxTimestamp() {
            return 4;
        }

        @Override
        public long rowCount() {
            return 5;
        }

        @Override
        public boolean mayHoldNull(final int column) {
            throw raise(failure);
        }

        @Override
        public void longs(final int column, final long from, final int n, final long[] dst) {
            throw raise(failure);
        }

        @Override
        public void doubles(final int column, final long from, final int n, final double[] dst) {
            throw raise(failure);
        }

        @Override
        public void booleans(final int column, final long from, final int n, final byte[] dst) {
            throw raise(failure);
        }

        @Override
        public void texts(final int column, final long from, final int n, final String[] dst) {
            throw raise(failure);
        }
    }
}
