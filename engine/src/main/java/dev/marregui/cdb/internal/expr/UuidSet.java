package dev.marregui.cdb.internal.expr;

import java.util.Arrays;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.Uuids;

/**
 * A set of UUIDs that are not NULL, by their halves, in one open-addressing table. Not changed once filled, so several
 * threads may read it.
 */
final class UuidSet {

    private static final int INITIAL_SLOTS = 16;

    private int size;
    // slot i's high half at 2i, its low half at 2i + 1; NULL's halves mark an empty slot
    private long[] slots = empty(INITIAL_SLOTS);

    void add(final long high, final long low) {
        final int at = find(high, low);
        if (!Uuids.isNull(slots[at], slots[at + 1])) {
            return;
        }
        slots[at] = high;
        slots[at + 1] = low;
        // a load factor of at most one half keeps probe runs short
        if (++size > slots.length >>> 2) {
            rehash();
        }
    }

    boolean contains(final long high, final long low) {
        final int at = find(high, low);
        return !Uuids.isNull(slots[at], slots[at + 1]);
    }

    long heapBytes() {
        return (long) Long.BYTES * slots.length;
    }

    private static long[] empty(final int slots) {
        final long[] halves = new long[2 * slots];
        Arrays.fill(halves, Uuids.NULL_HALF);
        return halves;
    }

    // the index of the pair's high half, or of the empty slot where it goes
    private int find(final long high, final long low) {
        final int mask = (slots.length >>> 1) - 1;
        long h = (high ^ low * 0xBF58476D1CE4E5B9L) * 0x9E3779B97F4A7C15L;
        h ^= h >>> 32;
        int slot = (int) h & mask;
        while (true) {
            final long slotHigh = slots[2 * slot];
            final long slotLow = slots[2 * slot + 1];
            if (slotHigh == high && slotLow == low || Uuids.isNull(slotHigh, slotLow)) {
                return 2 * slot;
            }
            slot = slot + 1 & mask;
        }
    }

    private void rehash() {
        final long[] old = slots;
        if (old.length > 1 << 29) {
            throw new CdbException("cannot hold more UUIDs in a set [size=" + size + ']', -1);
        }
        slots = empty(old.length);
        for (int i = 0; i < old.length; i += 2) {
            if (!Uuids.isNull(old[i], old[i + 1])) {
                final int at = find(old[i], old[i + 1]);
                slots[at] = old[i];
                slots[at + 1] = old[i + 1];
            }
        }
    }
}
