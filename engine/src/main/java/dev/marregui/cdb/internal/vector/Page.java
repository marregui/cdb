package dev.marregui.cdb.internal.vector;

import java.util.List;

import dev.marregui.cdb.CdbType;

/**
 * A batch of up to {@link #CAPACITY} rows, by column. A page {@link Cursor#next} returns belongs to the caller: the
 * cursor never writes it again, so a result can keep it without a copy. A page {@link Cursor#borrow} lends is the
 * cursor's own, {@link #clear}ed and refilled on the next call. An operator fills a page until it {@link #isFull}, by
 * its rows or by its text bytes, so any page of a cursor may hold fewer than {@link #CAPACITY} rows. Text here is what
 * the values of no fixed size take: the elements of an array count as the bytes of a text do.
 */
public final class Page {

    /** The most rows a page holds. */
    public static final int CAPACITY = 1024;
    /**
     * The text bytes a page holds before it takes no further row; its last row may pass it, so a longer value still
     * has a page. 960 KiB: a thousand rows of up to 960 bytes stay one page, and eleven threads that each pass a few
     * pages on at once take tens of megabytes of a 512 MiB heap, however long the texts. The 64 KiB under 1 MiB hold
     * the last row: G1 gives a large array whole regions, of 1 MiB on such a heap, and an array just past one takes
     * two. A join that read 262 MB of texts ahead ran out of memory there with a bound of 1 MiB.
     */
    public static final int TEXT_BYTES = 960 << 10;
    // -ea runs poison a lent page at its next loan (relend)
    private static final boolean POISONS = Page.class.desiredAssertionStatus();

    public final Vector[] columns;
    public int size;
    // the columns that may hold text bytes, found when first asked: whoever fills a page asks once per row at most
    private Vector[] texts;
    // the bytes of a text its rows share, which the bound leaves out (leaveOutTexts)
    private long leftOut;

    /** A page with the given columns and {@code size} rows. */
    public Page(final Vector[] columns, final int size) {
        this.columns = columns;
        this.size = size;
    }

    /** Drops the first {@code count} rows, moving the rest to the front of each column; {@code count <= size}. */
    public void dropFirst(final int count) {
        final int kept = size - count;
        for (final Vector column : columns) {
            column.copy(column, count, 0, kept);
        }
        size = kept;
    }

    /**
     * This page, or a copy with room for its rows alone when more than half of what it takes is room for others: what
     * an operator keeps, so that a few rows of a wide table take, and count as, a few rows.
     */
    public Page trimmed() {
        if (size == CAPACITY || heapBytes() <= 2L * usedBytes()) {
            return this;
        }
        final Vector[] copies = new Vector[columns.length];
        for (int c = 0; c < copies.length; c++) {
            copies[c] = Vector.of(columns[c].type, size);
            copies[c].copy(columns[c], 0, 0, size);
        }
        return new Page(copies, size);
    }

    /**
     * Leaves the texts the page holds now out of its {@link #TEXT_BYTES}, until it is {@link #clear}ed: a row's that
     * the rows after it share, which a page closed early would only have copied again into the next one.
     */
    public void leaveOutTexts() {
        leftOut = 0L;
        leftOut = TEXT_BYTES - textRoom();
    }

    /**
     * {@link #leaveOutTexts} for an empty page whose first row will be a copy of row {@code row} of {@code source}: of
     * its texts, those that the row after it in {@code source} shares.
     */
    public void leaveOutShared(final Page source, final int row) {
        if (row + 1 < source.size) {
            leftOut = copyBytes(source, -1, row + 1, 1) - copyBytes(source, row, row + 1, 1);
        }
    }

    /** Counts the texts left out of the {@link #TEXT_BYTES} again, as no row to come shares them. */
    public void countTexts() {
        leftOut = 0L;
    }

    /** True when the page takes no further row: it holds {@link #CAPACITY} rows or {@link #TEXT_BYTES} of text. */
    public boolean isFull() {
        return size >= CAPACITY || textRoom() <= 0;
    }

    /** The bytes of text the page still takes before it {@link #isFull}; 0 or less when it takes none. */
    public long textRoom() {
        if (texts == null) {
            texts = texts(columns);
        }
        long room = TEXT_BYTES + leftOut;
        for (final Vector column : texts) {
            room -= column.textBytes();
        }
        return room;
    }

    /**
     * How many of the {@code n} rows of {@code source} from {@code from}, of the same column types, a copy into this
     * page takes before the page {@link #isFull}: at least 1 for {@code n > 0} while it is not. {@code last} is the
     * row of {@code source} that the page's last row is a copy of, negative when it is of none.
     */
    public int rowsTaken(final Page source, final int last, final int from, final int n) {
        final int most = Math.min(n, CAPACITY - size);
        final long room = textRoom();
        if (fits(source, most, room) || copyBytes(source, last, from, most) < room) {
            return most;
        }
        long bytes = 0L;
        int taken = 0;
        int before = last;
        while (taken < most && bytes < room) {
            bytes += copyBytes(source, before, from + taken, 1);
            before = from + taken++;
        }
        return taken;
    }

