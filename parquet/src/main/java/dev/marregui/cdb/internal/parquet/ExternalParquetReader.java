package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.nio.channels.Channels;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.column.ColumnDescriptor;
import org.apache.parquet.column.ColumnReader;
import org.apache.parquet.column.impl.ColumnReadStoreImpl;
import org.apache.parquet.column.page.DataPage;
import org.apache.parquet.column.page.DictionaryPage;
import org.apache.parquet.column.page.PageReadStore;
import org.apache.parquet.column.page.PageReader;
import org.apache.parquet.column.statistics.Statistics;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.metadata.BlockMetaData;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.io.DelegatingSeekableInputStream;
import org.apache.parquet.io.InputFile;
import org.apache.parquet.io.SeekableInputStream;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName;
import org.apache.parquet.schema.Type;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.store.partition.ExternalParquet;
import dev.marregui.cdb.internal.store.partition.ExternalRows;
import dev.marregui.cdb.internal.store.partition.ExternalSchema;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/** Reads Parquet files any program wrote, one row group at a time, over the already checked open file. */
final class ExternalParquetReader implements ExternalParquet {

    // the most one read buffer takes; below the 512 KiB from which G1 allocates outside the young generation
    private static final int BUFFER_BYTES = 128 * 1024;
    // the heap a dictionary takes for each text, UUID or decimal beside its bytes: an object of 32 bytes, padded, and
    // its reference
    private static final long OBJECT_ENTRY_BYTES = 40L;
    // the part of the heap one row's texts may take: with the row group's half, and twice as much while a column's
    // array grows, a quarter is left; not measured
    private static final long ROW_SHARE = 8L;

    @Override
    public ExternalRows open(
            final ExternalFile file,
            final List<Field> fields,
            final boolean[] needed,
            final GroupFilter filter
    ) {
        final PageCodecs codecs = new PageCodecs(file.name(), maxLoadBytes());
        final ParquetFileReader reader = reader(file, codecs);
        try {
            return new Rows(file, reader, codecs, fields, needed, filter);
        } catch (final RuntimeException | Error failure) {
            close(reader, failure);
            throw failure;
        }
    }

    @Override
    public ExternalSchema schema(final ExternalFile file) {
        try (ParquetFileReader reader = reader(file, new PageCodecs(file.name(), maxLoadBytes()))) {
            final List<Field> fields = new ArrayList<>();
            final Map<String, String> unreadable = new LinkedHashMap<>();
            final Map<String, FileColumn> columns = columns(reader);
            for (final Type field : reader.getFileMetaData().getSchema().getFields()) {
                final FileColumn column = columns.get(field.getName());
                if (column == null) {
                    unreadable.put(field.getName(), FileColumn.typeName(field));
                } else {
                    fields.add(new Field(column.name(), column.type()));
                }
            }
            return timestamped(reader, fields, unreadable);
        } catch (final CdbException failure) {
            throw failure;
        } catch (final IOException | RuntimeException | OutOfMemoryError failure) {
            throw unreadable(file, failure);
        }
    }

    // a column cdb reads has one chunk, a list's under the path of its element
    private static ColumnChunkMetaData chunk(final BlockMetaData block, final String column) {
        for (final ColumnChunkMetaData chunk : block.getColumns()) {
            if (chunk.getPath().toArray()[0].equals(column)) {
                return chunk;
            }
        }
        throw new IllegalStateException("row group has no chunk of a column [column=" + column + ']');
    }

