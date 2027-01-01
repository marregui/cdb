package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.B;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY1;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY2;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY4;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.MV;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.change;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.isTouched;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.membership;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.refresh;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.row;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.sums;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.toCompute;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A row that arrives while a view is refreshed: its mark is a later transaction's than the refresh began with, so it
/// stays until the next refresh, which makes the view what its query gives. The view is a sum per day, refreshed by the
/// calls a refresh makes.
class ViewLateRowTest {

    private static final long WAIT_MILLIS = 1_000L;
    private static final long WAIT_SECONDS = 10L;

    @TempDir
    private Path root;

    /// The row lands in a day the refresh stores, before the refresh reads the table or after it: the day is still to
    /// compute when the refresh ends, the other day is not, and the next refresh leaves nothing to compute.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theMarkOfARowThatArrivesDuringARefreshStays(final boolean beforeTheRead) {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
            insert(store, DAY1, 1L);
            insert(store, DAY2, 2L);

            final Map<String, Long> upTo = store.views().begin(MV.name());
            if (beforeTheRead) {
                insert(store, DAY1, 10L);
            }
            final Map<Long, Long> read = sums(store, B.name());
            if (!beforeTheRead) {
                insert(store, DAY1, 10L);
            }
            ScopedValue.where(Store.VIEW_WRITE, MV.name()).run(() -> {
                try (final TableWriter writer = store.writer(MV.name(), WAIT_MILLIS)) {
                    for (final long day : List.of(DAY1, DAY2)) {
                        row(writer, day, read.get(day));
                    }
                    writer.commit();
                }
            });
            store.views().cleared(MV.name(), TimeSpans.ALL, Map.of(B.name(), TimeSpans.ALL), upTo);

            assertThat(isTouched(toCompute(store), DAY1)).isTrue();
            assertThat(isTouched(toCompute(store), DAY2)).isFalse();
            refresh(store);
            assertThat(toCompute(store).isEmpty()).isTrue();
            assertThat(sums(store, MV.name())).isEqualTo(Map.of(DAY1, 11L, DAY2, 2L));
        }
    }

    /// A day that was detached and attached again before a checkpoint is a day like any other after it: when its rows
    /// are deleted, and a late row for it expires as it is written, the view's next refresh takes its sum away.
    @Test
    void aDayAttachedBeforeACheckpointIsNotGoneAfterIt() {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
            insert(store, DAY2, 2L);
            insert(store, DAY4, 4L);
            membership(store, PartitionAction.DETACH);
            membership(store, PartitionAction.ATTACH);
            store.checkpoint(B.name());
            insert(store, DAY4, 40L);
            // the marks follow the checkpoint before: this one leaves those of the attach behind
            store.checkpoint(B.name());
            refresh(store);
            assertThat(sums(store, MV.name())).isEqualTo(Map.of(DAY2, 2L, DAY4, 44L));

            change(store, "DELETE FROM b WHERE v = 2");
            try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
                b.setTtl(Retention.DAY_MICROS);
                b.commit();
            }
            insert(store, DAY2, 20L);
            assertThat(sums(store, B.name())).isEqualTo(Map.of(DAY4, 44L));
        }
        try (final Store store = Store.open(root)) {
            refresh(store);
            assertThat(sums(store, MV.name())).isEqualTo(Map.of(DAY4, 44L));
        }
    }

    /// The listener is told of a mark with the lock free: another thread reads the view's marks during the call.
    @Test
    void theListenerIsToldWithoutTheLock() throws Exception {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
            refresh(store);
            final AtomicReference<TimeSpans> seen = new AtomicReference<>();
            final AtomicReference<Exception> failure = new AtomicReference<>();
            store.views().listen(new Views.Listener() {
                @Override
                public void columnsChanged(final String view) {
                }

                @Override
                public void dirty(final String view) {
                    final FutureTask<TimeSpans> marks = new FutureTask<>(() -> toCompute(store));
                    Thread.ofVirtual().name("read-marks-" + view).start(marks);
                    try {
                        seen.set(marks.get(WAIT_SECONDS, TimeUnit.SECONDS));
                    } catch (final Exception e) {
                        failure.set(e);
                    }
                }

                @Override
                public void requested(final String view, final TimeSpans output) {
                }
            });
            insert(store, DAY1, 1L);
            assertThat(failure).hasNullValue();
            assertThat(isTouched(seen.get(), DAY1)).isTrue();
        }
    }

    /// A table that does not open gives its view no transaction to read up to, and a refresh no rows: its day is still
    /// to compute in the store that opens the table again.
    @Test
    void theMarksOfATableThatDidNotOpenStay() throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
            insert(store, DAY1, 1L);
            store.checkpoint(B.name());
        }
        final Path txn = root.resolve(B.name()).resolve(TableFiles.TXN);
        final byte[] sound = Files.readAllBytes(txn);
        Files.write(txn, new byte[] {1, 2, 3});
        try (final Store store = Store.open(root)) {
            assertThat(store.views().begin(MV.name())).containsEntry(B.name(), 0L);
            assertThatThrownBy(() -> store.freshReader(B.name())).isInstanceOf(CdbException.class);
        }
        Files.write(txn, sound);
        try (final Store store = Store.open(root)) {
            assertThat(isTouched(toCompute(store), DAY1)).isTrue();
            refresh(store);
            assertThat(sums(store, MV.name())).isEqualTo(Map.of(DAY1, 1L));
        }
    }

    /// A mark of the view's own ranges is told to who listens, one of a view that is gone to no one.
    @Test
    void aMarkOfAViewThatIsGoneIsNone() {
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
            final List<String> told = new ArrayList<>();
            store.views().listen(new Views.Listener() {
                @Override
                public void columnsChanged(final String view) {
                    told.add("columns of " + view);
                }

                @Override
                public void dirty(final String view) {
                    told.add(view);
                }

                @Override
                public void requested(final String view, final TimeSpans output) {
                    told.add("request of " + view);
                }
            });
            store.views().markOwn("gone", TimeSpans.ALL);
            store.views().markOwn(MV.name(), TimeSpans.ALL);
            assertThat(told).containsExactly(MV.name());
            assertThat(isTouched(toCompute(store), DAY1)).isTrue();
        }
    }

    private static void insert(final Store store, final long ts, final long value) {
        try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
            row(b, ts, value);
            b.commit();
        }
    }
}
