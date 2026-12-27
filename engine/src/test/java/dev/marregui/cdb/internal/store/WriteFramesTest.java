package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.WriteFrames;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A commit whose files a pool's threads write and force leaves the files of one written on the calling thread,
/// byte for byte, and is as durable.
class WriteFramesTest {

    private static final long START = micros("2026-11-01T00:00:00Z");
    private static final long SECOND_MICROS = 1_000_000L;
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // eleven hours of rows 4 s apart, over the bytes one write buffer holds in no column
    private static final int ROWS = 10_000;
    private static final TableDef HOURS = new TableDef("t", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("s", CdbType.SYMBOL),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("n", CdbType.LONG),
            new ColumnDef("a", CdbType.DOUBLE_ARRAY)), 0, PartitionBy.HOUR, List.of(), 0L);

    /// A force that fails on a pool's thread, of the files or of the folders, fails the commit with its cause: no row
    /// shows, no folder of it stays, and the table opened again takes the same rows.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aForceThatFailsOnAPoolThreadFailsTheCommit(final boolean folders, @TempDir final Path root)
            throws IOException {
        final Path table = root.resolve("t");
        final DiskModel disk = new DiskModel(root);
        StoreFiles.recorder = disk;
        try (final QueryPool pool = QueryPool.of(4); final Store store = Store.open(root)) {
            store.directRows = 0;
            store.create(HOURS, false);
            if (folders) {
                disk.failFolderForce(folder -> table.equals(folder.getParent()));
            } else {
                disk.failForce(file -> file.getFileName().toString().endsWith(".d"));
            }
            try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                append(w, 0);
                assertThatThrownBy(() -> w.commit(on(pool))).isInstanceOf(CdbException.class)
                        .hasCauseInstanceOf(IOException.class);
            }
            try (final TableReader reader = store.reader("t")) {
                assertThat(rows(reader)).isEmpty();
            }
            assertThat(PutPageTest.files(table)).noneMatch(name -> name.endsWith(".d"));
            disk.failFolderForce(_ -> false);
            disk.failForce(_ -> false);
        }
        try (final QueryPool pool = QueryPool.of(4); final Store store = Store.open(root)) {
            store.directRows = 0;
            try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                append(w, 0);
                w.commit(on(pool));
            }
            try (final TableReader reader = store.reader("t")) {
                assertThat(rows(reader)).hasSize(ROWS);
            }
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// New partitions, partitions written over and rows that replace others by the dedup keys, of fixed, text and
    /// array columns: the same rows and the same files, whether the parts run in order or on four threads.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPoolWritesTheFilesOneThreadWrites(final boolean dedup, @TempDir final Path root) throws IOException {
        final TableDef def = new TableDef("t", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("s", CdbType.SYMBOL),
                new ColumnDef("v", CdbType.VARCHAR),
                new ColumnDef("n", CdbType.LONG),
                new ColumnDef("a", CdbType.DOUBLE_ARRAY)), 0, PartitionBy.HOUR,
                dedup ? List.of("ts", "s") : List.of(), 0L);
        final Path one = root.resolve("one");
        final Path four = root.resolve("four");
        try (final QueryPool pool = QueryPool.of(4);
                final Store serial = Store.open(one);
                final Store pooled = Store.open(four)) {
            for (final Store store : new Store[] {serial, pooled}) {
                store.directRows = 0;
                store.create(def, false);
                final WriteFrames frames = store == serial ? WriteFrames.SERIAL : on(pool);
                for (int commit = 0; commit < 3; commit++) {
                    try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                        append(w, commit);
                        w.commit(frames);
                    }
                }
            }
            try (final TableReader expected = serial.reader("t"); final TableReader actual = pooled.reader("t")) {
                assertThat(rows(actual)).isEqualTo(rows(expected)).hasSizeGreaterThan(ROWS);
            }
            final List<String> files = PutPageTest.files(one.resolve("t"));
            assertThat(PutPageTest.files(four.resolve("t"))).isEqualTo(files)
                    .hasSizeGreaterThan(11 * def.columns().size());
            for (final String file : files) {
                assertThat(Files.mismatch(one.resolve("t").resolve(file), four.resolve("t").resolve(file))).as(file)
                        .isEqualTo(-1L);
            }
        }
    }

    /// A power cut right after `_txn` names a commit leaves all its rows: every file a pool's threads wrote, and every
    /// folder made for them, was forced before. The table's folder keeps its changes at once here, the disk on which a
    /// force that comes too late shows.
    @Test
    void aPoolForcesWhatTheCheckpointNamesBeforeIt(@TempDir final Path scratch) throws IOException {
        final Path root = Files.createDirectory(scratch.resolve("live"));
        final Path table = root.resolve("t");
        final Path txn = table.resolve(TableFiles.TXN);
        final DiskModel disk = new DiskModel(root);
        final AtomicInteger named = new AtomicInteger();
        StoreFiles.recorder = disk;
        try (final QueryPool pool = QueryPool.of(4); final Store store = Store.open(root)) {
            store.directRows = 0;
            store.create(HOURS, false);
            disk.afterMove(path -> {
                if (txn.equals(path)) {
                    named.set(disk.operations());
                }
            });
            try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                append(w, 0);
                w.commit(on(pool));
            }
        } finally {
            StoreFiles.recorder = null;
        }
        assertThat(named.get()).isPositive();
        final Path cut = scratch.resolve("cut");
        DiskModel.write(cut, disk.at(named.get(), table::equals).strictImage());
        try (final Store store = Store.open(cut); final TableReader reader = store.reader("t")) {
            assertThat(rows(reader)).hasSize(ROWS);
        }
    }

    // commits overlap by most of their hours, every fifth row on an earlier commit's timestamp and symbol
    private static void append(final TableWriter w, final int commit) {
        for (int r = 0; r < ROWS; r++) {
            final int shift = r % 5 == 0 ? 0 : commit * 3_600 + commit;
            w.newRow(START + (4L * (r * 7_919L % ROWS) + shift) * SECOND_MICROS);
            w.putText(1, "sensor-" + r % (100 + commit));
            w.putText(2, r % 11 == 0 ? null : "note " + commit + ' ' + r);
            w.putLong(3, r);
            ArraySamples.put(w, 4, new double[] {commit, r});
            w.endRow();
        }
    }

    private static WriteFrames on(final QueryPool pool) {
        return (count, part) -> {
            try (final Job<Boolean> job = pool.submit(count, frame -> {
                try {
                    part.write(frame);
                } catch (final IOException e) {
                    throw new UncheckedIOException(e);
                }
                return Boolean.TRUE;
            }, new QueryContext(null, pool))) {
                for (int frame = 0; frame < count; frame++) {
                    job.await(frame);
                }
            } catch (final UncheckedIOException e) {
                throw e.getCause();
            }
        };
    }
}
