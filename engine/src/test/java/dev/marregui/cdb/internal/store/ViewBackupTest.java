package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.exec.BackupRunner;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.files.ViewFiles;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.B;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY1;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY2;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY3;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.MV;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.change;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.checkMarks;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.refresh;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.row;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.sums;
import static org.assertj.core.api.Assertions.assertThat;

/// A backup has a store's views with the rows they stored and what they have yet to store, so a copy opened later
/// answers and refreshes as the original would.
class ViewBackupTest {

    // copies taken while the table is written: each lands at another point of its commits and refreshes
    private static final int ROUNDS = 10;
    // a hang shows as a failure long before the suite's own limit; a round takes well under a second
    private static final long STOP_SECONDS = 30L;
    // the writer and the refresh take turns on one thread: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    /// The copy has the view, its rows with their dropped day, its TTL and what is still to be stored, no more. The
    /// view is created with a name that sorts before its table's too.
    @Test
    void copiesAViewWithItsState(@TempDir final Path dir) {
        final Path folder = dir.resolve("backup");
        final TableDef first = new TableDef("a_view", MV.columns(), 0, MV.partitionBy(), MV.dedupKeys(),
                Retention.DAY_MICROS).withView(MV.view());
        final Views.Dirty dirty;
        final Map<Long, Long> stored;
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(B, false);
            store.create(first, false);
            store.create(MV, false);
            for (final long day : new long[] {DAY1, DAY2, DAY3}) {
                commit(store, day);
            }
            refresh(store);
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-01'");
            commit(store, DAY3 + 5L);
            store.views().markOwn(MV.name(), TimeSpans.of(DAY2, DAY2));
            store.views().invalid(first.name(), Views.Invalidity.NOT_PLANNED, "no column v");
            store.views().invalid(MV.name(), null, "a time is missing");
            dirty = store.views().dirty(MV.name());
            stored = sums(store, MV.name());

            assertThat(backUp(store, folder)).isEqualTo(3L);
        }
        assertThat(stored).containsOnlyKeys(DAY1, DAY2, DAY3);
        try (final Store copy = Store.open(folder)) {
            final Views.Dirty copied = copy.views().dirty(MV.name());
            assertThat(copied.own()).isEqualTo(dirty.own()).isEqualTo(TimeSpans.of(DAY2, DAY2));
            assertThat(copied.input()).isEqualTo(dirty.input())
                    .isEqualTo(Map.of(B.name(), TimeSpans.of(DAY3 + 5L, DAY3 + 5L)));
            assertThat(copied.removed()).isEqualTo(dirty.removed()).isNotEmpty();
            assertThat(copy.def(MV.name())).isEqualTo(MV);
            assertThat(copy.def(first.name())).isEqualTo(first);
            assertThat(copy.views().statuses()).filteredOn(status -> status.def().name().equals(first.name()))
                    .singleElement().satisfies(status -> {
                        assertThat(status.invalidityOrNull()).isEqualTo(Views.Invalidity.NOT_PLANNED);
                        assertThat(status.reason()).isEqualTo("no column v");
                    });
            assertThat(copy.views().statuses()).filteredOn(status -> status.def().name().equals(MV.name()))
                    .singleElement().satisfies(status -> {
                        assertThat(status.invalidityOrNull()).isNull();
                        assertThat(status.reason()).isEqualTo("a time is missing");
                    });
            assertThat(sums(copy, MV.name())).isEqualTo(stored);

            refresh(copy);

            assertThat(sums(copy, MV.name()).get(DAY1)).isEqualTo(stored.get(DAY1));
            assertThat(sums(copy, MV.name()).get(DAY3)).isEqualTo(2L);
            assertThat(copy.views().dirty(MV.name()).input()).isEmpty();
        }
    }

    /// The copy of a view whose state could not be read is invalid with that cause at each of its opens, not one that
    /// has nothing to compute.
    @Test
    void aViewWhoseStateCannotBeReadIsInvalidInTheCopy(@TempDir final Path dir) throws IOException {
        final Path folder = dir.resolve("backup");
        final Path live = dir.resolve("store");
        try (final Store store = Store.open(live)) {
            store.create(B, false);
            store.create(MV, false);
            commit(store, DAY1);
            refresh(store);
        }
        Files.writeString(live.resolve(MV.name()).resolve(ViewFiles.VIEW), "format=9\n");
        try (final Store store = Store.open(live)) {
            commit(store, DAY1);
            assertThat(backUp(store, folder)).isEqualTo(2L);
        }
        for (int open = 0; open < 2; open++) {
            try (final Store copy = Store.open(folder)) {
                assertThat(copy.views().statuses()).singleElement().satisfies(status -> {
                    assertThat(status.invalidityOrNull()).isEqualTo(Views.Invalidity.STATE_UNREADABLE);
                    assertThat(status.reason()).startsWith("cannot read its state");
                });
                assertThat(copy.views().dirty(MV.name()).own()).isEqualTo(TimeSpans.ALL);
                assertThat(sums(copy, MV.name())).isEqualTo(Map.of(DAY1, 1L));
            }
        }
    }

    /// Commits and refreshes that run during the copy never leave it with a day whose stored sum is wrong and not
    /// marked, though its table and its view are copied one after the other.
    @Test
    void marksWhatCommitsDuringTheCopyChanged(@TempDir final Path dir) throws InterruptedException {
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(B, false);
            store.create(MV, false);
            commit(store, DAY1);
            copyWhile(store, dir, () -> {
                commit(store, DAY1);
                commit(store, DAY3);
                refresh(store);
            });
        }
    }

    /// A day dropped from the table before the backup, that a row reaches after the backup copied the table: the
    /// table's copy has no row of it, so the copy's view keeps what it stored.
    @Test
    void keepsADroppedDayWrittenDuringTheCopy(@TempDir final Path dir) throws InterruptedException {
        final Path folder = dir.resolve("backup");
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(B, false);
            store.create(named("z"), false);
            store.create(MV, false);
            commit(store, DAY1);
            commit(store, DAY2);
            refresh(store);
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-01'");
            backUpAndBefore(store, "z", folder, () -> commit(store, DAY1));
        }
        try (final Store copy = Store.open(folder)) {
            assertThat(sums(copy, B.name())).containsOnlyKeys(DAY2);
            assertThat(sums(copy, MV.name())).containsEntry(DAY1, 1L);

            refresh(copy);

            assertThat(sums(copy, MV.name())).containsEntry(DAY1, 1L);
        }
    }

    /// As above, but a refresh stored that row's day too: its sum is of a row the table's copy lacks, so the copy's
    /// view keeps what was stored before.
    @Test
    void keepsADroppedDayRefreshedDuringTheCopy(@TempDir final Path dir) throws InterruptedException {
        final Path folder = dir.resolve("backup");
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(B, false);
            store.create(named("z"), false);
            store.create(MV, false);
            commit(store, DAY1);
            commit(store, DAY1);
            commit(store, DAY2);
            refresh(store);
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-01'");
            backUpAndBefore(store, "z", folder, () -> {
                commit(store, DAY1);
                refresh(store);
            });
            assertThat(sums(store, MV.name())).containsEntry(DAY1, 1L);
        }
        try (final Store copy = Store.open(folder)) {
            assertThat(sums(copy, B.name())).containsOnlyKeys(DAY2);

            refresh(copy);

            assertThat(sums(copy, MV.name())).isEqualTo(Map.of(DAY1, 2L, DAY2, 1L));
        }
    }

    /// A dropped day that a row reaches, and a refresh stores, while the backup waits for the view's rows: the copy has
    /// both the row and its sum, or the day as it was before, never the sum of a row its table lacks.
    @Test
    void agreesOnADroppedDayRefreshedAsTheViewIsRead(@TempDir final Path dir) throws InterruptedException {
        final Path folder = dir.resolve("backup");
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(B, false);
            store.create(MV, false);
            commit(store, DAY1);
            commit(store, DAY1);
            commit(store, DAY2);
            refresh(store);
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-01'");
            backUpAndBefore(store, MV.name(), folder, () -> {
                commit(store, DAY1);
                refresh(store);
            });
            assertThat(sums(store, MV.name())).containsEntry(DAY1, 1L);
        }
        try (final Store copy = Store.open(folder)) {
            refresh(copy);

            assertThat(sums(copy, MV.name())).containsEntry(DAY2, 1L)
                    .containsEntry(DAY1, sums(copy, B.name()).getOrDefault(DAY1, 2L));
        }
    }

    /// A partition dropped from the table after the backup copied the table, and before it reads the view's state, is
    /// in the copy: its view does not take it for one whose rows are gone.
    @Test
    void computesADayDroppedDuringTheCopy(@TempDir final Path dir) throws InterruptedException {
        final Path folder = dir.resolve("backup");
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(B, false);
            store.create(named("z"), false);
            store.create(MV, false);
            commit(store, DAY1);
            commit(store, DAY2);
            refresh(store);
            commit(store, DAY1);
            backUpAndBefore(store, "z", folder,
                    () -> change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-01'"));
        }
        try (final Store copy = Store.open(folder)) {
            assertThat(sums(copy, B.name())).containsEntry(DAY1, 2L);

            refresh(copy);

            assertThat(sums(copy, MV.name())).isEqualTo(sums(copy, B.name()));
        }
    }

    /// A partition dropped from the view's own table after the backup read what the view has yet to store, and before
    /// it reads the view's rows, is missing from the copy and marked there: the drop runs while the backup waits for
    /// the view's apply lock.
    @Test
    void marksWhatTheViewLostDuringTheCopy(@TempDir final Path dir) throws InterruptedException {
        final Path folder = dir.resolve("backup");
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(B, false);
            store.create(MV, false);
            commit(store, DAY1);
            refresh(store);
            final TableState view = state(store, MV.name());
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread backup = backup(store, folder, new AtomicLong(), failure);
            view.applyLock.lock();
            try {
                backup.start();
                assertEventually(() -> view.applyLock.hasQueuedThread(backup), "the backup waits for the view's rows");
                change(store, "ALTER TABLE mv DROP PARTITION LIST '2026-11-01'");
            } finally {
                view.applyLock.unlock();
                backup.join(TimeUnit.SECONDS.toMillis(STOP_SECONDS));
            }
            assertThat(backup.isAlive()).isFalse();
            assertThat(failure.get()).isNull();
        }
        try (final Store copy = Store.open(folder)) {
            assertThat(checkMarks(copy, "")).doesNotContainKey(DAY1);
            refresh(copy);
            assertThat(sums(copy, MV.name())).isEqualTo(sums(copy, B.name())).containsOnlyKeys(DAY1);
        }
    }

    /// A view dropped after the backup listed it, and before its turn, is left out of the copy, which has the tables:
    /// the drop runs while the backup waits for the rows of a table that sorts after the view.
    @Test
    void leavesOutAViewDroppedDuringTheCopy(@TempDir final Path dir) throws InterruptedException {
        final Path folder = dir.resolve("backup");
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(B, false);
            store.create(MV, false);
            store.create(named("z"), false);
            commit(store, DAY1);
            refresh(store);
            final TableState last = state(store, "z");
            final AtomicLong copied = new AtomicLong();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread backup = backup(store, folder, copied, failure);
            last.applyLock.lock();
            try {
                backup.start();
                assertEventually(() -> last.applyLock.hasQueuedThread(backup), "the backup waits for the last table");
                assertThat(store.dropView(MV.name(), WAIT_MILLIS)).isTrue();
            } finally {
                last.applyLock.unlock();
                backup.join(TimeUnit.SECONDS.toMillis(STOP_SECONDS));
            }
            assertThat(backup.isAlive()).isFalse();
            assertThat(failure.get()).isNull();
            assertThat(copied.get()).isEqualTo(2L);
        }
        try (final Store copy = Store.open(folder)) {
            assertThat(copy.tables()).containsExactlyInAnyOrder(B.name(), "z");
            assertThat(copy.views().statuses()).isEmpty();
            assertThat(sums(copy, B.name())).containsOnlyKeys(DAY1);
        }
    }

    /// A view made and stored after the backup listed the tables is left out of the copy, which has the tables: the
    /// original keeps the view, and the copy takes one of that name.
    @Test
    void leavesOutAViewMadeDuringTheCopy(@TempDir final Path dir) throws InterruptedException {
        final Path folder = dir.resolve("backup");
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(B, false);
            store.create(named("z"), false);
            commit(store, DAY1);
            backUpAndBefore(store, "z", folder, () -> {
                store.create(MV, false);
                commit(store, DAY2);
                refresh(store);
            });
            assertThat(sums(store, MV.name())).isEqualTo(Map.of(DAY1, 1L, DAY2, 1L));
        }
        try (final Store copy = Store.open(folder)) {
            assertThat(copy.tables()).containsExactlyInAnyOrder(B.name(), "z");
            assertThat(copy.views().statuses()).isEmpty();
            assertThat(sums(copy, B.name())).isEqualTo(Map.of(DAY1, 1L));

            copy.create(MV, false);
            refresh(copy);

            assertThat(sums(copy, MV.name())).isEqualTo(Map.of(DAY1, 1L));
        }
    }

    /// A view is left out when the copy lacks a table it reads: the table is dropped, its view first, before the
    /// backup came to it, and both are made again before the backup came to the view.
    @Test
    void leavesOutAViewWhoseTableWasDroppedDuringTheCopy(@TempDir final Path dir) throws InterruptedException {
        final Path folder = dir.resolve("backup");
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(named("a"), false);
            store.create(B, false);
            store.create(named("c"), false);
            store.create(MV, false);
            commit(store, DAY1);
            final TableState before = state(store, "a");
            final TableState after = state(store, "c");
            final AtomicLong copied = new AtomicLong();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread backup = backup(store, folder, copied, failure);
            after.applyLock.lock();
            try {
                before.applyLock.lock();
                try {
                    backup.start();
                    assertEventually(() -> before.applyLock.hasQueuedThread(backup), "the backup waits before b");
                    assertThat(store.dropView(MV.name(), WAIT_MILLIS)).isTrue();
                    assertThat(store.dropTable(B.name(), WAIT_MILLIS)).isTrue();
                } finally {
                    before.applyLock.unlock();
                }
                assertEventually(() -> after.applyLock.hasQueuedThread(backup), "the backup waits after b");
                store.create(B, false);
                store.create(MV, false);
            } finally {
                after.applyLock.unlock();
                backup.join(TimeUnit.SECONDS.toMillis(STOP_SECONDS));
            }
            assertThat(backup.isAlive()).isFalse();
            assertThat(failure.get()).isNull();
            assertThat(copied.get()).isEqualTo(2L);
        }
        try (final Store copy = Store.open(folder)) {
            assertThat(copy.tables()).containsExactlyInAnyOrder("a", "c");
            assertThat(copy.views().statuses()).isEmpty();
        }
    }

    private static TableDef named(final String table) {
        return new TableDef(table, B.columns(), 0, B.partitionBy(), List.of(), 0L);
    }

    // a thread, not started, that backs the store up and leaves the tables it copied, or why it failed
    private static Thread backup(final Store store, final Path folder, final AtomicLong copied,
            final AtomicReference<Throwable> failure) {
        return Thread.ofPlatform().name("ViewBackupTest-backup").unstarted(() -> {
            try {
                copied.set(backUp(store, folder));
            } catch (final Throwable e) {
                failure.set(e);
            }
        });
    }

    private static long backUp(final Store store, final Path folder) {
        return BackupRunner.run(new Plan.Backup(folder.toString()), store, ParquetPartition.Origin.CDB);
    }

    // backs the store up, and runs step while the backup waits for the rows of table; it copies z after b
    private static void backUpAndBefore(final Store store, final String table, final Path folder, final Runnable step)
            throws InterruptedException {
        final TableState last = state(store, table);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread backup = backup(store, folder, new AtomicLong(), failure);
        last.applyLock.lock();
        try {
            backup.start();
            assertEventually(() -> last.applyLock.hasQueuedThread(backup), "the backup waits for " + table);
            step.run();
        } finally {
            last.applyLock.unlock();
            backup.join(TimeUnit.SECONDS.toMillis(STOP_SECONDS));
        }
        assertThat(backup.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
    }

    private static void commit(final Store store, final long ts) {
        try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
            row(b, ts, 1L);
            b.commit();
        }
    }

    // backs the store up ROUNDS times while a thread repeats step, and checks each copy
    private static void copyWhile(final Store store, final Path dir, final Runnable step) throws InterruptedException {
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final CountDownLatch started = new CountDownLatch(1);
        final Thread writer = Thread.ofPlatform().name("ViewBackupTest-writer").start(() -> {
            try {
                while (!stop.get()) {
                    step.run();
                    started.countDown();
                }
            } catch (final Throwable e) {
                failure.set(e);
                started.countDown();
            }
        });
        try {
            assertThat(started.await(STOP_SECONDS, TimeUnit.SECONDS)).isTrue();
            for (int round = 0; round < ROUNDS; round++) {
                final Path folder = dir.resolve("backup-" + round);
                backUp(store, folder);
                try (final Store copy = Store.open(folder)) {
                    final String cut = " [round=" + round + ']';
                    checkMarks(copy, cut);
                    refresh(copy);
                    assertThat(sums(copy, MV.name())).as("refreshed" + cut).isEqualTo(sums(copy, B.name()));
                }
            }
        } finally {
            stop.set(true);
            writer.join(TimeUnit.SECONDS.toMillis(STOP_SECONDS));
        }
        assertThat(writer.isAlive()).isFalse();
        assertThat(failure.get()).isNull();
    }

    static TableState state(final Store store, final String table) {
        for (final TableState state : store.states()) {
            if (state.key.equals(table)) {
                return state;
            }
        }
        throw new AssertionError("no table [table=" + table + ']');
    }
}
