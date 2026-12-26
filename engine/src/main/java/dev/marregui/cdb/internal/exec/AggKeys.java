package dev.marregui.cdb.internal.exec;

import java.util.Arrays;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.agg.Values;
import dev.marregui.cdb.internal.vector.Hashing;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The distinct key tuples seen, numbered from 0 in first-seen order: an open-addressing table of group numbers over
 * one {@link Values} column per key. NULL equals NULL, so NULL keys form one group. With no key column every row is
 * group 0. A SYMBOL key whose vector carries keys in the dictionary the table saw first is compared by key, without
 * decoding; any other by its text. A text hashes alike either way. With exactly one key column, of type SYMBOL,
 * a row carrying a key of that dictionary finds its group by the key, dense from 0, without
 * hashing; the first row of each key takes the hashed path, so a group is numbered, hashed and slotted alike on both.
 * With exactly a LONG or TIMESTAMP key then a SYMBOL key (a SAMPLE BY bucket and one SYMBOL key), the groups of the
 * current first-key value are cached by dictionary key, emptied when that value changes: a row of the same first-key
 * value as the row before finds its group by its key, without hashing, once a row of its key has probed for it.
 */
final class AggKeys {

    /**
     * The most groups a table holds, and the most distinct rows a set operation holds: the most rows a result holds
     * (the server's row limit, as the IN subquery's set takes it; a test ties the two), as every group stays in memory
     * until the last input row is read. Past it the query fails rather than run the heap out.
     */
    static final int MAX_GROUPS = 1_000_000;
    private static final int INITIAL_GROUPS = 16;
    private static final int INITIAL_SLOTS = 64;
    // the dense arrays' bound, set by the design: DENSE_KEYS slots whatever the groups, else 32 bytes per group, so
    // groupByKey (4-byte slots) stays within 16 KiB or KEYS_PER_GROUP slots per group, and groupByBucketKey (8-byte
    // slots) within 32 KiB or BUCKET_KEYS_PER_GROUP slots per group
    private static final int DENSE_KEYS = 4096;
    private static final int KEYS_PER_GROUP = 8;
    private static final int BUCKET_KEYS_PER_GROUP = KEYS_PER_GROUP / 2;
    // the largest array size every JVM allocates
    private static final int MAX_ARRAY_SIZE = Integer.MAX_VALUE - 8;
    // the stamp half of a slot of groupByBucketKey, and one step of the stamp
    private static final long STAMP_MASK = 0xFFFF_FFFF_0000_0000L;
    private static final long STAMP_STEP = 1L << 32;

    // true with a LONG or TIMESTAMP key then a SYMBOL key, when the groups of a first-key value are cached by key
    private final boolean bucketSymbol;
    private final Values[] columns;
    // per key column the dictionary of the first vector seen that carries keys, null until one is seen
    private final SymbolDictionary[] dictionaries;
    // per SYMBOL key column, per group the key of its value in that column's dictionary or Vector.NO_KEY; null for
    // other columns
    private final int[][] symbolKeys;
    // the first-key value whose groups groupByBucketKey caches
    private long bucket = Vector.NULL_LONG;
    // with bucketSymbol, per key of the SYMBOL column's dictionary, the stamp of the first-key value it was set under
    // (high half) and group + 1 (low half): a slot of another stamp is empty; null until a page takes that path; its
    // length never exceeds the dictionary's keys, nor DENSE_KEYS or BUCKET_KEYS_PER_GROUP slots per group
    private long[] groupByBucketKey;
    // with one SYMBOL key column, group + 1 per key of that column's dictionary, 0 for a key no row has carried yet;
    // null for any other key set
    private int[] groupByKey;
    private int[] hashes = new int[INITIAL_GROUPS];
    private int size;
    // group + 1 per slot, 0 for an empty slot
    private int[] slots = new int[INITIAL_SLOTS];
    // the stamp of bucket's slots in groupByBucketKey, never 0, so a slot never set is empty
    private long stamp = STAMP_STEP;

    AggKeys(final List<CdbType> types) {
        this(types, true);
    }

