package dev.marregui.cdb.internal.parquet;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.format.ColumnMetaData;
import org.apache.parquet.format.CompressionCodec;
import org.apache.parquet.format.Encoding;
import org.apache.parquet.format.PageHeader;
import org.apache.parquet.format.RowGroup;
import org.apache.parquet.format.Util;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.MessageTypeParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A damaged file is refused by its name: no crash and no wrong row, and the store reads the next file.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ParquetDamageTest {

    // the first page of the first column follows the magic number
    private static final int FIRST_PAGE = 4;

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

    /// A file of three rows, damaged in one way and read whole, fails its statement, which names the file and what is
    /// wrong with it; the undamaged file then gives its rows.
    @ParameterizedTest(name = "{0}")
    @MethodSource("damages")
    void refusesADamagedFile(final Damage damage) throws IOException {
        final byte[] whole = written();
        Files.write(files.resolve("f.parquet"), damage.change().apply(whole.clone()));

        assertThatThrownBy(() -> cdb.run("SELECT n, v FROM read_parquet('f.parquet')"))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot read Parquet file")
                .hasMessageContaining("file=f.parquet");

        Files.write(files.resolve("g.parquet"), whole);
        final CdbResult rows = cdb.run("SELECT n + v FROM read_parquet('g.parquet') ORDER BY n");
        assertThat(rows.rowCount()).isEqualTo(3);
        assertThat(rows.getLong(2, 0)).isEqualTo(35L);
    }

    /// A page that does not unpack to the bytes its header records, garbled or of another size, is refused. The file
    /// has no page checksums, which would refuse it at once.
    @ParameterizedTest
    @CsvSource({"GZIP, garbled", "GZIP, size"})
    void refusesAPageThatDoesNotUnpack(final CompressionCodecName codec, final String damaged) throws IOException {
        final Path file = dir.resolve("packed.parquet");
        final MessageType schema = MessageTypeParser.parseMessageType("message t { required int64 v; }");
        final SimpleGroupFactory groups = new SimpleGroupFactory(schema);
        try (final ParquetWriter<Group> writer = ExampleParquetWriter.builder(new LocalOutputFile(file))
                .withConf(new PlainParquetConfiguration())
                .withType(schema)
                .withDictionaryEncoding(false)
                .withCompressionCodec(codec)
                .withPageWriteChecksumEnabled(false)
                .build()) {
            for (long v = 0L; v < 1_000L; v++) {
                writer.write(groups.newGroup().append("v", v % 10L));
            }
        }
        final byte[] bytes = Files.readAllBytes(file);
        final ByteArrayInputStream in = new ByteArrayInputStream(bytes, FIRST_PAGE, bytes.length - FIRST_PAGE);
        final PageHeader header = Util.readPageHeader(in);
        final int data = bytes.length - in.available();
        if (damaged.equals("garbled")) {
            Arrays.fill(bytes, data, data + header.getCompressed_page_size(), (byte) 0xff);
        } else {
            header.setUncompressed_page_size(header.getUncompressed_page_size() + 1);
            final ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            Util.writePageHeader(header, encoded);
            assertThat(encoded.size()).isEqualTo(data - FIRST_PAGE);
            System.arraycopy(encoded.toByteArray(), 0, bytes, FIRST_PAGE, data - FIRST_PAGE);
        }
        Files.write(files.resolve("f.parquet"), bytes);

        assertThatThrownBy(() -> cdb.run("SELECT v FROM read_parquet('f.parquet')"))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot read Parquet file")
                .hasMessageContaining("file=f.parquet");
    }

    /// The magic number before the first page is not looked at, and a file with that one alone damaged stays readable:
    /// the footer, whose own magic number is checked, says where every page is, so all rows are there and right.
    @Test
    void readsAFileWhoseFirstBytesAreWrong() throws IOException {
        final byte[] bytes = written();
        bytes[0] = '2';
        Files.write(files.resolve("f.parquet"), bytes);

        assertThat(cdb.run("SELECT sum(n + v) FROM read_parquet('f.parquet')").getLong(0, 0)).isEqualTo(68L);
    }

    /// A text longer than what is left of its page, the first of the page or behind rows that are whole, fails the
    /// statement that reads them all: no row of the page is answered as if the file were good. The file has no page
    /// checksums, which would refuse it at once.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', value = {
            "first; SELECT v FROM read_parquet('f.parquet')",
            "third; SELECT v FROM read_parquet('f.parquet')",
            "third; SELECT count(v) FROM read_parquet('f.parquet')",
            "third; SELECT v, count(*) FROM read_parquet('f.parquet') GROUP BY v"})
    void refusesATextThatRunsPastItsPage(final String damaged, final String sql) throws IOException {
        final Path file = dir.resolve("texts.parquet");
        final MessageType schema = MessageTypeParser.parseMessageType("message t { required binary v (UTF8); }");
        final SimpleGroupFactory groups = new SimpleGroupFactory(schema);
        try (final ParquetWriter<Group> writer = ExampleParquetWriter.builder(new LocalOutputFile(file))
                .withConf(new PlainParquetConfiguration())
                .withType(schema)
                .withDictionaryEncoding(false)
                .withPageWriteChecksumEnabled(false)
                .build()) {
            for (final String v : List.of("first", "second", "third")) {
                writer.write(groups.newGroup().append("v", v));
            }
        }
        final byte[] bytes = Files.readAllBytes(file);
        // the four bytes before a text are its length, the lowest first
        bytes[new String(bytes, StandardCharsets.ISO_8859_1).indexOf(damaged) - 3] = 1;
        Files.write(files.resolve("f.parquet"), bytes);

        assertThatThrownBy(() -> cdb.run(sql))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot read Parquet file")
                .hasMessageContaining("file=f.parquet");
    }

    private Stream<Damage> damages() {
        return Stream.of(
                new Damage("cut footer", file -> Arrays.copyOf(file, file.length - 12)),
                new Damage("wrong magic", file -> {
                    file[file.length - 1] = '2';
                    return file;
                }),
                new Damage("codec number no reader knows", ParquetDamageTest::withUnknownCodec),
                new Damage("page of codes and no dictionary", file -> withPageHeader(file, header -> header
                        .getData_page_header().setEncoding(Encoding.RLE_DICTIONARY))),
                new Damage("page says fewer values than the footer", file -> withValuesOfTheFirstPage(file, 2)),
                new Damage("row group without a column", file -> ParquetFooters.changed(file,
                        footer -> footer.getRow_groups().getFirst().getColumns().removeLast())),
                new Damage("cut page", this::withoutTheEndOfTheLastPage),
                new Damage("page says more values than it has", file -> withValuesOfTheFirstPage(file, 50)),
                new Damage("footer and page say more values than there are", file -> ParquetFooters.changed(
                        withValuesOfTheFirstPage(file, 5), footer -> {
                            final RowGroup group = footer.getRow_groups().getFirst();
                            group.setNum_rows(5L);
                            group.getColumns().forEach(column -> column.getMeta_data().setNum_values(5L));
                        })),
                new Damage("more rows than values", file -> ParquetFooters.changed(file,
                        footer -> footer.getRow_groups().getFirst().setNum_rows(4L))),
                new Damage("column with fewer values than rows", file -> withSecondColumn(file,
                        column -> column.setNum_values(2L))),
                new Damage("fewer rows than values", file -> ParquetFooters.changed(file,
                        footer -> footer.getRow_groups().getFirst().setNum_rows(2L))));
    }

    private static byte[] withSecondColumn(final byte[] file, final Consumer<ColumnMetaData> change)
            throws IOException {
        return ParquetFooters.changed(file,
                footer -> change.accept(footer.getRow_groups().getFirst().getColumns().get(1).getMeta_data()));
    }

    // eight bytes leave the end of the last column's page, and what follows moves up to where they were
    private byte[] withoutTheEndOfTheLastPage(final byte[] file) throws IOException {
        final Path copy = Files.write(dir.resolve("copy.parquet"), file);
        final int end;
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(copy),
                ParquetReadOptions.builder().build())) {
            final ColumnChunkMetaData chunk = reader.getRowGroups().getFirst().getColumns().getLast();
            end = Math.toIntExact(chunk.getStartingPos() + chunk.getTotalSize());
        }
        final byte[] cut = new byte[file.length - 8];
        System.arraycopy(file, 0, cut, 0, end - 8);
        System.arraycopy(file, end, cut, end - 8, file.length - end);
        return cut;
    }

    // the footer under two codecs differs in the codec's one byte, which then gets a number of no codec
    private static byte[] withUnknownCodec(final byte[] file) throws IOException {
        final byte[] one = withSecondColumn(file, column -> column.setCodec(CompressionCodec.UNCOMPRESSED));
        final byte[] other = withSecondColumn(file, column -> column.setCodec(CompressionCodec.LZO));
        final int at = Arrays.mismatch(one, other);
        one[at] = 0x7e;
        return one;
    }

    // a value count below 64 takes one byte in a page header, so the header keeps its length
    private static byte[] withValuesOfTheFirstPage(final byte[] file, final int values) throws IOException {
        return withPageHeader(file, header -> header.getData_page_header().setNum_values(values));
    }

    private static byte[] withPageHeader(final byte[] file, final Consumer<PageHeader> change) throws IOException {
        final ByteArrayInputStream in = new ByteArrayInputStream(file, FIRST_PAGE, file.length - FIRST_PAGE);
        final PageHeader header = Util.readPageHeader(in);
        final int length = file.length - FIRST_PAGE - in.available();
        change.accept(header);
        final ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        Util.writePageHeader(header, encoded);
        assertThat(encoded.size()).isEqualTo(length);
        System.arraycopy(encoded.toByteArray(), 0, file, FIRST_PAGE, length);
        return file;
    }

    private byte[] written() throws IOException {
        final Path file = dir.resolve("whole.parquet");
        final MessageType schema =
                MessageTypeParser.parseMessageType("message t { required int64 n; optional int64 v; }");
        final SimpleGroupFactory groups = new SimpleGroupFactory(schema);
        try (final ParquetWriter<Group> writer = ExampleParquetWriter.builder(new LocalOutputFile(file))
                .withConf(new PlainParquetConfiguration())
                .withType(schema)
                .withDictionaryEncoding(false)
                .build()) {
            for (final long n : List.of(1L, 2L, 3L)) {
                writer.write(groups.newGroup().append("n", n).append("v", n == 3L ? 32L : n * 10L));
            }
        }
        return Files.readAllBytes(file);
    }

    private interface Change {

        byte[] apply(byte[] file) throws IOException;
    }

    private record Damage(String name, Change change) {

        @Override
        public String toString() {
            return name;
        }
    }
}
