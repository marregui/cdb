package dev.marregui.cdb.internal.store.partition;

import java.util.Arrays;

import dev.marregui.cdb.internal.store.files.Growth;
import dev.marregui.cdb.internal.store.wal.RowBlock;

/**
 * The dictionary keys of one SYMBOL column of a block, found by the values' bytes: a String is made of a value the
 * first time a row holds it, and only then is the table's dictionary asked. The dictionary meets each value where its
 * first row stands, so it gives new values the keys it would give them asked for every row. A value rows share is read
 * once: its start tells it from then on. The block's rows must not change meanwhile. Used by one thread.
 */
public final class SymbolKeys {

    // a power of two; a sizing hint
    private static final int INITIAL_SLOTS = 256;

    private final int column;
    private final RowBlock rows;
    private final SymbolTable table;
    // open addressing, a slot's place from its hash: the first row of a value, plus one, 0 for an empty slot, with the
    // value's hash and key
    private int[] firstRows = new int[INITIAL_SLOTS];
    private int[] hashes = new int[INITIAL_SLOTS];
    private int[] keys = new int[INITIAL_SLOTS];
    private int count;
    // the same of the values rows share, a slot's place from the value's start, -1 for an empty slot
    private long[] starts = new long[INITIAL_SLOTS];
    private int[] startKeys = new int[INITIAL_SLOTS];
    private int startCount;

    /** The keys {@code table} gives the values of SYMBOL {@code column} of {@code rows}. */
    public SymbolKeys(final SymbolTable table, final RowBlock rows, final int column) {
        this.table = table;
        this.rows = rows;
        this.column = column;
        Arrays.fill(starts, -1L);
    }

    /** The key of the value of {@code row}, added to the dictionary when new; -1 for NULL. */
    public int key(final int row) {
        final int length = rows.valueLength(column, row);
        if (length < 0) {
            return -1;
        }
        // values without bytes start where the next value does
        if (length == 0 || !rows.isShared(column, row)) {
            return keyOfText(row);
        }
        final long start = rows.valueStart(column, row);
        final int slot = startSlot(start);
        if (starts[slot] == start) {
            return startKeys[slot];
        }
        final int key = keyOfText(row);
        starts[slot] = start;
        startKeys[slot] = key;
        startCount++;
        if (startCount > starts.length / 2) {
            growStarts();
        }
        return key;
    }

    private int keyOfText(final int row) {
        final int hash = mix(rows.textHash(column, row));
        final int mask = firstRows.length - 1;
        int slot = hash & mask;
        while (firstRows[slot] != 0) {
            if (hashes[slot] == hash && rows.textEquals(column, firstRows[slot] - 1, row)) {
                return keys[slot];
            }
            slot = (slot + 1) & mask;
        }
        final int key = table.intern(rows.textAt(column, row));
        firstRows[slot] = row + 1;
        hashes[slot] = hash;
        keys[slot] = key;
        count++;
        if (count > firstRows.length / 2) {
            grow();
        }
        return key;
    }

    private static int mix(final int hash) {
        final int h = hash * 0x9E3779B9;
        return h ^ (h >>> 16);
    }

    // the slot that holds start, else the free one it goes to
    private int startSlot(final long start) {
        final int mask = starts.length - 1;
        int slot = mix(Long.hashCode(start)) & mask;
        while (starts[slot] != start && starts[slot] != -1L) {
            slot = (slot + 1) & mask;
        }
        return slot;
    }

    private void growStarts() {
        final long[] oldStarts = starts;
        final int[] oldKeys = startKeys;
        final int slots = Growth.doubled(oldStarts.length, "symbol slots");
        startKeys = new int[slots];
        starts = new long[slots];
        Arrays.fill(starts, -1L);
        for (int i = 0; i < oldStarts.length; i++) {
            if (oldStarts[i] != -1L) {
                final int slot = startSlot(oldStarts[i]);
                starts[slot] = oldStarts[i];
                startKeys[slot] = oldKeys[i];
            }
        }
    }

    private void grow() {
        final int[] oldRows = firstRows;
        final int[] oldHashes = hashes;
        final int[] oldKeys = keys;
        final int slots = Growth.doubled(oldRows.length, "symbol slots");
        firstRows = new int[slots];
        hashes = new int[slots];
        keys = new int[slots];
        final int mask = slots - 1;
        for (int i = 0; i < oldRows.length; i++) {
            if (oldRows[i] != 0) {
                int slot = oldHashes[i] & mask;
                while (firstRows[slot] != 0) {
                    slot = (slot + 1) & mask;
                }
                firstRows[slot] = oldRows[i];
                hashes[slot] = oldHashes[i];
                keys[slot] = oldKeys[i];
            }
        }
    }
}
