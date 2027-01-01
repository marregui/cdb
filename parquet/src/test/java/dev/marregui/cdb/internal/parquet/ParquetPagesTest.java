package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.format.RowGroup;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.io.api.Binary;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.MessageTypeParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.store.files.ExternalFiles;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What `read_parquet` gives for pages, dictionaries and footers as other writers may leave them.
class ParquetPagesTest {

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

    /// Of two texts that are no UTF-8, the failure is the first row's, though its column comes second.
    @Test
    void refusesTheFirstRowThatIsNoText() throws IOException {
        write("message t { required binary a (STRING); required int64 n; required binary b (STRING); }", false,
                builder -> builder, 3, (row, group) -> group
                        .append("a", Binary.fromConstantByteArray(text(row == 2)))
                        .append("n", (long) row)
                        .append("b", Binary.fromConstantByteArray(text(row == 1))));

        assertThatThrownBy(() -> cdb.run("SELECT a, n, b FROM read_parquet('f.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("column=b");
    }

    /// Timestamps out of range in a dictionary fail the statement that reads one of them, NULLs and good rows before
    /// them or not; a statement that does not name the column answers.
    @Test
    void refusesATimestampOutOfRangeFromADictionary() throws IOException {
        final long[] values = {1L, Long.MAX_VALUE, 1L, Long.MAX_VALUE - 1L, 1L};
        write("message t { required int64 n; optional int64 v (TIMESTAMP(MILLIS,true)); }", true,
                builder -> builder, 40, (row, group) -> {
                    group.append("n", (long) row);
                    if (row % 7 != 0) {
                        group.append("v", values[row % values.length]);
                    }
                });

        assertThatThrownBy(() -> cdb.run("SELECT v FROM read_parquet('f.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("column=v");
        assertThat(cdb.run("SELECT n FROM read_parquet('f.parquet')").rowCount()).isEqualTo(40);
    }

    /// A text column whose metadata says cdb archived it as JSON is read as JSON.
    @Test
    void readsTextRecordedAsJsonAsJson() throws IOException {
        write("message t { required binary v (STRING); }", false,
                builder -> builder.withExtraMetaData(Map.of(ParquetPartitionCodec.COLUMN_TYPE + 0, "JSON")), 1,
                (_, group) -> group.append("v", "{}"));

        assertThat(cdb.run("SELECT v FROM read_parquet('f.parquet')").type(0)).isEqualTo(CdbType.JSON);
    }

    /// A file with cdb's metadata whose last row group has no statistics is given no designated timestamp.
    @Test
    void trustsNoTimestampWhenTheLastGroupRecordsNoBounds() throws IOException {
        write("message t { required int64 ts (TIMESTAMP(MICROS,true)); }", false,
                builder -> builder.withRowGroupRowCountLimit(2).withExtraMetaData(Map.of(
                        ParquetPartitionCodec.FORMAT, ParquetPartitionCodec.FORMAT_VERSION,
                        ParquetPartitionCodec.TIMESTAMP_INDEX, "0")),
                4, (row, group) -> group.append("ts", (long) row));
        final Path file = files.resolve("f.parquet");
        Files.write(file, ParquetFooters.changed(Files.readAllBytes(file), footer -> footer.getRow_groups()
                .getLast().getColumns().getFirst().getMeta_data().unsetStatistics()));
        final ExternalFile found = ExternalFiles.of(files, dir.resolve("root")).find("f.parquet", 0).getFirst();

        assertThat(new ExternalParquetReader().schema(found).timestampIndex()).isNegative();
    }

    /// A column grouped by is counted right whether the file keeps it in a dictionary, a small one, one over the size
    /// kept as keys, or none.
    @ParameterizedTest(name = "{0}, dictionary={1}, length={2}")
    @CsvSource({"STRING, true, 1", "STRING, false, 1", "JSON, false, 1", "ENUM, true, 1", "STRING, true, 2000"})
    void groupsTexts(final String annotation, final boolean hasDictionary, final int length) throws IOException {
        final int distinct = 1_500;
        write("message t { required binary v (" + annotation + "); }", hasDictionary,
                builder -> builder.withDictionaryPageSize(8 << 20).withRowGroupSize(64L << 20), 2 * distinct,
                (row, group) -> group.append("v", "\"" + "x".repeat(length) + row % distinct + '"'));

        final CdbResult rows = cdb.run("SELECT v, count(*) FROM read_parquet('f.parquet') GROUP BY v");

        assertThat(rows.rowCount()).isEqualTo(distinct);
        for (int i = 0; i < distinct; i++) {
            assertThat(rows.getLong(i, 1)).isEqualTo(2L);
        }
        assertThat(cdb.run("SELECT count(*) FROM read_parquet('f.parquet') WHERE v::VARCHAR = '\"" + "x".repeat(length)
                + "7\"'").getLong(0, 0)).isEqualTo(2L);
    }

    /// A NULL among a list's doubles reads as the NULL element.
    @Test
    void readsANullElementOfAList() throws IOException {
        write("message t { optional group v (LIST) { repeated group list { optional double element; } } }", false,
                builder -> builder, 1, (_, group) -> {
                    final Group list = group.addGroup("v");
                    list.addGroup("list").append("element", 1.5);
                    list.addGroup("list");
                });

        final CdbResult rows = cdb.run("SELECT v FROM read_parquet('f.parquet')");

        assertThat(rows.getDoubleArray(0, 0)).containsExactly(1.5, Double.NaN);
    }

    /// A column all NULL gives its rows to `IS NULL` and none to a comparison.
    @Test
    void readsAColumnOfNothingButNulls() throws IOException {
        write("message t { required int64 n; optional int64 v; }", false, builder -> builder, 4,
                (row, group) -> group.append("n", (long) row));

        assertThat(cdb.run("SELECT n FROM read_parquet('f.parquet') WHERE v IS NULL").rowCount()).isEqualTo(4);
        assertThat(cdb.run("SELECT n FROM read_parquet('f.parquet') WHERE v > 0").rowCount()).isZero();
    }

    /// A row group of no rows adds none.
    @Test
    void readsPastAnEmptyRowGroup() throws IOException {
        write("message t { required int64 n; }", false, builder -> builder, 3,
                (row, group) -> group.append("n", (long) row));
        final Path file = files.resolve("f.parquet");
        Files.write(file, ParquetFooters.changed(Files.readAllBytes(file), footer -> {
            final RowGroup empty = footer.getRow_groups().getFirst().deepCopy();
            empty.setNum_rows(0L);
            footer.getRow_groups().add(empty);
        }));

        assertThat(cdb.run("SELECT n FROM read_parquet('f.parquet')").rowCount()).isEqualTo(3);
    }

    /// A list of another element, or a number of another meaning, is no column of cdb's; a signed annotation is.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "optional group v (LIST) { repeated group list { optional int64 element (TIMESTAMP(MICROS,true)); } }|f",
            "optional group v (LIST) { repeated group list { optional int32 element; } }|f",
            "optional group v (LIST) { repeated group list { optional binary element; } }|f",
            "optional group v (LIST) { repeated group list { optional boolean element; } }|f",
            "optional int64 v (TIME(MICROS,true))|f",
            "optional group v (LIST) { repeated group list { optional int64 element (INTEGER(64,true)); } }|t",
            "optional int64 v (INTEGER(64,true))|t"})
    void readsOnlyTheShapesItHasATypeFor(final String column, final String isRead) throws IOException {
        final String schema = "message t { required int64 n; " + column + (column.endsWith("}") ? " }" : "; }");
        write(schema, false, builder -> builder, 1,
                (_, group) -> group.append("n", 1L));

        if (isRead.equals("t")) {
            assertThat(cdb.run("SELECT v FROM read_parquet('f.parquet')").rowCount()).isOne();
        } else {
            assertThatThrownBy(() -> cdb.run("SELECT v FROM read_parquet('f.parquet')"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("column=v");
        }
        assertThat(cdb.run("SELECT n FROM read_parquet('f.parquet')").getLong(0, 0)).isOne();
    }

    /// A file that cdb's own metadata describes keeps its designated timestamp only when that names a timestamp column
    /// of the format cdb reads, with bounds the file records.
    @ParameterizedTest(name = "format={0}, index={1}, rows={2}, statistics={3}")
    @CsvSource({"1, 0, 2, true, 0", "9, 0, 2, true, -1", "1, 1, 2, true, -1", "1, 7, 2, true, -1",
            "1, 0, 0, true, 0", "1, 0, 2, false, -1"})
    void keepsTheTimestampItCanTrust(
            final String format,
            final String index,
            final int count,
            final boolean hasStatistics,
            final int expected
    ) throws IOException {
        write("message t { required int64 ts (TIMESTAMP(MICROS,true)); required int64 n; }", false,
                builder -> builder.withStatisticsEnabled(hasStatistics).withExtraMetaData(Map.of(
                        ParquetPartitionCodec.FORMAT, format, ParquetPartitionCodec.TIMESTAMP_INDEX, index)),
                count, (row, group) -> group.append("ts", (long) row).append("n", (long) row));

        final ExternalFiles found = ExternalFiles.of(files, dir.resolve("root"));

        assertThat(new ExternalParquetReader().schema(found.find("f.parquet", 0).getFirst()).timestampIndex())
                .isEqualTo(expected);
    }

    /// A file whose column is gone, or of another type, by the time it is opened is refused by both names.
    @ParameterizedTest
    @CsvSource({"n, VARCHAR", "gone, LONG"})
    void refusesAColumnTheFileNoLongerHas(final String name, final CdbType type) throws IOException {
        write("message t { required int64 n; }", false, builder -> builder, 1,
                (_, group) -> group.append("n", 1L));
        final ExternalFile file = ExternalFiles.of(files, dir.resolve("root")).find("f.parquet", 0).getFirst();

        assertThatThrownBy(() -> new ExternalParquetReader().open(file, List.of(new Field(name, type)),
                new boolean[] {true}, new boolean[1], null))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("file=f.parquet, column=" + name);
    }

    /// A partition cdb archived, read as a file, gives its text columns the types they had.
    @Test
    void readsAnArchivedPartitionWithItsTextTypes() throws IOException {
        cdb.run("CREATE TABLE t (ts TIMESTAMP, s SYMBOL, j JSON, v VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO t VALUES ('2026-11-14T00:00:00Z', 'a', '{\"k\":1}', 'b'),"
                + " ('2026-11-15T00:00:00Z', 'c', '2', 'd')");
        cdb.run("ALTER TABLE t DETACH PARTITION LIST '2026-11-14' TO PARQUET");
        try (final Stream<Path> stored = Files.walk(dir.resolve("root"))) {
            Files.copy(stored.filter(path -> path.endsWith("data.parquet")).findFirst().orElseThrow(),
                    files.resolve("f.parquet"));
        }

        final CdbResult rows = cdb.run("SELECT s, j, v FROM read_parquet('f.parquet')");

        assertThat(List.of(rows.type(0), rows.type(1), rows.type(2)))
                .containsExactly(CdbType.SYMBOL, CdbType.JSON, CdbType.VARCHAR);
        assertThat(rows.getText(0, 1)).isEqualTo("{\"k\":1}");
        final CdbResult grouped = cdb.run("SELECT s, count(*) FROM read_parquet('f.parquet') GROUP BY s");
        assertThat(grouped.getText(0, 0)).isEqualTo("a");
        assertThat(grouped.getLong(0, 1)).isOne();
    }

    private static byte[] text(final boolean isBroken) {
        return isBroken ? new byte[] {'a', (byte) 0xff} : "a".getBytes(StandardCharsets.US_ASCII);
    }

    private void write(
            final String schema,
            final boolean hasDictionary,
            final UnaryOperator<ExampleParquetWriter.Builder> options,
            final int count,
            final Rows rows
    ) throws IOException {
        final MessageType type = MessageTypeParser.parseMessageType(schema);
        final SimpleGroupFactory groups = new SimpleGroupFactory(type);
        final ExampleParquetWriter.Builder builder = ExampleParquetWriter
                .builder(new LocalOutputFile(files.resolve("f.parquet")))
                .withConf(new PlainParquetConfiguration())
                .withType(type)
                .withDictionaryEncoding(hasDictionary);
        try (final ParquetWriter<Group> writer = options.apply(builder).build()) {
            for (int i = 0; i < count; i++) {
                final Group group = groups.newGroup();
                rows.fill(i, group);
                writer.write(group);
            }
        }
    }

    private interface Rows {

        void fill(int row, Group group);
    }
}
