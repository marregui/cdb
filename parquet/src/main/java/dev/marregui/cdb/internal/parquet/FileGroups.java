package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.apache.parquet.column.statistics.Statistics;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.metadata.BlockMetaData;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.hadoop.metadata.ParquetMetadata;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.Type;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.store.partition.ExternalParquet;
import dev.marregui.cdb.internal.store.partition.ExternalParquet.GroupFilter;
import dev.marregui.cdb.internal.store.partition.ExternalParquet.GroupMemory;
import dev.marregui.cdb.internal.store.partition.ExternalRows;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Vector;

/** The row groups of one open file, found by its footer, which was read once and every group's rows share. */
final class FileGroups implements ExternalParquet.Groups {

    private final List<BlockMetaData> blocks;
    // per field its column in the file, null for one that is not read
    private final FileColumn[] columns;
    private final ExternalFile file;
    private final GroupFilter filter;
    private final ParquetMetadata footer;
    private final ChannelFile input;
    private final boolean[] keyed;
    // the columns read, null when there are none
    private final MessageType schema;

    /** The groups of {@code file}, open as {@code input}, which this closes; {@code footer} is the file's. */
    FileGroups(
            final ExternalFile file,
            final ChannelFile input,
            final ParquetMetadata footer,
            final List<Field> fields,
            final boolean[] needed,
            final boolean[] keyed,
            final GroupFilter filter
    ) {
        this.file = file;
        this.input = input;
        this.footer = footer;
        this.keyed = keyed;
        this.filter = filter;
        blocks = footer.getBlocks();
        columns = new FileColumn[fields.size()];
        final MessageType stored = footer.getFileMetaData().getSchema();
        final List<Type> read = new ArrayList<>();
        for (final FileColumn column : ExternalParquetReader.columns(footer).values()) {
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
    }

    @Override
    public void close() throws IOException {
        input.close();
    }

    @Override
    public int count() {
        return blocks.size();
    }

    @Override
    public long maxBytes() {
        return ExternalParquetReader.maxLoadBytes();
    }

    @Override
    public ExternalRows open(final int group, final GroupMemory memory) {
        try {
            final long rows = blocks.get(group).getRowCount();
            if (schema == null) {
                return new GroupRows(file, null, null, null, columns, keyed, group, rows, 0L);
            }
            final PageCodecs codecs = new PageCodecs(file.name(), maxBytes(), memory);
            // closes a stream of its own, which leaves the file open
            final ParquetFileReader reader = new ParquetFileReader(input, footer,
                    ExternalParquetReader.options(codecs), input.newStream());
            reader.setRequestedSchema(schema);
            return new GroupRows(file, reader, codecs, schema, columns, keyed, group, rows,
                    chunkBytes(blocks.get(group)));
        } catch (final CdbException failure) {
            throw failure;
        } catch (final IOException | RuntimeException | OutOfMemoryError failure) {
            throw ExternalParquetReader.unreadable(file, failure);
        }
    }

    @Override
    public long storedBytes(final int group) {
        try {
            final BlockMetaData block = blocks.get(group);
            if (block.getRowCount() < 0) {
                throw new IOException("row group has a negative row count [rows=" + block.getRowCount() + ']');
            }
            if (block.getRowCount() == 0 || excluded(block)) {
                return SKIPPED;
            }
            final long bytes = chunkBytes(block);
            if (bytes > maxBytes()) {
                throw new CdbException("cannot read Parquet row group over the limit; write smaller row groups or"
                        + " give cdb more heap [file=" + file.name() + ", bytes=" + bytes + ", limitBytes="
                        + maxBytes() + ']', -1);
            }
            return bytes;
        } catch (final CdbException failure) {
            throw failure;
        } catch (final IOException | RuntimeException | OutOfMemoryError failure) {
            throw ExternalParquetReader.unreadable(file, failure);
        }
    }

    // what the columns read take in the file, 0 when none is
    private long chunkBytes(final BlockMetaData block) throws IOException {
        long bytes = 0;
        for (final FileColumn column : columns) {
            if (column != null) {
                final ColumnChunkMetaData chunk = ExternalParquetReader.chunk(block, column.name());
                if (!PageCodecs.reads(chunk.getCodec())) {
                    throw new CdbException("cannot read Parquet column with unsupported codec [file=" + file.name()
                            + ", column=" + column.name() + ", codec=" + chunk.getCodec() + ']', -1);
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
        return bytes;
    }

    // true when the statistics of the group leave no row the filter keeps
    private boolean excluded(final BlockMetaData block) {
        for (int i = 0; i < columns.length; i++) {
            // the statistics of a list are its elements'
            if (columns[i] == null || columns[i].type().isArray() || !filter.bounds(i)) {
                continue;
            }
            final Statistics<?> statistics = ExternalParquetReader.chunk(block, columns[i].name()).getStatistics();
            if (statistics == null || statistics.isEmpty()) {
                continue;
            }
            if (!statistics.hasNonNullValue()) {
                if (statistics.isNumNullsSet() && statistics.getNumNulls() == block.getRowCount()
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
}
