package dev.marregui.cdb.internal.parquet;

import java.io.IOException;

import io.airlift.compress.zstd.ZstdCompressor;
import org.apache.parquet.bytes.BytesInput;
import org.apache.parquet.compression.CompressionCodecFactory.BytesInputDecompressor;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The pages of one row group share a limit, whatever each of them says it holds.
class PageCodecsTest {

    private static final int PAGE_BYTES = 1_000;

    /// Each column keeps its first page, which may be its dictionary, and its largest later one; many pages of a column
    /// count once, one more column is refused with the file's name, and the next row group starts from nothing.
    @Test
    void theColumnsOfARowGroupShareTheLimit() throws IOException {
        final PageCodecs codecs = new PageCodecs("wide.parquet", 10L * PAGE_BYTES);
        final BytesInput page = page();
        for (int group = 0; group < 2; group++) {
            codecs.startGroup(PAGE_BYTES);
            for (int c = 0; c < 4; c++) {
                final BytesInputDecompressor column = codecs.getDecompressor(CompressionCodecName.ZSTD);
                for (int i = 0; i < 20; i++) {
                    assertThat(column.decompress(page, PAGE_BYTES).size()).isEqualTo(PAGE_BYTES);
                }
            }
            final BytesInputDecompressor fifth = codecs.getDecompressor(CompressionCodecName.ZSTD);
            fifth.decompress(page, PAGE_BYTES);
            assertThatThrownBy(() -> fifth.decompress(page, PAGE_BYTES)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("file=wide.parquet, bytes=11000, limitBytes=10000");
        }
    }

    /// A page is refused by the size it says, before anything is allocated for it.
    @Test
    void aPageOfAnImpossibleSizeIsRefused() throws IOException {
        final PageCodecs codecs = new PageCodecs("one.parquet", 10L * PAGE_BYTES);
        codecs.startGroup(0L);
        final BytesInputDecompressor column = codecs.getDecompressor(CompressionCodecName.ZSTD);
        final BytesInput page = page();
        assertThatThrownBy(() -> column.decompress(page, Integer.MAX_VALUE)).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> column.decompress(page, -1)).isInstanceOf(IOException.class);
    }

    private static BytesInput page() {
        final byte[] plain = new byte[PAGE_BYTES];
        final ZstdCompressor compressor = new ZstdCompressor();
        final byte[] out = new byte[compressor.maxCompressedLength(PAGE_BYTES)];
        return BytesInput.from(out, 0, compressor.compress(plain, 0, PAGE_BYTES, out, 0, out.length));
    }
}
