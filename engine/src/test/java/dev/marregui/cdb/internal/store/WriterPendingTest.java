package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.partition.ColumnPacker;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.partition.Version;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.store.Refusals.refused;
import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What a writer does with one change while another is pending, or while its table is suspended, its dictionaries are
/// full or a view reads it: the answer a user gets, and the rows a reopened store then holds. The class sets
/// [StoreFiles#recorder], a static: safe because cdb's tests run no two classes at once in one JVM, and each test
/// resets it.
class WriterPendingTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    private static final long DAY3 = DAY2 + Retention.DAY_MICROS;
    private static final TableDef M = new TableDef("m", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("v", CdbType.LONG),
            new ColumnDef("s", CdbType.SYMBOL)), 0, PartitionBy.DAY, List.of(), 0L);
    private static final TableDef VIEW = new TableDef("mv", M.columns(), 0, PartitionBy.DAY, List.of(), 0L)
            .withView(new ViewDef("SELECT ts, v, s FROM m", new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0L),
                    List.of(new ViewInput("m", ViewMapping.EXACT, 1L, "d", 0L, 0L))));
    // any key at all is over it
    private static final long NO_SYMBOLS = 1L;
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    @TempDir
    private Path root;

    @AfterEach
    void forgetTheRecorder() {
        StoreFiles.recorder = null;
    }

    /// A column added in the middle of a row takes that row's value; a generated column that reads no JSON column of
    /// the table's own, or that is added with a row open or pending, is refused; so is a value for a column that is
    /// not there or of a type its column does not take.
    @Test
    void aColumnAddedInARowTakesItsValue() {
        final TableDef def = new TableDef("m", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("at", CdbType.TIMESTAMP_NS),
                new ColumnDef("doc", CdbType.JSON),
                generated("g", "doc")), 0, PartitionBy.DAY, List.of(), 0L);
        final byte[] text = "a".getBytes(StandardCharsets.UTF_8);
        try (final Store store = Store.open(root)) {
            store.create(def, false);
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                for (final String source : List.of("gone", "at", "g")) {
                    refused(() -> w.addColumn(generated("h", source)),
                            "refuse generated column that does not read a JSON column of its table");
                }
                w.newRow(DAY1);
                refused(() -> w.addColumn(generated("h", "doc")), "cannot add generated column with rows pending");
                refused(() -> w.putDouble(1, 1.0), "refuse value of another type");
                for (final int column : new int[] {-1, def.columns().size()}) {
                    assertThat(w.putUtf8(column, text, 0, 1)).as("column " + column).isFalse();
                    refused(() -> w.putText(column, "a"), "refuse unknown column index");
                }
                w.putLong(1, 5L);
                assertThat(w.addColumn(new ColumnDef("late", CdbType.LONG))).isEqualTo(4);
                w.putLong(4, 7L);
                final Vector ts = Vector.of(CdbType.TIMESTAMP, 1);
                assertThat(w.putPage(new Page(new Vector[] {ts}, 1), new int[] {0})).as("page in a row").isFalse();
                w.endRow();
                refused(() -> w.addColumn(generated("h", "doc")), "cannot add generated column with rows pending");
                w.commit();
            }
        }
        assertReopened(List.of(DAY1 + "|5|null|null|7"));
    }

    /// A copied document that its pending schema refuses is kept, one put is not, and a NULL meets any schema; a
    /// logged row is read back by the next open as it is, its schema pending or not.
    @Test
    void aPendingSchemaLetsCopiesIn() throws IOException {
        final TableDef def = new TableDef("m", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("doc", CdbType.JSON)), 0, PartitionBy.DAY, List.of(), 0L);
        final JsonSchema schema = JsonSchema.compile("{\"type\":\"object\"}");
        final Path cut = root.resolve("cut");
        final Path live = Files.createDirectory(root.resolve("live"));
        final List<String> expected = List.of(DAY1 + "|\"[1]\"", DAY1 + 1L + "|null");
        try (final Store store = Store.open(live)) {
            store.create(def, false);
            write(store, w -> w.setJsonSchema("doc", schema, true));
            store.applierPaused = true;
            write(store, w -> {
                w.newRow(DAY1);
                w.copyJson(1, "[1]");
                w.endRow();
                w.newRow(DAY1 + 1L);
                w.putText(1, null);
                w.endRow();
                w.newRow(DAY1 + 2L);
                refused(() -> w.putText(1, "[2]"), "refuse JSON schema violation");
            });
            Folders.copyTree(live, cut);
            store.applierPaused = false;
            assertThat(read(store)).isEqualTo(expected);
            refused(() -> write(store, w -> {
                w.setJsonSchema("doc", schema, false);
                w.commit();
            }), "refuse existing JSON schema violation");
        }
        try (final Store store = Store.open(cut)) {
            assertThat(read(store)).isEqualTo(expected);
        }
    }

    /// A partition change and an import wait for no pending change of any kind: each is refused with the change kept,
    /// and both hold once it is rolled back.
    @Test
    void aPartitionChangeIsRefusedWithAnyChangePending() {
        final List<Consumer<TableWriter>> changes = List.of(
                w -> w.newRow(DAY1),
                w -> row(w, DAY1, 9L, "a"),
                TableWriter::truncate,
                w -> w.dropPartition(DAY1),
                w -> w.setTtl(Retention.DAY_MICROS * 5_000L),
                w -> {
                    row(w, DAY1, 9L, "a");
                    w.replaceColumns(DAY1, new int[] {1});
                });
        final ParquetPartition source = new ParquetPartition(DAY1, root.resolve("any"), 1L, DAY1, DAY1, 3);
        try (final Store store = filled(); final TableWriter w = store.writer("m", WAIT_MILLIS)) {
            for (final Consumer<TableWriter> change : changes) {
                change.accept(w);
                refused(() -> w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1}),
                        "finish or roll back pending changes before changing partition membership");
                refused(() -> w.importDetachedParquet(source, ParquetPartition.Origin.CDB),
                        "finish or roll back pending changes before importing");
                w.rollback();
            }
            assertThat(w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1})).isEqualTo(1L);
        }
        assertReopened(List.of(DAY2 + "|2|\"b\""));
    }

    /// One commit replaces a column in two partitions, each with its own rows. A table without a designated timestamp
    /// has no partition to name, and a partition is replaced once.
    @Test
    void oneCommitReplacesAColumnInTwoPartitions() {
        final int[] v = {1};
        final TableDef flat = new TableDef("flat", M.columns(), -1, PartitionBy.NONE, List.of(), 0L);
        try (final Store store = filled()) {
            store.create(flat, false);
            try (final TableWriter w = store.writer("flat", WAIT_MILLIS)) {
                refused(() -> w.replaceColumns(DAY1, v), "refuse column replacement inside a row, a replay or without");
            }
            write(store, w -> {
                row(w, DAY1, 10L, "x");
                w.replaceColumns(DAY1, v);
                row(w, DAY2, 20L, "x");
                w.replaceColumns(DAY2, v);
            });
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                row(w, DAY1, 11L, "x");
                w.replaceColumns(DAY1, v);
                row(w, DAY2, 21L, "x");
                w.replaceColumns(DAY2, v);
                row(w, DAY1, 12L, "x");
                refused(() -> w.replaceColumns(DAY1, v), "cannot replace columns of a partition the table lacks");
            }
        }
        assertReopened(List.of(DAY1 + "|10|\"a\"", DAY2 + "|20|\"b\""));
    }

    /// Rows answered before a column replacement, applied after it was asked for, expire its partition: the commit is
    /// refused, and the table holds the rows answered.
    @Test
    void aReplacementWhosePartitionExpiredIsRefused() {
        final long later = DAY1 + 10L * Retention.DAY_MICROS;
        try (final Store store = filled()) {
            write(store, w -> w.setTtl(Retention.DAY_MICROS));
            store.directRows = Integer.MAX_VALUE;
            store.applierPaused = true;
            write(store, w -> row(w, later, 3L, "c"));
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                row(w, DAY2, 20L, "b");
                w.replaceColumns(DAY2, new int[] {1});
                store.applierPaused = false;
                // the read waits for every commit answered
                assertThat(read(store)).containsExactly(later + "|3|\"c\"");
                assertThatThrownBy(w::commit).isInstanceOf(CdbException.class);
            }
        }
        assertReopened(List.of(later + "|3|\"c\""));
    }

    /// With the dictionaries full, a page goes row by row, and the rows given in place of a table's that loses the
    /// column before its SYMBOL may repeat that column's values but bring no new one.
    @Test
    void aFullDictionaryKnowsItsColumnAfterADrop() {
        try (final Store store = filled()) {
            store.symbolBudget.limitBytes(NO_SYMBOLS);
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                final Vector ts = Vector.of(CdbType.TIMESTAMP, 1);
                ts.setLong(0, DAY3);
                assertThat(w.putPage(new Page(new Vector[] {ts}, 1), new int[] {0})).isFalse();
                w.truncate();
                w.dropColumn("v");
                w.newRow(DAY3);
                w.putText(1, "b");
                w.endRow();
                w.newRow(DAY3 + 1L);
                w.putText(1, "new");
                assertThatThrownBy(w::endRow).isInstanceOf(CdbException.class);
                w.commit();
            }
        }
        assertReopened(List.of(DAY3 + "|\"b\""));
    }

    /// An apply that fails for good suspends the table: a partition change, an import and a compression are refused as
    /// a commit is, and the next open applies the row that was answered.
    @Test
    void aSuspendedTableRefusesPartitionChanges() {
        final ParquetPartition source = new ParquetPartition(DAY1, root.resolve("any"), 1L, DAY1, DAY1, 3);
        try (final Store store = filled()) {
            store.directRows = Integer.MAX_VALUE;
            store.applierPaused = true;
            write(store, w -> row(w, DAY3, 3L, "c"));
            final TableState state = state(store);
            state.suspend("apply failed");
            assertThat(state.poisoned()).as("the suspension alone refuses").isFalse();
            try (final DefaultWriter w = (DefaultWriter) store.writer("m", WAIT_MILLIS)) {
                final String refusal = "refuse commit to failed table";
                refused(() -> w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1}), refusal);
                refused(() -> w.importDetachedParquet(source, ParquetPartition.Origin.CDB), refusal);
                refused(() -> w.adoptCompressed(null, null), refusal);
            }
        }
        assertReopened(List.of(DAY1 + "|1|\"a\"", DAY2 + "|2|\"b\"", DAY3 + "|3|\"c\""));
    }

    /// A view's rows are its query's: a DELETE and an UPDATE of them are refused, and the same writes by the view
    /// itself, an import among them, hold.
    @Test
    void aViewTakesRowsFromItselfAlone() {
        final Consumer<TableWriter> delete = w -> {
            w.markDelete();
            w.dropPartition(DAY1);
        };
        final Consumer<TableWriter> update = w -> {
            row(w, DAY1, 9L, "a");
            w.replaceColumns(DAY1, new int[] {1});
        };
        try (final Store store = filled()) {
            store.create(VIEW, false);
            byTheView(() -> writeView(store, w -> {
                row(w, DAY1, 1L, "a");
                row(w, DAY2, 2L, "b");
            }));
            for (final Consumer<TableWriter> change : List.of(delete, update)) {
                refused(() -> writeView(store, change), "refuse to write rows of a materialized view");
            }
            byTheView(() -> writeView(store, update));
            assertThat(read(store, "mv")).containsExactly(DAY1 + "|9|\"a\"", DAY2 + "|2|\"b\"");
            byTheView(() -> writeView(store, delete));
            final ParquetPartition source;
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
            }
            try (final TableReader backup = store.backupReader("m")) {
                source = backup.parquetPartitions().getFirst();
                byTheView(() -> {
                    try (final TableWriter w = store.writer("mv", WAIT_MILLIS)) {
                        w.importDetachedParquet(source, ParquetPartition.Origin.CDB);
                        w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1});
                    }
                });
            }
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store, "mv")).containsExactly(DAY1 + "|1|\"a\"", DAY2 + "|2|\"b\"");
        }
    }

    /// The store's own compression leaves the newest partition, and one written meanwhile, as it is. One
    /// whose `_txn` cannot be written changes nothing and the table goes on; one whose files cannot be forced stops the
    /// table until the next open, which finds every row.
    @Test
    void aCompressionInTheBackgroundHoldsOrLeavesTheTable() throws IOException {
        final List<String> expected = new ArrayList<>(List.of(DAY1 + "|1|\"a\"", DAY2 + "|2|\"b\""));
        try (final Store store = filled()) {
            write(store, w -> w.setCompressed(true));
            assertThat(adopt(store, 1)).as("the newest").isFalse();
            assertThat(adopt(store, 0, w -> {
                row(w, DAY1 + 1L, 5L, "b");
                w.commit();
            })).as("written since").isFalse();
            expected.add(1, DAY1 + 1L + "|5|\"b\"");
            failForces("_txn.tmp");
            refused(() -> adopt(store, 0), "cannot commit partition membership");
            StoreFiles.recorder = null;
            write(store, w -> row(w, DAY3, 3L, "c"));
            expected.add(DAY3 + "|3|\"c\"");
            assertThat(adopt(store, 0)).isTrue();
            assertThat(read(store)).isEqualTo(expected);
            failForces("");
            refused(() -> adopt(store, 1), "cannot commit partition membership");
            StoreFiles.recorder = null;
            refused(() -> write(store, w -> row(w, DAY3 + 1L, 4L, "c")), "refuse commit to failed table");
        }
        assertReopened(expected);
    }

    /// Commits of new keys, all at one timestamp, come to a partition in parts of few rows: no part can begin within
    /// the timestamp, and every row is there, before and after a reopen.
    @Test
    void keysAtOneTimeStayTogether() {
        final TableDef keyed = new TableDef("m", M.columns(), 0, PartitionBy.DAY, List.of("ts", "s"), 0L);
        final List<String> expected = new ArrayList<>();
        try (final Store store = Store.open(root)) {
            store.directRows = 0;
            store.partLimits = new LateTail.Limits(8, 2);
            store.create(keyed, false);
            for (int commit = 0; commit < 30; commit++) {
                // the first ten a time each, so that the partition has parts before the rest
                final long ts = DAY1 + Math.min(commit, 10);
                final int from = commit * 3;
                write(store, w -> {
                    for (int key = from; key < from + 3; key++) {
                        row(w, ts, key, "k" + key);
                        expected.add(ts + "|" + key + "|\"k" + key + '"');
                    }
                });
                assertThat(read(store)).as("commit=" + commit).containsExactlyInAnyOrderElementsOf(expected);
            }
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).containsExactlyInAnyOrderElementsOf(expected);
        }
    }

    /// Commits that give the newest rows again replace them, before and after a reopen: one row with a new one,
    /// which keeps the last part short, and at times three, which that part then keeps whole.
    @Test
    void newestRowsGivenAgainAreReplaced() {
        final TableDef keyed = new TableDef("m", M.columns(), 0, PartitionBy.DAY, List.of("ts"), 0L);
        final TreeMap<Long, String> expected = new TreeMap<>();
        try (final Store store = Store.open(root)) {
            store.directRows = 0;
            store.partLimits = new LateTail.Limits(8, 2);
            store.create(keyed, false);
            long last = DAY1;
            for (int commit = 0; commit < 60; commit++) {
                final boolean three = commit % 9 == 8;
                final long oldest = three ? last - 2L : last;
                final long newest = three ? last : last + 1L;
                final long v = commit;
                last = newest;
                write(store, w -> {
                    for (long ts = oldest; ts <= newest; ts++) {
                        row(w, ts, v, "a");
                        expected.put(ts, ts + "|" + v + "|\"a\"");
                    }
                });
                assertThat(read(store)).as("commit=" + commit).isEqualTo(List.copyOf(expected.values()));
                assertThat(state(store).current().partitions()).as("parts after commit=" + commit)
                        .allMatch(part -> part.rowCount() > 0L);
            }
        }
        assertReopened(List.copyOf(expected.values()));
    }

    /// A partition dropped or detached by an interrupted thread is gone, before and after a reopen, and the thread
    /// keeps its interrupt.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPartitionTakenUnderAnInterruptIsGone(final boolean detached) {
        try (final Store store = filled()) {
            Thread.currentThread().interrupt();
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                if (detached) {
                    assertThat(w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY1})).isEqualTo(1L);
                } else {
                    w.dropPartition(DAY1);
                    w.commit();
                }
            } finally {
                assertThat(Thread.interrupted()).as("interrupt kept").isTrue();
            }
            assertThat(read(store)).containsExactly(DAY2 + "|2|\"b\"");
        }
        assertReopened(List.of(DAY2 + "|2|\"b\""));
    }

    /// The parts of a partition are joined before they are written as Parquet: a disk failure at the first of them
    /// refuses the detach, leaves no folder, and the detach then holds.
    @Test
    void aDetachThatCannotJoinItsPartsLeavesThem() throws IOException {
        try (final Store store = filled()) {
            store.partLimits = new LateTail.Limits(8, 2);
            final List<String> expected = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                final long ts = DAY3 + i * 10L;
                final long v = i;
                write(store, w -> row(w, ts, v, "a"));
                expected.add(ts + "|" + v + "|\"a\"");
            }
            write(store, w -> row(w, DAY3 + 5L, 99L, "a"));
            expected.add(1, DAY3 + 5L + "|99|\"a\"");
            assertThat(state(store).current().partitions()).as("parts").hasSizeGreaterThan(3);
            final List<String> folders = Folders.in(root.resolve("m"));
            StoreFiles.recorder = new SilentRecorder() {
                @Override
                public void wrote(final Path file, final long position, final ByteBuffer bytes) throws IOException {
                    throw new IOException("injected write");
                }
            };
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                final long[] day = {DAY3};
                refused(() -> w.changePartitionMembership(PartitionAction.DETACH_PARQUET, day),
                        "cannot convert partitions");
                StoreFiles.recorder = null;
                assertThat(Folders.in(root.resolve("m"))).containsExactlyInAnyOrderElementsOf(folders);
                assertThat(w.changePartitionMembership(PartitionAction.DETACH_PARQUET, day)).isEqualTo(1L);
                assertThat(w.changePartitionMembership(PartitionAction.ATTACH, day)).isEqualTo(1L);
            }
            expected.addAll(0, List.of(DAY1 + "|1|\"a\"", DAY2 + "|2|\"b\""));
            assertThat(read(store)).isEqualTo(expected);
        }
    }

    /// A column rename, alone or with every row given up, told to a view's listener that fails: the rename is refused,
    /// the column keeps its name and values, and the next rename holds.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRenameWhoseTellingFailsChangesNothing(final boolean emptied) {
        final Consumer<TableWriter> rename = w -> {
            if (emptied) {
                w.truncate();
            }
            w.renameColumn("s", "t");
        };
        final IllegalStateException failure = new IllegalStateException("fail to tell");
        try (final Store store = filled()) {
            store.create(VIEW, false);
            store.views().listen(new Views.Listener() {
                private boolean failed;

                @Override
                public void columnsChanged(final String view) {
                    // told once the rename holds
                }

                @Override
                public void dirty(final String view) {
                    if (!failed) {
                        failed = true;
                        throw failure;
                    }
                }

                @Override
                public void requested(final String view, final TimeSpans output) {
                    // no read here
                }
            });
            assertThatThrownBy(() -> write(store, rename)).isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("fail to tell");
            try (final TableReader r = store.reader("m")) {
                assertThat(r.def()).isEqualTo(M);
                assertThat(rows(r)).containsExactly(DAY1 + "|1|\"a\"", DAY2 + "|2|\"b\"");
            }
            write(store, rename);
            write(store, w -> row(w, DAY3, 3L, "c"));
        }
        try (final Store store = Store.open(root); final TableReader r = store.reader("m")) {
            assertThat(r.def().columnIndex("t")).isEqualTo(2);
            final List<String> expected = List.of(DAY1 + "|1|\"a\"", DAY2 + "|2|\"b\"", DAY3 + "|3|\"c\"");
            assertThat(rows(r)).isEqualTo(emptied ? expected.subList(2, 3) : expected);
        }
    }

    /// A view follows a table whose every row is given anew, the oldest of them expiring in the same commit, one
    /// without a designated timestamp, any row of which may change any of the view's, and one without partitions whose
    /// rows are updated.
    @Test
    void aViewFollowsRowsGivenAnew() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE b (ts TIMESTAMP, k LONG) TIMESTAMP(ts) PARTITION BY DAY TTL 1 DAY");
            cdb.run("CREATE TABLE names (k LONG, w LONG)");
            cdb.run("INSERT INTO names VALUES (1, 10)");
            cdb.run("CREATE TABLE whole (ts TIMESTAMP, k LONG) TIMESTAMP(ts) PARTITION BY NONE");
            cdb.run("CREATE MATERIALIZED VIEW sums REFRESH ON READ PARTITION BY DAY AS"
                    + " SELECT ts, sum(k) AS n FROM whole SAMPLE BY 1d");
            cdb.run("INSERT INTO whole VALUES ('2026-11-01T01:00:00Z', 1), ('2026-11-02T01:00:00Z', 2)");
            assertThat(number(cdb, "SELECT sum(n) FROM sums")).isEqualTo(3L);
            cdb.run("UPDATE whole SET k = k + 10");
            assertThat(number(cdb, "SELECT sum(n) FROM sums")).isEqualTo(23L);
            replaceWhole(ViewPowerCutTest.store(cdb));
            assertThat(number(cdb, "SELECT sum(n) FROM sums")).isEqualTo(300L);
            cdb.run("CREATE MATERIALIZED VIEW days REFRESH ON READ PARTITION BY DAY AS"
                    + " SELECT ts, count() AS n FROM b SAMPLE BY 1d");
            cdb.run("CREATE MATERIALIZED VIEW named REFRESH ON READ FULL REFRESH PARTITION BY DAY AS"
                    + " SELECT b.ts, w FROM b JOIN names ON b.k = names.k");
            cdb.run("INSERT INTO b VALUES ('2026-11-01T01:00:00Z', 1)");
            assertThat(number(cdb, "SELECT count(*) FROM days")).isEqualTo(1L);
            assertThat(number(cdb, "SELECT sum(w) FROM named")).isEqualTo(10L);
            try (final TableWriter w = ViewPowerCutTest.store(cdb).writer("b", WAIT_MILLIS)) {
                w.truncate();
                for (final long ts : new long[] {DAY1, DAY1 + 9L * Retention.DAY_MICROS}) {
                    w.newRow(ts);
                    w.putLong(1, 2L);
                    w.endRow();
                }
                w.commit();
            }
            assertThat(number(cdb, "SELECT count(*) FROM days")).isEqualTo(1L);
            assertThat(number(cdb, "SELECT count(*) FROM named")).isZero();
            cdb.run("INSERT INTO names VALUES (2, 20)");
            assertThat(number(cdb, "SELECT sum(w) FROM named")).isEqualTo(20L);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(number(cdb, "SELECT count(*) FROM days")).isEqualTo(1L);
            assertThat(number(cdb, "SELECT sum(w) FROM named")).isEqualTo(20L);
        }
    }

    /// Commits of few rows, many at the newest timestamp or one committed before, go to parts of few rows: the table
    /// holds what each commit gave, the later of two rows with one key, before and after a reopen. Replay with
    /// `-Dcdb.tail.seed=<seed>`.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rowsAtOneTimeMoveWithTheirPart(final boolean keyed) {
        final long seed = Long.getLong("cdb.tail.seed", System.nanoTime());
        System.out.println("rowsAtOneTimeMoveWithTheirPart keyed=" + keyed + " seed=" + seed);
        final Random random = new Random(seed);
        final TableDef def = new TableDef("m", M.columns(), 0, PartitionBy.DAY, keyed ? List.of("ts") : List.of(), 0L);
        // by timestamp, its rows in the order given
        final TreeMap<Long, List<String>> expected = new TreeMap<>();
        try (final Store store = Store.open(root)) {
            store.directRows = 0;
            store.partLimits = new LateTail.Limits(8, 2);
            store.create(def, false);
            long newest = DAY1;
            for (int commit = 0; commit < 120; commit++) {
                try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                    final boolean same = random.nextInt(3) == 0;
                    for (int i = 1 + random.nextInt(9); i > 0; i--) {
                        newest += same ? 0L : random.nextInt(3);
                        final long ts = Math.max(DAY1, newest - (same ? 0L : random.nextInt(5)));
                        final long v = random.nextInt(1_000);
                        row(w, ts, v, "a");
                        final List<String> at = expected.computeIfAbsent(ts, _ -> new ArrayList<>());
                        if (keyed) {
                            at.clear();
                        }
                        at.add(ts + "|" + v + "|\"a\"");
                    }
                    w.commit();
                }
                assertThat(read(store)).as("seed=" + seed + " commit=" + commit)
                        .isEqualTo(expected.values().stream().flatMap(List::stream).toList());
            }
        }
        assertReopened(expected.values().stream().flatMap(List::stream).toList());
    }

    /// A text column's offsets are gone from the folder a commit would append to: the commit is refused and appends
    /// nothing, and holds once the file is put back, with every row before it.
    @Test
    void aFolderShortOfAFileTakesNoRows() throws IOException {
        final TableDef def = new TableDef("m", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("note", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0L);
        try (final Store store = Store.open(root)) {
            store.directRows = 0;
            store.create(def, false);
            write(store, w -> note(w, DAY1));
            final Path table = root.resolve("m");
            final Path offsets = table.resolve(Folders.in(table).getFirst()).resolve("note.i");
            final Path away = Files.move(offsets, root.resolve("away"));
            refused(() -> write(store, w -> note(w, DAY1 + 1L)), "cannot commit");
            Files.move(away, offsets);
            write(store, w -> note(w, DAY1 + 2L));
        }
        assertReopened(List.of(DAY1 + "|\"n" + DAY1 + '"', DAY1 + 2L + "|\"n" + (DAY1 + 2L) + '"'));
    }

    // what the store's thread does with the partition at index, here on the test's; whether the table took it
    private boolean adopt(final Store store, final int index) throws IOException {
        return adopt(store, index, _ -> { });
    }

    // as adopt, the writer given to `meanwhile` once the partition is compressed
    private boolean adopt(final Store store, final int index, final Consumer<TableWriter> meanwhile)
            throws IOException {
        final Path prepared = Files.createDirectory(root.resolve("prepared"));
        final TableState state = state(store);
        final TableState.Snapshot held = state.acquire();
        try (final DefaultWriter w = (DefaultWriter) store.writer("m", WAIT_MILLIS)) {
            final Version v = held.partitions().get(index);
            ColumnPacker.compress(prepared, held.def(), v);
            meanwhile.accept(w);
            return w.adoptCompressed(v, prepared);
        } finally {
            state.release(held);
            StoreFiles.deleteFolder(prepared);
        }
    }

    private void assertReopened(final List<String> expected) {
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).as("reopened").isEqualTo(expected);
        }
    }

    private static void byTheView(final Runnable write) {
        ScopedValue.where(Store.VIEW_WRITE, "mv").run(write);
    }

    // every force of a file whose name ends so fails
    private static void failForces(final String end) {
        StoreFiles.recorder = new SilentRecorder() {
            @Override
            public void forcing(final Path file) throws IOException {
                if (file.getFileName().toString().endsWith(end)) {
                    throw new IOException("injected force");
                }
            }
        };
    }

    // one row a day, in its partition when this returns, as is each commit after
    private Store filled() {
        final Store store = Store.open(root);
        store.directRows = 0;
        store.create(M, false);
        write(store, w -> {
            row(w, DAY1, 1L, "a");
            row(w, DAY2, 2L, "b");
        });
        return store;
    }

    private static ColumnDef generated(final String name, final String source) {
        return new ColumnDef(name, CdbType.JSON).withGenerated(new Generated(source, JsonPath.parse("$.v"), true));
    }

    private static void note(final TableWriter w, final long ts) {
        w.newRow(ts);
        w.putText(1, "n" + ts);
        w.endRow();
    }

    private static long number(final Cdb cdb, final String sql) {
        return cdb.run(sql).getLong(0, 0);
    }

    private static List<String> read(final Store store) {
        return read(store, "m");
    }

    private static List<String> read(final Store store, final String table) {
        try (final TableReader r = store.reader(table)) {
            return rows(r);
        }
    }

    // gives the rows of the table without partitions 100 and 200
    private static void replaceWhole(final Store store) {
        final long hour = TimeUnit.HOURS.toMicros(1L);
        try (final TableWriter w = store.writer("whole", WAIT_MILLIS)) {
            w.newRow(DAY1 + hour);
            w.putLong(1, 100L);
            w.endRow();
            w.newRow(DAY2 + hour);
            w.putLong(1, 200L);
            w.endRow();
            w.replaceColumns(TableStates.state(store, "whole").current().partitions().getFirst().lowerBound(),
                    new int[] {1});
            w.commit();
        }
    }

    private static void row(final TableWriter w, final long ts, final long v, final String s) {
        w.newRow(ts);
        w.putLong(1, v);
        w.putText(2, s);
        w.endRow();
    }

    private static TableState state(final Store store) {
        return TableStates.state(store, "m");
    }

    private static void write(final Store store, final Consumer<TableWriter> change) {
        write(store, "m", change);
    }

    private static void write(final Store store, final String table, final Consumer<TableWriter> change) {
        try (final TableWriter w = store.writer(table, WAIT_MILLIS)) {
            change.accept(w);
            w.commit();
        }
    }

    private static void writeView(final Store store, final Consumer<TableWriter> change) {
        write(store, "mv", change);
    }
}
