package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static dev.marregui.cdb.internal.store.Eventually.await;
import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.TableStates.state;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// One thread applies the commits of every table: a table that never stops committing keeps none of the others waiting,
/// and a read of a table waits for as long as the thread makes progress with the tables before it.
class ApplierTurnTest {

    private static final long TS = micros("2026-11-01T00:00:00Z");
    // no other writer holds a table in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // a read's wait in the case where it must outlast a write: 3.7 s above a step of it, for a loaded machine
    private static final long READ_WAIT_NANOS = TimeUnit.SECONDS.toNanos(4L);
    // how long each day of that write takes: fourteen of them outlast the read's wait
    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(300L);
    private static final int DAYS = 14;

    /// The store's file operations are watched no longer.
    @AfterEach
    void unwatch() {
        StoreFiles.recorder = null;
    }

    /// Each batch of `a` finds the next commit of `a` logged before it ends: its turn ends all the same, and `b`, which
    /// was queued meanwhile, is applied and read while `a` goes on.
    @Test
    void aTableThatNeverStopsKeepsNoOtherWaiting(@TempDir final Path root) throws Exception {
        final AtomicInteger batches = new AtomicInteger();
        final AtomicBoolean more = new AtomicBoolean(true);
        try (final ExecutorService writers = Executors.newSingleThreadExecutor(Thread.ofPlatform()
                .name("test-applier-writer").factory());
             final ExecutorService readers = Executors.newSingleThreadExecutor(Thread.ofPlatform()
                     .name("test-applier-reader").factory());
             final Store store = open(root)) {
            store.readWaitNanos = Eventually.EVENTUALLY_NANOS;
            StoreFiles.recorder = onValue(root, () -> {
                if (more.get()) {
                    final int n = batches.incrementAndGet();
                    done(writers.submit(() -> commit(store, "a", n, 1)));
                }
            });
            try {
                commit(store, "a", 0, 1);
                assertEventually(() -> batches.get() > 1, "the batches of a");
                commit(store, "b", 0, 1);
                // on a thread of its own: behind a turn without an end the read has none either
                assertThat(rowsOfB(readers, store).get(Eventually.EVENTUALLY_NANOS, TimeUnit.NANOSECONDS))
                        .isEqualTo(1L);
                final int before = batches.get();
                assertEventually(() -> batches.get() > before, "a still commits and is applied");
            } finally {
                // the close waits for the turn, which has no end without this when the test fails
                more.set(false);
            }
        }
    }

    /// `a` is queued again in each of its own turns, and `b`, which no read waits for, is due by its deadline alone: a
    /// pass ends with the tables queued at its begin, and the deadlines come after it.
    @Test
    void aTableDueByItsDeadlineIsServedBesideOneThatNeverStops(@TempDir final Path root) throws Exception {
        final AtomicInteger batches = new AtomicInteger();
        final AtomicBoolean more = new AtomicBoolean(true);
        try (final ExecutorService writers = Executors.newSingleThreadExecutor(Thread.ofPlatform()
                .name("test-applier-writer").factory());
             final Store store = open(root)) {
            final TableState a = state(store, "a");
            // a checkpoint of a would end the chain of its turns
            store.checkpointRecords = Integer.MAX_VALUE;
            store.checkpointIdleNanos = TimeUnit.HOURS.toNanos(1L);
            StoreFiles.recorder = onValue(root, () -> {
                if (more.get()) {
                    final int n = batches.incrementAndGet();
                    done(writers.submit(() -> commit(store, "a", n, 1)));
                    a.demand();
                }
            });
            try {
                commit(store, "a", 0, 1);
                assertEventually(() -> batches.get() > 1, "the batches of a");
                commit(store, "b", 0, 1);
                final TableState b = state(store, "b");
                assertEventually(() -> b.appliedTxn() == 1L, "b applied at its deadline");
            } finally {
                more.set(false);
            }
        }
    }

