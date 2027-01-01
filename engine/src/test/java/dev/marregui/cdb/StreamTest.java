package dev.marregui.cdb;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.exec.Executor;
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

/// A query handed over batch by batch: the rows of the whole answer in their order, few held ahead of a slow receiver
/// and all of them counted, and the UTF-8 of a text written as it is stored.
class StreamTest {

    private static final String THREE_PAGES = "SELECT x, x * 0.5 h FROM long_sequence(3000)";

    @TempDir
    private Path root;
    private Cdb cdb;

    /// An empty store.
    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
    }

    /// Closes the store.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// The batches together are the whole answer's rows, each of a page at most, whatever the offset and the bound.
    @Test
    void batchesAreTheRowsOfTheWholeAnswer() {
        for (final long offset : new long[] {0L, 1L, 1_024L, 1_500L, 2_999L, 5_000L}) {
            for (final int maxRows : new int[] {0, 1, 1_024, 1_025, 2_999, 9_999}) {
                final List<Long> streamed = new ArrayList<>();
                cdb.<RuntimeException>stream(THREE_PAGES, offset, maxRows, null, batch -> {
                    assertThat(batch.rowCount()).isBetween(0, 1_024);
                    streamed.addAll(longs(batch));
                });

                assertThat(streamed).as("offset %d, maxRows %d", offset, maxRows)
                        .isEqualTo(longs(cdb.run(THREE_PAGES, offset, maxRows, null)));
            }
        }
    }

    /// A query without rows hands over one batch without rows, which tells its columns.
    @Test
    void noRowsAreOneEmptyBatch() {
        final List<CdbResult> batches = new ArrayList<>();

        cdb.<RuntimeException>stream(THREE_PAGES + " WHERE x < 0", 0L, 0, null, batches::add);

        assertThat(batches).hasSize(1);
        assertThat(batches.getFirst().rowCount()).isZero();
        assertThat(batches.getFirst().columnName(1)).isEqualTo("h");
    }

    /// While the receiver holds a batch, the query's threads read some pages ahead, then stand still at 2 MiB of them
    /// at most, all counted, though the rows left are seven times that. The rows are whole when it goes on.
    ///
    /// Threads that reach the 2 MiB together each give back the rows they were reading. Two columns make those at most
    /// 1 MiB for each thread, so the last to be refused leaves the rest held: with four columns one thread's rows are
    /// all of the 2 MiB, and nothing may be held by the time the receiver looks.
    @Test
    void aSlowReceiverHoldsFewPages() {
        final int rows = 1_000_000;
        cdb.run("CREATE TABLE big (ts TIMESTAMP, a LONG, b LONG, c LONG, d LONG) TIMESTAMP(ts) PARTITION BY DAY", 0);
        cdb.run("INSERT INTO big SELECT cast(x AS timestamp), x, x, x, x FROM long_sequence(" + rows + ')', 0);
        final QueryMemory.Budget budget = QueryMemory.budget();
        final long before = budget.usedBytes();
        final long[] seen = new long[2];

        cdb.<RuntimeException>stream("SELECT a, b FROM big", 0L, 0, null, batch -> {
            if (seen[0] == 0L) {
                final long startNanos = System.nanoTime();
                // the threads need a few milliseconds to fill 2 MiB, a starved one longer; once they began, half a
                // second would let them read every row
                while (System.nanoTime() - startNanos < TimeUnit.MILLISECONDS.toNanos(500)
                        || seen[1] < 1L << 19 && System.nanoTime() - startNanos < TimeUnit.SECONDS.toNanos(30)) {
                    seen[1] = Math.max(seen[1], budget.usedBytes() - before);
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                }
            }
            seen[0] += batch.rowCount();
        });

        assertThat(seen[0]).isEqualTo(rows);
        assertThat(seen[1]).isBetween(1L << 19, 2L << 20);
        assertThat(budget.usedBytes()).isEqualTo(before);
    }

    /// The batch the receiver holds is counted too: a page of long texts, all made for it, is more than a query holds
    /// for free.
    @Test
    void theBatchHandedOverIsCounted() {
        final int length = 3_000;
        cdb.<RuntimeException>stream("SELECT concat('" + "x".repeat(length) + "', x) s FROM long_sequence(1024)", 0L, 0,
                null, batch -> assertThat(QueryMemory.current().heldBytes())
                        .isGreaterThanOrEqualTo((long) batch.rowCount() * length));
    }

    /// While a stream's receiver stands still, its query is no longer the oldest of those that hold memory: of two
    /// started later that fill the budget together, the older waits until the other has ended, and gets what it asks.
    @Test
    void aSlowReceiverKeepsNoOtherQueryFromWaiting() throws InterruptedException {
        final AtomicInteger batches = new AtomicInteger();

        // 3 MiB are more than a query holds for free: the sort draws on the budget before the first batch, and still
        // holds its rows while the receiver has it
        cdb.<InterruptedException>stream("SELECT concat('" + "x".repeat(3_000) + "', x) s FROM long_sequence(1024)"
                + " ORDER BY s", 0L, 0, null, _ -> {
                    if (batches.getAndIncrement() == 0) {
                        theOlderOfTwoGoesOn(false, () -> { });
                    }
                });

        assertThat(batches.get()).isPositive();
    }

    /// Of two streams past their first batch that fill the budget together, the older waits and goes on while the other
    /// is refused. Once it has what it asked for it is the oldest for no other again: two more queries do the same
    /// beside it.
    @Test
    void ofTwoStreamsThatNeedMoreTheOlderGoesOn() throws InterruptedException {
        theOlderOfTwoGoesOn(true, () -> theOlderOfTwoGoesOn(false, () -> { }));
    }

    /// A column change that refuses a query's plan once rows are handed over ends the query: planned again, it would
    /// hand them over twice. Before the first batch the refusal passes, and the statement is planned again.
    @Test
    void aStalePlanIsNotRunAgainOnceRowsAreOut() {
        try (final Store store = Store.open(root.resolve("changing"))) {
            Executor.execute(change("CREATE TABLE t (ts TIMESTAMP, a LONG, b LONG) TIMESTAMP(ts)"), store, 0L);
            final Store.PlannedDefs defs = store.plannedDefs();
            assertThat(defs.apply("t")).isNotNull();
            Executor.execute(new Plan.DropColumn("t", "a"), store, 0L);
            final List<CdbResult> batches = new ArrayList<>();

            assertThatThrownBy(() -> stream(new Refused(store, 1), defs, batches)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("cannot finish a query whose table definitions changed");
            assertThat(batches).hasSize(1);
            batches.clear();
            assertThatThrownBy(() -> stream(new Refused(store, 0), defs, batches))
                    .isInstanceOf(Store.DefinitionChanged.class);
            assertThat(batches).isEmpty();
        }
    }

    /// A cancel between two batches ends the query before the next one, and what the receiver throws ends it as it is.
    /// The memory of both is given back.
    @Test
    void aCancelOrAFailureEndsTheQuery() {
        final long before = QueryMemory.budget().usedBytes();
        final CdbCancel cancel = new CdbCancel();
        final List<CdbResult> batches = new ArrayList<>();

        assertThatThrownBy(() -> cdb.<RuntimeException>stream(THREE_PAGES, 0L, 0, cancel, batch -> {
            batches.add(batch);
            cancel.cancel();
        })).isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isCancellation()).isTrue());
        assertThat(batches).hasSize(1);

        final IOException failure = new IOException("client gone");
        assertThatThrownBy(() -> cdb.<IOException>stream(THREE_PAGES, 0L, 0, null, _ -> {
            throw failure;
        })).isSameAs(failure);
        assertThat(QueryMemory.budget().usedBytes()).isEqualTo(before);
    }

    /// A statement that changes the store is refused and changes nothing.
    @Test
    void aChangeIsRefused() {
        cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY", 0);

        assertThatThrownBy(() -> cdb.<RuntimeException>stream("DROP TABLE t", 0L, 0, null, _ -> {
            throw new AssertionError("a change has no batch");
        })).isInstanceOf(CdbException.class)
                .hasMessageContaining("refuse to stream a statement that changes the store");
        assertThat(cdb.run("SHOW TABLES", 0).rowCount()).isEqualTo(1);
    }

    /// `writeText` writes the bytes `getText` encodes to: of a stored SYMBOL and VARCHAR, a computed text and an empty
    /// one, and of a letter whose first byte is that of a half pair; nothing for NULL, and `?` for the half of a pair,
    /// which a table refuses and a literal can hold.
    @Test
    void writeTextIsTheUtf8OfTheText() throws IOException {
        final String half = "a" + (char) 0xD83D + "b";
        cdb.run("CREATE TABLE t (ts TIMESTAMP, s SYMBOL, v VARCHAR) TIMESTAMP(ts) PARTITION BY DAY", 0);
        cdb.run("INSERT INTO t VALUES ('2026-01-01', 'grün', '🌍 é'), ('2026-01-02', '', ''), ('2026-01-03', null,"
                + " null), ('2026-01-04', 'grün', 'plain'), ('2026-01-05', '한', '한글')", 0);

        final CdbResult result = cdb.run("SELECT s, v, concat(s, '-', v) c, '" + half + "' h FROM t", 0);

        assertThat(result.rowCount()).isEqualTo(5);
        for (int row = 0; row < result.rowCount(); row++) {
            for (int column = 0; column < 4; column++) {
                final ByteArrayOutputStream out = new ByteArrayOutputStream();
                result.writeText(row, column, out);
                final String text = result.getText(row, column);
                assertThat(out.toByteArray()).as("row %d, column %d", row, column)
                        .isEqualTo(text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private static Plan.Change change(final String sql) {
        return (Plan.Change) Planner.plan(Parser.parse(sql), _ -> null, 0L);
    }

    private static List<Long> longs(final CdbResult result) {
        final List<Long> values = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            values.add(result.getLong(row, 0));
        }
        return values;
    }

    // a query that only counts memory, on a thread of its own; `failure` gets what ends it
    private static Thread query(final String name, final AtomicReference<Throwable> failure, final Holder holder) {
        return Thread.ofPlatform().name("test-" + name).start(() -> {
            try {
                QueryMemory.<Void, Exception>scoped(() -> {
                    holder.hold(QueryMemory.current());
                    return null;
                });
            } catch (final Exception | AssertionError e) {
                failure.set(e);
            }
        });
    }

    private static void stream(final Cursor cursor, final Store.PlannedDefs defs, final List<CdbResult> batches) {
        ScopedValue.where(Store.PLANNED_UNDER, defs).run(() -> QueryMemory.<Void, RuntimeException>scoped(() -> {
            CdbResult.<RuntimeException>stream(cursor, 0L, 0, null, -1, page -> batches.add(CdbResult.of(page)));
            return null;
        }));
    }

    // two queries that fill the budget together, both past their first batch when `sending`: the older waits for the
    // younger, which is refused, gets what it asks, gives it back and runs `then` before it ends
    private static void theOlderOfTwoGoesOn(final boolean sending, final Then then) throws InterruptedException {
        final long limit = QueryMemory.budget().limitBytes();
        // what a query holds before it draws on the budget
        final long free = 1L << 20;
        final CountDownLatch olderHolds = new CountDownLatch(1);
        final CountDownLatch youngerHolds = new CountDownLatch(1);
        final CountDownLatch olderAsks = new CountDownLatch(1);
        final AtomicReference<Throwable> older = new AtomicReference<>();
        final AtomicReference<Throwable> younger = new AtomicReference<>();

        final Thread first = query("older", older, memory -> {
            memory.add(free + limit / 2L);
            if (sending) {
                memory.startSending();
            }
            olderHolds.countDown();
            assertThat(youngerHolds.await(10, TimeUnit.SECONDS)).isTrue();
            olderAsks.countDown();
            // more than is left beside the younger's quarter, and less than without it
            memory.add(limit * 3L / 8L);
            memory.remove(limit * 3L / 8L + limit / 2L);
            then.run();
        });
        assertThat(olderHolds.await(10, TimeUnit.SECONDS)).isTrue();
        final Thread second = query("younger", younger, memory -> {
            memory.add(free + limit / 4L);
            if (sending) {
                memory.startSending();
            }
            youngerHolds.countDown();
            assertThat(olderAsks.await(10, TimeUnit.SECONDS)).isTrue();
            final long startNanos = System.nanoTime();
            while (first.isAlive() && first.getState() != Thread.State.TIMED_WAITING
                    && System.nanoTime() - startNanos < TimeUnit.SECONDS.toNanos(10)) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            memory.add(limit / 2L);
        });

        assertThat(second.join(Duration.ofSeconds(30))).isTrue();
        assertThat(first.join(Duration.ofSeconds(60))).isTrue();
        assertThat(younger.get()).isInstanceOfSatisfying(CdbException.class,
                e -> assertThat(e.isMemoryBusy()).isTrue());
        assertThat(older.get()).isNull();
    }

    /// What a query of a test counts.
    private interface Holder {
        void hold(QueryMemory memory) throws Exception;
    }

    /// The pages of a query on no table, the first `before` of them, then a read of `t`, which a stale plan is refused.
    private static final class Refused implements Cursor {

        private final int before;
        private final Cursor pages;
        private int taken;
        private final Store store;

        private Refused(final Store store, final int before) {
            this.store = store;
            this.before = before;
            pages = Executor.open(Planner.plan(Parser.parse(THREE_PAGES), _ -> null, 0L), store, 0L);
        }

        @Override
        public List<Field> fields() {
            return pages.fields();
        }

        @Override
        public Page next() {
            if (taken == before) {
                store.reader("t").close();
            }
            taken++;
            return pages.next();
        }

        @Override
        public void close() {
            pages.close();
        }
    }

    /// What a query of a test does once it has its memory.
    private interface Then {
        void run() throws InterruptedException;
    }
}
