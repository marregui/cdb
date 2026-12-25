package dev.marregui.cdb.internal.store;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;

/// UUID columns on disk: the metadata format they need, the bytes of tables without one, and their values through the
/// log and a reopen.
class UuidStoreTest {

    /// A table's metadata is in the UUID format only while it has a UUID column; before and after, and in the tables
    /// beside it, every byte is what older releases write.
    @Test
    void onlyAUuidColumnRaisesTheFormat(@TempDir final Path root) throws Exception {
        final String plain = """
                format=2
                name=plain
                partitionBy=DAY
                timestamp=0
                ttl=0
                dedup=
                col=ts:TIMESTAMP
                col=v:LONG
                """;
        final String nanos = """
                format=4
                name=nanos
                partitionBy=DAY
                timestamp=0
                ttl=0
                dedup=
                col=ts:TIMESTAMP_NS
                """;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE plain (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE nanos (ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE beside (ts TIMESTAMP, u UUID) TIMESTAMP(ts) PARTITION BY DAY");
            assertMeta(root, "plain", plain);
            assertMeta(root, "nanos", nanos);
            assertThat(Files.readString(meta(root, "beside"))).startsWith("format=5\n").contains("col=u:UUID\n");
            cdb.run("INSERT INTO plain VALUES (0, 7)");
            cdb.run("ALTER TABLE plain ADD COLUMN u UUID");
            cdb.run("INSERT INTO plain VALUES (1, 8, '" + UuidSamples.MAX + "')");
            assertThat(Files.readString(meta(root, "plain"))).startsWith("format=5\n");
        }
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult rows = cdb.run("SELECT u FROM plain ORDER BY ts");
            assertThat(rows.isNull(0, 0)).isTrue();
            assertThat(rows.getUuid(1, 0)).isEqualTo(UuidSamples.MAX);
            cdb.run("ALTER TABLE plain DROP COLUMN u");
            assertMeta(root, "plain", plain);
            assertMeta(root, "nanos", nanos);
        }
    }

    /// UUIDs applied from the log one commit at a time or in one batch are the values written, on the same handle and
    /// after a reopen; NULL's pattern reads as NULL.
    @Test
    void theLogKeepsEveryValue(@TempDir final Path root) {
        final TableDef def = new TableDef("a", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("u", CdbType.UUID)), 0, PartitionBy.DAY, List.of(), 0L);
        final List<UUID> written = new ArrayList<>(UuidSamples.SORTED);
        written.add(UuidSamples.NULL);
        final List<UUID> expected = new ArrayList<>(UuidSamples.SORTED);
        expected.add(null);
        for (final boolean batch : List.of(false, true)) {
            final Path path = root.resolve(batch ? "batch" : "one");
            try (final Store store = Store.open(path)) {
                store.create(def, false);
                store.applyOnCommit = !batch;
                store.applierPaused = batch;
                for (int i = 0; i < written.size(); i++) {
                    // This test owns the only writer. The timeout bounds fixture failures.
                    try (final TableWriter writer = store.writer(def.name(), 1_000)) {
                        writer.newRow(i);
                        UuidSamples.put(writer, 1, written.get(i));
                        writer.endRow();
                        writer.commit();
                    }
                }
                store.applierPaused = false;
            }
            try (final Cdb cdb = Cdb.open(path)) {
                final CdbResult rows = cdb.run("SELECT u FROM a ORDER BY ts");
                final List<UUID> read = new ArrayList<>();
                for (int row = 0; row < rows.rowCount(); row++) {
                    read.add(rows.getUuid(row, 0));
                }
                assertThat(read).as("batch=%s", batch).isEqualTo(expected);
            }
        }
    }

    private static void assertMeta(final Path root, final String table, final String expected) throws Exception {
        assertThat(Files.readAllBytes(meta(root, table))).containsExactly(expected.getBytes(StandardCharsets.UTF_8));
    }

    private static Path meta(final Path root, final String table) {
        return root.resolve(table).resolve(TableFiles.META);
    }
}
