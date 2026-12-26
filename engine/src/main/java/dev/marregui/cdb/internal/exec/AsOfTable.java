package dev.marregui.cdb.internal.exec;

import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Hashing;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The right rows of an ASOF join by key: each key's rows are one run, in input order and so in time order. A row is
 * named by its page and its row in it, {@link #pageOf} and {@link Rows#ROW_MASK}. Rows without a time are left out, as
 * they match nothing. Not changed once built, so the frames of the left side search it on several threads, each with a
 * {@link Finder} of its own.
 */
final class AsOfTable {

    /** What {@link Finder#find} answers for a left row without a match. */
    static final int NONE = -1;
    /** The most pages a table takes, so that a row's name is an int. */
    static final int MAX_PAGES = 1 << 20;
    /**
     * The most heap a right row takes beside its page: its key's number (4), its place in the runs (8 + 4), its key's
     * start (4), first row (4) and slots, four per key, and the half of them the last growth read (16 + 8).
     */
    static final long ROW_BYTES = 48L;

    // a finder keeps what it found for as many keys as a frame has rows: more would cost more to make than they save
    private static final int REMEMBERED = Frames.FRAME_ROWS;
    private static final int INITIAL_SLOTS = 16;

    private final int[] leftKeys;
    private final int leftTimestamp;
    private final List<Page> pages;
    private final int[] rightKeys;
    private final AsOfTimes times;
    // one row of each key, to compare a key with
    private int[] firstRows;
    private int groups;
    // a key's number plus one, 0 for an empty slot
    private int[] slots = new int[INITIAL_SLOTS];
    // the runs: key g's rows are at starts[g] to starts[g + 1] of rowOf and timeInUnit
    private int[] rowOf;
    private int[] starts;
    private long[] timeInUnit;

    private AsOfTable(final List<Page> pages, final Plan.AsOfJoin plan, final AsOfTimes times) {
        this.pages = pages;
        this.times = times;
        leftTimestamp = plan.leftTimestamp();
        leftKeys = plan.keys().stream().mapToInt(Plan.AsOfKey::left).toArray();
        rightKeys = plan.keys().stream().mapToInt(Plan.AsOfKey::right).toArray();
    }

    /**
     * The table of the {@code rows} rows of {@code pages}, at most {@link #MAX_PAGES}, whose caller counted
     * {@link #ROW_BYTES} for each; null when they have more than {@link AggKeys#MAX_GROUPS} keys.
     */
    static AsOfTable of(
            final List<Page> pages,
            final int rows,
            final Plan.AsOfJoin plan,
            final AsOfTimes times,
            final QueryContext context
    ) {
        final AsOfTable table = new AsOfTable(pages, plan, times);
        return table.fill(rows, plan.rightTimestamp(), context) ? table : null;
    }

    /** A finder for left rows that ascend by time, for one thread. */
    Finder finder() {
        return new Finder();
    }

    Page pageOf(final int row) {
        return pages.get(row >>> Rows.PAGE_SHIFT);
    }

    int pageIndex(final int row) {
        return row >>> Rows.PAGE_SHIFT;
    }

    int pageCount() {
        return pages.size();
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
            starts[g + 1] = starts[g] + counts[g];
        }
        // from here on, where the next row of a key goes
        System.arraycopy(starts, 0, counts, 0, groups);
        rowOf = new int[starts[groups]];
        timeInUnit = new long[starts[groups]];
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

    // the number of the right row's key, added when it is new; NONE when there is no number left for it
    private int groupOf(final Page page, final int r, final int row) {
        int slot = slot(page, r, rightKeys);
        if (slots[slot] != 0) {
            return slots[slot] - 1;
        }
        if (groups == AggKeys.MAX_GROUPS) {
            return NONE;
        }
        if (groups + 1 > slots.length / 2) {
            slots = new int[2 * slots.length];
            for (int g = 0; g < groups; g++) {
                slots[slot(pageOf(firstRows[g]), firstRows[g] & Rows.ROW_MASK, rightKeys)] = g + 1;
            }
            slot = slot(page, r, rightKeys);
        }
        if (groups == firstRows.length) {
            firstRows = Arrays.copyOf(firstRows, 2 * groups);
        }
        firstRows[groups] = row;
        slots[slot] = ++groups;
        return groups - 1;
    }

    // the slot of the key in columns of the row, an empty one when the table does not hold it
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
            if (!Rows.same(page.columns[columns[k]], row, storedPage.columns[rightKeys[k]], stored & Rows.ROW_MASK)) {
                return false;
            }
        }
        return true;
    }

    /** Finds the right row in force at each of the left rows it is given, which ascend by time. */
    final class Finder {

        // the left dictionary the numbers in groupOfSymbol belong to
        private SymbolDictionary dictionary;
        // by symbol key: the number of its key plus two, 1 for one the table does not hold, 0 when not looked up yet
        private int[] groupOfSymbol = new int[0];
        // by key number: the first row of its run after the last left row of the key, plus one, 0 for none yet; null
        // when the table has too many keys
        private final int[] nextOf = groups <= REMEMBERED ? new int[groups] : null;

        /** The right row in force at row {@code row} of {@code page}, or {@link #NONE}. */
        int find(final Page page, final int row) {
            final long leftInUnit = page.columns[leftTimestamp].getLong(row);
            if (leftInUnit == Vector.NULL_LONG || groups == 0) {
                return NONE;
            }
            final int group = leftKeys.length == 1 ? groupOf(page, row) : lookUp(page, row);
            if (group == NONE) {
                return NONE;
            }
            final int next = next(group, leftInUnit);
            return next == starts[group] || times.pastTolerance(leftInUnit, timeInUnit[next - 1])
                    ? NONE
                    : rowOf[next - 1];
        }

        // the first row of the key's run after the time
        private int next(final int group, final long leftInUnit) {
            final int end = starts[group + 1];
            int next;
            if (nextOf != null && nextOf[group] != 0) {
                next = nextOf[group] - 1;
                while (next < end && !times.rightAfter(timeInUnit[next], leftInUnit)) {
                    next++;
                }
            } else {
                next = starts[group];
                int high = end;
                while (next < high) {
                    final int middle = (next + high) >>> 1;
                    if (times.rightAfter(timeInUnit[middle], leftInUnit)) {
                        high = middle;
                    } else {
                        next = middle + 1;
                    }
                }
            }
            if (nextOf != null) {
                nextOf[group] = next + 1;
            }
            return next;
        }

        // the one key's number, a SYMBOL's looked up once for each dictionary key
        private int groupOf(final Page page, final int row) {
            final Vector key = page.columns[leftKeys[0]];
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
            return leftKeys.length == 0 ? 0 : slots[slot(page, row, leftKeys)] - 1;
        }
    }
}
