package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.apache.parquet.bytes.BytesInput;
import org.apache.parquet.bytes.HeapByteBufferAllocator;
import org.apache.parquet.column.Encoding;
import org.apache.parquet.column.ParquetProperties;
import org.apache.parquet.column.values.ValuesWriter;
import org.apache.parquet.column.values.delta.DeltaBinaryPackingValuesWriterForInteger;
import org.apache.parquet.column.values.deltalengthbytearray.DeltaLengthByteArrayValuesWriter;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.format.ColumnChunk;
import org.apache.parquet.format.ColumnMetaData;
import org.apache.parquet.format.FileMetaData;
import org.apache.parquet.format.Statistics;
import org.apache.parquet.hadoop.ParquetFileWriter;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.io.api.Binary;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.MessageTypeParser;
import org.apache.parquet.schema.PrimitiveType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What `read_parquet` makes of files cdb did not write: columns it has no type for, values its types cannot hold, and
/// statistics and row counts that do not say what the pages hold.
class ParquetExternalTest {

    @TempDir
    private Path dir;
    private Path files;
    private Cdb cdb;

    /// Opens a store with an empty files folder beside it.
    @BeforeEach
    void open() throws IOException {
        files = Files.createDirectory(dir.resolve("files"));
        cdb = Cdb.open(dir.resolve("root"), new CdbOptions(0L, 0L, files));
    }

    /// Closes the store.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// A column of a shape cdb has no type for is refused by its name, alone or under a star, and the columns beside it
    /// are read.
    @ParameterizedTest
    @ValueSource(strings = {
        "optional group c (LIST) { repeated group list { optional int64 element; optional int64 other; } }",
        "optional group c (LIST) { optional group list { optional int64 element; } }",
        "optional group c (LIST) { repeated group list { repeated int64 element; } }",
        "optional group c (LIST) { repeated group list { optional group element { optional int64 x; } } }",
        "optional group c (LIST) { repeated group list { optional float element; } }",
        "optional group c (LIST) { repeated group list { optional double element; } optional int64 other; }",
        "optional group c (LIST) { repeated group list { optional int64 element (INTEGER(64,false)); } }",
        "optional group c { optional int64 x; }",
        "optional binary c (BSON)",
        "optional int32 c (TIME(MILLIS,true))",
        "optional int64 c (INTEGER(64,false))",
        "optional int96 c",
        "repeated int64 c"
    })
    void refusesOnlyAColumnItHasNoTypeFor(final String column) throws IOException {
        write("message t { required int64 n; " + column + (column.endsWith("}") ? " }" : "; }"),
                group -> group.append("n", 7L), 1);

        assertThat(cdb.run("SELECT n FROM read_parquet('f.parquet')").getLong(0, 0)).isEqualTo(7L);
        for (final String items : List.of("*", "c")) {
            assertThatThrownBy(() -> cdb.run("SELECT " + items + " FROM read_parquet('f.parquet')"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("column=c");
        }
    }

    /// A LIST whose repeated field is the element itself, as older writers have it, is an array.
    @Test
    void readsAListWhoseRepeatedFieldIsTheElement() throws IOException {
        write("message t { optional group v (LIST) { repeated int64 element; } }",
                group -> group.addGroup("v").append("element", 1L).append("element", 2L), 1);

        assertThat(cdb.run("SELECT v FROM read_parquet('f.parquet')").getLongArray(0, 0)).containsExactly(1L, 2L);
    }

    /// A date or a time past cdb's range fails the statement that reads it, by the file and the column, and no other.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusesATimeOutOfRangeOnlyWhereItIsRead(final boolean hasDictionary) throws IOException {
        write("message t { required int64 n; required int32 d (DATE); required int64 m (TIMESTAMP(MILLIS,true)); }",
                group -> group.append("n", 1L).append("d", Integer.MAX_VALUE).append("m", Long.MAX_VALUE), 300,
                hasDictionary);

        assertThat(cdb.run("SELECT sum(n) FROM read_parquet('f.parquet')").getLong(0, 0)).isEqualTo(300L);
        for (final String column : List.of("d", "m")) {
            assertThatThrownBy(() -> cdb.run("SELECT " + column + " FROM read_parquet('f.parquet')"))
                    .isInstanceOf(CdbException.class)
                    .hasMessageContaining("file=f.parquet")
                    .hasMessageContaining("column=" + column);
        }
    }

    /// A decimal of no bytes is no number: the row that holds it fails its statement, with a dictionary and without.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusesADecimalOfNoBytes(final boolean hasDictionary) throws IOException {
        write("message t { required binary d (DECIMAL(9,2)); }", group -> group.append("d", Binary.EMPTY), 300,
                hasDictionary);

        assertThatThrownBy(() -> cdb.run("SELECT d FROM read_parquet('f.parquet')"))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("file=f.parquet")
                .hasMessageContaining("column=d");
    }

