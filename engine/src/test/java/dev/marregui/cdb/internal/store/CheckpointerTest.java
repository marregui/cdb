package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static dev.marregui.cdb.internal.store.TableStates.state;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/// The checkpoints that come due on the applier run on the store's checkpointer, so a slow force of one table keeps no
/// other table's commits unapplied:
///
/// - a commit on another table is applied and read while one table's checkpoint is held, its log's drain included
/// - a table waiting for its checkpoint costs the applier no turn
/// - a drop, a close and a direct commit wait for the checkpoint they meet, and what they leave is whole
/// - a checkpoint that fails refuses its own table's commits and no other's
/// - a table that waits long for its checkpoint takes commits only as fast as its log may grow
/// - forces made ahead of a checkpoint hold back no read of their table, and end for whoever needs its files
///
/// A checkpoint is held at [Store#beforeTxnReplace], its files forced and its `_txn` not yet replaced, or at its first
/// force. The failure case and [HeldForce] set [StoreFiles#recorder], a static: safe because cdb's tests run no two
/// classes at once in one JVM.
class CheckpointerTest {

    private static final long TS = micros("2026-11-01T00:00:00Z");
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // the bound of a wait for a thread to reach its point: only a hang reaches it
    private static final long LATCH_SECONDS = 60L;
    // a log of 4 of these is drained by its checkpoint: more than one commit's record, fewer than a hundred's
    private static final long CHECKPOINT_BYTES = 512L;
    private static final int DIRECT_ROWS = 2;

    @AfterEach
    void clearRecorder() {
        StoreFiles.recorder = null;
    }

    /// While `a`'s checkpoint is held, a commit on `b` is answered, applied and read back; so is a commit on `a` once
    /// its checkpoint ends. In the drain's case `a`'s log holds 4 checkpoints' worth, so the held checkpoint also keeps
    /// the log from taking the commit.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anotherTablesCommitIsReadWhileACheckpointIsHeld(final boolean drain, @TempDir final Path root)
            throws InterruptedException {
        try (final Store store = open(root, "a", "b"); final Held held = new Held(store)) {
            final TableState a = state(store, "a");
            final List<String> expected = new ArrayList<>();
            store.checkpointBytes = CHECKPOINT_BYTES;
            store.applierPaused = true;
            do {
                commit(store, "a", expected.size(), 1);
                expected.add(row(expected.size()));
            } while (drain && a.wal.bytes() < 4L * CHECKPOINT_BYTES);
            store.applierPaused = false;
            store.applier().wake();
            held.awaitEntered();
            commit(store, "b", 0, 1);
            assertThat(read(store, "b")).containsExactly(row(0));
            final int next = expected.size();
            final Attempt attempt = new Attempt(() -> commit(store, "a", next, 1));
            if (drain) {
                assertEventually(() -> attempt.thread.getState() == Thread.State.BLOCKED, "a's log takes no commit");
            }
            assertThat(a.checkpointed().txn()).as("a's checkpoint still held").isZero();
            held.release();
            attempt.awaitAnswered();
            expected.add(row(next));
            assertThat(read(store, "a")).containsExactlyElementsOf(expected);
            awaitCheckpointed(store, "a", expected.size());
            awaitCheckpointed(store, "b", 1L);
        }
    }

    /// `b`, applied and due by its idle time too, waits behind `a`'s held checkpoint: the passes of the applier's loop
    /// serve no table meanwhile, and `b` is checkpointed once `a`'s ends. The window is ten times the 10 ms after which
    /// the applier looks again at a table it finds busy.
    @Test
    void aTableWaitingForItsCheckpointCostsNoTurn(@TempDir final Path root) throws InterruptedException {
        try (final Store store = open(root, "a", "b"); final Held held = new Held(store)) {
            commit(store, "a", 0, 1);
            held.awaitEntered();
            store.checkpointIdleNanos = 1L;
            commit(store, "b", 0, 1);
            assertThat(read(store, "b")).containsExactly(row(0));
            final Applier applier = store.applier();
            final Thread thread = thread("cdb-applier-" + root.getFileName());
            awaitParked(applier, thread);
            final long turns = applier.turns();
            final long startNanos = System.nanoTime();
            while (System.nanoTime() - startNanos < TimeUnit.MILLISECONDS.toNanos(100L)) {
                final long passes = applier.passes();
                LockSupport.unpark(thread);
                assertEventually(() -> applier.passes() > passes, "a pass after the wake-up");
                awaitParked(applier, thread);
            }
            assertThat(applier.turns() - turns).as("turns while b waits").isZero();
            assertThat(state(store, "b").checkpointed().txn()).as("b still waits").isZero();
            held.release();
            awaitCheckpointed(store, "b", 1L);
        }
    }