    /// The write of `a` takes longer than a read's wait, each of its days less: a read of `b`, queued behind it, gets
    /// its row.
    @Test
    void aReadWaitsBehindAnotherTableThatGoesOn(@TempDir final Path root) throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch reading = new CountDownLatch(1);
        try (final ExecutorService readers = Executors.newSingleThreadExecutor(Thread.ofPlatform()
                .name("test-applier-reader").factory());
             final Store store = open(root)) {
            store.readWaitNanos = READ_WAIT_NANOS;
            StoreFiles.recorder = onValue(root, () -> {
                entered.countDown();
                await(reading, "the read waits");
                final long startNanos = System.nanoTime();
                assertEventually(() -> System.nanoTime() - startNanos >= STEP_NANOS, "a slow day");
            });
            commit(store, "a", 0, DAYS);
            await(entered, "the write of a");
            commit(store, "b", 0, 1);
            final TableState b = state(store, "b");
            final long startNanos = System.nanoTime();
            final Future<Long> rows = rowsOfB(readers, store);
            assertEventually(b::demanded, "the read waits");
            reading.countDown();
            assertThat(rows.get(Eventually.EVENTUALLY_NANOS, TimeUnit.NANOSECONDS)).isEqualTo(1L);
            assertThat(System.nanoTime() - startNanos).as("the write outlasted the read's wait")
                    .isGreaterThan(READ_WAIT_NANOS);
        }
    }

    /// The write of `a` stands still: the read of `b` behind it is refused, and a later one gets the row.
    @Test
    void aReadBehindATableThatStandsStillIsRefused(@TempDir final Path root) throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);
        try (final Store store = open(root)) {
            StoreFiles.recorder = onValue(root, () -> {
                entered.countDown();
                await(released, "the test lets the write go");
            });
            try {
                commit(store, "a", 0, 1);
                await(entered, "the write of a");
                commit(store, "b", 0, 1);
                store.readWaitNanos = TimeUnit.MILLISECONDS.toNanos(1L);
                assertThatThrownBy(() -> store.reader("b")).isInstanceOfSatisfying(CdbException.class,
                        e -> assertThat(e.isNotYetApplied()).isTrue());
            } finally {
                released.countDown();
            }
            store.readWaitNanos = Eventually.EVENTUALLY_NANOS;
            try (final TableReader b = store.reader("b")) {
                assertThat(b.rowCount()).isEqualTo(1L);
            }
        }
    }

    /// The apply lock of `b` is held while the thread still writes `a`, which is before it: that is what the reads of
    /// `b` wait for, so they count it.
    @Test
    void aTableThatIsHeldBeforeItsTurnCountsTheProgressBeforeIt(@TempDir final Path root) throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);
        try (final Store store = open(root)) {
            StoreFiles.recorder = onValue(root, () -> {
                entered.countDown();
                await(released, "the test lets the write go");
            });
            final TableState b = state(store, "b");
            ApplyLocks.lockApply(b);
            try {
                final long heldNanos = System.nanoTime();
                commit(store, "a", 0, 1);
                await(entered, "the write of a");
                commit(store, "b", 0, 1);
                assertThat(store.applier().progressBefore(b) - heldNanos)
                        .as("nanos from the take of the lock to the progress b counts from").isNotNegative();
            } finally {
                released.countDown();
                b.applyLock.unlock();
            }
        }
    }

    /// The turn of `b` found its apply lock held, and the lock is free by the time the thread writes `a`: until the
    /// thread comes back to it, `b` is behind `a`, and its reads count what the thread does there.
    @Test
    void aTableWhoseLockWasHeldCountsTheProgressBeforeItsRetry(@TempDir final Path root) throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch released = new CountDownLatch(1);
        try (final Store store = open(root)) {
            StoreFiles.recorder = onValue(root, () -> {
                entered.countDown();
                await(released, "the test lets the write go");
            });
            final TableState b = state(store, "b");
            try {
                final long queuedNanos;
                ApplyLocks.lockApply(b);
                try {
                    final long heldNanos = System.nanoTime();
                    commit(store, "b", 0, 1);
                    b.demand();
                    store.applier().demanded(b);
                    assertEventually(() -> b.lockedOut, "the turn of b finds its lock held");
                    assertThat(store.applier().progressBefore(b) - heldNanos)
                            .as("nanos from the take of the lock to the turn of b").isNotNegative();
                    queuedNanos = System.nanoTime();
                    commit(store, "a", 0, 1);
                    state(store, "a").demand();
                    store.applier().demanded(state(store, "a"));
                    await(entered, "the write of a");
                } finally {
                    b.applyLock.unlock();
                }
                assertThat(store.applier().progressBefore(b) - queuedNanos)
                        .as("nanos from the commit of a to the progress b counts from").isNotNegative();
            } finally {
                released.countDown();
            }
        }
    }

    /// The holder of the apply lock of `b` stands still: a read of `b` is refused, though commits go on queueing the
    /// table and the thread goes on looking at it.
    @Test
    void aReadBehindAHolderThatStandsStillIsRefused(@TempDir final Path root) throws Exception {
        try (final ExecutorService readers = Executors.newSingleThreadExecutor(Thread.ofPlatform()
                .name("test-applier-reader").factory());
             final Store store = open(root)) {
            final TableState b = state(store, "b");
            ApplyLocks.lockApply(b);
            try {
                commit(store, "b", 0, 1);
                store.readWaitNanos = TimeUnit.MILLISECONDS.toNanos(200L);
                final Future<Long> rows = rowsOfB(readers, store);
                final AtomicInteger commits = new AtomicInteger();
                // a commit every look, each of which queues b again
                assertEventually(() -> {
                    commit(store, "b", commits.incrementAndGet(), 1);
                    return rows.isDone();
                }, "the read is refused");
                assertThatThrownBy(rows::get).cause().isInstanceOfSatisfying(CdbException.class,
                        e -> assertThat(e.isNotYetApplied()).isTrue());
            } finally {
                b.applyLock.unlock();
                store.readWaitNanos = Eventually.EVENTUALLY_NANOS;
            }
        }
    }

    private static Store open(final Path root) {
        final Store store = Store.open(root);
        for (final String table : List.of("a", "b")) {
            store.create(new TableDef(table, List.of(
                    new ColumnDef("value", CdbType.DOUBLE),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L), false);
        }
        return store;
    }

    private static Future<Long> rowsOfB(final ExecutorService readers, final Store store) {
        return readers.submit(() -> {
            try (final TableReader reader = store.reader("b")) {
                return reader.rowCount();
            }
        });
    }

    // one commit of a row a day, so that its apply writes one value file a day
    private static void commit(final Store store, final String table, final int offset, final int days) {
        try (final TableWriter writer = store.writer(table, WAIT_MILLIS)) {
            for (int d = 0; d < days; d++) {
                writer.newRow(TS + offset + d * Retention.DAY_MICROS);
                writer.putDouble(0, d);
                writer.endRow();
            }
            writer.commit();
        }
    }

    // runs hook on the applier's thread as it writes a value file of a
    private static SilentRecorder onValue(final Path root, final FileHook hook) {
        return new SilentRecorder() {
            @Override
            public void wrote(final Path file, final long position, final ByteBuffer bytes) throws IOException {
                if (file.startsWith(root.resolve("a")) && file.getFileName().toString().equals("value.d")) {
                    hook.run();
                }
            }
        };
    }

    private static void done(final Future<?> task) throws IOException {
        try {
            task.get(Eventually.EVENTUALLY_NANOS, TimeUnit.NANOSECONDS);
        } catch (final Exception e) {
            throw new IOException("cannot commit during an apply", e);
        }
    }
}
