package dev.marregui.cdb.internal.parquet;

import java.io.IOException;

import org.apache.parquet.CorruptDeltaByteArrays;
import org.apache.parquet.VersionParser.ParsedVersion;
import org.apache.parquet.bytes.ByteBufferInputStream;
import org.apache.parquet.bytes.BytesUtils;
import org.apache.parquet.column.ColumnDescriptor;
import org.apache.parquet.column.Dictionary;
import org.apache.parquet.column.Encoding;
import org.apache.parquet.column.ValuesType;
import org.apache.parquet.column.page.DataPageV1;
import org.apache.parquet.column.page.DataPageV2;
import org.apache.parquet.column.page.DictionaryPage;
import org.apache.parquet.column.page.PageReader;
import org.apache.parquet.column.values.RequiresPreviousReader;
import org.apache.parquet.column.values.ValuesReader;
import org.apache.parquet.column.values.rle.RunLengthBitPackingHybridDecoder;

/**
 * The pages of one flat column in one row group, each opened with Parquet's own decoders: which rows hold a value, and
 * the decoder their values, or the codes of their dictionary, are read from in order. A caller opens the next page with
 * {@link #left}, asks {@link #isPresent} once for each row, and reads one value for each that is.
 */
final class ChunkPages {

    private final ColumnDescriptor column;
    // null for a chunk with no dictionary
    private final Dictionary dictionary;
    private final long dictionaryBytes;
    private final PageReader pages;
    // who wrote the file, null when it does not say in the usual way
    private final ParsedVersion writer;
    // true when the page's values are codes of the dictionary
    private boolean coded;
    private int left;
    // the levels of the page: of one format or the other, none in a column where no row is NULL
    private ValuesReader levelsV1;
    private RunLengthBitPackingHybridDecoder levelsV2;
    private ValuesReader values;

    ChunkPages(final ColumnDescriptor column, final PageReader pages, final ParsedVersion writer) throws IOException {
        this.column = column;
        this.pages = pages;
        this.writer = writer;
        final DictionaryPage page = pages.readDictionaryPage();
        dictionaryBytes = page == null ? 0L : page.getBytes().size();
        dictionary = page == null ? null : page.getEncoding().initDictionary(column, page);
    }

    /** The chunk's dictionary, null when it has none. */
    Dictionary dictionary() {
        return dictionary;
    }

    /** The bytes the dictionary's values take in the file, unpacked. */
    long dictionaryBytes() {
        return dictionaryBytes;
    }

    /** Whether the page's values are read as codes of the dictionary, {@code values().readValueDictionaryId()}. */
    boolean isCoded() {
        return coded;
    }

    /** Whether the next row holds a value; it does not when it is NULL. The page has a row left. */
    boolean isPresent() throws IOException {
        left--;
        if (levelsV1 != null) {
            return levelsV1.readInteger() == column.getMaxDefinitionLevel();
        }
        return levelsV2 == null || levelsV2.readInt() == column.getMaxDefinitionLevel();
    }

    /** The rows left in the page, at least one: the next page is opened when the last one has none. */
    int left() throws IOException {
        while (left <= 0) {
            switch (pages.readPage()) {
                case null -> throw new IOException("column has fewer values than its row group has rows [column="
                        + column.getPath()[0] + ']');
                case final DataPageV1 page -> open(page);
                case final DataPageV2 page -> open(page);
                default -> throw new IOException("column has a page of an unknown kind [column="
                        + column.getPath()[0] + ']');
            }
        }
        return left;
    }

    /** What the page's values are read from. */
    ValuesReader values() {
        return values;
    }

    private void open(final DataPageV1 page) throws IOException {
        final int rows = page.getValueCount();
        final ByteBufferInputStream in = page.getBytes().toInputStream();
        // a flat column repeats nothing, and its levels of that take no bytes, but the page says how they are written
        page.getRlEncoding().getValuesReader(column, ValuesType.REPETITION_LEVEL).initFromPage(rows, in);
        final ValuesReader levels = page.getDlEncoding().getValuesReader(column, ValuesType.DEFINITION_LEVEL);
        levels.initFromPage(rows, in);
        levelsV1 = column.getMaxDefinitionLevel() == 0 ? null : levels;
        levelsV2 = null;
        open(page.getValueEncoding(), in, rows);
    }

    private void open(final DataPageV2 page) throws IOException {
        levelsV1 = null;
        levelsV2 = column.getMaxDefinitionLevel() == 0 ? null : new RunLengthBitPackingHybridDecoder(
                BytesUtils.getWidthFromMaxInt(column.getMaxDefinitionLevel()),
                page.getDefinitionLevels().toInputStream());
        open(page.getDataEncoding(), page.getData().toInputStream(), page.getValueCount());
    }

    private void open(final Encoding encoding, final ByteBufferInputStream in, final int rows) throws IOException {
        final ValuesReader before = values;
        coded = encoding.usesDictionary();
        if (coded && dictionary == null) {
            throw new IOException("column has a page of codes and no dictionary [column=" + column.getPath()[0]
                    + ", encoding=" + encoding + ']');
        }
        values = coded ? encoding.getDictionaryBasedValuesReader(column, ValuesType.VALUES, dictionary)
                : encoding.getValuesReader(column, ValuesType.VALUES);
        values.initFromPage(rows, in);
        // some versions of Parquet's writer began a page with the text the page before it ended with
        if (CorruptDeltaByteArrays.requiresSequentialReads(writer, encoding)
                && values instanceof final RequiresPreviousReader sequential) {
            sequential.setPreviousReader(before);
        }
        left = rows;
    }
}