    /// The name a writer gives itself only picks the workarounds for its faults: a file with another is read.
    @Test
    void readsAFileOfAWriterWithoutAVersion() throws IOException {
        write("message t { required int64 n; }", group -> group.append("n", 7L), 1);
        final Path file = files.resolve("f.parquet");
        final byte[] changed = ParquetFooters.changed(Files.readAllBytes(file),
                footer -> footer.setCreated_by("somebody"));
        Files.delete(file);
        Files.write(file, changed);

        assertThat(cdb.run("SELECT n FROM read_parquet('f.parquet')").getLong(0, 0)).isEqualTo(7L);
    }

    /// Of two texts that are no JSON the one of the earlier row is reported, whichever column holds it.
    @Test
    void reportsTheEarliestRowOfTextThatIsNoJson() throws IOException {
        final int[] row = {0};
        write("message t { required binary a (JSON); required binary b (JSON); }", group -> {
            final int i = row[0]++;
            group.append("a", i == 7 ? "{" : "1").append("b", i == 3 ? "}" : "2");
        }, 10);

        assertThatThrownBy(() -> cdb.run("SELECT a, b FROM read_parquet('f.parquet')"))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("file=f.parquet")
                .hasMessageContaining("column=b");
    }

    /// Strings written as the differences between neighbours read as they were written: the first of a page differs
    /// from the last of the page before when the file is of a writer version that carried it over, and from nothing
    /// when it is of another.
    @ParameterizedTest
    @CsvSource({"parquet-mr version 1.6.0 (build abc), true", "parquet-mr version 1.15.0 (build abc), false",
            "someone, false"})
    void readsDeltaStringsAsTheirWriterMeantThem(final String createdBy, final boolean carried) throws IOException {
        writeDeltaStrings(carried, 10, 100);
        final Path file = files.resolve("f.parquet");
        final byte[] changed = ParquetFooters.changed(Files.readAllBytes(file),
                footer -> footer.setCreated_by(createdBy));
        Files.write(file, changed);

        final CdbResult rows = cdb.run("SELECT s FROM read_parquet('f.parquet')");

        assertThat(rows.rowCount()).isEqualTo(1_000);
        for (int i = 0; i < rows.rowCount(); i++) {
            assertThat(rows.getText(i, 0)).isEqualTo("prefix-" + i);
        }
    }

    /// Rows grouped by a dictionary's strings, one of them NULL, are counted under each.
    @Test
    void groupsByTheStringsOfADictionary() throws IOException {
        final int[] row = {0};
        write("message t { optional binary s (STRING); }", group -> {
            final int i = row[0]++ % 3;
            if (i < 2) {
                group.append("s", i == 0 ? "a" : "b");
            }
        }, 300, true);

        final CdbResult rows = cdb.run("SELECT s, count(*) FROM read_parquet('f.parquet') GROUP BY s ORDER BY s");

        assertThat(rows.rowCount()).isEqualTo(3);
        assertThat(rows.getText(0, 0)).isEqualTo("a");
        assertThat(rows.getText(1, 0)).isEqualTo("b");
        assertThat(rows.isNull(2, 0)).isTrue();
        for (int i = 0; i < rows.rowCount(); i++) {
            assertThat(rows.getLong(i, 1)).isEqualTo(100L);
        }
    }

    /// A count of the rows reads no column.
    @Test
    void countsTheRowsWithoutAColumn() throws IOException {
        write("message t { required int64 n; }", group -> group.append("n", 1L), 5);

        assertThat(cdb.run("SELECT count(*) FROM read_parquet('f.parquet')").getLong(0, 0)).isEqualTo(5L);
    }

