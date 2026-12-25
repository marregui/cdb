package dev.marregui.cdb.internal.parquet;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.apache.hadoop.io.compress.CodecPool;
import org.apache.hadoop.util.NativeCodeLoader;
import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.column.ColumnDescriptor;
import org.apache.parquet.column.ColumnReader;
import org.apache.parquet.column.ColumnWriter;
import org.apache.parquet.column.Encoding;
import org.apache.parquet.column.EncodingStats;
import org.apache.parquet.column.ParquetProperties;
import org.apache.parquet.column.impl.ColumnReadStoreImpl;
import org.apache.parquet.column.impl.ColumnWriteStoreV1;
import org.apache.parquet.column.page.PageReadStore;
import org.apache.parquet.compression.CompressionCodecFactory;
import org.apache.parquet.compression.CompressionCodecFactory.BytesInputCompressor;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.CodecFactory;
import org.apache.parquet.hadoop.ColumnChunkPageWriteStore;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetFileWriter;
import org.apache.parquet.hadoop.metadata.BlockMetaData;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.io.OutputFile;
import org.apache.parquet.io.PositionOutputStream;
import org.apache.parquet.io.api.Binary;
import org.apache.parquet.io.api.Converter;
import org.apache.parquet.io.api.GroupConverter;
import org.apache.parquet.io.api.PrimitiveConverter;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.PrimitiveType;
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName;
import org.apache.parquet.schema.Type;
import org.apache.parquet.schema.Types;
import org.jetbrains.annotations.VisibleForTesting;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.partition.ExternalParquet;
import dev.marregui.cdb.internal.store.partition.ParquetFormat;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Vector;

/** The {@link ParquetFormat} over Apache Parquet Java, found as a service. */
public final class ParquetPartitionCodec implements ParquetFormat {
    static final String COLUMN_TYPE = "cdb.type.";
    // The schemas read are flat. Values are read directly from the column cursors.
    static final GroupConverter FLAT = new GroupConverter() {
        private final PrimitiveConverter primitive = new PrimitiveConverter() {
        };

        @Override
        public Converter getConverter(final int fieldIndex) {
            return primitive;
        }

        @Override
        public void start() {
        }

        @Override
        public void end() {
        }
    };
    static final String FORMAT = "cdb.partition.format";
    static final String FORMAT_VERSION = "1";
    static final String TIMESTAMP_INDEX = "cdb.timestamp.index";

    // Keep the logger referenced because JUL retains loggers weakly.
    private static final Logger CODEC_POOL_LOG = logger(CodecPool.class.getName(), Level.WARNING);
    private static final Logger NATIVE_LOADER_LOG = logger(NativeCodeLoader.class.getName(), Level.SEVERE);
    // Keep normal page, compression and read buffers below a 512 KiB G1 humongous allocation.
    private static final int PAGE_BYTES = 128 * 1024;
    // A conservative unbenchmarked cap on the values in a narrow page.
    private static final int PAGE_ROWS = 4_096;
    private static final String PARTITION_START = "cdb.partition.start";
    // The JFR allocation check stays below 512 KiB with this raw-value budget, except for individual wide rows.
    private static final long ROW_GROUP_BYTES = 384L * 1024;
    // A conservative unbenchmarked cap on narrow rows within a row group.
    private static final int ROW_GROUP_ROWS = 65_536;
    private static final String SCHEMA_NAME = "cdb_partition";

    /** For {@link java.util.ServiceLoader}. */
    public ParquetPartitionCodec() {
    }

