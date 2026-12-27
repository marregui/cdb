package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.column.statistics.Statistics;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.metadata.BlockMetaData;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.hadoop.metadata.ParquetMetadata;
import org.apache.parquet.schema.Type;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.store.partition.ExternalParquet;
import dev.marregui.cdb.internal.store.partition.ExternalSchema;
import dev.marregui.cdb.internal.vector.Field;

/** Reads Parquet files any program wrote, one row group at a time, over the already checked open file. */
final class ExternalParquetReader implements ExternalParquet {

    // the most one read buffer takes; below the 512 KiB from which G1 allocates outside the young generation
    private static final int BUFFER_BYTES = 128 * 1024;

    /** The chunk of {@code column}: a column cdb reads has one, a list's under the path of its element. */
    static ColumnChunkMetaData chunk(final BlockMetaData block, final String column) {
        for (final ColumnChunkMetaData chunk : block.getColumns()) {
            if (chunk.getPath().toArray()[0].equals(column)) {
                return chunk;
            }
        }
        throw new IllegalStateException("row group has no chunk of a column [column=" + column + ']');
    }

    /** The columns cdb can read by name; a file cdb archived gives its text columns the types they had. */
    static Map<String, FileColumn> columns(final ParquetMetadata footer) {
        final Map<String, FileColumn> columns = new LinkedHashMap<>();
        final Map<String, String> metadata = footer.getFileMetaData().getKeyValueMetaData();
        final List<Type> stored = footer.getFileMetaData().getSchema().getFields();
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

    /**
     * The most bytes the chosen chunks and the pages of a row group may take: half the heap, the rest is for what the
     * statement builds.
     */
    static long maxLoadBytes() {
        return Runtime.getRuntime().maxMemory() / 2;
    }

    @Override
    public Groups open(
            final ExternalFile file,
            final List<Field> fields,
            final boolean[] needed,
            final boolean[] keyed,
            final GroupFilter filter
    ) {
        final ChannelFile input = new ChannelFile(file.open(), file.name());
        try {
            return new FileGroups(file, input, footer(file, input), fields, needed, keyed, filter);
        } catch (final RuntimeException | Error failure) {
            try {
                input.close();
            } catch (final IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** How a file is read, its pages unpacked by {@code codecs}. */
    static ParquetReadOptions options(final PageCodecs codecs) {
        return ParquetReadOptions.builder(new PlainParquetConfiguration())
                .withMaxAllocationInBytes(BUFFER_BYTES)
                .usePageChecksumVerification()
                .withCodecFactory(codecs)
                .build();
    }

    @Override
    public ExternalSchema schema(final ExternalFile file) {
        try (final ChannelFile input = new ChannelFile(file.open(), file.name())) {
            final ParquetMetadata footer = footer(file, input);
            final List<Field> fields = new ArrayList<>();
            final Map<String, String> unreadable = new LinkedHashMap<>();
            final Map<String, FileColumn> columns = columns(footer);
            for (final Type field : footer.getFileMetaData().getSchema().getFields()) {
                final FileColumn column = columns.get(field.getName());
                if (column == null) {
                    unreadable.put(field.getName(), FileColumn.typeName(field));
                } else {
                    fields.add(new Field(column.name(), column.type()));
                }
            }
            return timestamped(footer, fields, unreadable);
        } catch (final CdbException failure) {
            throw failure;
        } catch (final IOException | RuntimeException | OutOfMemoryError failure) {
            throw unreadable(file, failure);
        }
    }

    /**
     * The failure of a file Parquet's reader could not read. A damaged page or footer can claim any number of values,
     * and the reader makes the array for them before it reads one: the memory it does not get is the file's failure,
     * not cdb's.
     */
    static CdbException unreadable(final ExternalFile file, final Throwable failure) {
        return new CdbException((failure instanceof OutOfMemoryError
                ? "cannot read Parquet file that is damaged or needs more memory than cdb has [file="
                : "cannot read Parquet file [file=") + file.name() + ']', failure);
    }

    private static ParquetMetadata footer(final ExternalFile file, final ChannelFile input) {
        final PageCodecs codecs = new PageCodecs(file.name(), maxLoadBytes());
        try (final ParquetFileReader reader = ParquetFileReader.open(input, options(codecs))) {
            return reader.getFooter();
        } catch (final IOException | RuntimeException | OutOfMemoryError failure) {
            throw unreadable(file, failure);
        }
    }

    // the designated timestamp of a file cdb archived, with the values its first and last row group record
    private static ExternalSchema timestamped(
            final ParquetMetadata footer,
            final List<Field> fields,
            final Map<String, String> unreadable
    ) {
        final ExternalSchema plain =
                new ExternalSchema(fields, unreadable, -1, Long.MIN_VALUE, Long.MAX_VALUE);
        final Map<String, String> metadata = footer.getFileMetaData().getKeyValueMetaData();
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
        final List<BlockMetaData> blocks = footer.getBlocks();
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
}
