package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbCancel;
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
import static org.assertj.core.api.Assertions.assertThat;

/// A read waits for its table's queued commits for as long as their apply, or the checkpoint before it, goes on: it is
/// refused once that stands still for [Store#readWaitNanos], and at once when the table is given up or the statement
/// cancelled.
///
/// The thread that writes is held in [StoreFiles#recorder], a static: safe because cdb's tests run no two classes at
/// once in one JVM.
class StoreReadProgressTest {

    private static final long TS = micros("2026-11-01T00:00:00Z");
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // a read's wait in the cases where it must outlast the whole work: 3.7 s above a step of it, for a loaded machine
    private static final long READ_WAIT_NANOS = TimeUnit.SECONDS.toNanos(4L);
    // how long each step of the work takes: fourteen of them outlast the read's wait
    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(300L);
    private static final int STEPS = 14;
    private static final int DAYS = 3;

    @AfterEach
    void clearRecorder() {
        StoreFiles.recorder = null;
    }

    /// The write of a batch, or the forces of the files or of the new folders by the checkpoint the batch waits behind,
    /// take longer than a read's wait, each of them less: the read gets the rows.
    @ParameterizedTest
    @EnumSource(Work.class)
    void aReadOutlastsAWriteThatGoesOn(final Work work, @TempDir final Path root) throws InterruptedException {
        final boolean checkpoint = work != Work.WRITE;
        final CountDownLatch reading = new CountDownLatch(1);
        final AtomicInteger steps = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        try (final Store store = open(root)) {
            final TableState state = store.states().iterator().next();
            store.readWaitNanos = READ_WAIT_NANOS;
            // a read has begun to wait once it demanded the apply; each step is counted from there
            final FileHook slow = () -> {
                entered.countDown();
                await(reading, "the read waits");
                // the steps of the one work: what the close does after it is as fast as it is
                if (steps.get() == STEPS) {
                    return;
                }
                final long startNanos = System.nanoTime();
                assertEventually(() -> System.nanoTime() - startNanos >= STEP_NANOS, "a slow step");
                steps.incrementAndGet();
            };
            StoreFiles.recorder = work.at(root, slow);
            if (checkpoint) {
                store.checkpointRecords = 1;
            }
            commitDays(store, 0, work.days);
            await(entered, "the first step");
            if (checkpoint) {
                store.checkpointRecords = Integer.MAX_VALUE;
                commitDays(store, 1, work.days);
            }
            final Read read = new Read(store, null);
            assertEventually(() -> read.thread.getState() == Thread.State.TIMED_WAITING && state.demanded(),
                    "the read waits");
            final long startNanos = System.nanoTime();
            reading.countDown();
            read.awaitEnd();
            assertThat(System.nanoTime() - startNanos).as("the write outlasted the read's wait")
                    .isGreaterThan(READ_WAIT_NANOS);
            assertThat(read.failure.get()).isNull();
            assertThat(read.rows.get()).isEqualTo(checkpoint ? 2L * work.days : work.days);
            assertThat(steps).hasValue(STEPS);
        }
    }

    /// A write that stands still refuses the read, which a later one may repeat.
    @Test
    void aReadOfAWriteThatStandsStillIsRefused(@TempDir final Path root) throws InterruptedException {
        try (final Held held = new Held(root); final Store store = open(root)) {
            store.readWaitNanos = TimeUnit.MILLISECONDS.toNanos(1L);
            commitDays(store, 0, DAYS);
            held.awaitEntered();
            final Read read = new Read(store, null);
            read.awaitEnd();
            assertThat(read.failure.get()).isInstanceOf(CdbException.class)
                    .hasMessageContaining("its logged commits are not applied yet")
                    .hasMessageContaining("suspended=false");
            held.release();
            store.readWaitNanos = Eventually.EVENTUALLY_NANOS;
            final Read later = new Read(store, null);
            later.awaitEnd();
            assertThat(later.rows.get()).isEqualTo(DAYS);
        }
    }

    /// A read that waits, its bound far off, ends at once when its table is suspended and when its statement is
    /// cancelled, the write still held.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWaitingReadEndsWithItsTableAndItsStatement(final boolean cancelled, @TempDir final Path root)
            throws InterruptedException {
        // the write is let go before the store closes, which waits for it
        try (final Store store = open(root); final Held held = new Held(root)) {
            final TableState state = store.states().iterator().next();
            // past the bound of the test's own wait: a read that waits it out fails the test
            store.readWaitNanos = 10L * Eventually.EVENTUALLY_NANOS;
            commitDays(store, 0, DAYS);
            held.awaitEntered();
            final CdbCancel cancel = new CdbCancel();
            final Read read = new Read(store, cancel);
            assertEventually(state::demanded, "the read waits");
            if (cancelled) {
                cancel.cancel();
            } else {
                state.suspend("injected apply failure");
            }
            read.awaitEnd();
            assertThat(held.isReleased()).as("the write still held").isFalse();
            if (cancelled) {
                assertThat(read.failure.get()).hasMessage(CdbException.queryCancelled().getMessage());
            } else {
                assertThat(read.failure.get()).isInstanceOf(CdbException.class)
                        .hasMessageContaining("suspended=true");
            }
        }
    }

