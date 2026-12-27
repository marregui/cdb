package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.StoreFiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// An INSERT whose files the pool cannot force, or that is interrupted while it does, fails with the disk's own
/// failure, and the table takes no commit until it is opened again.
class InsertForceTest {

    private static final String INSERT = "INSERT INTO m SELECT CAST(x * 2592000 AS TIMESTAMP), 'note-' || x, x"
            + " FROM long_sequence(100000)";
    // the bound of a wait for the statement's thread to act: far past what it takes, so only a hang reaches it
    private static final long EVENTUALLY_NANOS = TimeUnit.SECONDS.toNanos(30L);

    /// A force that fails is the cause reported, and refuses later commits, though a part before it failed otherwise.
    @Test
    void aFailedForceIsNotHiddenByAnotherFailure(@TempDir final Path root) {
        final AtomicInteger forces = new AtomicInteger();
        final CountDownLatch failed = new CountDownLatch(1);
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE m (ts TIMESTAMP, note VARCHAR, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            StoreFiles.recorder = new Forcing(file -> {
                if (!file.toString().endsWith(".d")) {
                    return;
                }
                switch (forces.incrementAndGet()) {
                    case 1 -> {
                        awaitOpen(failed);
                        throw new IllegalStateException("injected failure");
                    }
                    case 2 -> {
                        failed.countDown();
                        throw new IOException("injected force failure");
                    }
                    default -> {
                        // holds
                    }
                }
            });
            try {
                assertThatThrownBy(() -> cdb.run(INSERT)).isInstanceOf(CdbException.class)
                        .hasCauseInstanceOf(IOException.class);
            } finally {
                StoreFiles.recorder = null;
            }
            assertThatThrownBy(() -> cdb.run(INSERT)).isInstanceOf(CdbException.class)
                    .hasCauseInstanceOf(IOException.class);
        }
    }

    /// A force that fails on a pool's thread is the cause the statement reports, as one on its own thread is.
    @Test
    void aFailedForceIsTheCauseReported(@TempDir final Path root) {
        final DiskModel disk = new DiskModel(root);
        StoreFiles.recorder = disk;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE m (ts TIMESTAMP, note VARCHAR, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            disk.failForce(file -> file.toString().endsWith(".d"));
            for (int i = 0; i < 2; i++) {
                assertThatThrownBy(() -> cdb.run(INSERT)).isInstanceOf(CdbException.class)
                        .hasCauseInstanceOf(IOException.class);
            }
            disk.failForce(_ -> false);
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// The statement fails with the force's own failure when there is one, no row shows, and the table takes no commit
    /// until it is opened again: a second force of the same files could hold and hide pages the first one lost.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInterruptedForceRefusesLaterCommits(final boolean fails, @TempDir final Path root) {
        final IOException failure = new IOException("injected force failure");
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE m (ts TIMESTAMP, note VARCHAR, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            final Interrupting forces = new Interrupting(Thread.currentThread(), fails ? failure : null);
            StoreFiles.recorder = new Forcing(forces);
            try {
                assertThatThrownBy(() -> cdb.run(INSERT)).isInstanceOf(CdbException.class)
                        .hasCauseInstanceOf(IOException.class)
                        .satisfies(e -> assertThat(e.getCause() == failure).isEqualTo(fails));
            } finally {
                StoreFiles.recorder = null;
                // the statement leaves the status set; the rest of the test waits on locks
                assertThat(Thread.interrupted()).isTrue();
            }
            assertThat(forces.done).isTrue();
            assertThatThrownBy(() -> cdb.run(INSERT)).isInstanceOf(CdbException.class)
                    .hasCauseInstanceOf(IOException.class);
            assertThat(cdb.run("SELECT n FROM m").rowCount()).isZero();
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run(INSERT).updateCount()).isEqualTo(100_000L);
        }
    }

    private static void awaitOpen(final CountDownLatch latch) {
        try {
            assertThat(latch.await(EVENTUALLY_NANOS, TimeUnit.NANOSECONDS)).isTrue();
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /// What a test does as a file is forced.
    private interface Force {

        void accept(Path file) throws IOException;
    }

    /// Runs `force` for each file as it is forced, and leaves the rest of the disk alone.
    private record Forcing(Force force) implements StoreFiles.Recorder {

        @Override
        public void created(final Path path) {
        }

        @Override
        public void deleted(final Path path) {
        }

        @Override
        public void folderForcing(final Path folder) {
        }

        @Override
        public void forcing(final Path file) throws IOException {
            force.accept(file);
        }

        @Override
        public void moved(final Path from, final Path to) {
        }

        @Override
        public void truncated(final Path file, final long size) {
        }

        @Override
        public void wrote(final Path file, final long position, final ByteBuffer bytes) {
        }
    }

    /// Interrupts the statement's thread once, from the first force on another thread, when it waits for that force,
    /// and lets the force go on or fail once the statement gave the wait up.
    private static final class Interrupting implements Force {

        private final AtomicBoolean done = new AtomicBoolean();
        private final IOException failure;
        private final Thread statement;

        private Interrupting(final Thread statement, final IOException failure) {
            this.statement = statement;
            this.failure = failure;
        }

        @Override
        public void accept(final Path file) throws IOException {
            if (Thread.currentThread() == statement || !file.toString().endsWith(".d")
                    || !done.compareAndSet(false, true)) {
                return;
            }
            final long startNanos = System.nanoTime();
            // it runs the other parts first, then parks
            while (statement.getState() != Thread.State.TIMED_WAITING
                    && System.nanoTime() - startNanos < EVENTUALLY_NANOS) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
            }
            statement.interrupt();
            // the close of the job, after the wait failed, takes the status to wait for this part
            while (statement.isInterrupted() && System.nanoTime() - startNanos < EVENTUALLY_NANOS) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L));
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}
