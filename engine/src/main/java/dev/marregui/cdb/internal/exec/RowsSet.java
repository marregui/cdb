package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * Distinct whole rows, NULL equal to NULL: an open-addressing table of row indexes into a {@link RowsBuffer}, a
 * power-of-two table with linear probing over the rows' hashes; no removal.
 */
final class RowsSet {

    private final QueryMemory.Holding index = QueryMemory.hold();
    private final RowsBuffer rows;
    private int[] hashes = new int[16];
    private int[] slots = new int[16];
    private int mask = 15;

    RowsSet(final List<Field> fields) {
        rows = new RowsBuffer(fields);
    }

    /** Adds row {@code row} of {@code page}; false when an equal row is already in. */
    boolean add(final Page page, final int row) {
        final int hash = (int) Rows.hash(page, row);
        int slot = hash & mask;
        int entry;
        while ((entry = slots[slot]) != 0) {
            if (matches(entry - 1, hash, page, row)) {
                return false;
            }
            slot = (slot + 1) & mask;
        }
        if (rows.rowCount() == AggKeys.MAX_GROUPS) {
            throw new CdbException("cannot hold more distinct rows in memory [limit=" + AggKeys.MAX_GROUPS + ']', -1);
        }
        final int index = rows.add(page, row);
        if (index == hashes.length) {
            hashes = Arrays.copyOf(hashes, hashes.length * 2);
        }
        hashes[index] = hash;
        slots[slot] = index + 1;
        if ((index + 1) * 2 > slots.length) {
            grow();
        }
        return true;
    }

    /** True when a row equal to row {@code row} of {@code page} is in. */
    boolean contains(final Page page, final int row) {
        final int hash = (int) Rows.hash(page, row);
        int slot = hash & mask;
        int entry;
        while ((entry = slots[slot]) != 0) {
            if (matches(entry - 1, hash, page, row)) {
                return true;
            }
            slot = (slot + 1) & mask;
        }
        return false;
    }

    /**
     * The rows in, in the order they were added, as packed pages: every page full but the last. The pages become the
     * caller's, still counted as held by the query, so the set must not be added to afterwards.
     */
    List<Page> rows() {
        final QueryMemory memory = QueryMemory.current();
        final List<Page> out = new ArrayList<>(rows.pageCount());
        long bytes = 0L;
        for (int i = 0; i < rows.pageCount(); i++) {
            final Page own = rows.page(i).trimmed();
            bytes += own.heapBytes();
            out.add(own);
        }
        release();
        memory.add(bytes);
        return out;
    }

    /** Stops counting the rows: they are let go. */
    void release() {
        rows.release();
        index.release();
        hashes = null;
        slots = null;
    }

    private boolean matches(final int index, final int hash, final Page page, final int row) {
        return hashes[index] == hash && Rows.same(rows.pageOf(index), index & Rows.ROW_MASK, page, row);
    }

    private void grow() {
        final int capacity = slots.length * 2;
        if (capacity < 0) {
            throw new CdbException("cannot hold more distinct rows in memory [rows=" + rows.rowCount() + "]", -1);
        }
        index.set((long) Integer.BYTES * (hashes.length + capacity));
        final int[] grown = new int[capacity];
        final int m = capacity - 1;
        for (int i = 0, n = rows.rowCount(); i < n; i++) {
            int slot = hashes[i] & m;
            while (grown[slot] != 0) {
                slot = (slot + 1) & m;
            }
            grown[slot] = i + 1;
        }
        slots = grown;
        mask = m;
    }
}
