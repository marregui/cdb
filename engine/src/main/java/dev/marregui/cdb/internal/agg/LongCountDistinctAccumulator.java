package dev.marregui.cdb.internal.agg;

import java.util.Arrays;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.vector.Hashing;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * {@code count_distinct} of LONG, TIMESTAMP, DOUBLE, BOOLEAN or UUID: one open-addressing table of (group, value bits)
 * pairs for all groups, NULLs skipped. DOUBLE values compare by their bits, BOOLEAN as 0 and 1.
 */
final class LongCountDistinctAccumulator implements Accumulator {

    // a slot whose group is EMPTY holds no pair; groups are indexes, never negative
    private static final int EMPTY = -1;
    private static final int INITIAL_SLOTS = 64;
    // the end of a chain of slots
    private static final int NO_SLOT = -1;

    // per group its first slot, per slot the next slot of its group: the pairs of one group without a pass over the
    // whole table, built when this table is first merged from, dropped when it gains a pair
    private int[] chainHeads;
    private int[] chainNext;
    private long[] counts = new long[16];
    private int[] groups = emptySlots(INITIAL_SLOTS);
    private long[] keys = new long[INITIAL_SLOTS];
    // the low halves of UUID keys, whose high halves are keys; null for the types of one long
    private long[] lows;
    private int size;

    LongCountDistinctAccumulator(final boolean uuid) {
        lows = uuid ? new long[INITIAL_SLOTS] : null;
    }

    @Override
    public void add(final int group, final Vector value, final int row) {
        switch (value.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                final long v = value.getLong(row);
                if (v != Vector.NULL_LONG) {
                    insert(group, v, 0L);
                }
            }
            case DOUBLE -> {
                final double v = value.getDouble(row);
                if (!Double.isNaN(v)) {
                    insert(group, Double.doubleToLongBits(v), 0L);
                }
            }
            case BOOLEAN -> {
                if (!value.isNull(row)) {
                    insert(group, value.getBoolean(row) ? 1L : 0L, 0L);
                }
            }
            case UUID -> {
                final long high = value.uuidHigh(row);
                final long low = value.uuidLow(row);
                if (!Uuids.isNull(high, low)) {
                    insert(group, high, low);
                }
            }
            case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY ->
                    throw new IllegalStateException("cannot count values as numbers [type=" + value.type + ']');
        }
    }

    @Override
    public void addAll(final int[] groupOfRow, final Vector value, final int rows) {
        if (value.type == CdbType.LONG || value.type.isTimestamp()) {
            for (int i = 0; i < rows; i++) {
                final long v = value.getLong(i);
                if (v != Vector.NULL_LONG) {
                    insert(groupOfRow[i], v, 0L);
                }
            }
        } else {
            for (int i = 0; i < rows; i++) {
                add(groupOfRow[i], value, i);
            }
        }
    }

    @Override
    public void ensure(final int groupCount) {
        if (groupCount > counts.length) {
            counts = Arrays.copyOf(counts, Values.grownCapacity(counts.length, groupCount));
        }
    }

    @Override
    public long heapBytes() {
        final long keyLongs = lows == null ? keys.length : 2L * keys.length;
        final long chains = chainHeads == null ? 0L : (long) chainHeads.length + chainNext.length;
        return Long.BYTES * (counts.length + keyLongs) + Integer.BYTES * (groups.length + chains);
    }

    @Override
    public void merge(final int group, final Accumulator from, final int fromGroup) {
        assert from != this : "cannot merge an accumulator into itself";
        final LongCountDistinctAccumulator other = (LongCountDistinctAccumulator) from;
        if (other.counts[fromGroup] == 0) {
            return;
        }
        other.chain();
        for (int i = other.chainHeads[fromGroup]; i != NO_SLOT; i = other.chainNext[i]) {
            insert(group, other.keys[i], other.low(i));
        }
    }

    @Override
    public void write(final int group, final Vector out, final int row) {
        Aggregates.writeLong(counts[group], out, row);
    }

    private static int[] emptySlots(final int capacity) {
        final int[] slots = new int[capacity];
        Arrays.fill(slots, EMPTY);
        return slots;
    }

    private void chain() {
        if (chainHeads != null) {
            return;
        }
        final int[] heads = new int[counts.length];
        Arrays.fill(heads, NO_SLOT);
        final int[] next = new int[keys.length];
        for (int i = 0; i < keys.length; i++) {
            if (groups[i] != EMPTY) {
                next[i] = heads[groups[i]];
                heads[groups[i]] = i;
            }
        }
        chainHeads = heads;
        chainNext = next;
    }

    private void insert(final int group, final long key, final long low) {
        final int mask = keys.length - 1;
        int i = slot(group, key, low, mask);
        while (groups[i] != EMPTY) {
            if (groups[i] == group && keys[i] == key && low(i) == low) {
                return;
            }
            i = (i + 1) & mask;
        }
        groups[i] = group;
        keys[i] = key;
        if (lows != null) {
            lows[i] = low;
        }
        counts[group]++;
        chainHeads = null;
        chainNext = null;
        // a load factor of at most one half keeps probe runs short
        if (++size > keys.length >>> 1) {
            rehash();
        }
    }

    private long low(final int i) {
        return lows == null ? 0L : lows[i];
    }

    private void rehash() {
        final int[] oldGroups = groups;
        final long[] oldKeys = keys;
        final long[] oldLows = lows;
        final int capacity = Values.grownCapacity(oldKeys.length, oldKeys.length * 2L);
        QueryMemory.current().require((Integer.BYTES + (oldLows == null ? 1L : 2L) * Long.BYTES) * capacity);
        groups = emptySlots(capacity);
        keys = new long[capacity];
        lows = oldLows == null ? null : new long[capacity];
        final int mask = capacity - 1;
        for (int j = 0; j < oldKeys.length; j++) {
            if (oldGroups[j] != EMPTY) {
                final long low = oldLows == null ? 0L : oldLows[j];
                int i = slot(oldGroups[j], oldKeys[j], low, mask);
                while (groups[i] != EMPTY) {
                    i = (i + 1) & mask;
                }
                groups[i] = oldGroups[j];
                keys[i] = oldKeys[j];
                if (lows != null) {
                    lows[i] = low;
                }
            }
        }
    }

    // low is not read for a key of one long
    private int slot(final int group, final long key, final long low, final int mask) {
        final long hash = lows == null ? Hashing.ofInGroup(key, group) : Hashing.inGroup(Hashing.of(key, low), group);
        return (int) hash & mask;
    }
}
