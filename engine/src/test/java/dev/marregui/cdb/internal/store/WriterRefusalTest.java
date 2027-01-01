package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.store.Refusals.refused;
import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// What a [TableWriter] refuses, and that a refusal takes nothing with it: the message a user is shown says which rule
/// was broken, the same writer then commits, and the table holds what was put outside the refused call.
class WriterRefusalTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    private static final int TS = 0;
    private static final int N = 1;
    private static final int ID = 2;
    private static final int DOC = 3;
    private static final int G = 4;
    private static final TableDef M = new TableDef("m", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("n", CdbType.LONG),
            new ColumnDef("id", CdbType.UUID),
            new ColumnDef("doc", CdbType.JSON),
            new ColumnDef("g", CdbType.JSON).withGenerated(new Generated("doc", JsonPath.parse("$.v"), true))),
            TS, PartitionBy.DAY, List.of(), 0L);
    private static final TableDef PLAIN = new TableDef("plain", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("n", CdbType.LONG)), TS, PartitionBy.DAY, List.of(), 0L);
    private static final TableDef WHOLE = new TableDef("whole", PLAIN.columns(), TS, PartitionBy.NONE, List.of(), 0L);
    private static final TableDef VIEW = new TableDef("v", PLAIN.columns(), TS, PartitionBy.DAY, List.of(), 0L)
            .withView(new ViewDef("SELECT ts, sum(n) n FROM plain SAMPLE BY 1d",
                    new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0L),
                    List.of(new ViewInput("plain", ViewMapping.EXACT, 1L, "d", 0L, 0L))));
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    /// A value, a row or an end of row out of its turn, of another type or for a column that is not there is refused,
    /// and a UUID text that is none drops its row; the rows around them are committed.
    @Test
    void aRowOutOfTurnIsRefused(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            final TableWriter closed;
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                closed = w;
                refused(() -> w.putLong(N, 1L), "refuse value outside a row");
                refused(w::endRow, "refuse end of row not started");
                refused(() -> w.newRow(Long.MIN_VALUE), "refuse row without designated timestamp");
                w.newRow(DAY1);
                refused(() -> w.newRow(DAY1), "refuse new row before the current one ended");
                refused(() -> w.putLong(-1, 1L), "refuse unknown column index");
                refused(() -> w.putLong(M.columns().size(), 1L), "refuse unknown column index");
                refused(() -> w.putLong(ID, 1L), "refuse value of another type");
                refused(() -> w.putText(G, "1"), "refuse value for generated column");
                refused(() -> w.putLong(TS, Long.MIN_VALUE), "refuse row without designated timestamp");
                refused(w::commit, "refuse commit inside a row");
                refused(() -> w.dropPartitions(DAY1, DAY2), "refuse partition drop inside a row");
                refused(() -> w.replaceColumns(DAY1, new int[] {N}), "refuse column replacement inside a row");
                refused(() -> w.renameColumn("n", "k"), "refuse column change with rows pending");
                w.putLong(TS, DAY1 + 1L);
                w.putLong(N, 7L);
                w.putText(ID, UuidSamples.MAX.toString());
                w.endRow();
                w.newRow(DAY1 + 2L);
                refused(() -> w.putText(ID, "no-uuid"), "refuse malformed UUID");
                refused(w::endRow, "refuse end of row not started");
                w.newRow(DAY1 + 3L);
                w.putText(ID, null);
                w.endRow();
                w.commit();
            }
            refused(() -> closed.newRow(DAY1), "refuse use of closed writer");
            closed.close();
            assertThat(read(store, "m")).containsExactly(
                    DAY1 + 1L + "|7|" + UuidSamples.MAX + "|null|null", DAY1 + 3L + "|null|null|null|null");
        }
    }

    /// A page with no rows is taken and adds none; one with fewer columns than it is said to have, a column before the
    /// first or without the designated timestamp is not taken.
    @Test
    void aPageThatDoesNotFitIsNotTaken(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(PLAIN, false);
            try (final TableWriter w = store.writer("plain", WAIT_MILLIS)) {
                final Vector ts = Vector.of(CdbType.TIMESTAMP, 1);
                final Vector n = Vector.of(CdbType.LONG, 1);
                ts.setLong(0, DAY1);
                n.setLong(0, 5L);
                assertThat(w.putPage(new Page(new Vector[] {ts, n}, 0), new int[] {TS, N})).as("no rows").isTrue();
                assertThat(w.putPage(new Page(new Vector[] {ts}, 1), new int[] {TS, N})).as("a column short")
                        .isFalse();
                assertThat(w.putPage(new Page(new Vector[] {ts, n}, 1), new int[] {TS, -1})).as("column -1")
                        .isFalse();
                assertThat(w.putPage(new Page(new Vector[] {n}, 1), new int[] {N})).as("no timestamp").isFalse();
                w.commit();
                assertThat(read(store, "plain")).isEmpty();
                assertThat(w.putPage(new Page(new Vector[] {ts, n}, 1), new int[] {TS, N})).isTrue();
                w.commit();
            }
            assertThat(read(store, "plain")).containsExactly(DAY1 + "|5");
        }
    }

    /// Only a JSON column that holds its own values takes a schema, and the schema it has already changes nothing:
    /// the writer then takes another change in the same transaction.
    @Test
    void aSchemaChangeNeedsAJsonColumnOfItsOwn(@TempDir final Path root) {
        final JsonSchema schema = JsonSchema.compile("{\"type\":\"object\"}");
        try (final Store store = Store.open(root)) {
            store.create(M, false);
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                refused(() -> w.setJsonSchema("n", schema, false), "cannot change schema of a column other than JSON");
                refused(() -> w.setJsonSchema("g", schema, false), "cannot change schema of a generated column");
                refused(() -> w.setJsonSchema("gone", schema, false), "cannot find column");
                w.setJsonSchema("doc", null, false);
                assertThat(w.def()).isSameAs(M);
                w.setJsonSchema("doc", schema, false);
                refused(() -> w.setJsonSchema("doc", null, false), "refuse second definition change");
                w.commit();
                assertThat(w.def().columns().get(DOC).schema()).isNotNull();
                w.newRow(DAY1);
                refused(() -> w.putText(DOC, "1"), "");
            }
        }
        try (final Store store = Store.open(root); final TableReader r = store.reader("m")) {
            assertThat(r.def().columns().get(DOC).schema()).isNotNull();
        }
    }

    /// A column replacement names a partition of the table once, brings that partition's rows, and leaves the
    /// designated timestamp, the dedup keys and the columns the table lacks alone; a rename that keeps the rows takes
    /// no new ones. After all the refusals the same writer replaces the column.
    @Test
    void aReplacementThatDoesNotFitIsRefused(@TempDir final Path root) {
        final TableDef def = new TableDef("m", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("k", CdbType.LONG),
                new ColumnDef("v", CdbType.LONG)), TS, PartitionBy.DAY, List.of("ts", "k"), 0L);
        final int[] v = {2};
        try (final Store store = Store.open(root)) {
            store.directRows = 0;
            store.create(def, false);
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                row(w, DAY1 + 1L, 1L, 10L);
                row(w, DAY1 + 2L, 2L, 20L);
                w.commit();
                refused(() -> w.replaceColumns(DAY2, v), "cannot replace columns of a partition the table lacks");
                refused(() -> w.replaceColumns(DAY1, v), "refuse column replacement whose rows are not");
                row(w, DAY1 + 1L, 1L, 11L);
                refused(() -> w.replaceColumns(DAY1, v), "refuse column replacement whose rows are not");
                row(w, DAY1 + 3L, 2L, 21L);
                refused(() -> w.replaceColumns(DAY1, v), "refuse column replacement whose rows are not");
                w.rollback();
                row(w, DAY1, 1L, 11L);
                row(w, DAY1 + 2L, 2L, 21L);
                refused(() -> w.replaceColumns(DAY1, v), "refuse column replacement whose rows are not");
                w.rollback();
                w.dropPartition(DAY2);
                refused(() -> w.replaceColumns(DAY1, v), "refuse column replacement with another change pending");
                w.rollback();
                w.truncate();
                refused(() -> w.replaceColumns(DAY1, v), "refuse column replacement with another change pending");
                w.rollback();
                w.renameColumn("v", "x");
                refused(() -> w.replaceColumns(DAY1, v), "refuse column replacement with another change pending");
                row(w, DAY1 + 4L, 4L, 40L);
                refused(w::commit, "refuse rows with a column drop or rename that keeps the rows");
                w.rollback();
                row(w, DAY1 + 1L, 1L, 11L);
                row(w, DAY1 + 2L, 2L, 21L);
                for (final int column : new int[] {TS, 1, -1, 3}) {
                    refused(() -> w.replaceColumns(DAY1, new int[] {column}),
                            "refuse column replacement of the designated timestamp, a dedup key or an unknown");
                }
                w.replaceColumns(DAY1, v);
                refused(() -> w.replaceColumns(DAY1, v), "cannot replace columns of a partition the table lacks or");
                refused(() -> w.renameColumn("v", "x"), "refuse column change with rows pending");
                row(w, DAY1 + 4L, 4L, 40L);
                refused(w::commit, "refuse rows appended after a column replacement");
                w.rollback();
                assertThat(read(store, "m")).containsExactly(DAY1 + 1L + "|1|10", DAY1 + 2L + "|2|20");
                row(w, DAY1 + 1L, 1L, 11L);
                row(w, DAY1 + 2L, 2L, 21L);
                w.replaceColumns(DAY1, v);
                w.commit();
            }
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store, "m")).containsExactly(DAY1 + 1L + "|1|11", DAY1 + 2L + "|2|21");
        }
    }

    /// Partitions are detached and attached by a request that names what and which, in a table that has partitions,
    /// with nothing pending.
    @Test
    void aMembershipRequestThatDoesNotFitIsRefused(@TempDir final Path root) {
        final long[] day = {DAY1};
        try (final Store store = Store.open(root)) {
            store.create(PLAIN, false);
            store.create(WHOLE, false);
            try (final TableWriter w = store.writer("whole", WAIT_MILLIS)) {
                row(w, DAY1, 1L);
                w.commit();
                refused(() -> w.changePartitionMembership(PartitionAction.DETACH, day),
                        "refuse partition membership change on an unpartitioned table");
                refused(() -> w.dropPartitions(DAY1, DAY2), "refuse partition drop of a table not partitioned");
            }
            try (final TableWriter w = store.writer("plain", WAIT_MILLIS)) {
                row(w, DAY1, 1L);
                refused(() -> w.changePartitionMembership(PartitionAction.DETACH, day), "finish or roll back pending");
                w.commit();
                refused(() -> w.changePartitionMembership(null, day), "refuse invalid partition membership request");
                refused(() -> w.changePartitionMembership(PartitionAction.DROP, day),
                        "refuse invalid partition membership request");
                refused(() -> w.changePartitionMembership(PartitionAction.DETACH, null),
                        "refuse invalid partition membership request");
                assertThat(w.changePartitionMembership(PartitionAction.DETACH, new long[] {DAY2})).isZero();
                assertThat(w.changePartitionMembership(PartitionAction.DETACH, day)).isEqualTo(1L);
                refused(() -> row(w, DAY1, 2L), "refuse row in detached partition");
                assertThat(w.changePartitionMembership(PartitionAction.ATTACH, day)).isEqualTo(1L);
            }
            assertThat(read(store, "plain")).containsExactly(DAY1 + "|1");
            assertThat(read(store, "whole")).containsExactly(DAY1 + "|1");
        }
    }

    /// A Parquet partition is imported only when its record describes the file and a partition of the table; each
    /// refused import leaves no folder behind, and the file with its own record is then taken.
    @Test
    void anImportThatDoesNotFitIsRefused(@TempDir final Path scratch) throws IOException {
        final Path source = Files.createDirectory(scratch.resolve("source"));
        final Path target = Files.createDirectory(scratch.resolve("target"));
        try (final Store from = Store.open(source); final Store to = Store.open(target)) {
            from.create(PLAIN, false);
            to.create(PLAIN, false);
            to.create(WHOLE, false);
            to.create(VIEW, false);
            try (final TableWriter w = from.writer("plain", WAIT_MILLIS)) {
                row(w, DAY1 + 1L, 1L);
                row(w, DAY1 + 2L, 2L);
                w.commit();
                w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1});
            }
            try (final TableReader backup = from.backupReader("plain")) {
                final ParquetPartition good = backup.parquetPartitions().getFirst();
                final long min = good.minTimestamp();
                final long max = good.maxTimestamp();
                final List<ParquetPartition> unfit = List.of(
                        record(good, DAY1, 0L, min, max, 2), record(good, DAY1, 2L, min, max, 0),
                        record(good, DAY1, 2L, min, max, 3), record(good, DAY1, 2L, max, min, 2),
                        record(good, DAY2, 2L, min, max, 2), record(good, DAY1, 2L, min, DAY2, 2));
                try (final TableWriter w = to.writer("whole", WAIT_MILLIS)) {
                    refused(() -> imported(w, good), "refuse Parquet partition import into an unpartitioned table");
                }
                try (final TableWriter w = to.writer("v", WAIT_MILLIS)) {
                    refused(() -> imported(w, good), "refuse to import rows of a materialized view");
                }
                try (final TableWriter w = to.writer("plain", WAIT_MILLIS)) {
                    refused(() -> imported(w, null), "refuse invalid Parquet partition import");
                    row(w, DAY2, 3L);
                    refused(() -> imported(w, good), "finish or roll back pending changes");
                    w.commit();
                    for (final ParquetPartition bad : unfit) {
                        refused(() -> imported(w, bad), "refuse Parquet partition that does not fit the table");
                    }
                    refused(() -> imported(w, record(good, DAY1, 3L, min, max, 2)), "");
                    refused(() -> imported(w, new ParquetPartition(DAY1, scratch.resolve("gone"), 2L, min, max, 2)),
                            "cannot import Parquet partition");
                    assertThat(to.partitionListing("plain").partitions()).hasSize(1);
                    assertThat(imported(w, good)).isEqualTo(2L);
                    w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1});
                }
            }
            assertThat(read(to, "plain")).containsExactly(DAY1 + 1L + "|1", DAY1 + 2L + "|2", DAY2 + "|3");
        }
    }

    /// A view's rows and columns come from its query: a row, a column change or a column more is refused, a partition
    /// drop is not.
    @Test
    void aViewsRowsAndColumnsAreItsQuerys(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(PLAIN, false);
            store.create(VIEW, false);
            try (final TableWriter w = store.writer("v", WAIT_MILLIS)) {
                row(w, DAY1, 1L);
                refused(w::commit, "refuse to write rows of a materialized view");
                w.rollback();
                w.addColumn(new ColumnDef("more", CdbType.LONG));
                refused(w::commit, "refuse to change columns of a materialized view");
                w.rollback();
                w.truncate();
                refused(w::commit, "refuse to write rows of a materialized view");
                w.rollback();
                w.dropPartition(DAY1);
                w.commit();
            }
            try (final TableReader r = store.reader("v")) {
                assertThat(r.def().columns()).isEqualTo(VIEW.columns());
                assertThat(r.rowCount()).isZero();
            }
        }
    }

    /// An interrupted thread's commit, partition change and import run to the end, no channel closed under them, and
    /// leave the thread interrupted.
    @Test
    void anInterruptOutlastsTheWrite(@TempDir final Path scratch) throws IOException {
        final Path source = Files.createDirectory(scratch.resolve("source"));
        final Path target = Files.createDirectory(scratch.resolve("target"));
        try (final Store from = Store.open(source); final Store to = Store.open(target)) {
            from.create(PLAIN, false);
            to.create(PLAIN, false);
            from.directRows = 0;
            try (final TableWriter w = from.writer("plain", WAIT_MILLIS)) {
                row(w, DAY1, 1L);
                interrupted(w::commit);
                interrupted(() -> w.changePartitionMembership(PartitionAction.DETACH_PARQUET, new long[] {DAY1}));
            }
            try (final TableReader backup = from.backupReader("plain");
                    final TableWriter w = to.writer("plain", WAIT_MILLIS)) {
                interrupted(() -> imported(w, backup.parquetPartitions().getFirst()));
                w.changePartitionMembership(PartitionAction.ATTACH, new long[] {DAY1});
            }
            assertThat(read(from, "plain")).isEmpty();
            assertThat(read(to, "plain")).containsExactly(DAY1 + "|1");
        }
    }

    private static long imported(final TableWriter w, final ParquetPartition source) {
        return w.importDetachedParquet(source, ParquetPartition.Origin.CDB);
    }

    // runs write with the thread's interrupt set, which must be set still when it returns
    private static void interrupted(final Runnable write) {
        Thread.currentThread().interrupt();
        try {
            write.run();
        } finally {
            assertThat(Thread.interrupted()).as("interrupt kept").isTrue();
        }
    }

    private static List<String> read(final Store store, final String table) {
        try (final TableReader r = store.reader(table)) {
            return rows(r);
        }
    }

    // the file of good under another record
    private static ParquetPartition record(final ParquetPartition good, final long lowerBound, final long rows,
            final long min, final long max, final int columns) {
        return new ParquetPartition(lowerBound, good.file(), rows, min, max, columns);
    }

    private static void row(final TableWriter w, final long ts, final long... values) {
        w.newRow(ts);
        for (int i = 0; i < values.length; i++) {
            w.putLong(i + 1, values[i]);
        }
        w.endRow();
    }
}
