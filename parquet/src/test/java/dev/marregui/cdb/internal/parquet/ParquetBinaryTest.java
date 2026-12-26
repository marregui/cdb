package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.hadoop.metadata.BlockMetaData;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.io.api.Binary;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.MessageTypeParser;
import org.apache.parquet.schema.PrimitiveType;
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `BINARY` in Parquet, both ways: a partition detached, read as a file and attached again, and files of another
/// program, whose bytes without an annotation are a `BINARY`. The large value comes from a seed printed and replayed
/// through `cdb.parquet_binary.seed`.
class ParquetBinaryTest {

    private static final long SEED = Long.getLong("cdb.parquet_binary.seed", System.nanoTime());
    // over 1 MiB
    private static final int LARGE = (1 << 20) + 12_345;
    private static final int REPEATS = 500;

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

    /// A detached partition's file has the column as bytes without an annotation, bounds or a dictionary; it reads back
    /// value by value through `read_parquet` and once attached.
    @Test
    void aPartitionKeepsItsBytes() throws IOException {
        final List<byte[]> values = values();
        cdb.run("CREATE TABLE t (ts TIMESTAMP, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
        try (final CdbAppender appender = cdb.appender()) {
            for (int i = 0; i < values.size(); i++) {
                appender.table("t").binaryColumn("b", values.get(i)).at(i);
            }
        }
        cdb.run("ALTER TABLE t DETACH PARTITION LIST '1970-01-01' TO PARQUET");
        assertThat(cdb.run("SELECT count() FROM t").getLong(0, 0)).isZero();
        final Path archive;
        try (final Stream<Path> found = Files.walk(dir.resolve("root"))) {
            archive = found.filter(path -> path.toString().endsWith(".parquet")).findFirst().orElseThrow();
        }

        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(archive),
                ParquetReadOptions.builder().build())) {
            final PrimitiveType type = reader.getFileMetaData().getSchema().getType("b").asPrimitiveType();
            assertThat(type.getPrimitiveTypeName()).isEqualTo(PrimitiveTypeName.BINARY);
            assertThat(type.getLogicalTypeAnnotation()).isNull();
            assertThat(reader.getRowGroups()).isNotEmpty();
            for (final BlockMetaData group : reader.getRowGroups()) {
                final ColumnChunkMetaData chunk = group.getColumns().get(1);
                assertThat(chunk.getStatistics().hasNonNullValue()).isFalse();
                assertThat(chunk.hasDictionaryPage()).isFalse();
            }
        }
        Files.copy(archive, files.resolve("t.parquet"));
        assertValues("SELECT b FROM read_parquet('t.parquet') ORDER BY ts", values);
        assertThat(cdb.run("ALTER TABLE t ATTACH PARTITION LIST '1970-01-01'").updateCount()).isEqualTo(1);
        assertValues("SELECT b FROM t ORDER BY ts", values);
    }

    /// Another program's bytes are a `BINARY` without an annotation, bytes that are no UTF-8 included, and a text or a
    /// JSON with one, plain and through a dictionary.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theAnnotationSaysTheType(final boolean hasDictionary) throws IOException {
        final List<byte[]> values = values();
        write("message t { required int64 n; optional binary raw; optional binary s (STRING);"
                + " optional binary e (ENUM); optional binary j (JSON); }", values, hasDictionary);

        final CdbResult typed = cdb.run("SELECT raw, s, e, j FROM read_parquet('f.parquet') WHERE n = 1");

        assertThat(List.of(typed.type(0), typed.type(1), typed.type(2), typed.type(3)))
                .containsExactly(CdbType.BINARY, CdbType.VARCHAR, CdbType.VARCHAR, CdbType.JSON);
        assertThat(typed.getBinary(0, 0)).isEmpty();
        assertThat(typed.getText(0, 1)).isEqualTo("text");
        assertThat(typed.getText(0, 2)).isEqualTo("text");
        assertThat(typed.getText(0, 3)).isEqualTo("[1]");
        assertValues("SELECT raw FROM read_parquet('f.parquet') WHERE n < " + values.size() + " ORDER BY n", values);
        assertThat(cdb.run("SELECT count(raw) FROM read_parquet('f.parquet')").getLong(0, 0))
                .isEqualTo(values.size() - 2 + REPEATS);
    }

    /// A condition on bytes finds its rows, though the file's bounds order them as another program does; one that would
    /// order them is refused.
    @Test
    void aConditionOnBytes() throws IOException {
        write("message t { required int64 n; optional binary raw; optional binary s (STRING);"
                + " optional binary e (ENUM); optional binary j (JSON); }", values(), true);

        assertThat(cdb.run("SELECT count() FROM read_parquet('f.parquet') WHERE raw = '\\xff00'::BINARY")
                .getLong(0, 0)).isEqualTo(1L + REPEATS);
        assertThat(cdb.run("SELECT count() FROM read_parquet('f.parquet') WHERE raw = '\\xff01'::BINARY")
                .getLong(0, 0)).isZero();
        assertThatThrownBy(() -> cdb.run("SELECT count() FROM read_parquet('f.parquet') WHERE raw > '\\xff00'::BINARY"))
                .isInstanceOf(CdbException.class).hasMessageContaining("BINARY");
    }

    // the values, then one value over and over, which a dictionary holds once
    private void write(final String schema, final List<byte[]> values, final boolean hasDictionary) throws IOException {
        final MessageType type = MessageTypeParser.parseMessageType(schema);
        final SimpleGroupFactory groups = new SimpleGroupFactory(type);
        try (final ParquetWriter<Group> writer = ExampleParquetWriter
                .builder(new LocalOutputFile(files.resolve("f.parquet")))
                .withConf(new PlainParquetConfiguration())
                .withType(type)
                .withExtraMetaData(Map.of("written.by", "a test"))
                .withCompressionCodec(CompressionCodecName.UNCOMPRESSED)
                .withDictionaryEncoding(hasDictionary)
                .build()) {
            for (int i = 0; i < values.size() + REPEATS; i++) {
                final Group group = groups.newGroup().append("n", (long) i).append("s", "text").append("e", "text")
                        .append("j", "[1]");
                final byte[] value = i < values.size() ? values.get(i) : new byte[] {-1, 0};
                if (value != null) {
                    group.append("raw", Binary.fromConstantByteArray(value));
                }
                writer.write(group);
            }
        }
    }

    // two NULLs, the empty value, bytes that end or break a text, every byte, and one over a mebibyte
    private static List<byte[]> values() {
        System.out.println("ParquetBinaryTest seed=" + SEED);
        final byte[] every = new byte[256];
        for (int i = 0; i < every.length; i++) {
            every[i] = (byte) i;
        }
        final byte[] large = new byte[LARGE];
        new Random(SEED).nextBytes(large);
        return Arrays.asList(null, new byte[0], new byte[] {0}, new byte[] {-1, 0},
                "text".getBytes(StandardCharsets.US_ASCII), every, null, large);
    }

    private void assertValues(final String sql, final List<byte[]> values) {
        final CdbResult rows = cdb.run(sql);
        assertThat(rows.type(0)).isEqualTo(CdbType.BINARY);
        assertThat(rows.rowCount()).isEqualTo(values.size());
        for (int i = 0; i < values.size(); i++) {
            // a failure prints the row's number, not a mebibyte
            assertThat(Arrays.equals(rows.getBinary(i, 0), values.get(i))).as("%s, row %d", sql, i).isTrue();
        }
    }
}
