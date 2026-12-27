package dev.marregui.cdb.internal.parquet;

import org.apache.parquet.column.ColumnDescriptor;
import org.apache.parquet.column.page.DataPage;
import org.apache.parquet.column.page.DictionaryPage;
import org.apache.parquet.column.page.PageReadStore;
import org.apache.parquet.column.page.PageReader;
import org.apache.parquet.schema.LogicalTypeAnnotation.DecimalLogicalTypeAnnotation;
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName;

/** The pages of a row group whose dictionaries are counted before the reader makes an array of their values. */
record CountedPages(PageReadStore pages, PageCodecs codecs) implements PageReadStore {

    // a number's place in Parquet's array of the dictionary, and in the one of cdb's values made from it
    private static final long NUMBER_ENTRY_BYTES = 2L * Long.BYTES;
    // the heap a dictionary takes for each text, UUID or decimal beside its bytes: an object of 32 bytes, padded, and
    // its reference
    private static final long OBJECT_ENTRY_BYTES = 40L;
    // that of a decimal kept as bytes, with cdb's number made from it
    private static final long DECIMAL_ENTRY_BYTES = OBJECT_ENTRY_BYTES + Double.BYTES;

    @Override
    public PageReader getPageReader(final ColumnDescriptor column) {
        final PageReader stored = pages.getPageReader(column);
        final PrimitiveTypeName type = column.getPrimitiveType().getPrimitiveTypeName();
        final long entryBytes;
        if (type != PrimitiveTypeName.BINARY && type != PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY) {
            entryBytes = NUMBER_ENTRY_BYTES;
        } else if (column.getPrimitiveType().getLogicalTypeAnnotation() instanceof DecimalLogicalTypeAnnotation) {
            entryBytes = DECIMAL_ENTRY_BYTES;
        } else {
            entryBytes = OBJECT_ENTRY_BYTES;
        }
        return new PageReader() {

            @Override
            public long getTotalValueCount() {
                return stored.getTotalValueCount();
            }

            @Override
            public DictionaryPage readDictionaryPage() {
                final DictionaryPage page = stored.readDictionaryPage();
                if (page != null) {
                    final long values = page.getDictionarySize();
                    if (values < 0L) {
                        throw new IllegalStateException("dictionary has a negative size [values=" + values + ']');
                    }
                    codecs.hold(values * entryBytes);
                }
                return page;
            }

            @Override
            public DataPage readPage() {
                return stored.readPage();
            }
        };
    }

    @Override
    public long getRowCount() {
        return pages.getRowCount();
    }
}