    /** {@code cacheBuckets} false keeps a LONG or TIMESTAMP key then a SYMBOL key on the hashed path. */
    AggKeys(final List<CdbType> types, final boolean cacheBuckets) {
        columns = new Values[types.size()];
        dictionaries = new SymbolDictionary[columns.length];
        symbolKeys = new int[columns.length][];
        for (int k = 0; k < columns.length; k++) {
            columns[k] = new Values(types.get(k));
            if (types.get(k) == CdbType.SYMBOL) {
                symbolKeys[k] = new int[INITIAL_GROUPS];
            }
        }
        groupByKey = columns.length == 1 && symbolKeys[0] != null ? new int[INITIAL_GROUPS] : null;
        bucketSymbol = cacheBuckets && columns.length == 2 && symbolKeys[1] != null
                && (types.get(0) == CdbType.LONG || types.get(0).isTimestamp());
    }

    /** The slots of the cache of a first-key value's groups, of a LONG or TIMESTAMP then SYMBOL key: 0 until used. */
    @TestOnly
    int bucketCacheSlots() {
        return groupByBucketKey == null ? 0 : groupByBucketKey.length;
    }

    /** The group of row {@code row} of {@code keys}, one vector per key column, added when new. */
    int groupOf(final Vector[] keys, final int row) {
        if (groupByKey != null) {
            final int key = keyOf(0, keys[0], row);
            if (key != Vector.NO_KEY) {
                if (key < groupByKey.length && groupByKey[key] != 0) {
                    return groupByKey[key] - 1;
                }
                // the key's value may already have a group, from a row that held it as text or from a merge
                final int group = probed(keys, row);
                setGroupByKey(key, group);
                return group;
            }
        }
        return probed(keys, row);
    }

    /**
     * The group of the key tuple of group {@code otherGroup} of {@code other}, a table of the same key types, added
     * when new.
     */
    int groupOf(final AggKeys other, final int otherGroup) {
        // both tables hash a tuple alike, so the other's hash is this one's
        final int hash = other.hashes[otherGroup];
        final int mask = slots.length - 1;
        int i = hash & mask;
        while (slots[i] != 0) {
            final int group = slots[i] - 1;
            if (hashes[group] == hash && same(group, other, otherGroup)) {
                return group;
            }
            i = (i + 1) & mask;
        }
        final int group = size;
        for (int k = 0; k < columns.length; k++) {
            columns[k].ensure(group + 1);
            columns[k].set(group, other.columns[k], otherGroup);
            if (symbolKeys[k] != null) {
                if (dictionaries[k] == null) {
                    dictionaries[k] = other.dictionaries[k];
                }
                setSymbolKey(k, group, other.dictionaries[k] == dictionaries[k]
                        ? other.symbolKeys[k][otherGroup]
                        : Vector.NO_KEY);
            }
        }
        return added(i, hash);
    }

    /** True when rows {@code a} and {@code b} of {@code keys} hold the same key tuple, so they share a group. */
    boolean sameRows(final Vector[] keys, final int a, final int b) {
        for (int k = 0; k < columns.length; k++) {
            if (symbolKeys[k] != null) {
                // two keys of one vector are of one dictionary
                final int keyA = keys[k].symbolKey(a);
                final int keyB = keys[k].symbolKey(b);
                if (keyA != Vector.NO_KEY && keyB != Vector.NO_KEY) {
                    if (keyA != keyB) {
                        return false;
                    }
                    continue;
                }
            }
            if (!Values.equal(keys[k], a, b)) {
                return false;
            }
        }
        return true;
    }

    /** The heap the table takes, estimated. */
    long heapBytes() {
        long bytes = (long) Integer.BYTES * (hashes.length + slots.length)
                + (groupByKey == null ? 0L : (long) Integer.BYTES * groupByKey.length)
                + (groupByBucketKey == null ? 0L : (long) Long.BYTES * groupByBucketKey.length);
        for (int k = 0; k < columns.length; k++) {
            bytes += columns[k].heapBytes();
            if (symbolKeys[k] != null) {
                bytes += (long) Integer.BYTES * symbolKeys[k].length;
            }
        }
        return bytes;
    }

    int size() {
        return size;
    }

    /** Writes key column {@code key} of {@code group} to {@code out[row]}, a vector of that column's type. */
    void write(final int group, final int key, final Vector out, final int row) {
        columns[key].write(group, out, row);
    }

    // numbers the next group, whose key columns are set: its hash kept, its slot taken, the table grown when due
    private int added(final int slot, final int hash) {
        final int group = size;
        if (group == MAX_GROUPS) {
            throw new CdbException("cannot hold more groups in memory [limit=" + MAX_GROUPS + ']', -1);
        }
        if (group == hashes.length) {
            hashes = Arrays.copyOf(hashes, Math.max(hashes.length * 2, group + 1));
        }
        hashes[group] = hash;
        slots[slot] = group + 1;
        size++;
        // a load factor of at most one half keeps probe runs short
        if (size > slots.length >>> 1) {
            rehash();
        }
        return group;
    }

