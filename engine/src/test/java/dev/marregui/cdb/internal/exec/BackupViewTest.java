package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.schema.TimeSpans;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A backup of a store with a materialised view: the copy's view answers what its query answers on the copy's tables,
/// whatever changed while the backup ran; and the folders a backup can be written to.
class BackupViewTest {

    private static final String CREATE = "CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY;

    @TempDir
    private Path root;

    /// The copy has the view's stored rows, and has nothing to compute where the source has nothing.
    @Test
    void aRefreshedViewIsCopiedWithItsRows() {
        final Path folder = root.resolve("backup");
        final List<String> stored;
        try (final Db db = new Db(root.resolve("source"))) {
            db.createBase();
            db.run(CREATE);
            db.run("REFRESH MATERIALIZED VIEW w");
            stored = db.stored("w");
            assertThat(backup(db, folder, () -> { })).isEqualTo(2L);
        }
        try (final Db copy = new Db(folder)) {
            assertThat(stored).isNotEmpty();
            assertThat(copy.stored("w")).isEqualTo(stored);
            assertThat(copy.dirty("w")).isEqualTo(TimeSpans.NONE);
            assertThat(copy.query("SELECT * FROM w")).isEqualTo(copy.query(HOURLY));
        }
    }

    /// A row stored and refreshed after the view's snapshot is in the table's copy and not in the view's: the copy
    /// knows that it has yet to compute it.
    @Test
    void aRefreshDuringTheBackupIsComputedAgainInTheCopy() {
        final Path folder = root.resolve("backup");
        try (final Db db = new Db(root.resolve("source"))) {
            db.createBase();
            db.run(CREATE);
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(backup(db, folder, () -> {
                db.run("INSERT INTO t VALUES ('2026-11-10T01:10:00Z', 'a', 1000)");
                db.run("REFRESH MATERIALIZED VIEW w");
            })).isEqualTo(2L);
        }
        try (final Db copy = new Db(folder)) {
            final List<String> expected = copy.query(HOURLY);
            assertThat(copy.stored("w")).isNotEqualTo(expected);
            assertThat(copy.query("SELECT * FROM w")).isEqualTo(expected);
            copy.run("REFRESH MATERIALIZED VIEW w");
            assertThat(copy.stored("w")).isEqualTo(expected);
        }
    }

    /// A view that is invalid is so in the copy, for the same reason.
    @Test
    void anInvalidViewKeepsItsReason() {
        final Path folder = root.resolve("backup");
        try (final Db db = new Db(root.resolve("source"))) {
            db.createBase();
            db.run(CREATE);
            db.store.views().invalid("w", Views.Invalidity.NOT_PLANNED, "no such column [column=v]");
            assertThat(backup(db, folder, () -> { })).isEqualTo(2L);
        }
        try (final Db copy = new Db(folder)) {
            assertThat(copy.status("w").invalidityOrNull()).isEqualTo(Views.Invalidity.NOT_PLANNED);
            assertThat(copy.status("w").reason()).isEqualTo("no such column [column=v]");
        }
    }

    /// A view dropped once the backup has begun is not in the copy, also where another took its name: the rows held are
    /// not those of the new one.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aViewDroppedDuringTheBackupIsLeftOut(final boolean again) {
        final Path folder = root.resolve("backup");
        try (final Db db = new Db(root.resolve("source"))) {
            db.createBase();
            db.run(CREATE);
            db.run("REFRESH MATERIALIZED VIEW w");
            assertThat(backup(db, folder, () -> {
                db.run("DROP MATERIALIZED VIEW w");
                if (again) {
                    db.run(CREATE);
                }
            })).isEqualTo(1L);
        }
        try (final Db copy = new Db(folder)) {
            assertThat(copy.store.tables()).containsExactly("t");
        }
    }

    /// The parents a backup's folder lacks are made.
    @Test
    void missingParentsAreMade() {
        final Path folder = root.resolve("a").resolve("b").resolve("backup");
        try (final Db db = new Db(root.resolve("source"))) {
            db.createBase();
            assertThat(backup(db, folder, () -> { })).isEqualTo(1L);
        }
        try (final Db copy = new Db(folder)) {
            assertThat(copy.query("SELECT count() FROM t")).containsExactly("250");
        }
    }

    /// A folder below a file, and a text that no path can be, are refused, and nothing is left behind.
    @Test
    void aFolderThatCannotBeMadeIsRefused() throws IOException {
        final Path file = Files.writeString(root.resolve("file"), "kept");
        final Path folder = file.resolve("sub").resolve("backup");
        try (final Db db = new Db(root.resolve("source"))) {
            db.createBase();
            assertThatThrownBy(() -> backup(db, folder, () -> { })).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("cannot back up into folder [folder=" + folder + ", temp=")
                    .hasCauseInstanceOf(IOException.class);
            assertThatThrownBy(() -> BackupRunner.run(new Plan.Backup("/a\0b"), db.store, ParquetPartition.Origin.CDB))
                    .isInstanceOf(CdbException.class)
                    .hasMessage("cannot back up into a folder that is not a path [folder=/a\0b]");
        }
        assertThat(file).hasContent("kept");
        assertThat(names(root)).containsExactlyInAnyOrder("file", "source");
    }

    /// What someone else wrote into the backup's folder during the copy is kept, and the backup fails.
    @Test
    void aFolderWrittenIntoDuringTheCopyIsKept() throws IOException {
        final Path folder = root.resolve("backup");
        try (final Db db = new Db(root.resolve("source"))) {
            db.createBase();
            assertThatThrownBy(() -> backup(db, folder, () -> write(folder.resolve("theirs"))))
                    .isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("cannot back up into folder [folder=" + folder + ", temp=");
        }
        assertThat(names(folder)).containsExactly("theirs");
        assertThat(names(root)).containsExactlyInAnyOrder("backup", "source");
    }

    /// Backs up `db` to `folder` and runs `during` once the views' snapshots are taken and no table is copied yet.
    private static long backup(final Db db, final Path folder, final Runnable during) {
        final AtomicBoolean ran = new AtomicBoolean();
        final long tables = BackupRunner.run(new Plan.Backup(folder.toString()), db.store, ParquetPartition.Origin.CDB,
                () -> {
                    if (ran.compareAndSet(false, true)) {
                        during.run();
                    }
                });
        assertThat(ran).isTrue();
        return tables;
    }

    private static List<String> names(final Path folder) throws IOException {
        try (final Stream<Path> files = Files.list(folder)) {
            return files.map(file -> file.getFileName().toString()).toList();
        }
    }

    private static void write(final Path file) {
        try {
            Files.writeString(file, "kept");
        } catch (final IOException e) {
            throw new AssertionError("cannot write file [file=" + file + ']', e);
        }
    }
}
