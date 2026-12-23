package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// JSON schema DDL shares the table's WAL and checkpoint boundaries.
class JsonSchemaStoreTest {

    private static final TableDef TABLE = new TableDef("events", List.of(new ColumnDef("doc", CdbType.JSON)),
            -1, PartitionBy.NONE, List.of(), 0L);
    private static final JsonSchema SCHEMA = JsonSchema.compile("{\"type\":\"integer\"}");
    // The test thread owns every writer and reader, so one second is only a guard against a leaked writer lease.
    private static final long WAIT_MILLIS = 1_000L;

    /// A WAL commit acknowledged before DDL must be checked, even if its rows were invisible at the start of DDL.
    @Test
    void checksQueuedRows(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.applierPaused = true;
            store.create(TABLE, false);
            try (final TableWriter writer = store.writer(TABLE.name(), WAIT_MILLIS)) {
                append(writer, "{}");
                writer.commit();
            }
            final TableState state = store.states().iterator().next();
            assertThat(state.queuedRows()).isEqualTo(1L);
            try (final TableWriter writer = store.writer(TABLE.name(), WAIT_MILLIS)) {
                writer.setJsonSchema("doc", SCHEMA, false);
                assertThatThrownBy(writer::commit).isInstanceOf(CdbException.class);
                writer.rollback();
                append(writer, "[]");
                writer.commit();
            }
            assertThat(store.def(TABLE.name())).isEqualTo(TABLE);
        }
    }

    /// Direct execution of a stale plan cannot reinstate a dropped schema or validate a replacement.
    @ParameterizedTest
    @ValueSource(strings = {"drop schema", "set schema ({\"type\":\"object\"}) for new writes", "validate schema"})
    void staleValidatePlanDoesNotChangeTheCurrentSchema(final String change, @TempDir final Path root) {
        final String alter = "alter table events alter column doc ";
        try (final Store store = Store.open(root)) {
            store.create(TABLE, false);
            try (final TableWriter writer = store.writer(TABLE.name(), WAIT_MILLIS)) {
                writer.setJsonSchema("doc", SCHEMA, true);
                writer.commit();
            }
            final Plan.Change stale = (Plan.Change) Planner.plan(
                    Parser.parse(alter + "validate schema"), store::def, 0L);
            final Plan.Change intervening = (Plan.Change) Planner.plan(Parser.parse(alter + change), store::def, 0L);
            Executor.execute(intervening, store, 0L);
            final TableDef expected = store.def(TABLE.name());
            assertThatThrownBy(() -> Executor.execute(stale, store, 0L)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("planned against another column definition");
            assertThat(store.def(TABLE.name())).isEqualTo(expected);
        }
    }

    /// Checked schema changes validate the rows that survive the same transaction's truncate or partition drop.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void checksOnlySurvivingRows(final boolean truncate, @TempDir final Path root) {
        final TableDef table = new TableDef("events", List.of(new ColumnDef("doc", CdbType.JSON),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L);
        try (final Store store = Store.open(root)) {
            store.create(table, false);
            try (final TableWriter writer = store.writer(table.name(), WAIT_MILLIS)) {
                append(writer, "{}");
                writer.newRow(Retention.DAY_MICROS);
                writer.putText(0, "1");
                writer.endRow();
                writer.commit();
                writer.setJsonSchema("doc", SCHEMA, false);
                if (truncate) {
                    writer.truncate();
                } else {
                    writer.dropPartitions(0L, Retention.DAY_MICROS);
                }
                writer.commit();
                assertThatThrownBy(() -> append(writer, "{}")).isInstanceOf(CdbException.class);
            }
        }
        try (final Store reopened = Store.open(root);
             final TableReader reader = reopened.reader(table.name())) {
            assertThat(reader.rowCount()).isEqualTo(truncate ? 0L : 1L);
            assertThat(reopened.def(table.name()).columns().getFirst().schema()).isEqualTo(SCHEMA);
        }
    }

    /// A snapshot of the disk after the new _meta was forced and before _txn was moved reopens under the old schema.
    @Test
    void powerCutBeforeCheckpointRenameKeepsOldDefinition(@TempDir final Path scratch) throws IOException {
        final Path root = Files.createDirectory(scratch.resolve("live"));
        final Path cut = scratch.resolve("cut");
        final DiskModel disk = new DiskModel(root);
        StoreFiles.recorder = disk;
        try (final Store store = Store.open(root)) {
            store.directRows = 0;
            store.create(TABLE, false);
            try (final TableWriter writer = store.writer(TABLE.name(), WAIT_MILLIS)) {
                append(writer, "1");
                writer.commit();
                store.beforeTxnReplace = () -> {
                    try {
                        DiskModel.write(cut, disk.strictImage());
                    } catch (final IOException e) {
                        throw new AssertionError(e);
                    }
                };
                writer.setJsonSchema("doc", SCHEMA, false);
                writer.commit();
                store.beforeTxnReplace = () -> {
                };
                assertThat(store.def(TABLE.name()).columns().getFirst().schema()).isEqualTo(SCHEMA);
            }
        } finally {
            StoreFiles.recorder = null;
        }
        try (final Store reopened = Store.open(cut);
             final TableWriter writer = reopened.writer(TABLE.name(), WAIT_MILLIS)) {
            assertThat(writer.def()).isEqualTo(TABLE);
            append(writer, "[]");
            writer.commit();
        }
    }

    private static void append(final TableWriter writer, final String document) {
        writer.newRow(0L);
        writer.putText(0, document);
        writer.endRow();
    }
}