    /**
     * True when copies of all rows of {@code source}, of the same column types, leave the page short of its
     * {@link #TEXT_BYTES}: known from the longest text of each column, so false for some pages that would fit.
     */
    public boolean takesTexts(final Page source) {
        return fits(source, source.size, textRoom());
    }

    /** The heap its rows take, the room for more rows aside. */
    public long usedBytes() {
        long bytes = 0L;
        for (final Vector column : columns) {
            bytes += column.usedBytes(size);
        }
        return bytes;
    }

    /** The heap its columns take. */
    public long heapBytes() {
        long bytes = 0L;
        for (final Vector column : columns) {
            bytes += column.heapBytes();
        }
        return bytes;
    }

    /** Empties the page for a refill, keeping its vectors and their grown arrays. */
    public void clear() {
        clear(null);
    }

    // clear of a page whose filler writes only the columns filled marks (all when null): the others are still empty
    private void clear(final boolean[] filled) {
        size = 0;
        leftOut = 0L;
        for (int c = 0; c < columns.length; c++) {
            if (filled == null || filled[c]) {
                columns[c].clear();
            }
        }
    }

    /**
     * Overwrites the first {@code size} rows with values no read of a live page gives (a LONG near its minimum, a NaN
     * of a payload no arithmetic makes, a SYMBOL key past any dictionary), so an operator that kept a lent page past
     * its next refill reads garbage a test sees. For {@code -ea} runs only.
     */
    void poison() {
        for (final Vector column : columns) {
            column.poison(size);
        }
    }

    /**
     * The page a cursor lends next, after it lent {@code lent} (null before the first): {@code lent} {@link #clear}ed
     * for its refill; under {@code -ea}, {@code lent} {@link #poison}ed and a new page instead, so a page kept past its
     * loan reads poison. The filler writes only the columns that {@code filled} marks (all when it is null): a new
     * page's are sized full ({@link #allocateFull}), and the others, empty as they were made, are not cleared.
     */
    public static Page relend(final Page lent, final List<Field> fields, final boolean[] filled) {
        if (lent == null) {
            return allocateFull(fields, filled);
        }
        if (POISONS) {
            lent.poison();
            return allocateFull(fields, filled);
        }
        lent.clear(filled);
        return lent;
    }

    /** {@link #relend} for a single vector of {@link #CAPACITY} values of {@code type}. */
    public static Vector relend(final Vector lent, final CdbType type) {
        if (lent == null) {
            return Vector.ofFull(type, CAPACITY);
        }
        if (POISONS) {
            lent.poison(CAPACITY);
            return Vector.ofFull(type, CAPACITY);
        }
        lent.clear();
        return lent;
    }

    /** An empty page with one vector of {@link #CAPACITY} values per field. */
    public static Page allocate(final List<Field> fields) {
        final Vector[] columns = new Vector[fields.size()];
        for (int i = 0; i < columns.length; i++) {
            columns[i] = Vector.of(fields.get(i).type(), CAPACITY);
        }
        return new Page(columns, 0);
    }

    // a page that is filled: the text vectors of the columns filled marks (all when null) sized for every row at once
    // (Vector.ofFull); a column left unwritten, as a scan's unread one, keeps the small start
    public static Page allocateFull(final List<Field> fields, final boolean[] filled) {
        final Vector[] columns = new Vector[fields.size()];
        for (int i = 0; i < columns.length; i++) {
            final CdbType type = fields.get(i).type();
            columns[i] = filled == null || filled[i] ? Vector.ofFull(type, CAPACITY) : Vector.of(type, CAPACITY);
        }
        return new Page(columns, 0);
    }

    // the text bytes a copy of n rows of source from from adds to this page after a copy of row last, if not negative
    private long copyBytes(final Page source, final int last, final int from, final int n) {
        long bytes = 0L;
        for (int c = 0; c < columns.length; c++) {
            if (columns[c].type.isText() || columns[c].type.isVariable()) {
                bytes += columns[c].copyBytes(source.columns[c], last, from, n);
            }
        }
        return bytes;
    }

    // true when no n rows of source take the room, by the longest text of each column: asked for each run of rows a
    // filter keeps, where the lengths of short texts are not worth reading; false when only they tell
    private boolean fits(final Page source, final int n, final long room) {
        long left = room;
        for (int c = 0; c < columns.length && left > 0L; c++) {
            if (columns[c].type.isText() || columns[c].type.isVariable()) {
                left -= columns[c].mostCopyBytes(source.columns[c], n);
            }
        }
        return left > 0L;
    }

    private static Vector[] texts(final Vector[] columns) {
        int count = 0;
        for (final Vector column : columns) {
            count += column.type.isText() || column.type.isVariable() ? 1 : 0;
        }
        final Vector[] texts = new Vector[count];
        int i = 0;
        for (final Vector column : columns) {
            if (column.type.isText() || column.type.isVariable()) {
                texts[i++] = column;
            }
        }
        return texts;
    }
}
