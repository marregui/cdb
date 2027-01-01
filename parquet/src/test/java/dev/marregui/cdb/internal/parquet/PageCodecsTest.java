package dev.marregui.cdb.internal.parquet;

import java.io.IOException;

import io.airlift.compress.zstd.ZstdCompressor;
import org.apache.parquet.bytes.BytesInput;
import org.apache.parquet.column.ColumnDescriptor;
import org.apache.parquet.column.Encoding;
import org.apache.parquet.column.page.DataPage;
import org.apache.parquet.column.page.DictionaryPage;
import org.apache.parquet.column.page.PageReadStore;
import org.apache.parquet.column.page.PageReader;
import org.apache.parquet.compression.CompressionCodecFactory.BytesInputDecompressor;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.PrimitiveType;
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName;
import org.apache.parquet.schema.Types;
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

    /// A page that is no page of its codec, or unpacks to another size than it says, is refused.
    @Test
    void aPageThatDoesNotUnpackIsRefused() throws IOException {
        final PageCodecs codecs = new PageCodecs("one.parquet", 10L * PAGE_BYTES);
        codecs.startGroup(0L);
        final BytesInput garbled = BytesInput.from(new byte[] {-1, -1, -1, -1, -1, -1, -1, -1});
        for (final CompressionCodecName codec : new CompressionCodecName[] {
                CompressionCodecName.SNAPPY, CompressionCodecName.ZSTD}) {
            assertThatThrownBy(() -> codecs.getDecompressor(codec).decompress(garbled, PAGE_BYTES))
                    .isInstanceOf(IOException.class).hasMessageContaining("cannot decompress page");
        }
        final BytesInput page = page();
        assertThatThrownBy(() -> codecs.getDecompressor(CompressionCodecName.ZSTD).decompress(page, PAGE_BYTES + 1))
                .isInstanceOf(IOException.class).hasMessageContaining("recordedBytes=1001");
    }

    /// A dictionary's values count by what they take as objects: a decimal kept as bytes also as cdb's number.
    @Test
    void aDictionaryCountsAsObjects() {
        final int values = 1_000;
        final PageCodecs codecs = new PageCodecs("names.parquet", 44L * values);
        codecs.startGroup(0L);
        final PageReadStore stored = new Dictionaries(values);
        final PrimitiveType text = Types.required(PrimitiveTypeName.BINARY).as(LogicalTypeAnnotation.stringType())
                .named("s");
        final PrimitiveType decimal = Types.required(PrimitiveTypeName.BINARY)
                .as(LogicalTypeAnnotation.decimalType(2, 30)).named("d");
        assertThat(new CountedPages(stored, codecs).getPageReader(column(text)).readDictionaryPage()).isNotNull();
        codecs.startGroup(0L);
        final PageReader decimals = new CountedPages(stored, codecs).getPageReader(column(decimal));
        assertThatThrownBy(decimals::readDictionaryPage).isInstanceOf(CdbException.class)
                .hasMessageContaining("bytes=48000");
    }

    private static ColumnDescriptor column(final PrimitiveType type) {
        return new ColumnDescriptor(new String[] {type.getName()}, type, 0, 0);
    }

    private static BytesInput page() {
        final byte[] plain = new byte[PAGE_BYTES];
        final ZstdCompressor compressor = new ZstdCompressor();
        final byte[] out = new byte[compressor.maxCompressedLength(PAGE_BYTES)];
        return BytesInput.from(out, 0, compressor.compress(plain, 0, PAGE_BYTES, out, 0, out.length));
    }

    /// Columns of no rows, each with a dictionary that says it has `values` values.
    private record Dictionaries(int values) implements PageReadStore, PageReader {

        @Override
        public PageReader getPageReader(final ColumnDescriptor column) {
            return this;
        }

        @Override
        public long getRowCount() {
            return 0L;
        }

        @Override
        public long getTotalValueCount() {
            return 0L;
        }

        @Override
        public DictionaryPage readDictionaryPage() {
            return new DictionaryPage(BytesInput.empty(), values, Encoding.PLAIN);
        }

        @Override
        public DataPage readPage() {
            return null;
        }
    }
}
