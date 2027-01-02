package dev.marregui.cdb.internal.exec;

import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.vector.Hashing;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The rows of one side of a join by key: each key has a number, and its rows are one run, in input order. A row is
 * named by its page and its row in it, {@link #pageOf} and {@link Rows#ROW_MASK}. Rows without a time are left out, as
 * they match nothing, and a key with NULL in a column where NULL matches nothing has an empty run; in any other, NULL
 * is a value like the rest. Not changed once built, so the other side's rows find their key on several threads, each
 * with a {@link Lookup} of its own.
 */
final class KeyedRows {

    /** The number of a key no row has. */
    static final int NONE = -1;
    /** The most pages the rows may take, so that a row's name is an int. */
    static final int MAX_PAGES = 1 << 20;
    /**
     * The most heap a row takes beside its page: its key's number (4), its place in the runs (8 + 4), its key's
     * start (4), first row (4) and slots, four per key, and the half of them the last growth read (16 + 8).
     */
    static final long ROW_BYTES = 48L;
    /** The heap a row of few keys takes while they are numbered: its key's number and count, its place and time. */
    static final long BUILD_BYTES = 20L;
    /** The keys one {@link Lookup} remembers: as many as a frame has rows, as more would cost more than they save. */
    static final int REMEMBERED = Frames.FRAME_ROWS;

    private static final int INITIAL_SLOTS = 16;

    // the key columns of the other side's rows
    private final int[] askedKeys;
    private final int[] keys;
    // those of them in which NULL matches nothing
    private final int[] keysWithoutNull;
    private final List<Page> pages;
    // one row of each key, to compare a key with
    private int[] firstRows;
    private int groups;
    // the runs: key g's rows are at starts[g] to starts[g + 1] of rowOf and timeInUnit; after the last run are the rows
    // of the keys that match nothing
    private int[] rowOf;
    // a key's number plus one, 0 for an empty slot
    private int[] slots = new int[INITIAL_SLOTS];
    private int[] starts;
    private long[] timeInUnit;

    private KeyedRows(
            final List<Page> pages,
            final int[] keys,
            final int[] keysWithoutNull,
            final int[] askedKeys
    ) {
        this.pages = pages;
        this.keys = keys;
        this.keysWithoutNull = keysWithoutNull;
        this.askedKeys = askedKeys;
    }

    /**
     * The {@code rows} rows of {@code pages}, at most {@link #MAX_PAGES}, by their columns {@code keys}, none for one
     * key that all rows have; the other side's are its columns {@code askedKeys}. A row's time is its column
     * {@code timestamp}. NULL is a key like the rest. The caller counted {@link #ROW_BYTES} for each row. Null when
     * they have more than {@link AggKeys#MAX_GROUPS} keys.
     */
    static KeyedRows of(
            final List<Page> pages,
            final int rows,
            final int[] keys,
            final int[] askedKeys,
            final int timestamp,
            final QueryContext context
    ) {
        return of(pages, rows, keys, new int[0], askedKeys, timestamp, context);
    }

    /** As {@link #of(List, int, int[], int[], int, QueryContext)}, NULL in {@code keysWithoutNull} matching nothing. */
    static KeyedRows of(
            final List<Page> pages,
            final int rows,
            final int[] keys,
            final int[] keysWithoutNull,
            final int[] askedKeys,
            final int timestamp,
            final QueryContext context
    ) {
        final KeyedRows keyed = new KeyedRows(pages, keys, keysWithoutNull, askedKeys);
        return keyed.fill(rows, timestamp, context) ? keyed : null;
    }

    /** The heap the built rows take beside their pages. */
    long heapBytes() {
        return (long) Integer.BYTES * (firstRows.length + rowOf.length + slots.length + starts.length)
                + (long) Long.BYTES * timeInUnit.length;
    }

    /** The number of keys. */
    int groups() {
        return groups;
    }

    /** The first place of key {@code group}'s run; the run ends where the next key's starts. */
    int start(final int group) {
        return starts[group];
    }

    /** The row at place {@code at} of the runs. */
    int row(final int at) {
        return rowOf[at];
    }

    /** The time of the row at place {@code at} of the runs, in its column's unit. */
    long timeInUnit(final int at) {
        return timeInUnit[at];
    }

    Page pageOf(final int row) {
        return pages.get(row >>> Rows.PAGE_SHIFT);
    }

    int pageCount() {
        return pages.size();
    }

    /** What finds the keys of the other side's rows, for one thread. */
    Lookup lookup() {
        return new Lookup();
    }

    // false when the rows have too many keys
    private boolean fill(final int rows, final int timestamp, final QueryContext context) {
        final int[] groupOf = new int[rows];
        firstRows = new int[Math.min(rows, INITIAL_SLOTS)];
        final int[] counts = new int[Math.min(rows, AggKeys.MAX_GROUPS) + 1];
        int n = 0;
        for (int p = 0; p < pages.size(); p++) {
            context.check();
            final Page page = pages.get(p);
            final Vector time = page.columns[timestamp];
            for (int r = 0; r < page.size; r++) {
                int group = NONE;
                if (time.getLong(r) != Vector.NULL_LONG) {
                    group = groupOf(page, r, p << Rows.PAGE_SHIFT | r);
                    if (group == NONE) {
                        return false;
                    }
                    counts[group]++;
                }
                groupOf[n++] = group;
            }
        }
        starts = new int[groups + 1];
        for (int g = 0; g < groups; g++) {
            starts[g + 1] = starts[g] + (matches(firstRows[g]) ? counts[g] : 0);
        }
        // from here on, where the next row of a key goes
        int held = starts[groups];
        for (int g = 0; g < groups; g++) {
            final int count = counts[g];
            final boolean empty = starts[g] == starts[g + 1];
            counts[g] = empty ? held : starts[g];
            held += empty ? count : 0;
        }
        rowOf = new int[held];
        timeInUnit = new long[held];
        n = 0;
        for (int p = 0; p < pages.size(); p++) {
            context.check();
            final Page page = pages.get(p);
            final Vector time = page.columns[timestamp];
            for (int r = 0; r < page.size; r++) {
                final int group = groupOf[n++];
                if (group != NONE) {
                    final int at = counts[group]++;
                    rowOf[at] = p << Rows.PAGE_SHIFT | r;
                    timeInUnit[at] = time.getLong(r);
                }
            }
        }
        return true;
    }

    // whether the key of row matches itself: asked once for each key, as a test of each row would cost every join
    private boolean matches(final int row) {
        for (final int key : keysWithoutNull) {
            if (pageOf(row).columns[key].isNull(row & Rows.ROW_MASK)) {
                return false;
            }
        }
        return true;
    }

    // the number of the row's key, added when it is new; NONE when there is no number left for it
    private int groupOf(final Page page, final int r, final int row) {
        int slot = slot(page, r, keys);
        if (slots[slot] != 0) {
            return slots[slot] - 1;
        }
        if (groups == AggKeys.MAX_GROUPS) {
            return NONE;
        }
        if (groups + 1 > slots.length / 2) {
            slots = new int[2 * slots.length];
            for (int g = 0; g < groups; g++) {
                slots[slot(pageOf(firstRows[g]), firstRows[g] & Rows.ROW_MASK, keys)] = g + 1;
            }
            slot = slot(page, r, keys);
        }
        if (groups == firstRows.length) {
            firstRows = Arrays.copyOf(firstRows, 2 * groups);
        }
        firstRows[groups] = row;
        slots[slot] = ++groups;
        return groups - 1;
    }

    // the slot of the key in columns of the row, an empty one when no row has it
    private int slot(final Page page, final int row, final int[] columns) {
        long hash = 0L;
        for (final int column : columns) {
            hash = Hashing.combine(hash, Rows.hash(page.columns[column], row));
        }
        final int mask = slots.length - 1;
        int slot = (int) hash & mask;
        while (slots[slot] != 0 && !same(page, row, columns, firstRows[slots[slot] - 1])) {
            slot = (slot + 1) & mask;
        }
        return slot;
    }

    private boolean same(final Page page, final int row, final int[] columns, final int stored) {
        final Page storedPage = pageOf(stored);
        for (int k = 0; k < columns.length; k++) {
            if (!Rows.same(page.columns[columns[k]], row, storedPage.columns[keys[k]], stored & Rows.ROW_MASK)) {
                return false;
            }
        }
        return true;
    }

    /** Finds the keys of the other side's rows. */
    final class Lookup {

        // the dictionary the numbers in groupOfSymbol belong to
        private SymbolDictionary dictionary;
        // by symbol key: the number of its key plus two, 1 for one no row has, 0 when not looked up yet
        private int[] groupOfSymbol = new int[0];

        /** The number of the key of row {@code row} of {@code page}, a page of the other side, or {@link #NONE}. */
        int groupOf(final Page page, final int row) {
            if (groups == 0) {
                return NONE;
            }
            if (askedKeys.length != 1) {
                return lookUp(page, row);
            }
            // the one key's number, a SYMBOL's looked up once for each dictionary key
            final Vector key = page.columns[askedKeys[0]];
            final int symbol = key.symbolKey(row);
            if (symbol < 0 || symbol >= REMEMBERED) {
                return lookUp(page, row);
            }
            if (key.symbolDictionary() != dictionary) {
                dictionary = key.symbolDictionary();
                Arrays.fill(groupOfSymbol, 0);
            }
            if (symbol >= groupOfSymbol.length) {
                groupOfSymbol = Arrays.copyOf(groupOfSymbol, Math.max(symbol + 1, 2 * groupOfSymbol.length));
            }
            if (groupOfSymbol[symbol] == 0) {
                groupOfSymbol[symbol] = lookUp(page, row) + 2;
            }
            return groupOfSymbol[symbol] - 2;
        }

        private int lookUp(final Page page, final int row) {
            return askedKeys.length == 0 ? 0 : slots[slot(page, row, askedKeys)] - 1;
        }
    }
}