    /// A row group without statistics, or with a bound cut short or cut inside a character, is read and filtered.
    @ParameterizedTest
    @ValueSource(strings = {"none", "empty", "short"})
    void readsARowGroupWhoseStatisticsSayNothing(final String kind) throws IOException {
        write("message t { required binary s (STRING); required fixed_len_byte_array(16) u (UUID); }",
                group -> group.append("s", "z").append("u", Binary.fromConstantByteArray(
                        ByteBuffer.allocate(16).putLong(-1L).putLong(-1L).array())), 3);
        final Path file = files.resolve("f.parquet");
        final byte[] changed = ParquetFooters.changed(Files.readAllBytes(file), footer -> {
            for (final ColumnChunk column : footer.getRow_groups().getFirst().getColumns()) {
                final ColumnMetaData meta = column.getMeta_data();
                if (kind.equals("none")) {
                    meta.unsetStatistics();
                } else if (kind.equals("empty")) {
                    meta.setStatistics(new Statistics());
                } else {
                    // a byte that no UTF-8 text holds, and too few for a UUID
                    final Statistics cut = meta.getStatistics();
                    cut.setMin_value(new byte[] {(byte) 0xc3});
                    cut.setMax_value(new byte[] {(byte) 0xc3});
                }
            }
        });
        Files.delete(file);
        Files.write(file, changed);

        assertThat(cdb.run("SELECT s FROM read_parquet('f.parquet') WHERE s = 'z'").rowCount()).isEqualTo(3);
        assertThat(cdb.run("SELECT u FROM read_parquet('f.parquet')"
                + " WHERE u = 'ffffffff-ffff-ffff-ffff-ffffffffffff'").rowCount()).isEqualTo(3);
    }

