package dev.marregui.cdb.internal.catalog;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
final class FileFixture {

    static final long DEFAULT_ROW_GROUP_BYTES = 8L << 20;
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final int PAGE_BYTES = 4 * 1024;

    private FileFixture() {
    }

    /// Writes `rows` rows of the message type `schema` to `file`; `fill` sets the values of each row's group.
    static void parquet(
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
        final SimpleGroupFactory groups = new SimpleGroupFactory(type);
        try (ParquetWriter<Group> writer = ExampleParquetWriter.builder(new LocalOutputFile(file))
                .withConf(new PlainParquetConfiguration())
                .withType(type)
                .withExtraMetaData(Map.of("written.by", "a test"))
                .withCodecFactory(new Codecs())
                .withCompressionCodec(codec)
                .withWriterVersion(version)
                .withRowGroupSize(rowGroupBytes)
                .withPageSize(PAGE_BYTES)
                .build()) {
            for (int i = 0; i < rows; i++) {
                final Group group = groups.newGroup();
                fill.accept(group, i);
                writer.write(group);
            }
        }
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

    private static Object value(final CdbResult result, final int row, final int column) {
        return switch (result.type(column)) {
            case BOOLEAN -> result.getBoolean(row, column);
            case LONG, TIMESTAMP, TIMESTAMP_NS -> result.isNull(row, column) ? "null" : result.getLong(row, column);
            case DOUBLE -> result.isNull(row, column) ? "null" : result.getDouble(row, column);
            case SYMBOL, VARCHAR, JSON -> result.getText(row, column);
            case UUID -> result.isNull(row, column) ? "null" : result.getUuid(row, column);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.at(result, row, column);
        };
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
