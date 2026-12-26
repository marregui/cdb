package dev.marregui.cdb.internal.store.partition;

import java.util.concurrent.atomic.AtomicLong;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;

/**
 * The heap a store's symbol dictionaries hold, by a stated estimate, and the bound past which a transaction brings
 * them no new value. The dictionaries stay in memory while their tables are open, so one that outgrew the heap would
 * end the process and every open after it. Opening and replaying a table count but are never refused. Safe from any
 * thread.
 */
public final class SymbolBudget {

    // a String and its array, headers and padding aside from the characters, as HotSpot lays them out with compressed
    // references: 24 and 16 bytes
    private static final int VALUE_BYTES = 40;
    // the value's reference, in an array that doubles
    private static final int REFERENCE_BYTES = 8;
    // the value's hash, in an array of the same length, once a query has asked for one
    private static final int HASH_BYTES = 16;
    // the value's slots in a hash table that is between a quarter and half full, 4 bytes each
    private static final int SLOT_BYTES = 16;
    // a String keeps one byte per character up to this one, two past it
    private static final char LATIN1_MAX = 0xFF;

    private final AtomicLong usedBytes = new AtomicLong();
    // a quarter of the heap: the queued commits take up to 64 MiB, and a dictionary that doubles its arrays, the
    // queries and the open that reads it all back need the rest; not measured
    // written by a test, or by the backup that opened the store, before it commits; read by the threads that write
    // rows
    private volatile long limitBytes = Runtime.getRuntime().maxMemory() / 4L;

    /** Lowers the bound to {@code bytes}, so a test reaches it with few values. */
    @TestOnly
    public void limitBytes(final long bytes) {
        limitBytes = bytes;
    }

    /** Lifts the bound: a copy of a store takes every value the store holds. */
    public void lift() {
        limitBytes = Long.MAX_VALUE;
    }

    /** What the dictionaries are estimated to hold. */
    @TestOnly
    public long usedBytes() {
        return usedBytes.get();
    }

    /** Whether the dictionaries hold more than the bound, so a value new to its column is to be refused. */
    public boolean full() {
        return usedBytes.get() > limitBytes;
    }

    /** The refusal of a value that {@code column} of {@code table} does not hold while the budget is full. */
    public CdbException refusal(final String table, final String column) {
        return new CdbException("refuse new SYMBOL value, the symbol dictionaries hold their share of the heap,"
                + " a column of many distinct values takes VARCHAR [table=" + table + ", column=" + column
                + ", bytes=" + usedBytes.get() + ", limit=" + limitBytes + ']', -1);
    }

    void add(final long bytes) {
        usedBytes.addAndGet(bytes);
    }

    /** The bytes one key of {@code value} is counted as. */
    static long keyBytes(final String value) {
        final int length = value.length();
        long bytes = length;
        for (int i = 0; i < length; i++) {
            if (value.charAt(i) > LATIN1_MAX) {
                bytes = 2L * length;
                break;
            }
        }
        return VALUE_BYTES + REFERENCE_BYTES + HASH_BYTES + SLOT_BYTES + (bytes + 7L & ~7L);
    }
}