    // groupsOf of a first key then a SYMBOL key carried in the table's dictionary: a row of the cached first-key value
    // whose key has a slot takes its group from it, any other probes and fills the slot when it has a key
    private void bucketGroupsOf(final Vector[] keys, final int rows, final int[] out) {
        final Vector buckets = keys[0];
        final Vector symbols = keys[1];
        if (groupByBucketKey == null) {
            groupByBucketKey = new long[0];
        }
        for (int row = 0; row < rows; row++) {
            final long value = buckets.getLong(row);
            if (value != bucket) {
                nextBucket(value);
            }
            final int key = symbols.symbolKey(row);
            final long[] dense = groupByBucketKey;
            final long slot = key >= 0 && key < dense.length ? dense[key] : 0L;
            if ((slot & STAMP_MASK) == stamp) {
                out[row] = (int) slot - 1;
            } else {
                final int group = probed(keys, row);
                if (key >= 0) {
                    setBucketKey(key, group);
                }
                out[row] = group;
            }
        }
    }

    // the length groupByBucketKey needs to hold `key`: its own, else within DENSE_KEYS or BUCKET_KEYS_PER_GROUP slots
    // per group and within the dictionary's keys, at least half again as long, so growth amortises, unless it then
    // holds every key of the dictionary; -1 when the key is left to the hashed path
    private int bucketLength(final int key) {
        final int length = groupByBucketKey.length;
        if (key < length) {
            return length;
        }
        final int keys = dictionaries[1].size();
        final long bound = Math.min(
                Math.min(Math.max(DENSE_KEYS, (long) BUCKET_KEYS_PER_GROUP * size), keys),
                MAX_ARRAY_SIZE);
        final long grown = Math.min(Math.max((long) length << 1, key + 1L), bound);
        return key < grown && (grown >= length + (length >> 1) || grown == keys) ? (int) grown : -1;
    }

    // the length a dense array by key of length `length` needs to hold `key`: its own, double it or the key + 1 when
    // that is further, or -1 when the key is left to the hashed path
    // a key past the array's length is kept only while the array stays within DENSE_KEYS or KEYS_PER_GROUP slots per
    // group, so a few high keys of a large dictionary take the hashed path instead of an array sized by the key
    private int denseLength(final int key, final int length) {
        if (key < length) {
            return length;
        }
        if (key >= Math.max(DENSE_KEYS, (long) KEYS_PER_GROUP * size)) {
            return -1;
        }
        if (key >= MAX_ARRAY_SIZE) {
            throw new CdbException("cannot grow the symbol key table [key=" + key + ']', -1);
        }
        return (int) Math.min(Math.max((long) length << 1, key + 1L), MAX_ARRAY_SIZE);
    }

    /** The hash of the key of row {@code row}, whose low bits choose its slot. */
    int hash(final Vector[] keys, final int row) {
        if (columns.length == 0) {
            return 0;
        }
        long h = Values.hash(keys[0], row);
        for (int k = 1; k < columns.length; k++) {
            h = Hashing.combine(h, Values.hash(keys[k], row));
        }
        return (int) h;
    }

    // the key of value row of vector in key column k's dictionary, Vector.NO_KEY when the vector carries none of it;
    // the first vector that carries keys gives the column its dictionary
    private int keyOf(final int k, final Vector vector, final int row) {
        final SymbolDictionary carried = vector.symbolDictionary();
        if (carried == null || vector.isNull(row)) {
            return Vector.NO_KEY;
        }
        if (dictionaries[k] == null) {
            dictionaries[k] = carried;
        }
        return carried == dictionaries[k] ? vector.symbolKey(row) : Vector.NO_KEY;
    }

