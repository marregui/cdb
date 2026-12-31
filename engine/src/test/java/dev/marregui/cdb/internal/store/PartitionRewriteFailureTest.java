package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import org.assertj.core.api.AbstractThrowableAssert;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.Eventually.assertEventually;
import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A rewrite that fails part way, after its folder holds a file, deletes the folder before the failure leaves the
/// commit: no half-written version stays on the disk while the store runs, and the reopened store holds only the
/// folders its `_txn` names. The class sets [StoreFiles#recorder], a static: safe because cdb's tests run no two
/// classes at once in one JVM, and each test resets it.
class PartitionRewriteFailureTest {

    private static final TableDef M = new TableDef("m", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("note", CdbType.VARCHAR),
            new ColumnDef("n", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0L);
    private static final long TS = micros("2026-11-01T00:00:00Z");
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    // the rows from which a commit is written at once and not logged, the store's own bound
    private static final int DIRECT_ROWS = 100_000;
    // how long a part goes on after another failed: a delete that does not wait for it falls inside, an open and a
    // delete of a small folder taking well under it
    private static final long LINGER_MILLIS = 200L;

    /// A commit written on its own thread (every commit a checkpoint) rewrites its partition, and the second file write
    /// of the rewrite fails: the commit throws, its folder is already gone, and the reopened store reads the previous
    /// transaction from the folders its `_txn` names, then takes the same commit.
    @ParameterizedTest
    @EnumSource(Failure.class)
    void aFailedRewriteOfADirectCommitLeavesNoFolder(final Failure failure, @TempDir final Path root)
            throws IOException {
        final Path table = root.resolve(M.name());
        final String first = TableFiles.folder(TS, PartitionBy.DAY, 1L);
        final FailSecondWrite recorder = new FailSecondWrite(table.resolve(TableFiles.folder(TS, PartitionBy.DAY, 2L)),
                failure);
        final List<String> before;
        try {
            try (final Store store = Store.open(root)) {
                store.directRows = 0;
                store.create(M, false);
                commit(store, TS + 10L, TS + 20L);
                before = read(store);
                assertThat(folders(table)).containsExactly(first);
                StoreFiles.recorder = recorder;
                try (final TableWriter w = store.writer(M.name(), WAIT_MILLIS)) {
                    row(w, TS + 15L);
                    assertThatThrownBy(w::commit).isInstanceOf(failure.thrown);
                }
                StoreFiles.recorder = null;
                assertThat(recorder.writes).as("writes into the rewrite's folder").hasValue(2);
                assertThat(folders(table)).containsExactly(first);
                assertThat(read(store)).isEqualTo(before);
            }
            try (final Store store = Store.open(root)) {
                assertThat(folders(table)).containsExactlyInAnyOrderElementsOf(named(table));
                assertThat(read(store)).isEqualTo(before);
                commit(store, TS + 15L);
                assertThat(read(store)).containsExactly(line(TS + 10L), line(TS + 15L), line(TS + 20L));
            }
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// A late row cuts a partition, and the second write into the second folder of the rows after the cut fails: the
    /// commit throws, both its folders are gone, the part before the cut still holds all its rows, and the same commit
    /// passes, on the open store after an I/O failure and on the reopened one after either.
    @ParameterizedTest
    @EnumSource(Failure.class)
    void aFailedCutLeavesThePartitionWhole(final Failure failure, @TempDir final Path root) throws IOException {
        final Path table = root.resolve(M.name());
        final String first = TableFiles.folder(TS, PartitionBy.DAY, 1L);
        final FailSecondWrite recorder = new FailSecondWrite(
                table.resolve(TableFiles.folder(TS, PartitionBy.DAY, 2L, 1)), failure);
        final long[] inOrder = LongStream.range(0L, 40L).map(i -> TS + 10L * i).toArray();
        final long late = TS + 155L;
        final List<String> after = LongStream.concat(LongStream.of(inOrder), LongStream.of(late)).sorted()
                .mapToObj(PartitionRewriteFailureTest::line).toList();
        try {
            try (final Store store = cutting(root)) {
                store.create(M, false);
                commit(store, inOrder);
                final List<String> before = read(store);
                StoreFiles.recorder = recorder;
                try (final TableWriter w = store.writer(M.name(), WAIT_MILLIS)) {
                    row(w, late);
                    assertThatThrownBy(w::commit).isInstanceOf(failure.thrown);
                }
                StoreFiles.recorder = null;
                assertThat(recorder.writes).as("writes into the second folder").hasValue(2);
                assertThat(folders(table)).containsExactly(first);
                assertThat(read(store)).isEqualTo(before);
                if (failure == Failure.RUNTIME) {
                    commit(store, late);
                    assertThat(read(store)).isEqualTo(after);
                }
            }
            try (final Store store = cutting(root)) {
                assertThat(folders(table)).containsExactlyInAnyOrderElementsOf(named(table));
                if (failure == Failure.ERROR) {
                    commit(store, late);
                }
                assertThat(read(store)).isEqualTo(after);
                assertThat(folders(table)).as("the part before the cut").contains(first).hasSizeGreaterThan(2);
            }
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// The applier's batch of a logged commit rewrites the partition, and an `Error` stops it at the second file
    /// write, as running out of heap did: the table is suspended, its rewrite's folder is already gone, and the
    /// reopened store replays the commit into the folders its `_txn` names.
    @Test
    void aFailedRewriteOfTheApplierSuspendsTheTableAndLeavesNoFolder(@TempDir final Path root) throws IOException {
        final Path table = root.resolve(M.name());
        final FailSecondWrite recorder = new FailSecondWrite(table.resolve(TableFiles.folder(TS, PartitionBy.DAY, 2L)),
                Failure.ERROR);
        try {
            try (final Store store = Store.open(root)) {
                store.create(M, false);
                commit(store, TS + 10L, TS + 20L);
                store.checkpoint(M.name());
                final List<String> applied = folders(table);
                assertThat(applied).containsExactly(TableFiles.folder(TS, PartitionBy.DAY, 1L));
                StoreFiles.recorder = recorder;
                commit(store, TS + 15L);
                assertEventually(() -> suspended(store), "table m suspended");
                StoreFiles.recorder = null;
                assertThat(recorder.writes).as("writes into the rewrite's folder").hasValue(2);
                assertThat(folders(table)).isEqualTo(applied);
            }
            try (final Store store = Store.open(root)) {
                assertThat(read(store)).containsExactly(line(TS + 10L), line(TS + 15L), line(TS + 20L));
                assertThat(folders(table)).containsExactlyInAnyOrderElementsOf(named(table));
            }
        } finally {
            StoreFiles.recorder = null;
        }
    }

    /// An `INSERT` whose new partitions' files the statement's pool writes, one of them failing at its second write
    /// while another part still writes: the statement fails as a commit on one thread does, no folder of it is left,
    /// none was deleted under a part still writing, and the rows are the ones before. After an I/O failure the table
    /// takes the same statement; after an `Error` it does once it is reopened.
    @ParameterizedTest
    @EnumSource(Failure.class)
    void aFailedPartOfAnInsertLeavesNoFolder(final Failure failure, @TempDir final Path root) throws IOException {
        final Path table = root.resolve(M.name());
        // DIRECT_ROWS over the three days that start at TS
        final String insert = "INSERT INTO m SELECT CAST(" + TS + " + x * 2592000 AS TIMESTAMP), 'note-' || x, x"
                + " FROM long_sequence(" + DIRECT_ROWS + ')';
        final String count = "SELECT count() FROM m";
        final FailWhileWriting recorder = new FailWhileWriting(
                table.resolve(TableFiles.folder(TS + Retention.DAY_MICROS, PartitionBy.DAY, 1L)),
                table.resolve(TableFiles.folder(TS + 2L * Retention.DAY_MICROS, PartitionBy.DAY, 1L)), failure);
        try {
            try (final Cdb cdb = Cdb.open(root)) {
                cdb.run("CREATE TABLE m (ts TIMESTAMP, note VARCHAR, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
                StoreFiles.recorder = recorder;
                final AbstractThrowableAssert<?, ?> thrown = assertThatThrownBy(() -> cdb.run(insert))
                        .isInstanceOf(failure.thrown);
                StoreFiles.recorder = null;
                if (failure == Failure.RUNTIME) {
                    thrown.hasMessageStartingWith("cannot commit [table=m, txn=1, cause=UncheckedIOException: "
                            + "java.io.IOException: injected rewrite write failure");
                }
                assertThat(recorder.writes).as("writes into the failing folder").hasValueGreaterThanOrEqualTo(2);
                assertThat(recorder.deletedUnderAWrite).as("a folder deleted while a part wrote").isFalse();
                assertThat(folders(table)).isEmpty();
                assertThat(cdb.run(count).getLong(0, 0)).isZero();
                if (failure == Failure.ERROR) {
                    assertThatThrownBy(() -> cdb.run(insert)).isInstanceOf(CdbException.class);
                    assertThat(folders(table)).isEmpty();
                }
            }
            try (final Cdb cdb = Cdb.open(root)) {
                assertThat(cdb.run(insert).updateCount()).isEqualTo(DIRECT_ROWS);
                assertThat(cdb.run(count).getLong(0, 0)).isEqualTo(DIRECT_ROWS);
                assertThat(folders(table)).hasSize(4).containsExactlyInAnyOrderElementsOf(named(table));
            }
        } finally {
            StoreFiles.recorder = null;
        }
    }

    // a store that cuts partitions into pieces of 8 rows and writes each commit on its own thread
    private static Store cutting(final Path root) {
        final Store store = Store.open(root);
        store.partLimits = new LateTail.Limits(8, 2);
        store.directRows = 0;
        return store;
    }

    private static void commit(final Store store, final long... timestamps) {
        try (final TableWriter w = store.writer(M.name(), WAIT_MILLIS)) {
            for (final long ts : timestamps) {
                row(w, ts);
            }
            w.commit();
        }
    }

    private static void row(final TableWriter w, final long ts) {
        w.newRow(ts);
        w.putText(1, "note-" + (ts - TS));
        w.putLong(2, ts - TS);
        w.endRow();
    }

    private static String line(final long ts) {
        return ts + "|\"note-" + (ts - TS) + "\"|" + (ts - TS);
    }

    private static List<String> read(final Store store) {
        try (final TableReader r = store.reader(M.name())) {
            return rows(r);
        }
    }

    private static boolean suspended(final Store store) {
        return store.walStatus().stream().anyMatch(s -> s.table().equals(M.name()) && s.suspended());
    }

    // the folders the table's _txn names
    private static List<String> named(final Path table) throws IOException {
        return TableFiles.decodeTxn(StoreFiles.readText(table.resolve(TableFiles.TXN)), table.toString())
                .partitions().stream().map(TableFiles.Entry::folder).toList();
    }

    private static List<String> folders(final Path table) throws IOException {
        try (final Stream<Path> entries = Files.list(table)) {
            return entries.filter(Files::isDirectory).map(p -> p.getFileName().toString()).toList();
        }
    }

    /// What the injected write failure throws, and what the commit then throws.
    enum Failure {

        /// An I/O failure: the commit wraps it in a [CdbException].
        RUNTIME(CdbException.class),
        /// Running out of heap: the commit rethrows it, and the table refuses commits until the store reopens.
        ERROR(OutOfMemoryError.class);

        final Class<? extends Throwable> thrown;

        Failure(final Class<? extends Throwable> thrown) {
            this.thrown = thrown;
        }
    }

    /// A recorder that fails the second write into a file of `folder`, once a file of the rewrite is on the disk.
    private static class FailSecondWrite extends SilentRecorder {

        final AtomicInteger writes = new AtomicInteger();
        private final Path folder;
        private final Failure failure;

        FailSecondWrite(final Path folder, final Failure failure) {
            this.folder = folder;
            this.failure = failure;
        }

        @Override
        public void wrote(final Path file, final long position, final ByteBuffer bytes) {
            if (folder.equals(file.getParent()) && writes.incrementAndGet() == 2) {
                switch (failure) {
                    case RUNTIME -> throw new UncheckedIOException(new IOException("injected rewrite write failure"
                            + " [file=" + file + ']'));
                    case ERROR -> throw new OutOfMemoryError("injected");
                }
            }
        }
    }

    /// Fails the second write into one folder, and holds the first write into another until then and for a while
    /// after, or until a path is deleted: a part that still runs when the other has failed.
    private static final class FailWhileWriting extends FailSecondWrite {

        final AtomicBoolean deletedUnderAWrite = new AtomicBoolean();
        private final CountDownLatch deleted = new CountDownLatch(1);
        private final CountDownLatch failing = new CountDownLatch(1);
        private final AtomicBoolean held = new AtomicBoolean();
        private final Path heldFolder;
        // written by the thread that writes into heldFolder, read by the one that deletes
        private volatile boolean writing;

        FailWhileWriting(final Path folder, final Path heldFolder, final Failure failure) {
            super(folder, failure);
            this.heldFolder = heldFolder;
        }

        @Override
        public void deleted(final Path path) {
            if (writing) {
                deletedUnderAWrite.set(true);
            }
            deleted.countDown();
        }

        @Override
        public void wrote(final Path file, final long position, final ByteBuffer bytes) {
            if (heldFolder.equals(file.getParent()) && held.compareAndSet(false, true)) {
                writing = true;
                try {
                    // bounded: on a pool of one thread the part that fails runs after this one
                    if (failing.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)
                            && deleted.await(LINGER_MILLIS, TimeUnit.MILLISECONDS)) {
                        deletedUnderAWrite.set(true);
                    }
                } catch (final InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                writing = false;
            }
            try {
                super.wrote(file, position, bytes);
            } catch (final RuntimeException | Error e) {
                failing.countDown();
                throw e;
            }
        }
    }
}
