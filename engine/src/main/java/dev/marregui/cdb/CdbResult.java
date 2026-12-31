package dev.marregui.cdb;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The rows of one statement, by column, in the pages the query produced: no copy and no row object. Immutable once
 * returned; read from any thread. A statement that changes the store has no columns and its {@link #updateCount()}.
 * <p>
 * Each accessor reads the column types its comment names; one of another type is refused with a {@link CdbException}.
 * A caller that reads every value in row order does it cheaper through a {@link #reader()}.
 */
public final class CdbResult {

    private final List<Field> fields;
    private final Page[] pages;
    // the row each page starts at, then the row count
    private final int[] starts;
    // each column's type, so that no value looks its field up
    private final CdbType[] types;
    private final int rowCount;
    private final long updateCount;
    private final boolean truncated;
    private final int timestampIndex;
    // the page of the row read last, where the next one most likely is. A guess any thread reads and writes with no
    // ordering: pageOf takes it only when that page holds the row, so a stale one costs a search, never a wrong value
    private int recentPage;

    private CdbResult(final List<Field> fields, final List<Page> pages, final long updateCount, final boolean truncated,
            final int timestampIndex) {
        this.fields = List.copyOf(fields);
        this.pages = pages.toArray(new Page[0]);
        this.updateCount = updateCount;
        this.truncated = truncated;
        this.timestampIndex = timestampIndex;
        types = new CdbType[fields.size()];
        for (int i = 0; i < types.length; i++) {
            types[i] = fields.get(i).type();
        }
        starts = new int[pages.size() + 1];
        for (int i = 0; i < pages.size(); i++) {
            starts[i + 1] = starts[i] + pages.get(i).size;
        }
        rowCount = starts[pages.size()];
    }

    /** Drains {@code cursor} up to {@code maxRows} rows (no bound when not positive), then closes it. */
    @TestOnly
    static CdbResult drain(final Cursor cursor, final int maxRows) {
        return drain(cursor, 0L, maxRows, null);
    }

    /**
     * Drains {@code cursor} as {@link #drain(Cursor, int)} does after skipping its first {@code offset} rows, and
     * throws a {@link CdbException} once {@code cancel} is cancelled, checked before each page; {@code cancel} may be
     * null. {@code maxRows} counts the rows kept after the skipped ones. The query's memory then holds the pages kept
     * and nothing else its operators held. A result of more rows than an int counts is refused.
     */
    static CdbResult drain(final Cursor cursor, final long offset, final int maxRows, final CdbCancel cancel) {
        final QueryMemory memory = QueryMemory.current();
        final long before = memory.heldBytes();
        final QueryMemory.Holding kept = QueryMemory.hold();
        final CdbResult result;
        try (cursor) {
            final List<Page> pages = new ArrayList<>();
            final long[] rows = new long[1];
            final boolean truncated = CdbResult.<RuntimeException>each(cursor, offset, maxRows, cancel, page -> {
                rows[0] += page.size;
                if (rows[0] > Integer.MAX_VALUE) {
                    throw new CdbException("refuse result over capacity, bound its rows or stream it [maxRows="
                            + Integer.MAX_VALUE + ']', -1);
                }
                final Page own = page.trimmed();
                kept.add(own.heapBytes());
                pages.add(own);
            });
            result = new CdbResult(cursor.fields(), pages, -1, truncated, designated(cursor.fields()));
        }
        memory.settle(before + kept.bytes());
        return result;
    }

    /**
     * Hands the rows of {@code cursor}, skipped, bounded and cancelled as {@link #drain(Cursor, long, int, CdbCancel)}
     * does, to {@code batches} a page at a time, counted in the query's memory until the next, then closes the cursor;
     * one batch without rows when there are none. From the first on, the query holds no other back that needs memory,
     * as {@code batches} may be slow. {@code timestampIndex} is each batch's {@link #timestampIndex()}.
     */
    static <X extends Throwable> void stream(
            final Cursor cursor,
            final long offset,
            final int maxRows,
            final CdbCancel cancel,
            final int timestampIndex,
            final Batches<X> batches
    ) throws X {
        try (cursor) {
            final List<Field> fields = List.copyOf(cursor.fields());
            final boolean[] handed = new boolean[1];
            final QueryMemory.Holding taken = QueryMemory.hold();
            try {
                CdbResult.<X>each(cursor, offset, maxRows, cancel, page -> {
                    if (!handed[0]) {
                        handed[0] = true;
                        QueryMemory.current().startSending();
                    }
                    taken.set(page.heapBytes());
                    batches.accept(new CdbResult(fields, List.of(page), -1, false, timestampIndex));
                });
            } catch (final Store.DefinitionChanged e) {
                if (handed[0]) {
                    // planned again, the query would hand the same rows over twice
                    throw new CdbException("cannot finish a query whose table definitions changed", e);
                }
                throw e;
            } finally {
                taken.release();
            }
            if (!handed[0]) {
                batches.accept(new CdbResult(fields, List.of(), -1, false, timestampIndex));
            }
        }
    }

    // hands the pages of cursor to pages, none empty, after the first offset rows and up to maxRows rows (no bound when
    // not positive), cancel checked before each; true when there were more
    private static <X extends Throwable> boolean each(final Cursor cursor, final long offset, final int maxRows,
            final CdbCancel cancel, final Pages<X> pages) throws X {
        long skipped = 0L;
        long rows = 0L;
        Page page;
        while ((page = cursor.next()) != null) {
            if (cancel != null && cancel.cancelled()) {
                throw CdbException.queryCancelled();
            }
            if (skipped < offset) {
                final int drop = (int) Math.min(offset - skipped, page.size);
                skipped += drop;
                page.dropFirst(drop);
            }
            final boolean truncated = maxRows > 0 && rows + page.size > maxRows;
            if (truncated) {
                page.size = (int) (maxRows - rows);
            }
            if (page.size > 0) {
                rows += page.size;
                pages.accept(page);
            }
            if (truncated) {
                return true;
            }
        }
        return false;
    }

    /**
     * The column that holds the statement's designated timestamp, which {@code /exec} names
     * {@code "timestamp"}; -1 when it has none. A result the planner did not tag (see {@link #withTimestampIndex(int)})
     * answers its first timestamp column.
     */
    public int timestampIndex() {
        return timestampIndex;
    }

    /** This result with {@code index}, a column of the planned query, as its designated timestamp (-1: none). */
    CdbResult withTimestampIndex(final int index) {
        return new CdbResult(fields, List.of(pages), updateCount, truncated, index);
    }

    private static int designated(final List<Field> fields) {
        for (int column = 0; column < fields.size(); column++) {
            if (fields.get(column).type().isTimestamp()) {
                return column;
            }
        }
        return -1;
    }

    /** The result of a statement that changed {@code count} rows. */
    static CdbResult updated(final long count) {
        return new CdbResult(List.of(), List.of(), count, false, -1);
    }

    /** The columns of a statement planned and not run: no rows; -1 as its update count. */
    static CdbResult described(final List<Field> fields) {
        return new CdbResult(fields, List.of(), -1, false, designated(fields));
    }

    public int columnCount() {
        return fields.size();
    }

    public String columnName(final int column) {
        return fields.get(column).name();
    }

    public CdbType type(final int column) {
        return types[column];
    }

    public int rowCount() {
        return rowCount;
    }

    /** A reader of these rows, on none of them yet; for one thread, while others read the result or their own. */
    public Reader reader() {
        return new Reader(this);
    }

    /** The rows changed by a statement that changes the store; -1 for a query. */
    public long updateCount() {
        return updateCount;
    }

    /** True when the query had more rows than the {@code maxRows} it was run with. */
    public boolean truncated() {
        return truncated;
    }

    // refuses a read of a column whose type the accessor does not take: its values lie elsewhere or mean another thing
    private void require(final int column, final boolean fits, final String accessor) {
        if (!fits) {
            throw new CdbException("refuse read of a column of another type [column=" + columnName(column) + ", type="
                    + type(column) + ", accessor=" + accessor + ']', -1);
        }
    }

    public boolean isNull(final int row, final int column) {
        final int p = pageOf(row);
        return pages[p].columns[column].isNull(row - starts[p]);
    }

    /** LONG, TIMESTAMP (microseconds) and TIMESTAMP_NS (nanoseconds); {@link Long#MIN_VALUE} for NULL. */
    public long getLong(final int row, final int column) {
        require(column, type(column) == CdbType.LONG || type(column).isTimestamp(), "getLong");
        final int p = pageOf(row);
        return pages[p].columns[column].getLong(row - starts[p]);
    }

    /** DOUBLE; NaN for NULL. */
    public double getDouble(final int row, final int column) {
        require(column, type(column) == CdbType.DOUBLE, "getDouble");
        final int p = pageOf(row);
        return pages[p].columns[column].getDouble(row - starts[p]);
    }

    /** BOOLEAN; false for NULL. */
    public boolean getBoolean(final int row, final int column) {
        require(column, type(column) == CdbType.BOOLEAN, "getBoolean");
        final int p = pageOf(row);
        return pages[p].columns[column].getBoolean(row - starts[p]);
    }

    /** UUID; null for NULL. */
    public UUID getUuid(final int row, final int column) {
        require(column, type(column) == CdbType.UUID, "getUuid");
        final int p = pageOf(row);
        final Vector values = pages[p].columns[column];
        final int i = row - starts[p];
        return values.isNull(i) ? null : new UUID(values.uuidHigh(i), values.uuidLow(i));
    }

    /** The high half of a UUID, {@link Long#MIN_VALUE} in it and in the low one for NULL. */
    public long getUuidHigh(final int row, final int column) {
        require(column, type(column) == CdbType.UUID, "getUuidHigh");
        final int p = pageOf(row);
        return pages[p].columns[column].uuidHigh(row - starts[p]);
    }

    /** See {@link #getUuidHigh}. */
    public long getUuidLow(final int row, final int column) {
        require(column, type(column) == CdbType.UUID, "getUuidLow");
        final int p = pageOf(row);
        return pages[p].columns[column].uuidLow(row - starts[p]);
    }

    /** BINARY: a copy of the bytes, null for NULL. */
    public byte[] getBinary(final int row, final int column) {
        require(column, type(column) == CdbType.BINARY, "getBinary");
        final int p = pageOf(row);
        return pages[p].columns[column].arrayBytes(row - starts[p]);
    }

    /** DOUBLE[]: a copy of the elements, NaN for a NULL one; null for a NULL array. */
    public double[] getDoubleArray(final int row, final int column) {
        require(column, type(column) == CdbType.DOUBLE_ARRAY, "getDoubleArray");
        final int p = pageOf(row);
        return pages[p].columns[column].doubleArrayAt(row - starts[p]);
    }

    /** LONG[]: a copy of the elements, {@link Long#MIN_VALUE} for a NULL one; null for a NULL array. */
    public long[] getLongArray(final int row, final int column) {
        require(column, type(column) == CdbType.LONG_ARRAY, "getLongArray");
        final int p = pageOf(row);
        return pages[p].columns[column].longArrayAt(row - starts[p]);
    }

    /** SYMBOL, VARCHAR and JSON; null for NULL. */
    public String getText(final int row, final int column) {
        require(column, type(column).isText(), "getText");
        final int p = pageOf(row);
        return pages[p].columns[column].textAt(row - starts[p]);
    }

    /**
     * Writes the UTF-8 bytes of a SYMBOL, VARCHAR or JSON to {@code out}, nothing for NULL; always valid UTF-8, an
     * unpaired surrogate as {@code ?}, as {@link String#getBytes(java.nio.charset.Charset)} writes it.
     */
    public void writeText(final int row, final int column, final OutputStream out) throws IOException {
        require(column, type(column).isText(), "writeText");
        final int p = pageOf(row);
        final int i = row - starts[p];
        final Vector texts = pages[p].columns[column];
        final byte[] bytes = texts.utf8(i);
        if (bytes != null && !hasSurrogate(bytes, texts.utf8Start(i), texts.utf8Length(i))) {
            out.write(bytes, texts.utf8Start(i), texts.utf8Length(i));
        } else if (!texts.isNull(i)) {
            out.write(texts.textAt(i).getBytes(StandardCharsets.UTF_8));
        }
    }

    // whether the text holds the 3 bytes of a lone surrogate, U+D800 to U+DFFF: 0xED, then 0xA0 or more
    private static boolean hasSurrogate(final byte[] bytes, final int start, final int length) {
        for (int i = start, last = start + length - 1; i < last; i++) {
            if (bytes[i] == (byte) 0xED && (bytes[i + 1] & 0xFF) >= 0xA0) {
                return true;
            }
        }
        return false;
    }

    private int pageOf(final int row) {
        final int recent = recentPage;
        if (holds(recent, row)) {
            return recent;
        }
        final int page = search(row);
        recentPage = page;
        return page;
    }

    private boolean holds(final int page, final int row) {
        return page < pages.length && starts[page] <= row && row < starts[page + 1];
    }

    // short texts fill every page but the last to its row capacity, so the division finds the page; pages of long texts
    // hold fewer rows, as do those of a filter, and the halving finds theirs
    private int search(final int row) {
        final int guess = Math.min(row / Page.CAPACITY, pages.length - 1);
        if (guess >= 0 && holds(guess, row)) {
            return guess;
        }
        int lo = 0;
        int hi = pages.length - 1;
        while (lo < hi) {
            final int mid = (lo + hi + 1) >>> 1;
            if (starts[mid] <= row) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }

    /** Takes a query's rows as {@link Cdb#stream} finds them. */
    @FunctionalInterface
    public interface Batches<X extends Throwable> {

        /** Takes the next rows; {@code batch} stays valid, and is the callee's to keep or drop. */
        void accept(CdbResult batch) throws X;
    }

    /**
     * Reads the values of one row after another, for a caller that writes a whole result out: {@link #moveTo} finds
     * the row's page once, and each value is then two array loads. The accessors answer as the result's own of that
     * name do, but check the column's type with {@code assert} only: on a column of another type they fail or answer
     * another value. They need a row moved to. One thread only.
     */
    public static final class Reader {

        private final CdbResult result;
        // the columns of the page the row is in, whose rows are [first, end)
        private Vector[] columns;
        private int first;
        private int end;
        // the row's index in the page
        private int index;

        private Reader(final CdbResult result) {
            this.result = result;
        }

        /** Moves to {@code row}, in any order; an {@link IndexOutOfBoundsException} when the result has no such row. */
        public void moveTo(final int row) {
            if (row < first || row >= end) {
                Objects.checkIndex(row, result.rowCount);
                final int page = result.search(row);
                columns = result.pages[page].columns;
                first = result.starts[page];
                end = result.starts[page + 1];
            }
            index = row - first;
        }

        public CdbType type(final int column) {
            return result.types[column];
        }

        /** Of a column of any type. */
        public boolean isNull(final int column) {
            return columns[column].isNull(index);
        }

        /** See {@link CdbResult#getLong}. */
        public long getLongQuick(final int column) {
            assert type(column) == CdbType.LONG || type(column).isTimestamp();
            return columns[column].getLong(index);
        }

        /** See {@link CdbResult#getDouble}. */
        public double getDoubleQuick(final int column) {
            assert type(column) == CdbType.DOUBLE;
            return columns[column].getDouble(index);
        }

        /** See {@link CdbResult#getBoolean}. */
        public boolean getBooleanQuick(final int column) {
            assert type(column) == CdbType.BOOLEAN;
            return columns[column].getBoolean(index);
        }

        /** See {@link CdbResult#getUuidHigh}. */
        public long getUuidHighQuick(final int column) {
            assert type(column) == CdbType.UUID;
            return columns[column].uuidHigh(index);
        }

        /** See {@link CdbResult#getUuidLow}. */
        public long getUuidLowQuick(final int column) {
            assert type(column) == CdbType.UUID;
            return columns[column].uuidLow(index);
        }

        /** See {@link CdbResult#getBinary}. */
        public byte[] getBinaryQuick(final int column) {
            assert type(column) == CdbType.BINARY;
            return columns[column].arrayBytes(index);
        }

        /** See {@link CdbResult#getDoubleArray}. */
        public double[] getDoubleArrayQuick(final int column) {
            assert type(column) == CdbType.DOUBLE_ARRAY;
            return columns[column].doubleArrayAt(index);
        }

        /** See {@link CdbResult#getLongArray}. */
        public long[] getLongArrayQuick(final int column) {
            assert type(column) == CdbType.LONG_ARRAY;
            return columns[column].longArrayAt(index);
        }

        /** See {@link CdbResult#getText}. */
        public String getTextQuick(final int column) {
            assert type(column).isText();
            return columns[column].textAt(index);
        }
    }

    /** Takes the pages {@link #each} hands over, each its own to keep. */
    @FunctionalInterface
    private interface Pages<X extends Throwable> {

        void accept(Page page) throws X;
    }
}
