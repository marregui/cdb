package dev.marregui.cdb.internal.store;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;
import dev.marregui.cdb.internal.store.wal.Wal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Generated columns on disk: the metadata format they need, the log that holds their values, and what a writer
/// refuses.
class GeneratedStoreTest {

    /// A table's metadata is in the format of generated columns only while it has one; before and after, every byte is
    /// what a table without one has.
    @Test
    void onlyAGeneratedColumnRaisesTheFormat(@TempDir final Path root) throws Exception {
        final String plain = """
                format=2
                name=t
                partitionBy=DAY
                timestamp=0
                ttl=0
                dedup=
                col=ts:TIMESTAMP
                col=doc:JSON
                """;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, doc JSON) TIMESTAMP(ts) PARTITION BY DAY");
            assertThat(meta(root)).isEqualTo(plain);
            cdb.run("ALTER TABLE t ADD COLUMN v LONG GENERATED ALWAYS AS (doc ->> 'v') STORED");
            assertThat(meta(root)).isEqualTo(plain.replace("format=2", "format=7") + "col=v:LONG:generated=text,doc,"
                    + base64("$.v") + '\n');
            cdb.run("ALTER TABLE t DROP COLUMN v");
            assertThat(meta(root)).isEqualTo(plain);
        }
    }

    /// A replay takes a generated column's values from the log: a store whose metadata names another path since the
    /// rows were logged reads the logged values, and computes only the rows written after by the new path.
    @Test
    void replayTakesTheLoggedValues(@TempDir final Path root) throws Exception {
        final Path crashed = crashedWithTwoRows(root);
        readAnotherPath(crashed);
        try (final Cdb cdb = Cdb.open(crashed)) {
            cdb.run("INSERT INTO t (ts, doc) VALUES (3, '{\"v\":3,\"w\":30}')");
            final CdbResult rows = cdb.run("SELECT v FROM t ORDER BY ts");
            assertThat(rows.rowCount()).isEqualTo(3);
            assertThat(rows.getLong(0, 0)).isEqualTo(1L);
            assertThat(rows.getLong(1, 0)).isEqualTo(2L);
            assertThat(rows.getLong(2, 0)).isEqualTo(30L);
        }
    }

    /// A BOOLEAN column reads its text as a cast does; one of the older kind, which is never NULL, still reads every
    /// text but `true` as false, and a missing value too.
    @Test
    void aBooleanReadsItsTextByItsKind(@TempDir final Path root) {
        final ColumnDef bool = new ColumnDef("b", CdbType.BOOLEAN)
                .withGenerated(new Generated("doc", JsonPath.parse("$.v"), true));
        final ColumnDef old = new ColumnDef("o", CdbType.BOOLEAN)
                .withGenerated(new Generated("doc", JsonPath.parse("$.v"), true)).asNullAsFalse();
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                    new ColumnDef("doc", CdbType.JSON), bool, old), 0, PartitionBy.DAY, List.of(), 0L), false);
            // This test owns the only writer. The timeout bounds fixture failures.
            try (final TableWriter writer = store.writer("t", 1_000)) {
                int ts = 0;
                for (final String value : List.of("\"TRUE\"", "\" yes \"", "\"off\"", "\"maybe\"", "null")) {
                    append(writer, ts++, "{\"v\":" + value + '}');
                }
                writer.commit();
            }
        }
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult rows = cdb.run("SELECT b::VARCHAR, o::VARCHAR FROM t ORDER BY ts");
            final String[] read = {"true", "true", "false", null, null};
            for (int i = 0; i < read.length; i++) {
                assertThat(rows.getText(i, 0)).as("row %s", i).isEqualTo(read[i]);
                assertThat(rows.getText(i, 1)).as("row %s of the older kind", i).isEqualTo(i == 0 ? "true" : "false");
            }
        }
    }

    /// A LONG column reads a text as it did before a cast took blanks and a plus sign: its older rows were so computed.
    @Test
    void aLongReadsNoTextWithABlankOrAPlus(@TempDir final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (doc JSON, n LONG GENERATED ALWAYS AS ((doc ->> 'n')::LONG) STORED)");
            cdb.run("INSERT INTO t (doc) VALUES ('{\"n\":\" 12 \"}'), ('{\"n\":\"+7\"}'), ('{\"n\":\"-7\"}'),"
                    + " ('{\"n\":8}')");
            final CdbResult rows = cdb.run("SELECT n, (doc ->> 'n')::LONG AS cast_now FROM t");
            final long[] read = {12L, 7L, -7L, 8L};
            for (int i = 0; i < read.length; i++) {
                assertThat(rows.isNull(i, 0)).as("row %s", i).isEqualTo(i < 2);
                assertThat(rows.getLong(i, 1)).as("row %s", i).isEqualTo(read[i]);
            }
        }
    }

    /// So does the replay of a record that truncates, which writes its rows one by one instead of as a block.
    @Test
    void replayOfATruncatingRecordTakesTheLoggedValues(@TempDir final Path root) throws Exception {
        final Path crashed = crashedWithTwoRows(root);
        final Wal wal = Wal.open(crashed.resolve("t"));
        try (final RowBlock rows = new RowBlock(table().columns(), 1)) {
            rows.setLong(0, 0, 4L);
            rows.setText(1, 0, "{\"v\":4,\"w\":40}");
            rows.setLong(2, 0, 4L);
            rows.size = 1;
            // a record goes after the last one the scan found
            wal.scan(0L, table()).forEach(entry -> entry.rows().close());
            wal.append(3L, true, null, rows);
        } finally {
            wal.close();
        }
        readAnotherPath(crashed);
        try (final Cdb cdb = Cdb.open(crashed)) {
            final CdbResult rows = cdb.run("SELECT v FROM t");
            assertThat(rows.rowCount()).isEqualTo(1);
            assertThat(rows.getLong(0, 0)).isEqualTo(4L);
        }
    }

    /// The writer refuses a value for a generated column, by name, and takes the row without it; it refuses a
    /// generated column that reads no JSON column, one added with rows pending, and the drop of its document.
    @Test
    void theWriterRefusesByName(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(table(), false);
            // This test owns the only writer. The timeout bounds fixture failures.
            try (final TableWriter writer = store.writer("t", 1_000)) {
                writer.newRow(1L);
                assertThatThrownBy(() -> writer.putLong(2, 5L)).isInstanceOf(CdbException.class)
                        .hasMessage("refuse value for generated column [table=t, column=v]");
                writer.putText(1, "{\"v\":7}");
                writer.endRow();
                assertThatThrownBy(() -> writer.addColumn(generated("late", "doc"))).isInstanceOf(CdbException.class)
                        .hasMessage("cannot add generated column with rows pending [table=t, column=late]");
                writer.commit();
                for (final String source : List.of("ts", "v", "gone")) {
                    assertThatThrownBy(() -> writer.addColumn(generated("other", source)))
                            .isInstanceOf(CdbException.class)
                            .hasMessage("refuse generated column that does not read a JSON column of its table "
                                    + "[table=t, column=other, source=" + source + ']');
                }
                assertThatThrownBy(() -> writer.dropColumn("doc")).isInstanceOf(CdbException.class)
                        .hasMessage("cannot drop a column a generated column reads [table=t, column=doc, "
                                + "generated=v]");
            }
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT v FROM t").getLong(0, 0)).isEqualTo(7L);
        }
    }

    /// Partitions whose generated column is replaced leave none of their documents in memory until the commit.
    @Test
    void aReplacementHoldsNoDocuments(@TempDir final Path root) {
        final int days = 4;
        final long dayMicros = 86_400_000_000L;
        final String document = "{\"v\":7,\"pad\":\"" + "x".repeat(1 << 20) + "\"}";
        try (final Store store = Store.open(root)) {
            store.create(table(), false);
            // This test owns the only writer. The timeout bounds fixture failures.
            try (final TableWriter writer = store.writer("t", 1_000)) {
                for (int day = 0; day < days; day++) {
                    append(writer, day * dayMicros, document);
                }
                writer.commit();
            }
            store.freshReader("t").close();
            final long before = RowBlock.liveBytes();
            try (final TableWriter writer = store.writer("t", 1_000)) {
                for (int day = 0; day < days; day++) {
                    append(writer, day * dayMicros, document);
                    writer.replaceColumns(day * dayMicros, new int[]{2});
                }
                assertThat(RowBlock.liveBytes() - before).isLessThan(1L << 20);
                writer.commit();
            }
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT count(*) FROM t WHERE v = 7 AND length(doc) > 1000000").getLong(0, 0))
                    .isEqualTo(days);
        }
    }

    private static void append(final TableWriter writer, final long timestamp, final String document) {
        writer.newRow(timestamp);
        writer.putText(1, document);
        writer.endRow();
    }

    // the files of a store whose log holds two rows its table does not have yet
    private static Path crashedWithTwoRows(final Path root) throws Exception {
        final Path crashed = root.resolve("crashed");
        final Path live = root.resolve("live");
        try (final Store store = Store.open(live)) {
            store.create(table(), false);
            store.applierPaused = true;
            write(store, 1L);
            write(store, 2L);
            final List<Path> files;
            try (final Stream<Path> walk = Files.walk(live)) {
                files = walk.toList();
            }
            for (final Path file : files) {
                Files.copy(file, crashed.resolve(live.relativize(file)));
            }
            store.applierPaused = false;
        }
        return crashed;
    }

    private static void readAnotherPath(final Path root) throws Exception {
        final Path meta = root.resolve("t").resolve(TableFiles.META);
        Files.writeString(meta, Files.readString(meta).replace(base64("$.v"), base64("$.w")));
    }

    private static TableDef table() {
        return new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP), new ColumnDef("doc", CdbType.JSON),
                generated("v", "doc")), 0, PartitionBy.DAY, List.of(), 0L);
    }

    private static ColumnDef generated(final String name, final String source) {
        return new ColumnDef(name, CdbType.LONG).withGenerated(new Generated(source, JsonPath.parse("$.v"), true));
    }

    private static void write(final Store store, final long v) {
        // This test owns the only writer. The timeout bounds fixture failures.
        try (final TableWriter writer = store.writer("t", 1_000)) {
            writer.newRow(v);
            writer.putText(1, "{\"v\":" + v + ",\"w\":" + 10L * v + '}');
            writer.endRow();
            writer.commit();
        }
    }

    private static String base64(final String path) {
        return Base64.getEncoder().encodeToString(path.getBytes(StandardCharsets.UTF_8));
    }

    private static String meta(final Path root) throws Exception {
        return Files.readString(root.resolve("t").resolve(TableFiles.META));
    }
}