    private static void close(final ParquetFileReader reader, final Throwable failure) {
        try {
            reader.close();
        } catch (final IOException | RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    // the columns cdb can read by name; a file cdb archived gives its text columns the types they had
    private static Map<String, FileColumn> columns(final ParquetFileReader reader) {
        final Map<String, FileColumn> columns = new LinkedHashMap<>();
        final Map<String, String> metadata = reader.getFileMetaData().getKeyValueMetaData();
        final List<Type> stored = reader.getFileMetaData().getSchema().getFields();
        for (int c = 0; c < stored.size(); c++) {
            final FileColumn column = FileColumn.of(stored.get(c));
            if (column == null) {
                continue;
            }
            CdbType type = column.type();
            if (type.isText()) {
                final String recorded = metadata.get(ParquetPartitionCodec.COLUMN_TYPE + c);
                for (final CdbType known : CdbType.values()) {
                    if (known.isText() && known.name().equals(recorded)) {
                        type = known;
                    }
                }
            }
            columns.put(column.name(), type == column.type() ? column : column.as(type));
        }
        return columns;
    }

    private static long maxLoadBytes() {
        // a row group's chosen chunks and their pages may take half the heap; the rest is for what the statement builds
        return Runtime.getRuntime().maxMemory() / 2;
    }

    private static ParquetFileReader reader(final ExternalFile file, final PageCodecs codecs) {
        final ExternalFile.Opened opened = file.open();
        try {
            final ParquetReadOptions options = ParquetReadOptions.builder(new PlainParquetConfiguration())
                    .withMaxAllocationInBytes(BUFFER_BYTES)
                    .usePageChecksumVerification()
                    .withCodecFactory(codecs)
                    .build();
            return ParquetFileReader.open(new ChannelFile(opened, file.name()), options);
        } catch (final IOException | RuntimeException | Error failure) {
            try {
                opened.close();
            } catch (final IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            if (failure instanceof final Error fatal && !(fatal instanceof OutOfMemoryError)) {
                throw fatal;
            }
            throw unreadable(file, failure);
        }
    }

    // the designated timestamp of a file cdb archived, with the values its first and last row group record
    private static ExternalSchema timestamped(
            final ParquetFileReader reader,
            final List<Field> fields,
            final Map<String, String> unreadable
    ) {
        final ExternalSchema plain =
                new ExternalSchema(fields, unreadable, -1, Long.MIN_VALUE, Long.MAX_VALUE);
        final Map<String, String> metadata = reader.getFileMetaData().getKeyValueMetaData();
        final String recorded = metadata.get(ParquetPartitionCodec.TIMESTAMP_INDEX);
        if (!unreadable.isEmpty() || recorded == null
                || !ParquetPartitionCodec.FORMAT_VERSION.equals(metadata.get(ParquetPartitionCodec.FORMAT))) {
            return plain;
        }
        int index = -1;
        for (int i = 0; i < fields.size(); i++) {
            if (Integer.toString(i).equals(recorded) && fields.get(i).type().isTimestamp()) {
                index = i;
            }
        }
        if (index < 0) {
            return plain;
        }
        final List<BlockMetaData> blocks = reader.getFooter().getBlocks();
        if (blocks.isEmpty()) {
            return new ExternalSchema(fields, unreadable, index, Long.MAX_VALUE, Long.MIN_VALUE);
        }
        final String name = fields.get(index).name();
        final Statistics<?> first = chunk(blocks.getFirst(), name).getStatistics();
        final Statistics<?> last = chunk(blocks.getLast(), name).getStatistics();
        if (first == null || last == null || !(first.genericGetMin() instanceof final Long firstKey)
                || !(last.genericGetMax() instanceof final Long lastKey) || !first.hasNonNullValue()
                || !last.hasNonNullValue()) {
            return plain;
        }
        return new ExternalSchema(fields, unreadable, index, firstKey, lastKey);
    }

    // a damaged page or footer can claim any number of values, and Parquet's reader makes the array for them before
    // it reads one: the memory it does not get is the file's failure, not cdb's
    private static CdbException unreadable(final ExternalFile file, final Throwable failure) {
        return new CdbException((failure instanceof OutOfMemoryError
                ? "cannot read Parquet file that is damaged or needs more memory than cdb has [file="
                : "cannot read Parquet file [file=") + file.name() + ']', failure);
    }

    /** The checked open file as Parquet's reader takes it; closing the stream closes the file. */
    private record ChannelFile(ExternalFile.Opened opened, String name) implements InputFile {

        @Override
        public long getLength() throws IOException {
            return opened.channel().size();
        }

        @Override
        public SeekableInputStream newStream() {
            return new DelegatingSeekableInputStream(Channels.newInputStream(opened.channel())) {

                @Override
                public void close() throws IOException {
                    opened.close();
                }

                @Override
                public long getPos() throws IOException {
                    return opened.channel().position();
                }

                @Override
                public void seek(final long position) throws IOException {
                    opened.channel().position(position);
                }
            };
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /** The pages of a row group whose dictionaries are counted before the reader makes an array of their values. */
    private record CountedPages(PageReadStore pages, PageCodecs codecs) implements PageReadStore {

        @Override
        public PageReader getPageReader(final ColumnDescriptor column) {
            final PageReader stored = pages.getPageReader(column);
            final PrimitiveTypeName type = column.getPrimitiveType().getPrimitiveTypeName();
            final boolean objects = type == PrimitiveTypeName.BINARY || type == PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY;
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
                            throw new IllegalStateException("dictionary has a negative size [values=" + values
                                    + ']');
                        }
                        codecs.hold(values * (objects ? OBJECT_ENTRY_BYTES : Long.BYTES));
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

    private static final class Rows implements ExternalRows {

        private final List<BlockMetaData> blocks;
        private final PageCodecs codecs;
        // per field its column in the file, null for one that is not read
        private final FileColumn[] columns;
        private final ExternalFile file;
        private final GroupFilter filter;
        private final Json json = new Json();
        // per field its lists in the row group, null for one that is no list
        private final ListValues[] lists;
        private final ParquetFileReader reader;
        private final ColumnReader[] readers;
        private final MessageType schema;
        private int block;
        private boolean closed;
        private PageReadStore pages;
        private long remaining;

        private Rows(
                final ExternalFile file,
                final ParquetFileReader reader,
                final PageCodecs codecs,
                final List<Field> fields,
                final boolean[] needed,
                final GroupFilter filter
        ) {
            this.file = file;
            this.reader = reader;
            this.codecs = codecs;
            this.filter = filter;
            blocks = reader.getFooter().getBlocks();
            columns = new FileColumn[fields.size()];
            lists = new ListValues[columns.length];
            readers = new ColumnReader[columns.length];
            final MessageType stored = reader.getFileMetaData().getSchema();
            final List<Type> read = new ArrayList<>();
            for (final FileColumn column : columns(reader).values()) {
                for (int i = 0; i < columns.length; i++) {
                    if (needed[i] && fields.get(i).name().equalsIgnoreCase(column.name())) {
                        columns[i] = column;
                        read.add(stored.getType(column.name()));
                    }
                }
            }
            for (int i = 0; i < columns.length; i++) {
                if (needed[i] && (columns[i] == null || columns[i].type() != fields.get(i).type())) {
                    throw new CdbException("cannot find column of Parquet file [file=" + file.name() + ", column="
                            + fields.get(i).name() + ']', -1);
                }
            }
            schema = read.isEmpty() ? null : new MessageType(stored.getName(), read);
            if (schema != null) {
                reader.setRequestedSchema(schema);
            }
        }

        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                try (reader) {
                    releasePages();
                }
            }
        }

        @Override
        public boolean read(final Page page) {
            try {
                if (remaining == 0) {
                    releasePages();
                    if (block == blocks.size()) {
                        return false;
                    }
                    load(block++);
                    if (remaining == 0) {
                        // a skipped group: the caller checks its cancel before the next
                        return true;
                    }
                }
                sized(page, (int) Math.min(remaining, Page.CAPACITY));
                for (int i = 0; i < columns.length; i++) {
                    if (columns[i] != null && !isSized(columns[i])) {
                        for (int row = 0; row < page.size; row++) {
                            decode(i, page.columns[i], row);
                        }
                    }
                }
                remaining -= page.size;
                return true;
            } catch (final CdbException failure) {
                throw failure;
            } catch (final IOException | RuntimeException | OutOfMemoryError failure) {
                throw unreadable(file, failure);
            }
        }

        private static boolean isNull(final ColumnReader values) {
            return values.getCurrentDefinitionLevel() < values.getDescriptor().getMaxDefinitionLevel();
        }

        // true for a column whose value says how many bytes it is before it is read
        private static boolean isBytes(final FileColumn column) {
            return column.type().isText() || column.type() == CdbType.BINARY;
        }

        // true for a column whose values take what they hold, not a fixed size
        private static boolean isSized(final FileColumn column) {
            return isBytes(column) || column.type().isArray();
        }

        private void decode(final int field, final Vector out, final int row) {
            final ColumnReader values = readers[field];
            if (isNull(values)) {
                out.setNull(row);
            } else {
                try {
                    columns[field].read(values, out, row, json);
                } catch (final ArithmeticException | IllegalArgumentException failure) {
                    throw new CdbException("cannot read value of Parquet column [file=" + file.name() + ", column="
                            + columns[field].name() + ", type=" + columns[field].type() + ']', failure);
                }
            }
            values.consume();
        }

        // true when the statistics of the group leave no row the filter keeps
        private boolean excluded(final BlockMetaData group) {
            for (int i = 0; i < columns.length; i++) {
                // the statistics of a list are its elements'
                if (columns[i] == null || columns[i].type().isArray() || !filter.bounds(i)) {
                    continue;
                }
                final Statistics<?> statistics = chunk(group, columns[i].name()).getStatistics();
                if (statistics == null || statistics.isEmpty()) {
                    continue;
                }
                if (!statistics.hasNonNullValue()) {
                    if (statistics.isNumNullsSet() && statistics.getNumNulls() == group.getRowCount()
                            && !filter.mayMatch(i, null)) {
                        return true;
                    }
                    continue;
                }
                final Vector range = Vector.of(columns[i].type(), 2);
                if (columns[i].range(statistics, range) && !filter.mayMatch(i, range)) {
                    return true;
                }
            }
            return false;
        }

        private void load(final int index) throws IOException {
            final BlockMetaData group = blocks.get(index);
            if (group.getRowCount() < 0) {
                throw new IOException("row group has a negative row count [rows=" + group.getRowCount() + ']');
            }
            if (group.getRowCount() == 0 || excluded(group)) {
                return;
            }
            if (schema == null) {
                remaining = group.getRowCount();
                return;
            }
            long bytes = 0;
            for (final FileColumn column : columns) {
                if (column != null) {
                    final ColumnChunkMetaData chunk = chunk(group, column.name());
                    if (!PageCodecs.reads(chunk.getCodec())) {
                        throw new CdbException("cannot read Parquet column with unsupported codec [file="
                                + file.name() + ", column=" + column.name() + ", codec=" + chunk.getCodec() + ']', -1);
                    }
                    final long size = chunk.getTotalSize();
                    if (size < 0) {
                        throw new IOException("row group has a column of a negative size [column=" + column.name()
                                + ", bytes=" + size + ']');
                    }
                    // false sizes stop at the largest long, so their sum cannot turn negative and pass the limit
                    bytes += Math.min(size, Long.MAX_VALUE - bytes);
                }
            }
            if (bytes > maxLoadBytes()) {
                throw new CdbException("cannot read Parquet row group over the limit; write smaller row groups or"
                        + " give cdb more heap [file=" + file.name() + ", bytes=" + bytes + ", limitBytes="
                        + maxLoadBytes() + ']', -1);
            }
            codecs.startGroup(bytes);
            pages = reader.readRowGroup(index);
            final ColumnReadStoreImpl store = new ColumnReadStoreImpl(new CountedPages(pages, codecs),
                    ParquetPartitionCodec.NO_RECORDS, schema, reader.getFileMetaData().getCreatedBy());
            for (final ColumnDescriptor stored : schema.getColumns()) {
                final int i = field(stored.getPath()[0]);
                final boolean list = columns[i].type().isArray();
                final long values = pages.getPageReader(stored).getTotalValueCount();
                if (!list && values != group.getRowCount()) {
                    throw new IOException("row group has columns of different lengths [column=" + columns[i].name()
                            + ", values=" + values + ", rows=" + group.getRowCount() + ']');
                }
                readers[i] = store.getColumnReader(stored);
                lists[i] = list ? new ListValues(schema, readers[i], values, group.getRowCount()) : null;
            }
            remaining = group.getRowCount();
        }

        // the field read from the file's column of that name
        private int field(final String column) {
            int i = 0;
            while (columns[i] == null || !columns[i].name().equals(column)) {
                i++;
            }
            return i;
        }

        private void releasePages() {
            final PageReadStore open = pages;
            pages = null;
            Arrays.fill(lists, null);
            Arrays.fill(readers, null);
            if (open != null) {
                open.close();
            }
            codecs.startGroup(0L);
        }

        // the bytes of the texts and binaries the readers are at
        private long rowBytes() {
            long bytes = 0L;
            for (int i = 0; i < columns.length; i++) {
                if (columns[i] != null && isBytes(columns[i]) && !isNull(readers[i])) {
                    bytes += readers[i].getBinary().length();
                }
            }
            return bytes;
        }

        // the texts, binaries and lists row by row, as only their values say how many of the next max rows the page
        // takes. A dictionary repeats a long value in every row at no cost to the file, so the page alone bounds them
        private void sized(final Page page, final int max) {
            int sizedColumns = 0;
            for (final FileColumn column : columns) {
                sizedColumns += column != null && isSized(column) ? 1 : 0;
            }
            if (sizedColumns == 0) {
                page.size = max;
                return;
            }
            final long limit = Runtime.getRuntime().maxMemory() / ROW_SHARE;
            while (page.size < max && !page.isFull()) {
                final long texts = rowBytes();
                // only its elements say how long a list is, so it is read up to what the texts leave
                long bytes = texts;
                for (int i = 0; i < columns.length && bytes <= limit; i++) {
                    if (lists[i] != null) {
                        bytes += lists[i].read(page.columns[i], page.size, limit - bytes);
                    }
                }
                if (bytes > limit) {
                    throw new CdbException("cannot read row with " + (texts > limit ? "texts" : "texts and arrays")
                            + " over the limit; give cdb more heap [file=" + file.name() + ", bytes=" + bytes
                            + ", limitBytes=" + limit + ']', -1);
                }
                for (final ListValues list : lists) {
                    if (list != null && page.size < remaining - 1L) {
                        list.next();
                    }
                }
                for (int i = 0; i < columns.length; i++) {
                    if (columns[i] != null && isBytes(columns[i])) {
                        decode(i, page.columns[i], page.size);
                    }
                }
                page.size++;
            }
        }
    }
}