    /// A row group of nothing but NULLs is skipped by a condition no NULL meets: its damage is not seen.
    @Test
    void skipsARowGroupOfNulls() throws IOException {
        final MessageType schema = MessageTypeParser.parseMessageType("message t { optional int64 v; }");
        final SimpleGroupFactory groups = new SimpleGroupFactory(schema);
        final Path file = files.resolve("f.parquet");
        try (final ParquetWriter<Group> writer = ExampleParquetWriter.builder(new LocalOutputFile(file))
                .withConf(new PlainParquetConfiguration())
                .withType(schema)
                .withRowGroupRowCountLimit(3)
                .build()) {
            for (int i = 0; i < 6; i++) {
                final Group group = groups.newGroup();
                writer.write(i < 3 ? group : group.append("v", (long) i));
            }
        }
        final byte[] bytes = Files.readAllBytes(file);
        // a byte of the first page's header
        bytes[4] ^= 0x55;
        Files.delete(file);
        Files.write(file, bytes);

        assertThatThrownBy(() -> cdb.run("SELECT v FROM read_parquet('f.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("file=f.parquet");
        assertThat(cdb.run("SELECT v FROM read_parquet('f.parquet') WHERE v > 0").rowCount()).isEqualTo(3);
    }

    /// Archived days are one table in time order, until one of them lacks the note of its time column: every row is
    /// still read, and a statement that needs the order is refused.
    @Test
    void aDayWithoutItsTimeNoteTakesTheOrderFromAll() throws IOException {
        cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO t VALUES ('2026-06-01T00:00:00Z', 1), ('2026-06-02T00:00:00Z', 2)");
        cdb.run("ALTER TABLE t DETACH PARTITION LIST '2026-06-01', '2026-06-02' TO PARQUET");
        try (final Stream<Path> found = Files.walk(dir.resolve("root"))) {
            for (final Path day : found.filter(path -> path.endsWith("data.parquet")).toList()) {
                Files.copy(day, files.resolve(day.getParent().getFileName() + ".parquet"));
            }
        }
        final String sampled = "SELECT ts, count() FROM read_parquet('*.parquet') SAMPLE BY 1d";
        assertThat(cdb.run(sampled).rowCount()).isEqualTo(2);
        final Path later;
        try (final Stream<Path> copies = Files.list(files)) {
            later = copies.max(Comparator.naturalOrder()).orElseThrow();
        }
        final byte[] changed = ParquetFooters.changed(Files.readAllBytes(later),
                FileMetaData::unsetKey_value_metadata);
        Files.delete(later);
        Files.write(later, changed);

        assertThat(cdb.run("SELECT sum(n) FROM read_parquet('*.parquet')").getLong(0, 0)).isEqualTo(3L);
        assertThatThrownBy(() -> cdb.run(sampled)).isInstanceOf(CdbException.class);
    }

    /// A list column whose row group states more rows, or fewer, than it has lists is refused.
    @ParameterizedTest
    @ValueSource(longs = {2L, 5L})
    void refusesAListColumnOfAnotherLength(final long stated) throws IOException {
        write("message t { optional group v (LIST) { repeated group list { optional int64 element; } } }",
                group -> group.addGroup("v").addGroup("list").append("element", 1L), 3);
        final Path file = files.resolve("f.parquet");
        final byte[] changed = ParquetFooters.changed(Files.readAllBytes(file),
                footer -> footer.getRow_groups().getFirst().setNum_rows(stated));
        Files.delete(file);
        Files.write(file, changed);

        assertThatThrownBy(() -> cdb.run("SELECT v FROM read_parquet('f.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("file=f.parquet");
    }

    private void write(final String schema, final Consumer<Group> row, final int rows) throws IOException {
        write(schema, row, rows, false);
    }

    private void write(final String schema, final Consumer<Group> row, final int rows, final boolean hasDictionary)
            throws IOException {
        final MessageType type = MessageTypeParser.parseMessageType(schema);
        final SimpleGroupFactory groups = new SimpleGroupFactory(type);
        try (final ParquetWriter<Group> writer = ExampleParquetWriter
                .builder(new LocalOutputFile(files.resolve("f.parquet")))
                .withConf(new PlainParquetConfiguration())
                .withType(type)
                .withDictionaryEncoding(hasDictionary)
                .build()) {
            for (int i = 0; i < rows; i++) {
                final Group group = groups.newGroup();
                row.accept(group);
                writer.write(group);
            }
        }
    }

    // pages of "prefix-" and the row's number; no writer of today carries the last text of a page into the next
    private void writeDeltaStrings(final boolean carried, final int pages, final int rows) throws IOException {
        final MessageType type = MessageTypeParser.parseMessageType("message t { required binary s (STRING); }");
        final PrimitiveType s = type.getType(0).asPrimitiveType();
        try (final ParquetFileWriter writer = new ParquetFileWriter(new LocalOutputFile(files.resolve("f.parquet")),
                type, ParquetFileWriter.Mode.CREATE, ParquetWriter.DEFAULT_BLOCK_SIZE,
                ParquetWriter.MAX_PADDING_SIZE_DEFAULT, null, ParquetProperties.builder().build());
             final ValuesWriter prefixes = new DeltaBinaryPackingValuesWriterForInteger(rows, rows * Long.BYTES,
                     HeapByteBufferAllocator.getInstance());
             final ValuesWriter suffixes = new DeltaLengthByteArrayValuesWriter(rows, rows * Long.BYTES,
                     HeapByteBufferAllocator.getInstance())) {
            writer.start();
            writer.startBlock((long) pages * rows);
            writer.startColumn(type.getColumns().getFirst(), (long) pages * rows, CompressionCodecName.UNCOMPRESSED);
            String before = "";
            for (int page = 0; page < pages; page++) {
                prefixes.reset();
                suffixes.reset();
                if (!carried) {
                    before = "";
                }
                for (int row = 0; row < rows; row++) {
                    final String text = "prefix-" + (page * rows + row);
                    int shared = 0;
                    while (shared < before.length() && shared < text.length()
                            && before.charAt(shared) == text.charAt(shared)) {
                        shared++;
                    }
                    prefixes.writeInteger(shared);
                    suffixes.writeBytes(Binary.fromString(text.substring(shared)));
                    before = text;
                }
                final BytesInput bytes = BytesInput.concat(prefixes.getBytes(), suffixes.getBytes());
                writer.writeDataPage(rows, Math.toIntExact(bytes.size()), bytes,
                        org.apache.parquet.column.statistics.Statistics.createStats(s), rows, Encoding.RLE,
                        Encoding.RLE, Encoding.DELTA_BYTE_ARRAY, null, null, null);
            }
            writer.endColumn();
            writer.endBlock();
            writer.end(Map.of());
        }
    }
}
