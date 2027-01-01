package dev.marregui.cdb.internal.store;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.Eventually.await;
import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static dev.marregui.cdb.internal.store.TableStates.state;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.THROWABLE;

/// A close whose last writes fail more than once tells every failure and keeps the root's lock until a close ends, and
/// the next open has every answered commit.
///
/// The cases set [StoreFiles#recorder], a static: safe because cdb's tests run no two classes at once in one JVM.
class StoreCloseFailureTest {

    private static final TableDef M = new TableDef("m", List.of(
            new ColumnDef("value", CdbType.DOUBLE),
            new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L);
    private static final TableDef N = new TableDef("n", M.columns(), 1, PartitionBy.DAY, List.of(), 0L);
    private static final long TS = micros("2026-11-01T00:00:00Z");
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // the close's wait behind a held apply lock: short, so the test does not sit out the store's own ten seconds
    private static final long CLOSE_WAIT_MILLIS = 50L;

    @AfterEach
    void clearRecorder() {
        StoreFiles.recorder = null;
    }

    /// Two tables fail alike: the close throws the first's `Error`, and in it the refusal that names both, which
    /// carries the second's. The next close closes both without another try of their writes.
    @Test
    void everyTablesFailureReachesTheCaller(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            store.create(N, false);
            store.applierPaused = true;
            commit(store, "m", 1.0);
            commit(store, "n", 2.0);
            final AtomicInteger failures = failWrites(2);
            assertThatThrownBy(store::close).isInstanceOf(InternalError.class).satisfies(first -> {
                assertThat(first.getSuppressed()).singleElement().isInstanceOf(CdbException.class);
                final Throwable refused = first.getSuppressed()[0];
                assertThat(refused).hasMessageContaining("table close failed, root lock kept")
                        .hasMessageContaining("failed=[");
                assertThat(refused.getSuppressed()).singleElement().isInstanceOf(InternalError.class)
                        .isNotSameAs(first);
            });
            assertThat(failures).hasValue(0);
            assertThatThrownBy(() -> Store.open(root)).isInstanceOf(CdbException.class);
        }
        assertRows(root, "1.0|" + TS, "2.0|" + TS);
    }

    /// A close that an apply still running refused, and a second one whose write of that table fails: it throws that
    /// failure, keeps the root's lock and leaves the table to a third. That one applies nothing again over what the
    /// failure left half-written: it closes the table with its log, from which the next open has the row.
    @Test
    void aLaterCloseThatFailsLeavesTheTableToTheNext(@TempDir final Path root) throws InterruptedException {
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            store.create(N, false);
            store.applierPaused = true;
            commit(store, "m", 1.0);
            commit(store, "n", 2.0);
            final TableState state = state(store, "m");
            final long closeWaitMillis = store.closeWaitMillis;
            final CountDownLatch held = new CountDownLatch(1);
            final CountDownLatch released = new CountDownLatch(1);
            final Thread apply = Thread.ofPlatform().name("test-apply-holder").start(() -> {
                ApplyLocks.lockApply(state);
                try {
                    held.countDown();
                    await(released, "the test lets the apply lock go");
                } finally {
                    state.applyLock.unlock();
                }
            });
            try {
                await(held, "the apply lock held");
                store.closeWaitMillis = CLOSE_WAIT_MILLIS;
                assertThatThrownBy(store::close).isInstanceOf(CdbException.class)
                        .hasMessageContaining("apply or checkpoint still running").hasMessageContaining("applying=[m");
            } finally {
                released.countDown();
                apply.join(TimeUnit.NANOSECONDS.toMillis(Eventually.EVENTUALLY_NANOS));
                store.closeWaitMillis = closeWaitMillis;
            }
            final AtomicInteger failures = failWrites(1);
            assertThatThrownBy(store::close).isInstanceOf(InternalError.class)
                    .satisfies(e -> assertThat(e.getSuppressed()).singleElement().asInstanceOf(THROWABLE)
                            .hasMessageContaining("table close failed").hasMessageContaining("failed=[m]"));
            assertThat(failures).hasValue(0);
            assertThatThrownBy(() -> Store.open(root)).isInstanceOf(CdbException.class);
            final AtomicInteger writes = new AtomicInteger();
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void wrote(final Path file, final long position, final ByteBuffer bytes) {
                    writes.incrementAndGet();
                }
            };
            assertThatCode(store::close).doesNotThrowAnyException();
            assertThat(writes).as("writes of the third close").hasValue(0);
        }
        assertRows(root, "1.0|" + TS, "2.0|" + TS);
    }

    private static AtomicInteger failWrites(final int times) {
        final AtomicInteger left = new AtomicInteger(times);
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void wrote(final Path file, final long position, final ByteBuffer bytes) {
                if (file.getFileName().toString().endsWith(".d") && left.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    throw new InternalError("injected column write error on close [file=" + file + ']');
                }
            }
        };
        return left;
    }

    private static void assertRows(final Path root, final String m, final String n) {
        StoreFiles.recorder = null;
        try (final Store reopened = Store.open(root)) {
            assertThat(read(reopened, "m")).containsExactly(m);
            assertThat(read(reopened, "n")).containsExactly(n);
        }
    }

    private static void commit(final Store store, final String table, final double value) {
        try (final TableWriter writer = store.writer(table, WAIT_MILLIS)) {
            writer.newRow(TS);
            writer.putDouble(0, value);
            writer.endRow();
            writer.commit();
        }
    }

    private static List<String> read(final Store store, final String table) {
        try (final TableReader reader = store.reader(table)) {
            return rows(reader);
        }
    }
}
