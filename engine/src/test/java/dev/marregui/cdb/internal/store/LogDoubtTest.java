package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CommitInDoubtException;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.wal.Wal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A commit whose record may be in the log is told apart from one that was refused: a client that sends a refused row
/// again does right, one that sends a row in doubt again may store it twice.
class LogDoubtTest {

    /// The store's file operations are watched no longer.
    @AfterEach
    void unwatch() {
        StoreFiles.recorder = null;
    }

    /// The log's force fails and its end cannot be cut back: the insert is in doubt and not visible, and the reopened
    /// store holds its row. The commit after it was never written, so it is refused and not in doubt.
    @Test
    void aRowTheLogMayHoldIsInDoubt(@TempDir final Path root) {
        final Path log = root.resolve("t").resolve(Wal.FILE);
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (x LONG)");
            cdb.run("INSERT INTO t VALUES (1)");
            StoreFiles.recorder = new FailingLog(log, true);
            assertThatThrownBy(() -> cdb.run("INSERT INTO t VALUES (2)")).isInstanceOfSatisfying(
                    CommitInDoubtException.class, e -> {
                        assertThat(e.written()).isFalse();
                        assertThat(e).hasCauseInstanceOf(IOException.class);
                    });
            StoreFiles.recorder = null;
            assertThat(log.toFile().setWritable(true)).isTrue();
            assertThat(cdb.run("SELECT x FROM t").rowCount()).isEqualTo(1);
            assertThatThrownBy(() -> cdb.run("INSERT INTO t VALUES (3)")).isInstanceOf(CdbException.class)
                    .isNotInstanceOf(CommitInDoubtException.class);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM t WHERE x = 2").rowCount()).isEqualTo(1);
            assertThat(cdb.run("SELECT x FROM t").rowCount()).isEqualTo(2);
        }
    }

    /// The force fails and the cut holds: the device may have kept the record all the same, so the row is in doubt too.
    @Test
    void aRowCutAfterAFailedForceIsInDoubt(@TempDir final Path root) {
        final Path log = root.resolve("t").resolve(Wal.FILE);
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (x LONG)");
            StoreFiles.recorder = new FailingLog(log, false);
            assertThatThrownBy(() -> cdb.run("INSERT INTO t VALUES (1)")).isInstanceOfSatisfying(
                    CommitInDoubtException.class, e -> assertThat(e.written()).isFalse());
            assertThat(cdb.run("SELECT x FROM t").rowCount()).isZero();
        }
        StoreFiles.recorder = null;
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM t").rowCount()).as("rows of the log cut back").isZero();
            cdb.run("INSERT INTO t VALUES (2)");
            assertThat(cdb.run("SELECT x FROM t").rowCount()).isEqualTo(1);
        }
    }

    /// The log cannot be opened for writing, so nothing of the row is in it: the insert is refused and not in doubt,
    /// and the table takes rows again once the log can be opened. The reopened store holds those alone.
    @Test
    void aRowThatNeverReachedTheLogIsRefused(@TempDir final Path root) {
        final Path log = root.resolve("t").resolve(Wal.FILE);
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (x LONG)");
            cdb.run("INSERT INTO t VALUES (1)");
            assertThat(log.toFile().setWritable(false)).isTrue();
            try {
                assertThatThrownBy(() -> cdb.run("INSERT INTO t VALUES (2)")).isInstanceOf(CdbException.class)
                        .isNotInstanceOf(CommitInDoubtException.class).hasCauseInstanceOf(IOException.class);
            } finally {
                assertThat(log.toFile().setWritable(true)).isTrue();
            }
            cdb.run("INSERT INTO t VALUES (3)");
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM t WHERE x = 2").rowCount()).isZero();
            assertThat(cdb.run("SELECT x FROM t").rowCount()).isEqualTo(2);
        }
    }

    /// The size of the log cannot be read, before anything is written: the insert is refused alone, and the table takes
    /// rows again once it can.
    @Test
    void aRowWhoseLogCannotBeMeasuredIsRefused(@TempDir final Path root) throws IOException {
        final Path folder = root.resolve("t");
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (x LONG)");
            cdb.run("INSERT INTO t VALUES (1)");
            final Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(folder);
            Files.setPosixFilePermissions(folder, Set.of());
            try {
                assertThatThrownBy(() -> cdb.run("INSERT INTO t VALUES (2)")).isInstanceOf(CdbException.class)
                        .isNotInstanceOf(CommitInDoubtException.class).hasCauseInstanceOf(IOException.class);
            } finally {
                Files.setPosixFilePermissions(folder, permissions);
            }
            cdb.run("INSERT INTO t VALUES (3)");
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT x FROM t WHERE x = 2").rowCount()).isZero();
            assertThat(cdb.run("SELECT x FROM t").rowCount()).isEqualTo(2);
        }
    }

    /// The force of the log fails unchecked: whether the disk holds the row is as unknown as after a failed one, and
    /// the insert says so.
    @Test
    void aRowWhoseForceFailsUncheckedIsInDoubt(@TempDir final Path root) {
        final Path log = root.resolve("t").resolve(Wal.FILE);
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (x LONG)");
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void forcing(final Path file) {
                    if (file.equals(log)) {
                        throw new IllegalStateException("injected force failure");
                    }
                }
            };
            assertThatThrownBy(() -> cdb.run("INSERT INTO t VALUES (1)")).isInstanceOfSatisfying(
                    CommitInDoubtException.class, e -> {
                        assertThat(e.written()).isFalse();
                        assertThat(e).hasCauseInstanceOf(IllegalStateException.class);
                    });
            StoreFiles.recorder = null;
        }
    }

    /// Fails the log's next force, and with `readOnly` leaves the log so that no one can open it to cut it.
    private static final class FailingLog extends SilentRecorder {

        private final Path log;
        private final boolean readOnly;
        private boolean failed;

        private FailingLog(final Path log, final boolean readOnly) {
            this.log = log;
            this.readOnly = readOnly;
        }

        @Override
        public void forcing(final Path file) throws IOException {
            if (!failed && file.equals(log)) {
                failed = true;
                if (readOnly && !log.toFile().setWritable(false)) {
                    throw new IllegalStateException("cannot make log read-only [file=" + log + ']');
                }
                throw new IOException("injected force failure");
            }
        }
    }
}
