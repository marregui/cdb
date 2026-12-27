package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.util.Arrays;

import org.apache.parquet.VersionParser;
import org.apache.parquet.VersionParser.ParsedVersion;
import org.apache.parquet.VersionParser.VersionParseException;
import org.apache.parquet.column.ColumnDescriptor;
import org.apache.parquet.column.impl.ColumnReadStoreImpl;
import org.apache.parquet.column.page.PageReadStore;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.schema.MessageType;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.store.partition.ExternalRows;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * The rows of one row group of a Parquet file, loaded by the first read. Its columns are read a run of rows at a time;
 * where the row has lists a run is one row, as only its elements say how long a list is.
 */
final class GroupRows implements ExternalRows {

    // the part of the heap one row's texts may take: with the row group's half, and twice as much while a column's
    // array grows, a quarter is left; not measured
    private static final long ROW_SHARE = 8L;

    private final PageCodecs codecs;
    // per field its column in the file, null for one that is not read
    private final FileColumn[] columns;
    private final ExternalFile file;
    // per field the reader of its values, null for one of another kind or that is not read
    private final FixedValues[] fixed;
    private final int group;
    private final boolean hasLists;
    private final Json json = new Json();
    // per field whether the page takes keys of its dictionary
    private final boolean[] keyed;
    private final ListValues[] lists;
    private final QueryMemory memory = QueryMemory.current();
    private final ParquetFileReader reader;
    private final long rows;
    // null when only the rows are counted: nothing is read then, and there is no reader
    private final MessageType schema;
    private final long storedBytes;
    private final TextValues[] texts;
    private boolean closed;
    // what the texts of the columns' dictionaries take, counted in memory as read ahead until this is closed: the
    // pages read hold them
    private long dictionaryBytes;
    private boolean loaded;
    private PageReadStore pages;
    private long remaining;

    /** The {@code rows} rows of {@code group}, whose columns read take {@code storedBytes}; closes {@code reader}. */
    GroupRows(
            final ExternalFile file,
            final ParquetFileReader reader,
            final PageCodecs codecs,
            final MessageType schema,
            final FileColumn[] columns,
            final boolean[] keyed,
            final int group,
            final long rows,
            final long storedBytes
    ) {
        this.file = file;
        this.reader = reader;
        this.codecs = codecs;
        this.schema = schema;
        this.columns = columns;
        this.keyed = keyed;
        this.group = group;
        this.rows = rows;
        this.storedBytes = storedBytes;
        fixed = new FixedValues[columns.length];
        lists = new ListValues[columns.length];
        texts = new TextValues[columns.length];
        boolean list = false;
        for (final FileColumn column : columns) {
            list |= column != null && column.type().isArray();
        }
        hasLists = list;
    }

    @Override
    public void close() throws IOException {
        if (!closed) {
            closed = true;
            try (reader) {
                release();
            } finally {
                memory.removeAhead(dictionaryBytes);
            }
        }
    }

    @Override
    public boolean read(final Page page) {
        try {
            if (!loaded) {
                loaded = true;
                load();
            }
            if (remaining == 0L) {
                release();
                return false;
            }
            final int most = (int) Math.min(remaining, Page.CAPACITY);
            sized(page, most);
            for (int i = 0; i < columns.length; i++) {
                if (fixed[i] != null) {
                    fixed[i].read(page.columns[i], page.size);
                }
            }
            remaining -= page.size;
            return true;
        } catch (final CdbException failure) {
            throw failure;
        } catch (final IOException | RuntimeException | OutOfMemoryError failure) {
            throw ExternalParquetReader.unreadable(file, failure);
        }
    }

    // null for a file that does not name its writer the usual way
    private static ParsedVersion writer(final String createdBy) {
        try {
            return VersionParser.parse(createdBy);
        } catch (final RuntimeException | VersionParseException _) {
            return null;
        }
    }

    // the field read from the file's column of that name
    private int field(final String column) {
        int i = 0;
        while (columns[i] == null || !columns[i].name().equals(column)) {
            i++;
        }
        return i;
    }