    /// A read interrupted while it waits says so and leaves its thread interrupted.
    @Test
    void anInterruptedReadSaysSo(@TempDir final Path root) throws InterruptedException {
        try (final Store store = open(root); final Held held = new Held(root)) {
            final TableState state = store.states().iterator().next();
            store.readWaitNanos = 10L * Eventually.EVENTUALLY_NANOS;
            commitDays(store, 0, DAYS);
            held.awaitEntered();
            final Read read = new Read(store, null);
            assertEventually(state::demanded, "the read waits");
            read.thread.interrupt();
            read.awaitEnd();
            assertThat(read.failure.get()).isInstanceOf(CdbException.class)
                    .hasMessageContaining("interrupted waiting for its commits")
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(read.interrupted.get()).as("the interrupt kept").isTrue();
        }
    }

    private static Store open(final Path root) {
        final Store store = Store.open(root);
        store.create(new TableDef("a", List.of(
                new ColumnDef("value", CdbType.DOUBLE),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L), false);
        return store;
    }

    // one commit of a row a day, so that its apply writes a file a column and day
    private static void commitDays(final Store store, final int offset, final int days) {
        try (final TableWriter writer = store.writer("a", WAIT_MILLIS)) {
            for (int d = 0; d < days; d++) {
                writer.newRow(TS + offset + d * Retention.DAY_MICROS);
                writer.putDouble(0, d);
                writer.endRow();
            }
            writer.commit();
        }
    }

    private static boolean isColumn(final Path root, final Path file) {
        return file.startsWith(root.resolve("a")) && file.getFileName().toString().endsWith(".d");
    }

    private static SilentRecorder onWrite(final Path root, final FileHook hook) {
        return new SilentRecorder() {
            @Override
            public void wrote(final Path file, final long position, final ByteBuffer bytes) throws IOException {
                if (isColumn(root, file)) {
                    hook.run();
                }
            }
        };
    }

    private static SilentRecorder onForce(final Path root, final FileHook hook) {
        return new SilentRecorder() {
            @Override
            public void forcing(final Path file) throws IOException {
                if (isColumn(root, file)) {
                    hook.run();
                }
            }
        };
    }

    private static SilentRecorder onFolderForce(final Path root, final FileHook hook) {
        return new SilentRecorder() {
            @Override
            public void folderForcing(final Path folder) throws IOException {
                if (root.resolve("a").equals(folder.getParent())) {
                    hook.run();
                }
            }
        };
    }

    /// The work a read waits for, and the days whose files or folders make its steps: each has two column files.
    private enum Work {
        WRITE(STEPS / 2), FILE_FORCES(STEPS / 2), FOLDER_FORCES(STEPS);

        final int days;

        Work(final int days) {
            this.days = days;
        }

        SilentRecorder at(final Path root, final FileHook hook) {
            return switch (this) {
                case WRITE -> onWrite(root, hook);
                case FILE_FORCES -> onForce(root, hook);
                case FOLDER_FORCES -> onFolderForce(root, hook);
            };
        }
    }

    /// Holds the thread that writes a column file of `a` until closed.
    private static final class Held implements AutoCloseable {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        Held(final Path root) {
            StoreFiles.recorder = onWrite(root, () -> {
                entered.countDown();
                await(released, "the test lets the write go");
            });
        }

        void awaitEntered() {
            await(entered, "a file held");
        }

        @Override
        public void close() {
            release();
        }

        boolean isReleased() {
            return released.getCount() == 0L;
        }

        void release() {
            released.countDown();
        }
    }

    /// A read of `a` on its own thread: its row count, or its failure.
    private static final class Read {

        private final AtomicReference<RuntimeException> failure = new AtomicReference<>();
        private final AtomicReference<Long> rows = new AtomicReference<>();
        private final AtomicBoolean ended = new AtomicBoolean();
        private final AtomicBoolean interrupted = new AtomicBoolean();
        private final Thread thread;

        Read(final Store store, final CdbCancel cancel) {
            this.thread = Thread.ofPlatform().daemon().name("read-progress-test").start(
                    () -> ScopedValue.where(Store.READ_CANCEL, cancel).run(() -> {
                        try (final TableReader reader = store.reader("a")) {
                            rows.set(reader.rowCount());
                        } catch (final RuntimeException e) {
                            failure.set(e);
                        } finally {
                            interrupted.set(Thread.currentThread().isInterrupted());
                            ended.set(true);
                        }
                    }));
        }

        void awaitEnd() {
            assertEventually(ended::get, "the read ends");
        }
    }
}