    @Override
    public FileRows open(
            final Path file,
            final TableDef def,
            final long lowerBoundMicros,
            final long rows,
            final long minTimestamp,
            final long maxTimestamp,
            final ParquetPartition.Origin origin
    ) throws IOException {
        final ParquetReadOptions options = ParquetReadOptions.builder(new PlainParquetConfiguration())
                .withMaxAllocationInBytes(PAGE_BYTES)
                .usePageChecksumVerification()
                .build();
        final ParquetFileReader reader;
        try {
            reader = ParquetFileReader.open(new LocalInputFile(file), options);
        } catch (final RuntimeException failure) {
            throw new IOException("cannot read detached Parquet footer [file=" + file + ']', failure);
        }
        try {
            final MessageType stored = reader.getFileMetaData().getSchema();
            final Map<String, String> metadata = reader.getFileMetaData().getKeyValueMetaData();
            final int columns = stored.getFieldCount();
            final int tableColumns = def.columns().size();
            if (columns <= def.timestampIndex() || columns > tableColumns
                    || !metadata(def, columns, lowerBoundMicros).entrySet().stream()
                            .allMatch(entry -> Objects.equals(entry.getValue(), metadata.get(entry.getKey())))
                    || !stored.equals(schema(def, columns))) {
                throw new IOException("invalid detached Parquet schema [file=" + file + ", footerColumns=" + columns
                        + ", tableColumns=" + tableColumns + ", timestampIndex=" + def.timestampIndex() + ']');
            }
            final long footerRows = reader.getRecordCount();
            if (rows <= 0L || footerRows != rows || minTimestamp > maxTimestamp || minTimestamp == Long.MIN_VALUE
                    || Retention.floor(def.timestampMicros(minTimestamp), def.partitionBy()) != lowerBoundMicros
                    || Retention.floor(def.timestampMicros(maxTimestamp), def.partitionBy()) != lowerBoundMicros) {
                throw new IOException("invalid detached Parquet catalogue range [file=" + file
                        + ", rows=" + rows + ", footerRows=" + footerRows + ", min=" + minTimestamp
                        + ", max=" + maxTimestamp + ", lowerBoundMicros=" + lowerBoundMicros + ']');
            }
            return new FileRows(reader, file, stored, def, rows, minTimestamp, maxTimestamp, origin);
        } catch (final IOException | RuntimeException | Error failure) {
            try {
                reader.close();
            } catch (final IOException | RuntimeException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /**
     * The bytes {@code file}'s values take decoded. A column whose chunks are all plain pages, or are not text, counts
     * their uncompressed sizes as the footer records them. A text column with another encoding in any chunk (a
     * dictionary, which this codec writes for SYMBOL alone, or delta strings) is read, and its values' UTF-8 bytes
     * summed: its footer records the encoded form, which can be far below them. A SYMBOL's dictionary is what its
     * table keeps, once, so a SYMBOL column of dictionary pages counts by its footer too.
     */
    @Override
    public long decodedBytes(final Path file) throws IOException {
        final ParquetReadOptions options = ParquetReadOptions.builder(new PlainParquetConfiguration())
                .withMaxAllocationInBytes(PAGE_BYTES)
                .build();
        try (ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file), options)) {
            final MessageType schema = reader.getFileMetaData().getSchema();
            final Map<String, String> metadata = reader.getFileMetaData().getKeyValueMetaData();
            final List<BlockMetaData> blocks = reader.getFooter().getBlocks();
            final boolean[] read = new boolean[schema.getColumns().size()];
            for (final BlockMetaData block : blocks) {
                final List<ColumnChunkMetaData> chunks = block.getColumns();
                for (int c = 0; c < read.length; c++) {
                    final boolean symbol = CdbType.SYMBOL.name().equals(metadata.get(COLUMN_TYPE + c));
                    read[c] |= !sizedByFooter(chunks.get(c), symbol);
                }
            }
            long bytes = 0L;
            for (final BlockMetaData block : blocks) {
                final List<ColumnChunkMetaData> chunks = block.getColumns();
                for (int c = 0; c < read.length; c++) {
                    if (!read[c]) {
                        bytes += chunks.get(c).getTotalUncompressedSize();
                    }
                }
            }
            return bytes + valueBytes(reader, schema, read);
        } catch (final RuntimeException failure) {
            throw new IOException("cannot size detached Parquet partition [file=" + file + ']', failure);
        }
    }

    // true when the chunk's uncompressed size holds its values: not text, plain pages, or a SYMBOL's dictionary; read
    // from the data pages' encodings, as the chunk's own list holds the levels' too (BIT_PACKED in every file this
    // codec writes); a footer without them, from an older writer, lists the chunk's and is read when it has more
    private static boolean sizedByFooter(final ColumnChunkMetaData chunk, final boolean symbol) {
        if (chunk.getPrimitiveType().getPrimitiveTypeName() != PrimitiveTypeName.BINARY) {
            return true;
        }
        final EncodingStats stats = chunk.getEncodingStats();
        final Set<Encoding> encodings = stats == null ? chunk.getEncodings() : stats.getDataEncodings();
        for (final Encoding encoding : encodings) {
            final boolean plain = encoding == Encoding.PLAIN || encoding == Encoding.RLE;
            if (!plain && !(symbol && encoding.usesDictionary())) {
                return false;
            }
        }
        return true;
    }

    // the UTF-8 bytes of the values of the columns read marks, every row group read for them alone
    private static long valueBytes(final ParquetFileReader reader, final MessageType schema, final boolean[] read)
            throws IOException {
        final List<Type> fields = new ArrayList<>();
        for (int c = 0; c < read.length; c++) {
            if (read[c]) {
                fields.add(schema.getType(c));
            }
        }
        if (fields.isEmpty()) {
            return 0L;
        }
        final MessageType projection = new MessageType(schema.getName(), fields);
        reader.setRequestedSchema(projection);
        final String createdBy = reader.getFileMetaData().getCreatedBy();
        long bytes = 0L;
        PageReadStore next;
        while ((next = reader.readNextRowGroup()) != null) {
            try (PageReadStore pages = next) {
                final ColumnReadStoreImpl store = new ColumnReadStoreImpl(pages, FLAT, projection, createdBy);
                for (final ColumnDescriptor descriptor : projection.getColumns()) {
                    final ColumnReader column = store.getColumnReader(descriptor);
                    final int defined = descriptor.getMaxDefinitionLevel();
                    for (long left = pages.getPageReader(descriptor).getTotalValueCount(); left > 0L; left--) {
                        if (column.getCurrentDefinitionLevel() == defined) {
                            bytes += column.getBinary().length();
                        }
                        column.consume();
                    }
                }
            }
        }
        return bytes;
    }

    @Override
    public ExternalParquet external() {
        return new ExternalParquetReader();
    }

    @Override
    public void write(final Path file, final TableDef def, final PartitionReader source) throws IOException {
        write(file, def, source, new LocalOutputFile(file));
    }

    /** The supplied output must create {@code file}, which the round-trip check reopens. */
    @VisibleForTesting
    void write(
            final Path file,
            final TableDef def,
            final PartitionReader source,
            final OutputFile output
    ) throws IOException {
        final int columns = def.columns().size();
        final MessageType schema = schema(def, columns);
        final SourceRows input = new SourceRows(def, source);
        final ParquetProperties.Builder builder = ParquetProperties.builder()
                .withPageSize(PAGE_BYTES)
                .withPageRowCountLimit(PAGE_ROWS)
                .withMinRowCountForPageSizeCheck(1)
                .withMaxRowCountForPageSizeCheck(1)
                .withPageWriteChecksumEnabled(true)
                .withDictionaryEncoding(false);
        for (final ColumnDef column : def.columns()) {
            if (column.type() == CdbType.SYMBOL) {
                builder.withDictionaryEncoding(column.name(), true);
            }
            if (column.type().isVarchar() || column.type() == CdbType.SYMBOL) {
                // Parquet can retain full text bounds from every page, even when their compressed pages are small.
                builder.withStatisticsEnabled(column.name(), false);
            }
        }
        writeColumns(output, schema, builder.build(), input, metadata(def, columns, source.lowerBound()));
        try (final FileRows actual = open(file, def, source.lowerBound(), source.rowCount(), source.minTimestamp(),
                source.maxTimestamp(), ParquetPartition.Origin.CDB)) {
            long row = 0;
            long nextGroup = 0;
            while (actual.next()) {
                if (row == nextGroup) {
                    input.resetText();
                    nextGroup = row + actual.groupRemaining + 1L;
                }
                for (int c = 0; c < columns; c++) {
                    if (!input.matches(actual, c, row)) {
                        throw new IOException("detached Parquet round trip changed a value [file=" + file
                                + ", row=" + row + ", column=" + def.columns().get(c).name() + ']');
                    }
                }
                row++;
            }
        }
    }

    private static void writeColumns(
            final OutputFile output,
            final MessageType schema,
            final ParquetProperties properties,
            final SourceRows input,
            final Map<String, String> metadata
    ) throws IOException {
        final List<ColumnDescriptor> descriptors = schema.getColumns();
        final ColumnWriter[] columns = new ColumnWriter[descriptors.size()];
        final CompressionCodecFactory codecs = new CodecFactory(new PlainParquetConfiguration(), PAGE_BYTES);
        try (final Closeable _ = codecs::release;
             final OwnedOutput owned = new OwnedOutput(output);
             final ParquetFileWriter writer = new ParquetFileWriter(owned, schema,
                     ParquetFileWriter.Mode.CREATE, ROW_GROUP_BYTES, 0, null, properties)) {
            final BytesInputCompressor gzip = codecs.getCompressor(CompressionCodecName.GZIP);
            writer.start();
            long row = 0L;
            int ordinal = 0;
            while (row < input.source.rowCount()) {
                try (final ColumnChunkPageWriteStore pages = ColumnChunkPageWriteStore.builder()
                             .withSchema(schema)
                             .withAllocator(properties.getAllocator())
                             .withCompressorProvider(_ -> gzip)
                             .withColumnIndexTruncateLength(properties.getColumnIndexTruncateLength())
                             .withPageWriteChecksumEnabled(true)
                             .withRowGroupOrdinal(ordinal++)
                             .build();
                     final ColumnWriteStoreV1 store = new ColumnWriteStoreV1(schema, pages, properties)) {
                    for (int c = 0; c < columns.length; c++) {
                        columns[c] = store.getColumnWriter(descriptors.get(c));
                    }
                    final long start = row;
                    long bytes = 0L;
                    input.resetText();
                    do {
                        for (int c = 0; c < columns.length; c++) {
                            bytes += input.append(columns[c], c, row, descriptors.get(c).getMaxDefinitionLevel());
                        }
                        store.endRecord();
                        row++;
                    } while (row < input.source.rowCount() && bytes < ROW_GROUP_BYTES && row - start < ROW_GROUP_ROWS);
                    writer.startBlock(row - start);
                    store.flush();
                    pages.flushToFileWriter(writer);
                    writer.endBlock();
                }
            }
            writer.end(metadata);
        }
    }

    private static Logger logger(final String name, final Level level) {
        final Logger log = Logger.getLogger(name);
        log.setLevel(level);
        return log;
    }

    private static Map<String, String> metadata(final TableDef def, final int columns, final long lowerBoundMicros) {
        final Map<String, String> metadata = new HashMap<>();
        metadata.put(FORMAT, FORMAT_VERSION);
        metadata.put(PARTITION_START, Long.toString(lowerBoundMicros));
        metadata.put(TIMESTAMP_INDEX, Integer.toString(def.timestampIndex()));
        for (int c = 0; c < columns; c++) {
            metadata.put(COLUMN_TYPE + c, def.columns().get(c).type().name());
        }
        return metadata;
    }

    private static MessageType schema(final TableDef def, final int columns) {
        final List<Type> fields = new ArrayList<>(columns);
        for (int c = 0; c < columns; c++) {
            final ColumnDef column = def.columns().get(c);
            final Type.Repetition repetition = c == def.timestampIndex() || column.type() == CdbType.BOOLEAN
                    ? Type.Repetition.REQUIRED : Type.Repetition.OPTIONAL;
            final PrimitiveTypeName physical = switch (column.type()) {
                case BOOLEAN -> PrimitiveTypeName.BOOLEAN;
                case LONG, TIMESTAMP, TIMESTAMP_NS -> PrimitiveTypeName.INT64;
                case DOUBLE -> PrimitiveTypeName.DOUBLE;
                case SYMBOL, VARCHAR, JSON -> PrimitiveTypeName.BINARY;
                case UUID -> PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY;
            };
            final Types.PrimitiveBuilder<PrimitiveType> field = Types.primitive(physical, repetition);
            switch (column.type()) {
                case TIMESTAMP -> field.as(LogicalTypeAnnotation.timestampType(true,
                        LogicalTypeAnnotation.TimeUnit.MICROS));
                case TIMESTAMP_NS -> field.as(LogicalTypeAnnotation.timestampType(true,
                        LogicalTypeAnnotation.TimeUnit.NANOS));
                case SYMBOL, VARCHAR -> field.as(LogicalTypeAnnotation.stringType());
                case JSON -> field.as(LogicalTypeAnnotation.jsonType());
                case UUID -> field.length(Uuids.BYTES).as(LogicalTypeAnnotation.uuidType());
                case BOOLEAN, LONG, DOUBLE -> {
                }
            }
            fields.add(field.named(column.name()));
        }
        return new MessageType(SCHEMA_NAME, fields);
    }

    /** Retains the stream because Parquet skips closing it after a file-writing failure. */
    private static final class OwnedOutput extends PositionOutputStream implements OutputFile {
        private final OutputFile file;
        private PositionOutputStream stream;

        private OwnedOutput(final OutputFile file) {
            this.file = file;
        }

        @Override
        public PositionOutputStream create(final long blockSizeHint) throws IOException {
            checkAvailable();
            stream = file.create(blockSizeHint);
            return this;
        }

        @Override
        public PositionOutputStream createOrOverwrite(final long blockSizeHint) throws IOException {
            checkAvailable();
            stream = file.createOrOverwrite(blockSizeHint);
            return this;
        }

        @Override
        public boolean supportsBlockSize() {
            return file.supportsBlockSize();
        }

        @Override
        public long defaultBlockSize() {
            return file.defaultBlockSize();
        }

        @Override
        public String getPath() {
            return file.getPath();
        }

        @Override
        public long getPos() throws IOException {
            return stream.getPos();
        }

        @Override
        public void write(final int value) throws IOException {
            stream.write(value);
        }

        @Override
        public void write(final byte[] values, final int offset, final int length) throws IOException {
            stream.write(values, offset, length);
        }

        @Override
        public void flush() throws IOException {
            stream.flush();
        }

        @Override
        public void close() throws IOException {
            final PositionOutputStream opened = stream;
            stream = null;
            if (opened != null) {
                opened.close();
            }
        }

        private void checkAvailable() {
            if (stream != null) {
                throw new IllegalStateException("Parquet output stream is already open [file=" + file.getPath() + ']');
            }
        }
    }

    private static final class FileRows implements Rows {
        private final ColumnReader[] columns;
        private final Path file;
        private final List<ColumnDef> definitions;
        private final int[] jsonColumns;
        private final Json json = new Json();
        private final long maxTimestamp;
        private final long minTimestamp;
        private final ParquetFileReader reader;
        private final long rows;
        private final MessageType schema;
        private final int timestamp;
        private boolean closed;
        private long groupRemaining;
        private PageReadStore pages;
        private long previousTimestamp;
        private long seen;

        private FileRows(
                final ParquetFileReader reader,
                final Path file,
                final MessageType schema,
                final TableDef def,
                final long rows,
                final long minTimestamp,
                final long maxTimestamp,
                final ParquetPartition.Origin origin
        ) {
            this.reader = reader;
            this.file = file;
            this.schema = schema;
            this.columns = new ColumnReader[schema.getFieldCount()];
            this.definitions = def.columns();
            this.jsonColumns = origin == ParquetPartition.Origin.IMPORTED
                    ? jsonColumns(definitions, columns.length)
                    : new int[0];
            this.timestamp = def.timestampIndex();
            this.rows = rows;
            this.minTimestamp = minTimestamp;
            this.maxTimestamp = maxTimestamp;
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
        public boolean booleanValue(final int column) {
            return hasValue(column) && columns[column].getBoolean();
        }

        @Override
        public int columnCount() {
            return columns.length;
        }

        @Override
        public double doubleValue(final int column) {
            return hasValue(column) ? columns[column].getDouble() : Double.NaN;
        }

        @Override
        public long longValue(final int column) {
            return hasValue(column) ? columns[column].getLong() : Long.MIN_VALUE;
        }

        @Override
        public boolean next() throws IOException {
            if (closed) {
                throw new IllegalStateException("detached Parquet reader is closed");
            }
            try {
                return advance();
            } catch (final RuntimeException failure) {
                throw new IOException("cannot decode detached Parquet partition [file=" + file + ", row=" + seen
                        + ']', failure);
            }
        }

        @Override
        public String textValue(final int column) {
            final Binary value = binaryValue(column);
            return value == null ? null : value.toStringUsingUTF8();
        }

        @Override
        public long uuidHigh(final int column) {
            return uuidHalf(column, 0);
        }

        @Override
        public long uuidLow(final int column) {
            return uuidHalf(column, Long.BYTES);
        }

        private Binary binaryValue(final int column) {
            return hasValue(column) ? columns[column].getBinary() : null;
        }

        // Parquet stores a UUID's bytes in the order of its text, the high half first
        private long uuidHalf(final int column, final int offset) {
            final Binary value = binaryValue(column);
            if (value == null) {
                return Uuids.NULL_HALF;
            }
            final ByteBuffer bytes = value.toByteBuffer();
            return bytes.order(ByteOrder.BIG_ENDIAN).getLong(bytes.position() + offset);
        }

        private static int[] jsonColumns(final List<ColumnDef> definitions, final int storedColumns) {
            final int[] indexes = new int[storedColumns];
            int size = 0;
            for (int c = 0; c < storedColumns; c++) {
                if (definitions.get(c).type() == CdbType.JSON) {
                    indexes[size++] = c;
                }
            }
            return Arrays.copyOf(indexes, size);
        }

        private void checkJson() throws IOException {
            for (final int c : jsonColumns) {
                final Binary binary = binaryValue(c);
                if (binary == null) {
                    continue;
                }
                final byte[] utf8 = binary.getBytesUnsafe();
                final ColumnDef column = definitions.get(c);
                // Pending schemas preserve archived history, as they do for a native partition.
                final JsonSchema rules = column.pending() ? null : column.schema();
                if (rules == null) {
                    final int invalid = json.invalidAt(utf8, 0, utf8.length);
                    if (invalid != Json.VALID) {
                        throw new IOException("refuse invalid detached Parquet JSON [file=" + file + ", row=" + seen
                                + ", column=" + column.name() + ", at=" + invalid + ']');
                    }
                    continue;
                }
                final String violation = rules.violation(json, utf8, 0, utf8.length);
                if (violation != null) {
                    throw new IOException("refuse detached Parquet JSON value [file=" + file + ", row=" + seen
                            + ", column=" + column.name() + ", violation=" + violation + ']');
                }
            }
        }

        private boolean advance() throws IOException {
            if (pages != null) {
                for (final ColumnReader column : columns) {
                    if (column.getCurrentDefinitionLevel() == column.getDescriptor().getMaxDefinitionLevel()) {
                        // The caller can skip columns, for example when it verifies an archive during backup.
                        column.skip();
                    }
                    if (groupRemaining > 0L) {
                        column.consume();
                    }
                }
            }
            if (groupRemaining == 0L) {
                releasePages();
                pages = reader.readNextRowGroup();
                if (pages == null) {
                    if (seen != rows || previousTimestamp != maxTimestamp) {
                        throw invalidRows(previousTimestamp);
                    }
                    return false;
                }
                groupRemaining = pages.getRowCount();
                if (groupRemaining <= 0L || groupRemaining > rows - seen) {
                    throw new IOException("invalid detached Parquet row group [file=" + file + ", row=" + seen
                            + ", groupRows=" + groupRemaining + ", remainingRows=" + (rows - seen) + ']');
                }
                final ColumnReadStoreImpl store = new ColumnReadStoreImpl(pages, FLAT, schema,
                        reader.getFileMetaData().getCreatedBy());
                final List<ColumnDescriptor> descriptors = schema.getColumns();
                for (int c = 0; c < columns.length; c++) {
                    final ColumnDescriptor descriptor = descriptors.get(c);
                    final long values = pages.getPageReader(descriptor).getTotalValueCount();
                    if (values != groupRemaining) {
                        throw new IOException("invalid detached Parquet column length [file=" + file + ", column="
                                + schema.getFieldName(c) + ", values=" + values + ", expected=" + groupRemaining + ']');
                    }
                    columns[c] = store.getColumnReader(descriptor);
                }
            }
            final long rowTimestamp = longValue(timestamp);
            if (rowTimestamp == Long.MIN_VALUE
                    || (seen == 0L ? rowTimestamp != minTimestamp : rowTimestamp < previousTimestamp)
                    || rowTimestamp > maxTimestamp) {
                throw invalidRows(rowTimestamp);
            }
            checkJson();
            groupRemaining--;
            previousTimestamp = rowTimestamp;
            seen++;
            return true;
        }

        private boolean hasValue(final int column) {
            if (column >= columns.length) {
                return false;
            }
            final ColumnReader value = columns[column];
            return value.getCurrentDefinitionLevel() == value.getDescriptor().getMaxDefinitionLevel();
        }

        private IOException invalidRows(final long actual) {
            return new IOException("invalid detached Parquet rows [file=" + file + ", row=" + seen
                    + ", expectedRows=" + rows + ", actual=" + actual + ", previous=" + previousTimestamp + ", min="
                    + minTimestamp + ", max=" + maxTimestamp + ']');
        }

        private void releasePages() {
            Arrays.fill(columns, null);
            final PageReadStore current = pages;
            pages = null;
            if (current != null) {
                current.close();
            }
        }
    }

    private static final class SourceRows {
        // Avoid re-encoding common symbols without retaining a partition's whole symbol dictionary.
        private static final int CACHEABLE_SYMBOL_CHARS = 128;
        private static final int CACHED_SYMBOLS = 1_024;

        private final boolean[] booleans = new boolean[1];
        private final List<ColumnDef> columns;
        private final double[] doubles = new double[1];
        private final long[] longs = new long[1];
        private final PartitionReader source;
        private final Map<String, Binary> symbols = new HashMap<>();
        private final String[] texts = new String[1];
        private final byte[] uuid = new byte[Uuids.BYTES];
        private final ByteBuffer uuidBytes = ByteBuffer.wrap(uuid);
        private final long[] uuidHalves = new long[2];
        private final Vector[] utf8;

        private SourceRows(final TableDef def, final PartitionReader source) {
            this.columns = def.columns();
            this.source = source;
            this.utf8 = new Vector[columns.size()];
        }

        // A vector appends UTF-8 bytes when written again. Its retained bytes belong to one row group.
        private void resetText() {
            for (int c = 0; c < columns.size(); c++) {
                final CdbType type = columns.get(c).type();
                if (type.isVarchar()) {
                    utf8[c] = Vector.of(type, 1);
                }
            }
        }

        private int append(final ColumnWriter column, final int c, final long row, final int defined) {
            read(c, row);
            return switch (columns.get(c).type()) {
                case BOOLEAN -> {
                    column.write(booleans[0], 0, defined);
                    yield 1;
                }
                case DOUBLE -> {
                    if (!Double.isNaN(doubles[0])) {
                        column.write(doubles[0], 0, defined);
                    } else {
                        column.writeNull(0, 0);
                    }
                    yield Double.BYTES;
                }
                case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                    if (longs[0] != Long.MIN_VALUE) {
                        column.write(longs[0], 0, defined);
                    } else {
                        column.writeNull(0, 0);
                    }
                    yield Long.BYTES;
                }
                case SYMBOL, VARCHAR, JSON -> {
                    final Binary binary = binary(c, row);
                    if (binary == null) {
                        column.writeNull(0, 0);
                        yield 1;
                    }
                    column.write(binary, 0, defined);
                    yield binary.length() + Integer.BYTES;
                }
                case UUID -> {
                    if (Uuids.isNull(uuidHalves[0], uuidHalves[1])) {
                        column.writeNull(0, 0);
                    } else {
                        uuidBytes.putLong(0, uuidHalves[0]).putLong(Long.BYTES, uuidHalves[1]);
                        column.write(Binary.fromReusedByteArray(uuid), 0, defined);
                    }
                    yield Uuids.BYTES;
                }
            };
        }

        private boolean matches(final FileRows actual, final int c, final long row) {
            read(c, row);
            return switch (columns.get(c).type()) {
                case BOOLEAN -> booleans[0] == actual.booleanValue(c);
                case DOUBLE -> Double.doubleToLongBits(doubles[0]) == Double.doubleToLongBits(actual.doubleValue(c));
                case LONG, TIMESTAMP, TIMESTAMP_NS -> longs[0] == actual.longValue(c);
                case SYMBOL, VARCHAR, JSON -> {
                    final Binary expected = binary(c, row);
                    final Binary archived = actual.binaryValue(c);
                    yield expected == null ? archived == null : archived != null && expected.equals(archived);
                }
                case UUID -> uuidHalves[0] == actual.uuidHigh(c) && uuidHalves[1] == actual.uuidLow(c);
            };
        }

        private Binary binary(final int c, final long row) {
            final Vector vector = utf8[c];
            if (vector != null) {
                source.read(c, row, 1, vector, 0);
                return vector.isNull(0) ? null : Binary.fromReusedByteArray(vector.utf8(0), vector.utf8Start(0),
                        vector.utf8Length(0));
            }
            source.texts(c, row, 1, texts);
            final String text = texts[0];
            if (text == null) {
                return null;
            }
            final Binary cached = symbols.get(text);
            if (cached != null) {
                return cached;
            }
            final Binary encoded = Binary.fromString(text);
            if (text.length() <= CACHEABLE_SYMBOL_CHARS && symbols.size() < CACHED_SYMBOLS) {
                symbols.put(text, encoded);
            }
            return encoded;
        }

        private void read(final int c, final long row) {
            switch (columns.get(c).type()) {
                case BOOLEAN -> source.booleans(c, row, 1, booleans);
                case DOUBLE -> source.doubles(c, row, 1, doubles);
                case LONG, TIMESTAMP, TIMESTAMP_NS -> source.longs(c, row, 1, longs);
                case UUID -> source.uuids(c, row, 1, uuidHalves);
                case SYMBOL, VARCHAR, JSON -> {
                }
            }
        }
    }
}
