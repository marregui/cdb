package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.nio.ByteBuffer;

import io.airlift.compress.Decompressor;
import io.airlift.compress.MalformedInputException;
import io.airlift.compress.snappy.SnappyDecompressor;
import io.airlift.compress.zstd.ZstdDecompressor;
import org.apache.parquet.bytes.BytesInput;
import org.apache.parquet.compression.CompressionCodecFactory;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.CodecFactory;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.partition.ExternalParquet.GroupMemory;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * Decompresses pages without native code: Snappy and Zstandard by a Java decoder, the others by Parquet's own. A page
 * says how many bytes it decompresses to; a page that would take the row group being read past {@code maxGroupBytes} is
 * refused before they are allocated. Used by one thread at a time.
 */
final class PageCodecs implements CompressionCodecFactory {

    // the buffer Parquet's own codecs copy with; the size of the pages cdb writes
    private static final int BUFFER_BYTES = 128 * 1024;

    private final String file;
    private final long maxGroupBytes;
    // where the row group being read is counted
    private final GroupMemory memory;
    private final CodecFactory parquet = new CodecFactory(new PlainParquetConfiguration(), BUFFER_BYTES);
    // what the row group being read takes: its loaded chunks and the pages of each column alive at once
    private long groupBytes;

    /** The codecs that read {@code file}, as messages name it, the group counted in the query's memory. */
    PageCodecs(final String file, final long maxGroupBytes) {
        this(file, maxGroupBytes, QueryMemory.hold()::set);
    }

    /** The codecs that read {@code file}, the group counted in {@code memory}. */
    PageCodecs(final String file, final long maxGroupBytes, final GroupMemory memory) {
        this.file = file;
        this.maxGroupBytes = maxGroupBytes;
        this.memory = memory;
    }

    @Override
    public BytesInputCompressor getCompressor(final CompressionCodecName codec) {
        throw new UnsupportedOperationException("cannot compress with a reader's codecs");
    }

    @Override
    public BytesInputDecompressor getDecompressor(final CompressionCodecName codec) {
        return switch (codec) {
            // its pages are the loaded chunk itself
            case UNCOMPRESSED -> parquet.getDecompressor(codec);
            case GZIP -> new Bounded(parquet.getDecompressor(codec));
            case SNAPPY -> new Bounded(new Pure(new SnappyDecompressor()));
            case ZSTD -> new Bounded(new Pure(new ZstdDecompressor()));
            case BROTLI, LZ4, LZ4_RAW, LZO ->
                    throw new UnsupportedOperationException("cannot decompress Parquet codec [codec=" + codec + ']');
        };
    }

    @Override
    public void release() {
        parquet.release();
    }

    /** Counts {@code bytes} more for the row group being read; past the limit it is refused. */
    void hold(final long bytes) {
        if (groupBytes + bytes > maxGroupBytes) {
            throw new CdbException("cannot unpack Parquet row group over the limit; write smaller pages or give cdb"
                    + " more heap [file=" + file + ", bytes=" + (groupBytes + bytes) + ", limitBytes="
                    + maxGroupBytes + ']', -1);
        }
        groupBytes += bytes;
        memory.set(groupBytes);
    }

    /** Whether this can decompress {@code codec}. */
    static boolean reads(final CompressionCodecName codec) {
        return switch (codec) {
            case UNCOMPRESSED, GZIP, SNAPPY, ZSTD -> true;
            case BROTLI, LZ4, LZ4_RAW, LZO -> false;
        };
    }

    /** Starts counting for a row group whose chunks take {@code loadedBytes} as they are stored. */
    void startGroup(final long loadedBytes) {
        groupBytes = loadedBytes;
        memory.set(loadedBytes);
    }

    /** One column's chunk in one row group: Parquet's reader asks for a decompressor for each. */
    private final class Bounded implements BytesInputDecompressor {

        private final BytesInputDecompressor codec;
        // the first page is the dictionary where there is one, alive to the end of the chunk
        private long firstBytes = -1L;
        private long largestBytes;

        private Bounded(final BytesInputDecompressor codec) {
            this.codec = codec;
        }

        @Override
        public BytesInput decompress(final BytesInput bytes, final int decompressedSize) throws IOException {
            check(decompressedSize);
            return codec.decompress(bytes, decompressedSize);
        }

        @Override
        public void decompress(
                final ByteBuffer input,
                final int compressedSize,
                final ByteBuffer output,
                final int decompressedSize
        ) throws IOException {
            check(decompressedSize);
            codec.decompress(input, compressedSize, output, decompressedSize);
        }

        @Override
        public void release() {
            codec.release();
        }

        private void check(final int bytes) throws IOException {
            final long more = firstBytes < 0L ? bytes : Math.max(0L, bytes - largestBytes);
            if (bytes < 0) {
                throw new IOException("cannot decompress page to a negative size [bytes=" + bytes + ']');
            }
            hold(more);
            if (firstBytes < 0L) {
                firstBytes = bytes;
            } else {
                largestBytes = Math.max(largestBytes, bytes);
            }
        }
    }

    private record Pure(Decompressor decoder) implements BytesInputDecompressor {

        @Override
        public BytesInput decompress(final BytesInput bytes, final int decompressedSize) throws IOException {
            return BytesInput.from(decode(bytes.toInputStream().readAllBytes(), decompressedSize));
        }

        @Override
        public void decompress(
                final ByteBuffer input,
                final int compressedSize,
                final ByteBuffer output,
                final int decompressedSize
        ) throws IOException {
            final byte[] compressed = new byte[compressedSize];
            input.get(compressed);
            output.put(decode(compressed, decompressedSize));
        }

        @Override
        public void release() {
        }

        private byte[] decode(final byte[] compressed, final int size) throws IOException {
            final byte[] page = new byte[size];
            final int written;
            try {
                written = decoder.decompress(compressed, 0, compressed.length, page, 0, size);
            } catch (final MalformedInputException | IllegalArgumentException | IndexOutOfBoundsException failure) {
                throw new IOException("cannot decompress page [compressedBytes=" + compressed.length + ']', failure);
            }
            if (written != size) {
                throw new IOException("cannot decompress page to its recorded size [bytes=" + written
                        + ", recordedBytes=" + size + ']');
            }
            return page;
        }
    }
}
