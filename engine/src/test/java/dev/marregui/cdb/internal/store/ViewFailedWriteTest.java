package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.ViewFiles;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.B;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY1;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.DAY2;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.MV;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.change;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.checkMarks;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.refresh;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.row;
import static dev.marregui.cdb.internal.store.ViewDirtyPowerCutTest.sums;
import static dev.marregui.cdb.internal.store.ViewFilesTest.stateFile;
import static dev.marregui.cdb.internal.store.ViewPowerCutTest.QUERY;
import static dev.marregui.cdb.internal.store.ViewsTest.state;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A view's state that cannot be written, by a commit, a checkpoint or an open, costs the tables it reads no commit
/// once it can be.
class ViewFailedWriteTest {

    // no test holds a writer across another's request: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    /// A commit of the table that is a checkpoint is refused with nothing changed, the next one holds, logged commits
    /// go on, and after a reopen the view is computed right.
    @Test
    void refusesOneDirectCommit(@TempDir final Path dir) throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        StoreFiles.recorder = model;
        try {
            try (final Store store = Store.open(root)) {
                store.create(B, false);
                store.create(MV, false);
                commit(store, DAY1, 1L);
                for (final boolean folder : new boolean[] {false, true}) {
                    // no day is marked, so the commit has a mark to store
                    refresh(store);
                    final Path view = stateFile(root).getParent();
                    if (folder) {
                        model.failFolderForce(path -> path.equals(view));
                    } else {
                        model.failForce(ViewFailedWriteTest::isState);
                    }
                    final long before = sums(store, B.name()).get(DAY1);
                    store.directRows = 1;
                    assertThatThrownBy(() -> commit(store, DAY1, 100L)).as("folder=" + folder)
                            .isInstanceOf(CdbException.class);
                    assertThat(sums(store, B.name())).containsEntry(DAY1, before);
                    store.directRows = 100_000;
                    commit(store, DAY1, 7L);
                    assertThat(sums(store, B.name())).containsEntry(DAY1, before + 7L);
                    model.failForce(_ -> false);
                    model.failFolderForce(_ -> false);
                    store.directRows = 1;
                    commit(store, DAY2, 3L);
                    store.directRows = 100_000;
                }
            }
            try (final Store store = Store.open(root)) {
                refresh(store);
                assertThat(sums(store, MV.name())).isEqualTo(sums(store, B.name())).containsEntry(DAY1, 15L);
            }
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// The checkpoint after a logged commit cannot write the state: the log keeps the commit, the table takes its next
    /// ones, and the checkpoint after them runs.
    @Test
    void keepsTheLogOfAFailedCheckpoint(@TempDir final Path dir) throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        StoreFiles.recorder = model;
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
            commit(store, DAY1, 1L);
            refresh(store);
            store.checkpointRecords = 1;
            final AtomicBoolean tried = new AtomicBoolean();
            model.failForce(path -> {
                final boolean state = isState(path);
                if (state) {
                    tried.set(true);
                }
                return state;
            });
            commit(store, DAY1, 2L);
            assertEventually(tried::get, "the checkpoint tried to write the state");
            // waits for the apply lock, which the checkpoint holds until it has failed
            assertThat(sums(store, B.name())).containsEntry(DAY1, 3L);
            final TableState table = state(store);
            assertThat(table.poisoned()).isFalse();
            assertThat(table.wal.records()).isPositive();
            model.failForce(_ -> false);
            commit(store, DAY2, 3L);
            assertThat(sums(store, B.name())).containsEntry(DAY1, 3L).containsEntry(DAY2, 3L);
            assertEventually(() -> table.wal.records() == 0, "the next checkpoint ran");
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// The state cannot be written at the open after a kill: every table opens and takes commits.
    @Test
    void opensTheTables(@TempDir final Path dir) throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final SortedMap<String, byte[]> killed;
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO b VALUES ('2026-11-01T01:00:00Z', 1), ('2026-11-02T01:00:00Z', 2)");
            cdb.run("CREATE MATERIALIZED VIEW mv REFRESH ON READ PARTITION BY DAY AS " + QUERY);
            cdb.run("CREATE TABLE other (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("REFRESH MATERIALIZED VIEW mv");
            cdb.run("INSERT INTO b VALUES ('2026-11-01T03:00:00Z', 5)");
            killed = model.killImage();
        } finally {
            StoreFiles.recorder = null;
        }
        final Path image = dir.resolve("image");
        DiskModel.write(image, killed);
        final DiskModel failing = DiskModel.of(image, killed);
        failing.failForce(ViewFailedWriteTest::isState);
        StoreFiles.recorder = failing;
        try (final Cdb cdb = Cdb.open(image)) {
            StoreFiles.recorder = null;
            final List<String> refused = new ArrayList<>();
            for (final String table : new String[] {"other", "b"}) {
                try {
                    cdb.run("INSERT INTO " + table + " VALUES ('2026-11-01T04:00:00Z', 6)");
                } catch (final RuntimeException e) {
                    refused.add(table + ": " + e);
                }
            }
            assertThat(refused).isEmpty();
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// The power goes during a drop, the state cannot be written at the next open, and the power goes again: a commit
    /// in between, which would take the drop's number, is refused until the state is written, so the drop that never
    /// held marks nothing.
    @Test
    void takesNoNumberOfALostTransaction(@TempDir final Path dir) throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final int from;
        StoreFiles.recorder = model;
        try (final Store store = Store.open(root)) {
            store.create(B, false);
            store.create(MV, false);
            store.directRows = 1;
            commit(store, DAY1, 1L);
            commit(store, DAY2, 2L);
            refresh(store);
            from = model.operations();
            change(store, "ALTER TABLE b DROP PARTITION LIST '2026-11-01'");
        } finally {
            StoreFiles.recorder = null;
        }
        int refused = 0;
        for (int k = from; k <= model.operations(); k++) {
            for (final boolean written : new boolean[] {false, true}) {
                final String cut = " [k=" + k + ", written=" + written + ']';
                final Path image = dir.resolve("image-" + k + '-' + written);
                final SortedMap<String, byte[]> first = model.at(k).strictImage();
                DiskModel.write(image, first);
                final DiskModel failing = DiskModel.of(image, first);
                failing.failForce(ViewFailedWriteTest::isState);
                StoreFiles.recorder = failing;
                final SortedMap<String, byte[]> second;
                try (final Store store = Store.open(image)) {
                    try {
                        commit(store, DAY2, 4L);
                    } catch (final CdbException _) {
                        refused++;
                    }
                    if (written) {
                        failing.failForce(_ -> false);
                        commit(store, DAY2, 8L);
                        assertThat(sums(store, B.name()).get(DAY2)).as("the commit holds" + cut)
                                .isGreaterThanOrEqualTo(10L);
                    }
                    second = failing.killImage();
                } finally {
                    StoreFiles.recorder = null;
                }
                final Path again = dir.resolve("again-" + k + '-' + written);
                DiskModel.write(again, second);
                try (final Store store = Store.open(again)) {
                    checkMarks(store, cut);
                }
            }
        }
        assertThat(refused).as("cuts that left the drop in the state alone").isPositive();
    }

    private static void commit(final Store store, final long ts, final long value) {
        try (final TableWriter b = store.writer(B.name(), WAIT_MILLIS)) {
            row(b, ts, value);
            b.commit();
        }
    }

    // the state file, or the one it is written to before it is renamed
    private static boolean isState(final Path path) {
        return path.getFileName().toString().startsWith(ViewFiles.VIEW);
    }
}