    /// The checkpointer leaves `b`, handed over before the applier was paused, as it is: the applier looks at `b` again
    /// without a commit, and `b` is checkpointed once the pause ends.
    @Test
    void aTableLeftWithoutItsCheckpointIsLookedAtAgain(@TempDir final Path root) throws InterruptedException {
        try (final Store store = open(root, "a", "b"); final Held held = new Held(store)) {
            commit(store, "a", 0, 1);
            held.awaitEntered();
            commit(store, "b", 0, 1);
            assertThat(read(store, "b")).containsExactly(row(0));
            final Applier applier = store.applier();
            awaitParked(applier, thread("cdb-applier-" + root.getFileName()));
            store.applierPaused = true;
            final long turns = applier.turns();
            held.release();
            assertEventually(() -> applier.turns() > turns, "a turn of b");
            assertThat(state(store, "b").checkpointed().txn()).as("b left as it was").isZero();
            store.applierPaused = false;
            awaitCheckpointed(store, "b", 1L);
        }
    }

    /// Dropping `a` waits for its held checkpoint, and dropping `b`, which waits behind it, does not. Neither is
    /// checkpointed after its drop, and the thread goes on to checkpoint `c`.
    @Test
    void aDropDuringTheCheckpointEndsBothAndTheThreadGoesOn(@TempDir final Path root) throws InterruptedException {
        try (final Store store = open(root, "a", "b", "c"); final Held held = new Held(store)) {
            commit(store, "a", 0, 1);
            held.awaitEntered();
            commit(store, "b", 0, 1);
            assertThat(read(store, "b")).containsExactly(row(0));
            final TableState a = state(store, "a");
            final TableState b = state(store, "b");
            assertThat(store.dropTable("b", WAIT_MILLIS)).isTrue();
            final Attempt drop = new Attempt(
                    () -> assertThat(store.dropTable("a", TimeUnit.SECONDS.toMillis(LATCH_SECONDS))).isTrue());
            drop.awaitApplyLockQueue(a);
            held.release();
            drop.awaitAnswered();
            commit(store, "c", 0, 1);
            awaitCheckpointed(store, "c", 1L);
            assertThat(b.checkpointed().txn()).as("b dropped before its checkpoint").isZero();
            assertThat(root.resolve("a")).doesNotExist();
            assertThat(root.resolve("b")).doesNotExist();
        }
    }

    /// A close that meets `a`'s held checkpoint waits for it, then checkpoints `b`, still waiting for the thread, on
    /// its own thread. No thread of the store is left, both logs are empty and a reopen reads every row.
    @Test
    void aCloseDuringTheCheckpointLeavesNoThreadAndEveryRow(@TempDir final Path root) throws InterruptedException {
        final Queue<String> checkpoints = new ConcurrentLinkedQueue<>();
        final Store store = open(root, "a", "b");
        try (final Held held = new Held(store, checkpoints)) {
            commit(store, "a", 0, 1);
            held.awaitEntered();
            commit(store, "b", 0, 1);
            commit(store, "a", 1, 1);
            assertThat(read(store, "b")).containsExactly(row(0));
            final Attempt close = new Attempt(store::close);
            // it waits for the held checkpoint: its join of the thread, or its bounded wait for the apply lock
            assertEventually(() -> close.thread.getState() == Thread.State.TIMED_WAITING, "the close waits");
            held.release();
            close.awaitAnswered();
        } finally {
            store.close();
        }
        for (final Thread thread : Thread.getAllStackTraces().keySet()) {
            assertThat(thread.getName()).doesNotEndWith("-" + root.getFileName());
        }
        assertThat(checkpoints).as("the threads of the checkpoints: a's on the store's, the close's two on its own")
                .containsExactly("cdb-checkpointer-" + root.getFileName(), Attempt.NAME, Attempt.NAME);
        try (final Store reopened = Store.open(root)) {
            assertThat(state(reopened, "a").wal.records()).isZero();
            assertThat(state(reopened, "b").wal.records()).isZero();
            assertThat(read(reopened, "a")).containsExactly(row(0), row(1));
            assertThat(read(reopened, "b")).containsExactly(row(0));
        }
    }

    /// A direct commit to `a` waits for `a`'s held checkpoint, then is answered: its own checkpoint names it, and a
    /// reopen reads the logged row and its two.
    @Test
    void aDirectCommitDuringTheCheckpointFollowsIt(@TempDir final Path root) throws InterruptedException {
        try (final Store store = open(root, "a"); final Held held = new Held(store)) {
            store.directRows = DIRECT_ROWS;
            commit(store, "a", 0, 1);
            held.awaitEntered();
            final Attempt direct = new Attempt(() -> commit(store, "a", 1, DIRECT_ROWS));
            direct.awaitApplyLockQueue(state(store, "a"));
            held.release();
            direct.awaitAnswered();
            assertThat(state(store, "a").checkpointed().txn()).as("the direct commit's checkpoint").isEqualTo(2L);
            assertThat(read(store, "a")).containsExactly(row(0), row(1), row(2));
        }
        try (final Store reopened = Store.open(root)) {
            assertThat(read(reopened, "a")).containsExactly(row(0), row(1), row(2));
        }
    }

