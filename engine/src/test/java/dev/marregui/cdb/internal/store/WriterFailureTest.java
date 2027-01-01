package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.CommitInDoubtException;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.Wal;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A change that shares or converts a partition's files fails at one of its steps: the failure reaches the caller, the
/// table keeps its rows and definition with no folder of the change left, and it takes the change again, in the same
/// store when its state is known and in a reopened one when it is not. The class sets [StoreFiles#recorder], a static:
/// safe because cdb's tests run no two classes at once in one JVM, and each test resets it.
class WriterFailureTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    private static final TableDef M = new TableDef("m", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("s", CdbType.SYMBOL),
            new ColumnDef("v", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0L);
    private static final List<String> BEFORE = List.of(line(DAY1 + 1L, "a", 1L), line(DAY1 + 2L, "b", 2L),
            line(DAY2 + 1L, "a", 3L));
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    @TempDir
    private Path root;

    @AfterEach
    void forgetTheRecorder() {
        StoreFiles.recorder = null;
    }

    /// A column rename and a column replacement share the files they keep; the second link fails, and with it, in the
    /// second run, the delete of the half-made folder: the failure carries that one, and the next change takes the
    /// folder's name.
    @ParameterizedTest
    @EnumSource(Change.class)
    void aFailedShareLeavesTheTableAsBefore(final Change change) throws IOException {
        try (final Store store = filled()) {
            final List<String> folders = Folders.in(root.resolve("m"));
            for (final boolean undeletable : new boolean[] {false, true}) {
                StoreFiles.recorder = new SilentRecorder() {
                    private boolean failed;

                    @Override
                    public void deleting(final Path path) {
                        if (failed && undeletable && path.getFileName().toString().endsWith(".d")) {
                            throw injected("delete");
                        }
                    }

                    @Override
                    public void linked(final Path source, final Path target) {
                        failed = true;
                        throw injected("link");
                    }
                };
                assertThatThrownBy(() -> write(store, change.write)).isInstanceOf(CdbException.class)
                        .hasMessageStartingWith("cannot commit").hasRootCauseInstanceOf(IOException.class)
                        .satisfies(e -> assertThat(e.getCause().getSuppressed()).hasSize(undeletable ? 1 : 0));
                StoreFiles.recorder = null;
                if (!undeletable) {
                    assertThat(Folders.in(root.resolve("m"))).isEqualTo(folders);
                }
                assertThat(read(store)).isEqualTo(BEFORE);
                try (final TableReader r = store.reader("m")) {
                    assertThat(r.def()).isEqualTo(M);
                }
            }
            write(store, change.write);
            assertThat(read(store)).isEqualTo(change.after);
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).isEqualTo(change.after);
        }
    }

    /// A rename stopped before its checkpoint, as the old definition is saved or the new dictionary is made, changes
    /// nothing, and the next rename holds.
    @ParameterizedTest
    @EnumSource(Early.class)
    void aRenameStoppedEarlyChangesNothing(final Early step) {
        final Path table = root.resolve("m");
        try (final Store store = filled()) {
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void deleting(final Path path) {
                    if (step == Early.NEW_DICTIONARY && path.equals(table.resolve("t.sym"))) {
                        throw injected("delete");
                    }
                }

                @Override
                public void folderForcing(final Path folder) throws IOException {
                    if (step == Early.PREVIOUS_ENTRY && folder.equals(table)) {
                        throw new IOException("injected force");
                    }
                }

                @Override
                public void forcing(final Path file) throws IOException {
                    if (step == Early.PREVIOUS && file.getFileName().toString().startsWith(TableFiles.META_PREV)) {
                        throw new IOException("injected force");
                    }
                }
            };
            assertThatThrownBy(() -> write(store, w -> w.renameColumn("s", "t"))).isInstanceOf(step.thrown);
            StoreFiles.recorder = null;
            assertThat(read(store)).isEqualTo(BEFORE);
            try (final TableReader r = store.reader("m")) {
                assertThat(r.def()).isEqualTo(M);
            }
            write(store, w -> w.renameColumn("s", "t"));
        }
        try (final Store store = Store.open(root); final TableReader r = store.reader("m")) {
            assertThat(r.def().columnIndex("t")).isEqualTo(1);
            assertThat(rows(r)).isEqualTo(BEFORE);
        }
    }

    /// The new name's dictionary of a failed rename cannot be deleted: the rename's failure carries that one, and the
    /// next rename to the name starts its dictionary afresh.
    @Test
    void aDictionaryOfAFailedRenameCannotBeDeleted() {
        final Path dictionary = root.resolve("m").resolve("t.sym");
        try (final Store store = filled()) {
            StoreFiles.recorder = new SilentRecorder() {
                private boolean failed;

                @Override
                public void deleting(final Path path) {
                    if (failed && path.equals(dictionary)) {
                        throw injected("delete");
                    }
                }

                @Override
                public void linked(final Path source, final Path target) {
                    failed = true;
                    throw injected("link");
                }
            };
            assertThatThrownBy(() -> write(store, w -> w.renameColumn("s", "t")))
                    .isInstanceOf(CdbException.class).hasMessageStartingWith("cannot commit")
                    .satisfies(e -> assertThat(e.getSuppressed()).hasSize(1));
            StoreFiles.recorder = null;
            assertThat(read(store)).isEqualTo(BEFORE);
            write(store, w -> w.renameColumn("s", "t"));
            assertThat(read(store)).isEqualTo(BEFORE);
        }
    }

    /// The old name's dictionary of a rename that holds cannot be deleted: the rename holds all the same, in this
    /// store and the next.
    @Test
    void aLeftoverThatCannotBeDeletedKeepsTheRename() throws IOException {
        final Path old = root.resolve("m").resolve("s.sym");
        try (final Store store = filled()) {
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void moved(final Path from, final Path to) {
                    if (to.getFileName().toString().equals(TableFiles.TXN) && Files.isRegularFile(old)) {
                        replaceByAFullFolder(old);
                    }
                }
            };
            write(store, w -> w.renameColumn("s", "t"));
            StoreFiles.recorder = null;
            assertThat(old).isDirectory();
            assertThat(read(store)).isEqualTo(BEFORE);
        }
        Files.delete(old.resolve("kept"));
        Files.delete(old);
        try (final Store store = Store.open(root); final TableReader r = store.reader("m")) {
            assertThat(r.def().columnIndex("t")).isEqualTo(1);
            assertThat(rows(r)).isEqualTo(BEFORE);
        }
    }

    /// A disk failure stops a compression as it writes the files: the statement is refused and says which, no folder is
    /// left, and the same request then holds; it holds too over a folder that could not be deleted, which the refusal
    /// carries.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCompressionThatCannotBeWrittenLeavesThePartition(final boolean undeletable) throws IOException {
        final long[] day = {DAY1};
        try (final Store store = filled()) {
            final List<String> folders = Folders.in(root.resolve("m"));
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void deleting(final Path path) {
                    if (undeletable) {
                        throw injected("delete");
                    }
                }

                @Override
                public void wrote(final Path file, final long position, final ByteBuffer bytes) throws IOException {
                    throw new IOException("injected write");
                }
            };
            assertThatThrownBy(() -> change(store, PartitionAction.COMPRESS, day)).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("cannot convert partitions [table=m, action=COMPRESS")
                    .hasRootCauseInstanceOf(IOException.class)
                    .satisfies(e -> assertThat(e.getSuppressed()).hasSize(undeletable ? 1 : 0));
            StoreFiles.recorder = null;
            assertThat(Folders.in(root.resolve("m"))).hasSize(folders.size() + (undeletable ? 1 : 0))
                    .containsAll(folders);
            assertThat(read(store)).isEqualTo(BEFORE);
            assertThat(change(store, PartitionAction.COMPRESS, day)).isEqualTo(1L);
            assertThat(read(store)).isEqualTo(BEFORE);
        }
    }

    /// An Error stops an attach of a Parquet partition as it writes the column files, or a detach at its checkpoint:
    /// what is in memory is in doubt, so the table takes no change until the store is opened again, which finds the
    /// partition where it was.
    @ParameterizedTest
    @EnumSource(value = PartitionAction.class, names = {"ATTACH", "DETACH"})
    void anErrorInAPartitionChangeRefusesTheNext(final PartitionAction action) throws IOException {
        final long[] day = {DAY1};
        final boolean attach = action == PartitionAction.ATTACH;
        final List<String> shown = attach ? BEFORE.subList(2, 3) : BEFORE;
        try (final Store store = filled()) {
            if (attach) {
                change(store, PartitionAction.DETACH_PARQUET, day);
            }
            final List<String> folders = Folders.in(root.resolve("m"));
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void wrote(final Path file, final long position, final ByteBuffer bytes) {
                    throw new OutOfMemoryError("injected");
                }
            };
            assertThatThrownBy(() -> change(store, action, day)).isInstanceOf(OutOfMemoryError.class);
            StoreFiles.recorder = null;
            assertThat(Folders.in(root.resolve("m"))).isEqualTo(folders);
            assertThat(read(store)).isEqualTo(shown);
            assertThatThrownBy(() -> change(store, action, day)).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("refuse commit to failed table");
            try (final DefaultWriter w = (DefaultWriter) store.writer("m", WAIT_MILLIS)) {
                assertThatThrownBy(() -> w.adoptCompressed(null, null)).isInstanceOf(CdbException.class)
                        .hasMessageStartingWith("refuse commit to failed table");
                final ParquetPartition source = new ParquetPartition(DAY1, root.resolve("any"), 2L, DAY1 + 1L,
                        DAY1 + 2L, 3);
                assertThatThrownBy(() -> w.importDetachedParquet(source, ParquetPartition.Origin.CDB))
                        .isInstanceOf(CdbException.class).hasMessageStartingWith("refuse commit to failed table");
            }
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).isEqualTo(shown);
            assertThat(change(store, action, day)).isEqualTo(1L);
            assertThat(read(store)).isEqualTo(attach ? BEFORE : BEFORE.subList(2, 3));
        }
    }

    /// An Error stops a commit of rows as it writes their files, in a new partition or at the end of one: what is in
    /// memory is in doubt, so the table takes no further commit until the store is opened again, which finds every row
    /// answered and none of the other.
    @ParameterizedTest
    @ValueSource(longs = {0L, 1L})
    void anErrorInACommitRefusesTheNext(final long daysAfter) {
        final long ts = DAY2 + daysAfter * Retention.DAY_MICROS + 2L;
        try (final Store store = filled()) {
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void wrote(final Path file, final long position, final ByteBuffer bytes) {
                    if (file.getFileName().toString().endsWith(".d")) {
                        throw new OutOfMemoryError("injected");
                    }
                }
            };
            assertThatThrownBy(() -> write(store, w -> row(w, ts, "a", 4L))).isInstanceOf(OutOfMemoryError.class);
            StoreFiles.recorder = null;
            assertThat(read(store)).isEqualTo(BEFORE);
            assertThatThrownBy(() -> write(store, w -> row(w, ts, "a", 5L))).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("refuse commit to failed table");
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).isEqualTo(BEFORE);
            write(store, w -> row(w, ts, "a", 6L));
            assertThat(read(store)).isEqualTo(Stream.concat(BEFORE.stream(), Stream.of(line(ts, "a", 6L))).toList());
        }
    }

    /// A detached partition's Parquet file is changed for another table's: an attach refuses one whose columns or
    /// whose rows' time are not those recorded, and the partition stays detached until its own file is back.
    @ParameterizedTest
    @EnumSource(Swapped.class)
    void anAttachRefusesAnotherFile(final Swapped swapped) throws IOException {
        final long[] day = {DAY1};
        final TableDef other = new TableDef("other", M.columns().subList(0, swapped.columns), 0, PartitionBy.DAY,
                List.of(), 0L);
        try (final Store store = filled()) {
            store.create(other, false);
            try (final TableWriter w = store.writer("other", WAIT_MILLIS)) {
                for (int i = 1; i <= 2; i++) {
                    w.newRow(DAY1 + i * swapped.stepMicros);
                    w.endRow();
                }
                w.commit();
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, day);
            }
            change(store, PartitionAction.DETACH_PARQUET, day);
            final Path file = parquet("m");
            final Path saved = root.resolve("saved.parquet");
            Files.copy(file, saved);
            Files.copy(parquet("other"), file, StandardCopyOption.REPLACE_EXISTING);
            final List<String> folders = Folders.in(root.resolve("m"));
            assertThatThrownBy(() -> change(store, PartitionAction.ATTACH, day)).isInstanceOf(CdbException.class);
            assertThat(Folders.in(root.resolve("m"))).isEqualTo(folders);
            assertThat(read(store)).isEqualTo(BEFORE.subList(2, 3));
            Files.move(saved, file, StandardCopyOption.REPLACE_EXISTING);
            assertThat(change(store, PartitionAction.ATTACH, day)).isEqualTo(1L);
            assertThat(read(store)).isEqualTo(BEFORE);
        }
    }

    /// A commit refused after its record was logged, whose record cannot be cut either, is in doubt: the table refuses
    /// the next, and the reopened store holds the commits answered, with or without the one in doubt.
    @Test
    void aRefusedCommitWhoseRecordCannotBeCutIsInDoubt() {
        final String doubtful = line(DAY2 + 2L, "c", 4L);
        final String next = line(DAY2 + 3L, "c", 5L);
        try (final Store store = filled()) {
            store.directRows = Integer.MAX_VALUE;
            final Runnable enqueue = store.beforeEnqueue;
            store.beforeEnqueue = () -> {
                StoreFiles.recorder = new SilentRecorder() {
                    @Override
                    public void forcing(final Path file) throws IOException {
                        if (file.getFileName().toString().equals(Wal.FILE)) {
                            throw new IOException("injected force");
                        }
                    }
                };
                throw injected("enqueue");
            };
            assertThatThrownBy(() -> write(store, w -> row(w, DAY2 + 2L, "c", 4L)))
                    .isInstanceOfSatisfying(CommitInDoubtException.class, e -> {
                        assertThat(e.written()).isFalse();
                        assertThat(e).hasCauseInstanceOf(UncheckedIOException.class);
                        assertThat(e.getCause().getSuppressed()).singleElement().isInstanceOf(IOException.class);
                    });
            StoreFiles.recorder = null;
            store.beforeEnqueue = enqueue;
            assertThatThrownBy(() -> write(store, w -> row(w, DAY2 + 3L, "c", 5L))).isInstanceOf(CdbException.class)
                    .hasMessageStartingWith("refuse commit to failed table");
        }
        try (final Store store = Store.open(root)) {
            write(store, w -> row(w, DAY2 + 3L, "c", 5L));
            assertThat(read(store)).filteredOn(line -> !line.equals(doubtful))
                    .containsExactlyElementsOf(Stream.concat(BEFORE.stream(), Stream.of(next)).toList());
        }
    }

    /// A view over a table follows its partitions as they leave it and are deleted, and rows that come after all of an
    /// unpartitioned table's were taken away.
    @Test
    void aViewFollowsWhatItsTableLosesAndGetsBack() {
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String by : List.of("", " PARTITION BY DAY")) {
                final String table = by.isEmpty() ? "whole" : "days";
                cdb.run("CREATE TABLE " + table + " (ts TIMESTAMP, n LONG) TIMESTAMP(ts)" + by);
                cdb.run("CREATE MATERIALIZED VIEW v_" + table + " REFRESH ON READ PARTITION BY DAY AS"
                        + " SELECT ts, sum(n) AS n FROM " + table + " SAMPLE BY 1d");
                cdb.run("INSERT INTO " + table + " VALUES ('2026-11-01T01:00:00Z', 1), ('2026-11-02T01:00:00Z', 2)");
                assertThat(total(cdb, "v_" + table)).isEqualTo(3L);
            }
            cdb.run("ALTER TABLE days DETACH PARTITION LIST '2026-11-01'");
            assertThat(total(cdb, "v_days")).isEqualTo(2L);
            cdb.run("ALTER TABLE days DROP DETACHED PARTITION LIST '2026-11-01'");
            assertThat(total(cdb, "v_days")).isEqualTo(2L);
            cdb.run("INSERT INTO days VALUES ('2026-11-01T02:00:00Z', 5)");
            assertThat(total(cdb, "v_days")).isEqualTo(7L);
            cdb.run("TRUNCATE TABLE whole");
            cdb.run("INSERT INTO whole VALUES ('2026-11-02T02:00:00Z', 9)");
            assertThat(total(cdb, "v_whole")).isEqualTo(9L);
        }
    }

    private static long change(final Store store, final PartitionAction action, final long... days) {
        try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
            return w.changePartitionMembership(action, days);
        }
    }

    private Store filled() {
        final Store store = Store.open(root);
        // each commit is in its partitions when it returns, none waits in the log
        store.directRows = 0;
        store.create(M, false);
        write(store, w -> {
            row(w, DAY1 + 1L, "a", 1L);
            row(w, DAY1 + 2L, "b", 2L);
            row(w, DAY2 + 1L, "a", 3L);
        });
        return store;
    }

    private static UncheckedIOException injected(final String step) {
        return new UncheckedIOException(new IOException("injected " + step));
    }

    private static String line(final long ts, final String s, final long v) {
        return ts + "|\"" + s + "\"|" + v;
    }

    private Path parquet(final String table) throws IOException {
        try (final Stream<Path> files = Files.walk(root.resolve(table))) {
            return files.filter(f -> f.endsWith(TableFiles.PARQUET_FILE)).findFirst().orElseThrow();
        }
    }

    private static List<String> read(final Store store) {
        try (final TableReader r = store.reader("m")) {
            return rows(r);
        }
    }

    private static void replaceByAFullFolder(final Path file) {
        try {
            Files.delete(file);
            Files.createDirectory(file);
            Files.createFile(file.resolve("kept"));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void row(final TableWriter w, final long ts, final String s, final long v) {
        w.newRow(ts);
        w.putText(1, s);
        w.putLong(2, v);
        w.endRow();
    }

    private static long total(final Cdb cdb, final String view) {
        return cdb.run("SELECT sum(n) FROM " + view).getLong(0, 0);
    }

    private static void write(final Store store, final Consumer<TableWriter> change) {
        try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
            change.accept(w);
            w.commit();
        }
    }

    /// A change that shares the files it does not write.
    private enum Change {
        RENAME(w -> w.renameColumn("s", "t"), BEFORE),
        REPLACE(w -> {
            row(w, DAY1 + 1L, "a", 10L);
            row(w, DAY1 + 2L, "b", 20L);
            w.replaceColumns(DAY1, new int[] {2});
        }, List.of(line(DAY1 + 1L, "a", 10L), line(DAY1 + 2L, "b", 20L), BEFORE.getLast()));

        private final List<String> after;
        private final Consumer<TableWriter> write;

        Change(final Consumer<TableWriter> write, final List<String> after) {
            this.after = after;
            this.write = write;
        }
    }

    /// Where a rename stops before its checkpoint.
    private enum Early {
        PREVIOUS(CdbException.class),
        PREVIOUS_ENTRY(CdbException.class),
        NEW_DICTIONARY(UncheckedIOException.class);

        private final Class<? extends Throwable> thrown;

        Early(final Class<? extends Throwable> thrown) {
            this.thrown = thrown;
        }
    }

    /// How another table's Parquet file differs from the one recorded: in its columns, or in its rows' time.
    private enum Swapped {
        COLUMNS(1, 1L),
        TIME(3, 10L);

        private final int columns;
        private final long stepMicros;

        Swapped(final int columns, final long stepMicros) {
            this.columns = columns;
            this.stepMicros = stepMicros;
        }
    }
}
