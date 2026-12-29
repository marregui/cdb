package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.store.ViewAppendedColumnTest.createJoined;
import static dev.marregui.cdb.internal.store.ViewColumnPowerCutTest.rowsOrFailure;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY2;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY3;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.store;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/// Telling of a change of columns fails: whoever changed them hears of what failed first, with the rest added to it,
/// and nothing of the failed change is left for the next one. The folder force of one test fails by a
/// [StoreFiles#recorder], a static: safe because cdb's tests run no two classes at once in one JVM, and the test resets
/// it.
class ViewColumnTellFailsTest {

    private static final String ROWS_OF_B = "SELECT ts, count() AS n FROM b SAMPLE BY 1d";
    private static final String ROWS_OF_C = "SELECT ts, count() AS n FROM c SAMPLE BY 1d";

    /// A flush adds a column to two tables, and telling of each fails: the first failure is thrown with the second
    /// added, the second table's row is not stored, and the next flush writes and tells of its own rows alone.
    @Test
    void aFlushThrowsTheFirstFailureAndKeepsNothing(@TempDir final Path dir) {
        try (final Cdb cdb = Cdb.open(dir.resolve("store"))) {
            createJoined(cdb);
            final FailingListener listener = new FailingListener();
            store(cdb).views().listen(listener);
            final String rowsOfC = rowsOrFailure(cdb, ROWS_OF_C);
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("b").longColumn("x", 1L).at(DAY2);
                appender.table("c").longColumn("x", 1L).at(DAY2);
                final Throwable thrown = catchThrowable(appender::flush);

                assertThat(listener.thrown).hasSize(2);
                assertThat(thrown).isSameAs(listener.thrown.getFirst());
                assertThat(thrown.getSuppressed()).containsExactly(listener.thrown.getLast());

                final String rowsOfB = rowsOrFailure(cdb, ROWS_OF_B);
                appender.table("b").longColumn("v", 1L).at(DAY3);
                appender.flush();

                assertThat(listener.thrown).hasSize(2);
                assertThat(rowsOrFailure(cdb, ROWS_OF_B)).isNotEqualTo(rowsOfB);
                assertThat(rowsOrFailure(cdb, ROWS_OF_C)).startsWith("[").isEqualTo(rowsOfC);
            }
        }
    }

    /// A flush adds a column with a commit left in doubt, and telling of the column fails: the flush throws that
    /// failure, and the durable wait after it still throws for the commit rather than answer that it is durable.
    @Test
    void aFlushWhoseTellingFailsKeepsTheCommitInDoubt(@TempDir final Path dir) {
        try (final Cdb cdb = Cdb.open(dir.resolve("store"))) {
            createJoined(cdb);
            // its _txn names the definition from here on, so the flush replaces it once
            cdb.run("ALTER TABLE b SET TTL 5000 DAYS");
            final FailingListener listener = new FailingListener();
            store(cdb).views().listen(listener);
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("b").longColumn("x", 1L).at(DAY2);
                final FailingFolderForce force = new FailingFolderForce();
                StoreFiles.recorder = force;
                final Throwable thrown;
                try {
                    thrown = catchThrowable(appender::flush);
                } finally {
                    StoreFiles.recorder = null;
                }

                assertThat(force.failed.get()).as("folder forces refused").isEqualTo(1);
                assertThat(listener.thrown).hasSize(1);
                assertThat(thrown).isSameAs(listener.thrown.getFirst());
                assertThatThrownBy(() -> appender.awaitDurable(0L)).isInstanceOf(CdbException.class);
            }
        }
    }

    /// A statement on the columns fails, and so does telling of it: the statement's failure is the one thrown, with the
    /// other added.
    @Test
    void aStatementThrowsItsOwnFailure(@TempDir final Path dir) {
        try (final Cdb cdb = Cdb.open(dir.resolve("store"))) {
            createJoined(cdb);
            final FailingListener listener = new FailingListener();
            final Store store = store(cdb);
            store.views().listen(listener);
            final CdbException failure = new CdbException("fail the checkpoint", -1);
            final Runnable before = store.beforeTxnReplace;
            store.beforeTxnReplace = () -> {
                throw failure;
            };
            final Throwable thrown = catchThrowable(() -> cdb.run("ALTER TABLE b ADD COLUMN x LONG"));
            store.beforeTxnReplace = before;

            assertThat(thrown).rootCause().isSameAs(failure);
            assertThat(listener.thrown).hasSize(1);
            assertThat(thrown.getSuppressed()).contains(listener.thrown.getFirst());
        }
    }

    // fails the folder force after the next rename of a _txn, which leaves that commit in doubt
    private static final class FailingFolderForce extends SilentRecorder {

        private final AtomicInteger failed = new AtomicInteger();
        private final AtomicBoolean renamed = new AtomicBoolean();

        @Override
        public void folderForcing(final Path folder) throws IOException {
            if (renamed.compareAndSet(true, false)) {
                failed.incrementAndGet();
                throw new IOException("refuse force of the folder [folder=" + folder + ']');
            }
        }

        @Override
        public void moved(final Path from, final Path to) {
            if (to.getFileName().toString().equals(TableFiles.TXN)) {
                renamed.set(true);
            }
        }
    }

    // fails each time it is told of a change of columns, with another exception
    private static final class FailingListener implements Views.Listener {

        private final List<RuntimeException> thrown = new ArrayList<>();

        @Override
        public void columnsChanged(final String view) {
            final RuntimeException failure = new IllegalStateException("fail to tell [view=" + view + ", call="
                    + (thrown.size() + 1) + ']');
            thrown.add(failure);
            throw failure;
        }

        @Override
        public void dirty(final String view) {
            // each commit does
        }

        @Override
        public void requested(final String view, final TimeSpans output) {
            // no read here
        }
    }
}