    /// `a`'s checkpoint fails: a failed force poisons the table, an Error suspends it, and either refuses its commits.
    /// `b`, due after it, is checkpointed by the same thread, and a reopen reads `a`'s answered row.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailedCheckpointRefusesItsTableAndNoOther(final boolean error, @TempDir final Path root) {
        final Path folder = root.resolve("a");
        try (final Store store = open(root, "a", "b")) {
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void forcing(final Path file) throws IOException {
                    if (error && file.startsWith(folder) && file.getFileName().toString().endsWith(".d")) {
                        throw new AssertionError("injected error [file=" + file + ']');
                    }
                    if (!error && file.equals(folder.resolve(TableFiles.TXN + ".tmp"))) {
                        throw new IOException("injected force failure [file=" + file + ']');
                    }
                }
            };
            commit(store, "a", 0, 1);
            final TableState a = state(store, "a");
            assertEventually(() -> error ? a.suspended() : a.poisoned(), "a given up");
            assertThatThrownBy(() -> commit(store, "a", 1, 1)).isInstanceOf(CdbException.class);
            commit(store, "b", 0, 1);
            awaitCheckpointed(store, "b", 1L);
            assertThat(read(store, "b")).containsExactly(row(0));
            assertThat(state(store, "b").poisoned()).isFalse();
        }
        StoreFiles.recorder = null;
        try (final Store reopened = Store.open(root)) {
            assertThat(read(reopened, "a")).containsExactly(row(0));
        }
    }

    /// `b` waits behind `a`'s held checkpoint and its log outgrows what a checkpoint drains: its next commit waits,
    /// while `b` is read and `c` takes a commit. Once `a`'s checkpoint ends every commit is answered and read.
    @Test
    void aLogPastItsDrainHoldsItsTablesCommits(@TempDir final Path root) throws InterruptedException {
        try (final Store store = open(root, "a", "b", "c"); final Held held = new Held(store)) {
            store.readWaitNanos = TimeUnit.SECONDS.toNanos(LATCH_SECONDS);
            handBehind(store, held, root);
            final TableState b = state(store, "b");
            final int commits = 200;
            final Attempt writes = new Attempt(() -> {
                for (int i = 1; i < commits; i++) {
                    commit(store, "b", i, 1);
                }
            });
            assertEventually(() -> LockSupport.getBlocker(writes.thread) instanceof Checkpointer, "a commit waits");
            final long bytes = b.wal.bytes();
            assertThat(bytes).isGreaterThanOrEqualTo(4L * CHECKPOINT_BYTES);
            commit(store, "c", 0, 1);
            assertThat(read(store, "c")).containsExactly(row(0));
            assertThat(read(store, "b")).hasSizeLessThan(commits);
            assertThat(b.wal.bytes()).as("the log while b waits").isEqualTo(bytes);
            held.release();
            writes.awaitAnswered();
            assertThat(read(store, "b")).hasSize(commits);
            awaitCheckpointed(store, "b", commits);
        }
    }

    /// The same commits are answered though the checkpoint never ends, each after its bounded wait.
    @Test
    void aCommitWaitsForTheLogWithABound(@TempDir final Path root) throws InterruptedException {
        try (final Store store = open(root, "a", "b"); final Held held = new Held(store)) {
            handBehind(store, held, root);
            store.readWaitNanos = TimeUnit.MILLISECONDS.toNanos(1L);
            final TableState b = state(store, "b");
            int commits = 1;
            while (b.wal.bytes() < 5L * CHECKPOINT_BYTES) {
                commit(store, "b", commits++, 1);
            }
            assertThat(b.checkpointed().txn()).as("b still waits").isZero();
            store.readWaitNanos = TimeUnit.SECONDS.toNanos(LATCH_SECONDS);
            assertThat(read(store, "b")).hasSize(commits);
        }
    }

    /// A commit that waits for its log ends its wait at once, answered, when the store closes, its thread is
    /// interrupted or its table is suspended, though the checkpoint before it is still held.
    @ParameterizedTest
    @ValueSource(strings = {"close", "interrupt", "suspend"})
    void aWaitingCommitGivesUp(final String event, @TempDir final Path root) throws InterruptedException {
        final Store store = open(root, "a", "b");
        try (final Held held = new Held(store)) {
            handBehind(store, held, root);
            store.readWaitNanos = 1L;
            final TableState b = state(store, "b");
            int commits = 1;
            while (b.wal.bytes() < 4L * CHECKPOINT_BYTES) {
                commit(store, "b", commits++, 1);
            }
            // past the bound of the attempt's own wait: a commit that waits it out fails the test
            store.readWaitNanos = TimeUnit.SECONDS.toNanos(10L * LATCH_SECONDS);
            final int last = commits;
            final Attempt commit = new Attempt(() -> commit(store, "b", last, 1));
            assertEventually(() -> LockSupport.getBlocker(commit.thread) instanceof Checkpointer, "the commit waits");
            Attempt close = null;
            switch (event) {
                case "close" -> close = new Attempt(store::close);
                case "interrupt" -> commit.thread.interrupt();
                default -> b.suspend("test");
            }
            commit.awaitAnswered();
            assertThat(state(store, "a").checkpointed().txn()).as("a's checkpoint still held").isZero();
            held.release();
            if (close != null) {
                close.awaitAnswered();
            }
        } finally {
            store.close();
        }
        try (final Store reopened = Store.open(root)) {
            assertThat(read(reopened, "b")).hasSizeGreaterThan(1).contains(row(0));
        }
    }

    /// A long log alone holds no commit: a table that is not handed to the checkpointer takes them without a wait.
    @Test
    void aLongLogHoldsNoCommitOfATableNotHandedOver(@TempDir final Path root) throws InterruptedException {
        try (final Store store = open(root, "a")) {
            store.checkpointBytes = CHECKPOINT_BYTES;
            store.applierPaused = true;
            store.readWaitNanos = TimeUnit.SECONDS.toNanos(10L * LATCH_SECONDS);
            final TableState a = state(store, "a");
            final Attempt commits = new Attempt(() -> {
                for (int i = 0; a.wal.bytes() < 5L * CHECKPOINT_BYTES; i++) {
                    commit(store, "a", i, 1);
                }
            });
            commits.awaitAnswered();
            store.applierPaused = false;
            store.applier().wake();
        }
    }

    /// The batch a drain applies fails on the checkpointer: it counts as a failure of the applier's does. Once, the
    /// batch is retried and the table checkpointed with both rows; again and again, the table is suspended, and a
    /// reopen reads both.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailedDrainCounts(final boolean lasting, @TempDir final Path root) throws InterruptedException {
        final AtomicBoolean failed = new AtomicBoolean();
        try (final Store store = open(root, "a", "b"); final Held held = new Held(store)) {
            handBehind(store, held, root);
            final TableState b = state(store, "b");
            StoreFiles.recorder = onColumns(root.resolve("b"), () -> lasting || !failed.getAndSet(true));
            commit(store, "b", 1, 1);
            store.checkpointBytes = 1L;
            held.release();
            assertEventually(() -> b.failures > 0, "the failure counted");
            if (lasting) {
                assertEventually(b::suspended, "b suspended");
            } else {
                awaitCheckpointed(store, "b", 2L);
            }
        }
        StoreFiles.recorder = null;
        try (final Store reopened = Store.open(root)) {
            assertThat(read(reopened, "b")).containsExactly(row(0), row(1));
        }
    }

    /// `b`'s batch failed on the applier and waits for its retry when the checkpointer comes to `b`: the checkpointer
    /// writes none of it, and the applier's retry does.
    @Test
    void aTableThatWaitsForItsRetryIsNotDrained(@TempDir final Path root) throws InterruptedException {
        final Queue<String> writers = new ConcurrentLinkedQueue<>();
        try (final Store store = open(root, "a", "b"); final Held held = new Held(store)) {
            handBehind(store, held, root);
            final TableState b = state(store, "b");
            StoreFiles.recorder = onColumns(root.resolve("b"), () -> {
                writers.add(Thread.currentThread().getName());
                return writers.size() == 1;
            });
            commit(store, "b", 1, 1);
            assertEventually(() -> b.failures > 0, "the applier's batch failed");
            store.checkpointBytes = 1L;
            held.release();
            awaitCheckpointed(store, "b", 2L);
            assertThat(read(store, "b")).containsExactly(row(0), row(1));
            assertThat(writers).hasSizeGreaterThan(1).containsOnly("cdb-applier-" + root.getFileName());
        }
    }

    /// A commit applied right after the checkpointer returned its table, before it told the applier so, is
    /// checkpointed without a further commit: the applier no longer finds the table handed over.
    @Test
    void aCommitAsTheTableIsReturnedIsCheckpointed(@TempDir final Path root) {
        final AtomicBoolean first = new AtomicBoolean(true);
        try (final Store store = open(root, "a")) {
            final Thread applier = thread("cdb-applier-" + root.getFileName());
            store.beforeCheckpointEnded = () -> {
                if (first.getAndSet(false)) {
                    commit(store, "a", 1, 1);
                    assertThat(read(store, "a")).containsExactly(row(0), row(1));
                    awaitParked(store.applier(), applier);
                }
            };
            commit(store, "a", 0, 1);
            awaitCheckpointed(store, "a", 2L);
        }
    }

    /// The close waits for the checkpointer's thread, not only for the lock its checkpoint holds.
    @Test
    void aCloseWaitsForTheThread(@TempDir final Path root) throws InterruptedException {
        final CountDownLatch returned = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Store store = open(root, "a");
        try {
            final Thread applier = thread("cdb-applier-" + root.getFileName());
            store.beforeCheckpointEnded = () -> {
                returned.countDown();
                try {
                    release.await(LATCH_SECONDS, TimeUnit.SECONDS);
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            };
            commit(store, "a", 0, 1);
            assertThat(returned.await(LATCH_SECONDS, TimeUnit.SECONDS)).as("a returned").isTrue();
            final Attempt close = new Attempt(store::close);
            assertEventually(() -> !applier.isAlive() && close.thread.getState() == Thread.State.TIMED_WAITING,
                    "the close waits for the checkpointer");
            release.countDown();
            close.awaitAnswered();
        } finally {
            release.countDown();
            store.close();
        }
    }

    /// Two tables that come due in one pass of the applier are each checkpointed once, by the checkpointer.
    @Test
    void twoTablesDueAtOnceAreEachCheckpointedOnce(@TempDir final Path root) {
        final Queue<String> checkpoints = new ConcurrentLinkedQueue<>();
        try (final Store store = open(root, "a", "b")) {
            store.beforeTxnReplace = () -> checkpoints.add(Thread.currentThread().getName());
            store.applierPaused = true;
            commit(store, "a", 0, 1);
            commit(store, "b", 0, 1);
            store.applierPaused = false;
            store.applier().wake();
            awaitCheckpointed(store, "a", 1L);
            awaitCheckpointed(store, "b", 1L);
            // a third table's checkpoint follows any second one of a or b in the thread's queue
            store.create(def("c"), false);
            commit(store, "c", 0, 1);
            awaitCheckpointed(store, "c", 1L);
            final String thread = "cdb-checkpointer-" + root.getFileName();
            assertThat(checkpoints).containsExactly(thread, thread, thread);
        }
    }

    /// The checkpoint's forces of `a`'s files, made ahead of it, hold back no read of `a`: a commit answered while one
    /// is held is applied and read, whether it appends to the partition being forced or replaces it. The checkpoint
    /// that follows forces the partition again, as the held force may have missed the commit's bytes.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCommitIsReadWhileItsTablesFilesAreForced(final boolean replaces, @TempDir final Path root)
            throws InterruptedException {
        try (final HeldForce held = new HeldForce(root.resolve("a"), false); final Store store = open(root, "a")) {
            store.aheadForces = 0;
            commit(store, "a", 1, 1);
            held.awaitEntered();
            final int second = replaces ? 0 : 2;
            commit(store, "a", second, 1);
            assertThat(read(store, "a")).containsExactlyInAnyOrder(row(1), row(second));
            assertThat(state(store, "a").checkpointed().txn()).as("a's files still being forced").isZero();
            final int before = held.forces();
            held.release();
            awaitCheckpointed(store, "a", 2L);
            // both columns of the folder the second commit wrote
            assertThat(held.forces() - before).isGreaterThanOrEqualTo(2);
            assertThat(state(store, "a").poisoned()).isFalse();
        }
        StoreFiles.recorder = null;
        try (final Store reopened = Store.open(root)) {
            assertThat(state(reopened, "a").wal.records()).isZero();
            assertThat(read(reopened, "a")).hasSize(2);
        }
    }

    /// Folders forced ahead are not forced again under the lock: each file of three new partitions is forced once.
    @Test
    void aFolderForcedAheadIsForcedOnce(@TempDir final Path root) {
        try (final HeldForce held = new HeldForce(root.resolve("a"), false); final Store store = open(root, "a")) {
            held.release();
            store.aheadForces = 0;
            commitDays(store, 3);
            awaitCheckpointed(store, "a", 1L);
            assertThat(held.forces()).as("forces of three partitions of two columns").isEqualTo(6);
        }
    }

    /// The forces a checkpoint has to make are its files', a text column's two included: three partitions of two text
    /// columns and a timestamp are 5 files and the folder's entries each, 18. One fewer allowed and they are made
    /// ahead, the table's apply lock free; 18 allowed and the checkpoint makes them itself, under it.
    @ParameterizedTest
    @ValueSource(ints = {17, 18})
    void theForcesAreCountedByFile(final int allowed, @TempDir final Path root) throws InterruptedException {
        try (final HeldForce held = new HeldForce(root.resolve("a"), false); final Store store = Store.open(root)) {
            store.checkpointRecords = 1;
            store.aheadForces = allowed;
            store.create(new TableDef("a", List.of(
                    new ColumnDef("name", CdbType.VARCHAR),
                    new ColumnDef("note", CdbType.VARCHAR),
                    new ColumnDef("ts", CdbType.TIMESTAMP)), 2, PartitionBy.DAY, List.of(), 0L), false);
            try (final TableWriter writer = store.writer("a", WAIT_MILLIS)) {
                for (int d = 0; d < 3; d++) {
                    writer.newRow(TS + d * Retention.DAY_MICROS);
                    writer.putText(0, "name");
                    writer.putText(1, "note");
                    writer.endRow();
                }
                writer.commit();
            }
            held.awaitEntered();
            final TableState a = state(store, "a");
            assertThat(a.applyLock.isLocked()).as("the forces under the apply lock").isEqualTo(allowed == 18);
            held.release();
            awaitCheckpointed(store, "a", 1L);
            assertThat(held.forces()).as("forces of three partitions of three columns").isEqualTo(9);
        }
    }

    /// A direct commit that meets the forces made ahead waits for the folder being forced alone, then checkpoints with
    /// the rest: only that folder was forced ahead.
    @Test
    void aDirectCommitEndsTheForcesAhead(@TempDir final Path root) throws InterruptedException {
        try (final HeldForce held = new HeldForce(root.resolve("a"), false); final Store store = open(root, "a")) {
            store.aheadForces = 0;
            commitDays(store, 3);
            held.awaitEntered();
            store.directRows = DIRECT_ROWS;
            final TableState a = state(store, "a");
            final Attempt direct = new Attempt(() -> commit(store, "a", 1, DIRECT_ROWS));
            assertEventually(() -> a.forceLock.hasQueuedThread(direct.thread), "the direct commit waits");
            held.release();
            direct.awaitAnswered();
            assertThat(a.checkpointed().txn()).isEqualTo(2L);
            assertThat(held.threads()).filteredOn(name -> !name.equals(Attempt.NAME))
                    .as("forces of the checkpointer, one folder's").hasSize(2);
            assertThat(read(store, "a")).hasSize(3 + DIRECT_ROWS);
        }
        StoreFiles.recorder = null;
        try (final Store reopened = Store.open(root)) {
            assertThat(read(reopened, "a")).hasSize(3 + DIRECT_ROWS);
        }
    }

    /// A force made ahead fails while a direct commit waits for the files: that commit is refused rather than force
    /// them again, as the table's later ones are, and a reopen reads the answered rows alone.
    @Test
    void aFailedForceAheadRefusesTheCommitThatWaits(@TempDir final Path root) throws InterruptedException {
        try (final HeldForce held = new HeldForce(root.resolve("a"), true); final Store store = open(root, "a")) {
            store.aheadForces = 0;
            commitDays(store, 3);
            held.awaitEntered();
            store.directRows = DIRECT_ROWS;
            final TableState a = state(store, "a");
            final Attempt direct = new Attempt(() -> assertThatThrownBy(() -> commit(store, "a", 1, DIRECT_ROWS))
                    .isInstanceOf(CdbException.class));
            assertEventually(() -> a.forceLock.hasQueuedThread(direct.thread), "the direct commit waits");
            held.release();
            direct.awaitAnswered();
            assertThat(a.poisoned()).isTrue();
            assertThat(a.checkpointed().txn()).as("no checkpoint after the failure").isZero();
            assertThatThrownBy(() -> commit(store, "a", 1, 1)).isInstanceOf(CdbException.class);
            assertThat(read(store, "a")).hasSize(3);
        }
        StoreFiles.recorder = null;
        try (final Store reopened = Store.open(root)) {
            assertThat(read(reopened, "a")).hasSize(3);
        }
    }

    /// A table given up for another reason during the forces made ahead has no more of its folders forced.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aTableGivenUpEndsTheForcesAhead(final boolean suspended, @TempDir final Path root)
            throws InterruptedException {
        try (final HeldForce held = new HeldForce(root.resolve("a"), false); final Store store = open(root, "a")) {
            store.aheadForces = 0;
            commitDays(store, 3);
            held.awaitEntered();
            final TableState a = state(store, "a");
            if (suspended) {
                a.suspend("injected apply failure");
            } else {
                a.poison("injected log failure", new IOException("injected log failure"));
            }
            held.release();
            // a table handed over after it: the checkpointer is done with `a`
            store.create(def("b"), false);
            commit(store, "b", 0, 1);
            awaitCheckpointed(store, "b", 1L);
            assertThat(held.forces()).as("forces of one folder").isEqualTo(2);
        }
    }

    /// A direct commit that waits for the forces made ahead when its table is given up is refused with the reason, not
    /// with a failed force that never was.
    @Test
    void aCommitThatWaitsIsRefusedWithTheReason(@TempDir final Path root) throws InterruptedException {
        try (final HeldForce held = new HeldForce(root.resolve("a"), false); final Store store = open(root, "a")) {
            store.aheadForces = 0;
            commitDays(store, 3);
            held.awaitEntered();
            store.directRows = DIRECT_ROWS;
            final TableState a = state(store, "a");
            final Attempt direct = new Attempt(() -> assertThatThrownBy(() -> commit(store, "a", 1, DIRECT_ROWS))
                    .isInstanceOf(CdbException.class).hasMessageContaining("injected log failure"));
            assertEventually(() -> a.forceLock.hasQueuedThread(direct.thread), "the direct commit waits");
            a.poison("injected log failure", new IOException("injected log failure"));
            held.release();
            direct.awaitAnswered();
        }
    }

    /// A drop and a close during the forces made ahead wait for one folder at most: the forces of the others are not
    /// made. The dropped table's folder goes once the forces let go of it; the closed one's rows are all there.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDropAndACloseEndTheForcesAhead(final boolean drop, @TempDir final Path root) throws InterruptedException {
        final Store store = open(root, "a");
        try (final HeldForce held = new HeldForce(root.resolve("a"), false)) {
            store.aheadForces = 0;
            commitDays(store, 3);
            held.awaitEntered();
            if (drop) {
                assertThat(store.dropTable("a", WAIT_MILLIS)).isTrue();
                held.release();
                assertEventually(() -> !Files.exists(root.resolve("a")), "a's folder deleted");
                assertThat(held.forces()).as("forces of one folder").isEqualTo(2);
            } else {
                final Attempt close = new Attempt(store::close);
                assertEventually(() -> close.thread.getState() == Thread.State.TIMED_WAITING, "the close waits");
                held.release();
                close.awaitAnswered();
                assertThat(held.threads()).filteredOn(name -> !name.equals(Attempt.NAME))
                        .as("forces of the checkpointer, one folder's").hasSize(2);
            }
        } finally {
            store.close();
        }
        StoreFiles.recorder = null;
        try (final Store reopened = Store.open(root)) {
            assertThat(reopened.tables()).hasSize(drop ? 0 : 1);
            if (!drop) {
                assertThat(state(reopened, "a").wal.records()).isZero();
                assertThat(read(reopened, "a")).hasSize(3);
            }
        }
    }

    // a store whose tables' checkpoints are due after each applied commit
    private static Store open(final Path root, final String... tables) {
        final Store store = Store.open(root);
        store.checkpointRecords = 1;
        for (final String table : tables) {
            store.create(def(table), false);
        }
        return store;
    }

    // `a`'s checkpoint held, and `b`, with one row applied, handed over behind it
    private static void handBehind(final Store store, final Held held, final Path root) throws InterruptedException {
        commit(store, "a", 0, 1);
        held.awaitEntered();
        commit(store, "b", 0, 1);
        assertThat(read(store, "b")).containsExactly(row(0));
        awaitParked(store.applier(), thread("cdb-applier-" + root.getFileName()));
        store.checkpointBytes = CHECKPOINT_BYTES;
    }

    // fails a write to a column file under `folder` when `fails` says so, asked once for each
    private static SilentRecorder onColumns(final Path folder, final BooleanSupplier fails) {
        return new SilentRecorder() {
            @Override
            public void wrote(final Path file, final long position, final ByteBuffer bytes) throws IOException {
                if (file.startsWith(folder) && file.getFileName().toString().endsWith(".d") && fails.getAsBoolean()) {
                    throw new IOException("injected write failure [file=" + file + ']');
                }
            }
        };
    }

    private static TableDef def(final String name) {
        return new TableDef(name, List.of(
                new ColumnDef("value", CdbType.DOUBLE),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L);
    }

    // one commit of `rows` rows, valued from `first` up, each at TS plus its value
    private static void commit(final Store store, final String table, final int first, final int rows) {
        try (final TableWriter writer = store.writer(table, WAIT_MILLIS)) {
            for (int r = 0; r < rows; r++) {
                writer.newRow(TS + first + r);
                writer.putDouble(0, first + r);
                writer.endRow();
            }
            writer.commit();
        }
    }

    // one commit to `a` of a row a day, so of as many new partitions
    private static void commitDays(final Store store, final int days) {
        try (final TableWriter writer = store.writer("a", WAIT_MILLIS)) {
            for (int d = 0; d < days; d++) {
                writer.newRow(TS - d * Retention.DAY_MICROS);
                writer.putDouble(0, d);
                writer.endRow();
            }
            writer.commit();
        }
    }

    private static List<String> read(final Store store, final String table) {
        try (final TableReader reader = store.reader(table)) {
            return rows(reader);
        }
    }

    private static String row(final int value) {
        return (double) value + "|" + (TS + value);
    }

    private static void awaitCheckpointed(final Store store, final String table, final long txn) {
        final TableState state = state(store, table);
        assertEventually(() -> state.checkpointed().txn() == txn, table + " checkpointed at " + txn);
    }

    // the thread parked in its loop, its blocker the applier
    private static void awaitParked(final Applier applier, final Thread thread) {
        assertEventually(() -> thread.getState() == Thread.State.TIMED_WAITING
                && LockSupport.getBlocker(thread) == applier, "the applier parked");
    }

    private static Thread thread(final String name) {
        for (final Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().equals(name)) {
                return thread;
            }
        }
        return fail("no such thread [name=" + name + ']');
    }

    private static void assertEventually(final BooleanSupplier condition, final String what) {
        final long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(LATCH_SECONDS);
        long backoffNanos = TimeUnit.MICROSECONDS.toNanos(100L);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadlineNanos > 0L) {
                fail("condition not reached [what=" + what + ", waitSeconds=" + LATCH_SECONDS + ']');
            }
            LockSupport.parkNanos(backoffNanos);
            backoffNanos = Math.min(backoffNanos * 2L, TimeUnit.MILLISECONDS.toNanos(10L));
        }
    }

    /// Holds the store's first checkpoint right before it replaces `_txn`, until released or closed.
    private static final class Held implements AutoCloseable {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean first = new AtomicBoolean(true);

        Held(final Store store) {
            this(store, new ConcurrentLinkedQueue<>());
        }

        /// Adds the name of each checkpoint's thread to `checkpoints`.
        Held(final Store store, final Queue<String> checkpoints) {
            store.beforeTxnReplace = () -> {
                checkpoints.add(Thread.currentThread().getName());
                if (first.getAndSet(false)) {
                    entered.countDown();
                    try {
                        release.await(LATCH_SECONDS, TimeUnit.SECONDS);
                    } catch (final InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                }
            };
        }

        void awaitEntered() throws InterruptedException {
            assertThat(entered.await(LATCH_SECONDS, TimeUnit.SECONDS)).as("a checkpoint held").isTrue();
        }

        void release() {
            release.countDown();
        }

        @Override
        public void close() {
            release();
        }
    }

    /// The recorder that holds the first force of a column file under a folder until released or closed, and then fails
    /// it when asked to. It keeps the name of the thread of each force of those files.
    private static final class HeldForce extends SilentRecorder implements AutoCloseable {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean first = new AtomicBoolean(true);
        private final Queue<String> threads = new ConcurrentLinkedQueue<>();
        private final Path folder;
        private final boolean fails;

        HeldForce(final Path folder, final boolean fails) {
            this.folder = folder;
            this.fails = fails;
            StoreFiles.recorder = this;
        }

        @Override
        public void forcing(final Path file) throws IOException {
            if (!file.startsWith(folder) || !file.getFileName().toString().endsWith(".d")) {
                return;
            }
            threads.add(Thread.currentThread().getName());
            if (first.getAndSet(false)) {
                entered.countDown();
                try {
                    release.await(LATCH_SECONDS, TimeUnit.SECONDS);
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                if (fails) {
                    throw new IOException("injected force failure [file=" + file + ']');
                }
            }
        }

        void awaitEntered() throws InterruptedException {
            assertThat(entered.await(LATCH_SECONDS, TimeUnit.SECONDS)).as("a force held").isTrue();
        }

        void release() {
            release.countDown();
        }

        int forces() {
            return threads.size();
        }

        List<String> threads() {
            return List.copyOf(threads);
        }

        @Override
        public void close() {
            release();
        }
    }

    /// An action on a thread of its own, its failure thrown to the test that waits for it.
    private static final class Attempt {

        static final String NAME = "checkpointer-test-attempt";

        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final Thread thread;

        Attempt(final Runnable action) {
            thread = Thread.ofPlatform().daemon().name(NAME).start(() -> {
                try {
                    action.run();
                } catch (final RuntimeException | Error e) {
                    failure.set(e);
                }
            });
        }

        void awaitApplyLockQueue(final TableState state) {
            assertEventually(() -> state.applyLock.hasQueuedThread(thread), "the attempt waits on the apply lock");
        }

        void awaitAnswered() throws InterruptedException {
            thread.join(TimeUnit.SECONDS.toMillis(LATCH_SECONDS));
            assertThat(thread.isAlive()).as("the attempt still runs").isFalse();
            assertThat(failure.get()).as("the attempt's failure").isNull();
        }
    }
}