    private void load() throws IOException {
        if (schema == null) {
            remaining = rows;
            return;
        }
        codecs.startGroup(storedBytes);
        pages = reader.readRowGroup(group);
        final String createdBy = reader.getFileMetaData().getCreatedBy();
        final ParsedVersion writer = writer(createdBy);
        final CountedPages counted = new CountedPages(pages, codecs);
        for (final ColumnDescriptor stored : schema.getColumns()) {
            final int i = field(stored.getPath()[0]);
            final FileColumn column = columns[i];
            final long values = pages.getPageReader(stored).getTotalValueCount();
            if (column.type().isArray()) {
                lists[i] = new ListValues(schema, new ColumnReadStoreImpl(counted, ParquetPartitionCodec.NO_RECORDS,
                        schema, createdBy).getColumnReader(stored), values, rows);
                continue;
            }
            if (values != rows) {
                throw new IOException("row group has columns of different lengths [column=" + column.name()
                        + ", values=" + values + ", rows=" + rows + ']');
            }
            final ChunkPages chunk = new ChunkPages(stored, counted.getPageReader(stored), writer);
            if (column.isBytes()) {
                texts[i] = new TextValues(file.name(), column, chunk, texts(i, chunk), json);
            } else {
                fixed[i] = new FixedValues(file.name(), column, chunk);
            }
        }
        remaining = rows;
    }

    // reads run rows a row at a time from column first on, after a value of that column was refused: the failure to
    // give is the first row's. The columns before it had none
    private void readByRow(final Page page, final int run, final int first) {
        for (int row = 0; row < run; row++) {
            for (int i = first; i < columns.length; i++) {
                if (texts[i] != null) {
                    texts[i].read(page.columns[i], page.size + row, 1);
                }
            }
        }
    }

    // the lists of the page's next row, read up to what its texts leave of the limit
    private void readLists(final Page page, final long limit) {
        long bytes = rowBytes(0);
        for (int i = 0; i < columns.length && bytes <= limit; i++) {
            if (lists[i] != null) {
                bytes += lists[i].read(page.columns[i], page.size, limit - bytes);
            }
        }
        if (bytes > limit) {
            throw refused("texts and arrays", bytes, limit);
        }
        for (final ListValues list : lists) {
            if (list != null && page.size < remaining - 1L) {
                list.next();
            }
        }
    }

    private CdbException refused(final String values, final long bytes, final long limit) {
        return new CdbException("cannot read row with " + values + " over the limit; give cdb more heap [file="
                + file.name() + ", bytes=" + bytes + ", limitBytes=" + limit + ']', -1);
    }

    private void release() {
        final PageReadStore open = pages;
        pages = null;
        Arrays.fill(fixed, null);
        Arrays.fill(lists, null);
        Arrays.fill(texts, null);
        try {
            if (open != null) {
                open.close();
            }
        } finally {
            if (codecs != null) {
                codecs.startGroup(0L);
            }
        }
    }

    // the bytes of the texts and binaries of a row that is ready
    private long rowBytes(final int row) {
        long bytes = 0L;
        for (final TextValues text : texts) {
            if (text != null) {
                bytes += text.bytes(row);
            }
        }
        return bytes;
    }

    // reads the texts, binaries and lists, as only their values say how many of the next most rows the page takes. A
    // dictionary repeats a long value in every row at no cost to the file, so the page alone bounds them
    private void sized(final Page page, final int most) throws IOException {
        final long limit = Runtime.getRuntime().maxMemory() / ROW_SHARE;
        while (page.size < most && !page.isFull()) {
            int run = hasLists ? 1 : most - page.size;
            for (final TextValues text : texts) {
                if (text != null) {
                    run = Math.min(run, text.ready());
                }
            }
            run = taken(run, page.textRoom(), limit);
            if (hasLists) {
                readLists(page, limit);
            }
            for (int i = 0; i < columns.length; i++) {
                if (texts[i] != null) {
                    try {
                        texts[i].read(page.columns[i], page.size, run);
                    } catch (final CdbException failure) {
                        readByRow(page, run, i);
                        throw failure;
                    }
                }
            }
            page.size += run;
        }
    }

    // how many of the next run rows go to a page with that room: it takes a row while it has some left. A row over
    // the limit is refused once those before it were read, as one of them may be refused first
    private int taken(final int run, final long room, final long limit) {
        long bytes = 0L;
        int taken = 0;
        while (taken < run && bytes < room) {
            final long row = rowBytes(taken);
            if (row > limit) {
                if (taken > 0) {
                    return taken;
                }
                throw refused("texts", row, limit);
            }
            bytes += row;
            taken++;
        }
        return taken;
    }

    // the dictionary of field i as keys, null when its values are set as bytes
    private TextDictionary texts(final int i, final ChunkPages chunk) {
        if (!keyed[i] || columns[i].type() != CdbType.VARCHAR || chunk.dictionary() == null) {
            return null;
        }
        final TextDictionary dictionary = TextDictionary.of(chunk.dictionary(), chunk.dictionaryBytes(), memory);
        if (dictionary != null) {
            dictionaryBytes += TextDictionary.heapBytes(chunk.dictionary(), chunk.dictionaryBytes());
        }
        return dictionary;
    }
}
