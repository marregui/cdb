package dev.marregui.cdb.internal.catalog;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.ObjIntConsumer;

import io.airlift.compress.Compressor;
import io.airlift.compress.snappy.SnappyCompressor;
import io.airlift.compress.zstd.ZstdCompressor;
import org.apache.parquet.bytes.BytesInput;
import org.apache.parquet.column.ParquetProperties.WriterVersion;
import org.apache.parquet.compression.CompressionCodecFactory;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.format.FileMetaData;
import org.apache.parquet.format.Util;
import org.apache.parquet.hadoop.CodecFactory;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.MessageTypeParser;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbResult;

/// Writes Parquet files with Parquet's own writer, as another program would, and reads results back as text.
public final class FileFixture {

    static final long DEFAULT_ROW_GROUP_BYTES = 8L << 20;
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int PAGE_BYTES = 4 * 1024;

    private FileFixture() {
    }

    /// Rewrites the footer of `file` as `change` leaves it.
    static void changeFooter(final Path file, final Consumer<FileMetaData> change) throws IOException {
        final byte[] whole = Files.readAllBytes(file);
        final int start = footerStart(whole);
        final FileMetaData footer = Util.readFileMetaData(new ByteArrayInputStream(whole, start, whole.length - start));
        change.accept(footer);
        writeWithFooter(file, Arrays.copyOf(whole, start), footer);
    }

    /// The byte the footer of a file of the bytes `whole` starts at.
    static int footerStart(final byte[] whole) {
        final int tail = whole.length - 2 * Integer.BYTES;
        return tail - ByteBuffer.wrap(whole).order(ByteOrder.LITTLE_ENDIAN).getInt(tail);
    }

    /// Overwrites `bytes` bytes of `file` from byte `from` on.
    static void overwrite(final Path file, final long from, final long bytes) throws IOException {
        try (final FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            final ByteBuffer junk = ByteBuffer.allocate(Math.toIntExact(bytes));
            Arrays.fill(junk.array(), (byte) 0xFF);
            channel.write(junk, from);
        }
    }

    /// Writes `rows` rows of the message type `schema` to `file`; `fill` sets the values of each row's group.
    public static void parquet(
            final Path file,
            final String schema,
            final int rows,
            final ObjIntConsumer<Group> fill
    ) throws IOException {
        parquet(file, schema, CompressionCodecName.UNCOMPRESSED, WriterVersion.PARQUET_1_0, DEFAULT_ROW_GROUP_BYTES,
                rows, fill);
    }

    /// As above, with a codec, a page version and the bytes of a row group.
    static void parquet(
            final Path file,
            final String schema,
            final CompressionCodecName codec,
            final WriterVersion version,
            final long rowGroupBytes,
            final int rows,
            final ObjIntConsumer<Group> fill
    ) throws IOException {
        final MessageType type = MessageTypeParser.parseMessageType(schema);
        write(writer(file, type)
                .withCompressionCodec(codec)
                .withWriterVersion(version)
                .withRowGroupSize(rowGroupBytes), type, rows, fill);
    }

    /// As the first, with no checksum in the pages, so that a page a test damages is still read.
    static void parquetWithoutChecksums(
            final Path file,
            final String schema,
            final int rows,
            final ObjIntConsumer<Group> fill
    ) throws IOException {
        final MessageType type = MessageTypeParser.parseMessageType(schema);
        write(writer(file, type).withPageWriteChecksumEnabled(false), type, rows, fill);
    }

    /// The rows of `result`, each value as text by its column's type, `null` for NULL.
    static List<String> rows(final CdbResult result) {
        final List<String> rows = new ArrayList<>(result.rowCount());
        for (int row = 0; row < result.rowCount(); row++) {
            final StringBuilder text = new StringBuilder();
            for (int column = 0; column < result.columnCount(); column++) {
                text.append(column == 0 ? "" : "|").append(value(result, row, column));
            }
            rows.add(text.toString());
        }
        return rows;
    }

    /// Writes `pages` to `file` and after them the footer: its bytes, their length in four bytes and the closing mark.
    static void writeWithFooter(final Path file, final byte[] pages, final FileMetaData footer)
            throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(pages);
        Util.writeFileMetaData(footer, out);
        out.write(ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(out.size() - pages.length)
                .array());
        out.write("PAR1".getBytes(StandardCharsets.US_ASCII));
        Files.write(file, out.toByteArray());
    }

    private static Object value(final CdbResult result, final int row, final int column) {
        return switch (result.type(column)) {
            case BOOLEAN -> result.isNull(row, column) ? "null" : result.getBoolean(row, column);
            case LONG, TIMESTAMP, TIMESTAMP_NS -> result.isNull(row, column) ? "null" : result.getLong(row, column);
            case DOUBLE -> result.isNull(row, column) ? "null" : result.getDouble(row, column);
            case SYMBOL, VARCHAR, JSON -> result.getText(row, column);
            case UUID -> result.isNull(row, column) ? "null" : result.getUuid(row, column);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.at(result, row, column);
        };
    }

    private static void write(
            final ExampleParquetWriter.Builder builder,
            final MessageType type,
            final int rows,
            final ObjIntConsumer<Group> fill
    ) throws IOException {
        final SimpleGroupFactory groups = new SimpleGroupFactory(type);
        try (final ParquetWriter<Group> writer = builder.build()) {
            for (int i = 0; i < rows; i++) {
                final Group group = groups.newGroup();
                fill.accept(group, i);
                writer.write(group);
            }
        }
    }

    private static ExampleParquetWriter.Builder writer(final Path file, final MessageType type) {
        return ExampleParquetWriter.builder(new LocalOutputFile(file))
                .withConf(new PlainParquetConfiguration())
                .withType(type)
                .withExtraMetaData(Map.of("written.by", "a test"))
                .withCodecFactory(new Codecs())
                .withPageSize(PAGE_BYTES);
    }

    // Parquet's writer has only native Snappy and Zstandard, which cdb leaves out
    private static final class Codecs implements CompressionCodecFactory {

        private final CodecFactory parquet = new CodecFactory(new PlainParquetConfiguration(), BUFFER_BYTES);

        @Override
        public BytesInputCompressor getCompressor(final CompressionCodecName codec) {
            return switch (codec) {
                case SNAPPY -> new Pure(codec, new SnappyCompressor());
                case ZSTD -> new Pure(codec, new ZstdCompressor());
                case UNCOMPRESSED, GZIP, BROTLI, LZ4, LZ4_RAW, LZO -> parquet.getCompressor(codec);
            };
        }

        @Override
        public BytesInputDecompressor getDecompressor(final CompressionCodecName codec) {
            return parquet.getDecompressor(codec);
        }

        @Override
        public void release() {
            parquet.release();
        }
    }

    private record Pure(CompressionCodecName codec, Compressor compressor)
            implements CompressionCodecFactory.BytesInputCompressor {

        @Override
        public BytesInput compress(final BytesInput bytes) throws IOException {
            final byte[] page = bytes.toInputStream().readAllBytes();
            final byte[] out = new byte[compressor.maxCompressedLength(page.length)];
            return BytesInput.from(out, 0, compressor.compress(page, 0, page.length, out, 0, out.length));
        }

        @Override
        public CompressionCodecName getCodecName() {
            return codec;
        }

        @Override
        public void release() {
        }
    }
}