    /**
     * The group of each of rows {@code 0..rows-1} of a single SYMBOL key column, or of a LONG or TIMESTAMP key then a
     * SYMBOL key column, of the table's dictionary, in {@code out}: by its dictionary key (and, for the pair, the
     * first key's value) where a row of it found its group, else as {@link #groupOf(Vector[], int)}: true; false,
     * {@code out} untouched, for keys of another shape or dictionary.
     */
    boolean groupsOf(final Vector[] keys, final int rows, final int[] out) {
        if (groupByKey == null && !bucketSymbol || rows == 0) {
            return false;
        }
        final int k = columns.length - 1;
        final Vector vector = keys[k];
        final SymbolDictionary carried = vector.symbolDictionary();
        if (carried == null) {
            return false;
        }
        if (dictionaries[k] == null) {
            dictionaries[k] = carried;
        }
        if (carried != dictionaries[k]) {
            return false;
        }
        if (bucketSymbol) {
            bucketGroupsOf(keys, rows, out);
            return true;
        }
        for (int row = 0; row < rows; row++) {
            final int key = vector.symbolKey(row);
            final int[] dense = groupByKey;
            out[row] = key >= 0 && key < dense.length && dense[key] != 0 ? dense[key] - 1 : groupOf(keys, row);
        }
        return true;
    }

    // a new first-key value: the next stamp empties every slot of groupByBucketKey, which are cleared only when the
    // stamps wrap
    private void nextBucket(final long value) {
        bucket = value;
        stamp += STAMP_STEP;
        if (stamp == 0L) {
            Arrays.fill(groupByBucketKey, 0L);
            stamp = STAMP_STEP;
        }
    }

    // the group of row row of keys found by its hash and probe, added when new
    private int probed(final Vector[] keys, final int row) {
        final int hash = hash(keys, row);
        final int mask = slots.length - 1;
        int i = hash & mask;
        while (slots[i] != 0) {
            final int group = slots[i] - 1;
            if (hashes[group] == hash && same(group, keys, row)) {
                return group;
            }
            i = (i + 1) & mask;
        }
        final int group = size;
        for (int k = 0; k < columns.length; k++) {
            columns[k].ensure(group + 1);
            columns[k].set(group, keys[k], row);
            if (symbolKeys[k] != null) {
                setSymbolKey(k, group, keyOf(k, keys[k], row));
            }
        }
        return added(i, hash);
    }

    private void rehash() {
        final int capacity = slots.length * 2;
        if (capacity <= 0) {
            throw new CdbException("cannot grow the key table [slots=" + slots.length + ']', -1);
        }
        slots = new int[capacity];
        final int mask = capacity - 1;
        for (int group = 0; group < size; group++) {
            int i = hashes[group] & mask;
            while (slots[i] != 0) {
                i = (i + 1) & mask;
            }
            slots[i] = group + 1;
        }
    }

    private boolean same(final int group, final AggKeys other, final int otherGroup) {
        for (int k = 0; k < columns.length; k++) {
            if (symbolKeys[k] != null && other.dictionaries[k] == dictionaries[k]) {
                final int key = other.symbolKeys[k][otherGroup];
                final int mine = symbolKeys[k][group];
                if (key != Vector.NO_KEY && mine != Vector.NO_KEY) {
                    if (key != mine) {
                        return false;
                    }
                    continue;
                }
            }
            if (!columns[k].sameAs(group, other.columns[k], otherGroup)) {
                return false;
            }
        }
        return true;
    }

    private boolean same(final int group, final Vector[] keys, final int row) {
        for (int k = 0; k < columns.length; k++) {
            if (symbolKeys[k] != null && keys[k].symbolDictionary() == dictionaries[k]) {
                final int key = keys[k].symbolKey(row);
                final int mine = symbolKeys[k][group];
                if (key != Vector.NO_KEY && mine != Vector.NO_KEY) {
                    if (key != mine) {
                        return false;
                    }
                    continue;
                }
            }
            if (!columns[k].sameAs(group, keys[k], row)) {
                return false;
            }
        }
        return true;
    }

    private void setBucketKey(final int key, final int group) {
        final int length = bucketLength(key);
        if (length < 0) {
            return;
        }
        if (length != groupByBucketKey.length) {
            groupByBucketKey = Arrays.copyOf(groupByBucketKey, length);
        }
        groupByBucketKey[key] = stamp | (group + 1);
    }

    private void setGroupByKey(final int key, final int group) {
        final int length = denseLength(key, groupByKey.length);
        if (length < 0) {
            return;
        }
        if (length != groupByKey.length) {
            groupByKey = Arrays.copyOf(groupByKey, length);
        }
        groupByKey[key] = group + 1;
    }

    private void setSymbolKey(final int k, final int group, final int key) {
        if (group == symbolKeys[k].length) {
            symbolKeys[k] = Arrays.copyOf(symbolKeys[k], Math.max(symbolKeys[k].length * 2, group + 1));
        }
        symbolKeys[k][group] = key;
    }
}
