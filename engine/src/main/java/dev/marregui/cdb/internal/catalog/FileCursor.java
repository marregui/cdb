package dev.marregui.cdb.internal.catalog;

import java.io.IOException;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.files.ExternalFile;
import dev.marregui.cdb.internal.store.partition.ExternalRows;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The rows of a {@link Plan.FileScan}: CSV files one at a time, Parquet files some row groups at once
 * ({@link ParquetFrames}). The file is checked after every read and before its rows are handed out, so a page never
 * holds a mix of two versions the file system can tell apart.
 */
public final class FileCursor implements Cursor {

    /** The function that reads CSV files. */
    public static final String READ_CSV = "read_csv";
    /** The function that reads Parquet files. */
    public static final String READ_PARQUET = "read_parquet";

    private final QueryContext ctx;
    // the VARCHAR columns that take keys
    private final boolean[] keyed;
    private final boolean[] needed;
    // the pages of the Parquet files, null for a scan of CSV files
    private final ParquetFrames parquet;
    private final Plan.FileScan scan;
    // the columns no operator reads, one vector each for every page
    private final Vector[] unread;
    private int index;
    private long lastKey = Long.MIN_VALUE;
    private String openName;
    private ExternalRows rows;

    /** The rows of {@code scan}, decoding the columns {@code needed} marks, for a reader that may stop early. */
    public FileCursor(final Plan.FileScan scan, final boolean[] needed, final QueryContext ctx) {
        this(scan, needed, new boolean[needed.length], false, ctx);
    }

    private FileCursor(
            final Plan.FileScan scan,
            final boolean[] needed,
            final boolean[] keyed,
            final boolean whole,
            final QueryContext ctx
    ) {
        this.scan = scan;
        this.needed = needed;
        this.keyed = keyed;
        this.ctx = ctx;
        unread = new Vector[needed.length];
        for (int i = 0; i < unread.length; i++) {
            unread[i] = needed[i] ? null : Vector.of(scan.fields().get(i).type(), Page.CAPACITY);
        }
        parquet = READ_CSV.equals(scan.function()) ? null
                : new ParquetFrames(scan, needed, keyed, this::page, whole, ctx);
    }

    @Override
    public void close() {
        index = scan.files().size();
        if (parquet == null) {
            release();
        } else {
            parquet.close();
        }
    }

    @Override
    public List<Field> fields() {
        return scan.fields();
    }

    @Override
    public Page next() {
        try {
            if (parquet != null) {
                final Page page = parquet.next();
                if (page != null) {
                    checkOrder(parquet.file(), page);
                }
                return page;
            }
            while (index < scan.files().size()) {
                ctx.check();
                final ExternalFile file = scan.files().get(index);
                final Page page = page();
                final boolean more = read(file, page);
                if (page.size > 0) {
                    checkOrder(file, page);
                    return page;
                }
                if (!more) {
                    index++;
                    release();
                }
            }
            return null;
        } catch (final RuntimeException | Error failure) {
            try {
                close();
            } catch (final CdbException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /**
     * The rows of {@code scan} for a reader of all of them that takes a text by its {@link Vector#symbolKey}: the
     * VARCHAR columns {@code keyed} marks may carry keys of their files' dictionaries.
     */
    public static FileCursor whole(
            final Plan.FileScan scan,
            final boolean[] needed,
            final boolean[] keyed,
            final QueryContext ctx
    ) {
        return new FileCursor(scan, needed, keyed, true, ctx);
    }

    // the plan above relies on this order where it is known; the file only claims it
    private void checkOrder(final ExternalFile file, final Page page) {
        if (scan.timestamp() < 0 || !needed[scan.timestamp()]) {
            return;
        }
        final Vector keys = page.columns[scan.timestamp()];
        for (int i = 0; i < page.size; i++) {
            final long key = keys.getLong(i);
            if (key < lastKey || key == Vector.NULL_LONG) {
                throw new CdbException("cannot read file with rows out of timestamp order [file=" + file.name() + ']',
                        -1);
            }
            lastKey = key;
        }
    }

    // called by the pool's workers too
    private Page page() {
        final Vector[] columns = unread.clone();
        for (int i = 0; i < columns.length; i++) {
            if (needed[i]) {
                final CdbType type = scan.fields().get(i).type();
                columns[i] = keyed[i] ? Vector.ofKeyed(type, Page.CAPACITY) : Vector.of(type, Page.CAPACITY);
            }
        }
        return new Page(columns, 0);
    }

    private boolean read(final ExternalFile file, final Page page) {
        final boolean more;
        try {
            if (rows == null) {
                rows = CsvRows.open(file, scan.fields(), needed);
                openName = file.name();
            }
            more = rows.read(page);
        } catch (final IOException failure) {
            // a file changed under the reader fails in any way: the change is the reason to give
            file.check();
            throw new CdbException("cannot read file [file=" + file.name() + ']', failure);
        } catch (final CdbException failure) {
            file.check();
            throw failure;
        }
        file.check();
        return more;
    }

    private void release() {
        final ExternalRows open = rows;
        rows = null;
        if (open != null) {
            try {
                open.close();
            } catch (final IOException failure) {
                throw new CdbException("cannot close file [file=" + openName + ']', failure);
            }
        }
    }
}
