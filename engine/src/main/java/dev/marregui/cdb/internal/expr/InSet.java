package dev.marregui.cdb.internal.expr;

import java.util.Arrays;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Hashing;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The values of an IN subquery, read once into a set in the type its operand meets them in ({@link Cast#common}), so
 * that {@code in_query} answers as {@code in} over the same values written out, with PostgreSQL's NULL rules: true for
 * a value in the set, NULL for a NULL operand and for a value that is not in a set that holds a NULL, else false. A
 * subquery without rows gives false for every operand, NULL included. Doubles are equal by value, so -0.0 is 0.0;
 * texts are equal by their characters, a SYMBOL's and a VARCHAR's alike; JSON values are equal by value, held as their
 * {@link JsonKeys}. Not changed once read, so the functions compiled over it on several threads share it.
 */
public final class InSet {

    // a text in the set beside its characters: its String and byte array, and the 4 slots it has in a table that
    // has just grown, on a 64-bit JVM
    private static final int ENTRY_BYTES = 88;

    private final CdbType domain;
    // DOUBLE values, sorted, -0.0 read as 0.0
    private final double[] doubles;
    // LONG, TIMESTAMP and BOOLEAN (as 0 or 1) values, sorted
    private final long[] longs;
    private final boolean nullListed;
    // the rows read, NULLs and repeats included
    private final long size;
    private final Texts texts;
    // UUID values
    private final UuidSet uuids;

    private InSet(
            final CdbType domain,
            final double[] doubles,
            final long[] longs,
            final boolean nullListed,
            final long size,
            final Texts texts,
            final UuidSet uuids
    ) {
        this.domain = domain;
        this.doubles = doubles;
        this.longs = longs;
        this.nullListed = nullListed;
        this.size = size;
        this.texts = texts;
        this.uuids = uuids;
    }

    /**
     * Every row of {@code rows}, a cursor of one column, read as values met by an operand of {@code operandType}; the
     * caller closes {@code rows}. More than {@code maxRows} rows fail at {@code pos}, the IN's position.
     */
    public static InSet read(
            final Cursor rows,
            final CdbType operandType,
            final long nowMicros,
            final int maxRows,
            final int pos
    ) {
        final CdbType valueType = rows.fields().getFirst().type();
        // the binder made the operand JSON where either side is, and refused JSON against a TIMESTAMP
        final boolean json = operandType == CdbType.JSON;
        final CdbType domain = json ? CdbType.JSON : Cast.common(operandType, valueType);
        final Bound column = new Bound.Column(0, valueType);
        final VectorFn values = json && valueType != CdbType.JSON ? JsonFns.scalar(column, nowMicros)
                : Cast.operand(column, domain, nowMicros);
        final boolean text = domain.isText();
        final Texts texts = new Texts();
        final JsonKeys keys = domain == CdbType.JSON ? new JsonKeys() : null;
        final UuidSet uuids = new UuidSet();
        final boolean asLongs = !text && domain != CdbType.DOUBLE && domain != CdbType.UUID;
        long[] longs = new long[asLongs ? Page.CAPACITY : 0];
        double[] doubles = new double[domain == CdbType.DOUBLE ? Page.CAPACITY : 0];
        boolean nullListed = false;
        int count = 0;
        long size = 0;
        final QueryMemory.Holding holding = QueryMemory.hold();
        long textBytes = 0L;
        for (Page page = rows.next(); page != null; page = rows.next()) {
            size += page.size;
            if (size > maxRows) {
                throw new CdbException("cannot run an IN subquery past its rows [limit=" + maxRows + ']', pos);
            }
            final Vector v = values.eval(page);
            for (int i = 0; i < page.size; i++) {
                if (v.isNull(i)) {
                    nullListed = true;
                } else if (keys != null) {
                    textBytes += added(texts, keys.of(v, i));
                } else if (text) {
                    textBytes += added(texts, v.textAt(i));
                } else if (domain == CdbType.DOUBLE) {
                    if (count == doubles.length) {
                        doubles = Arrays.copyOf(doubles, 2 * count);
                    }
                    doubles[count++] = byValue(v.getDouble(i));
                } else if (domain == CdbType.UUID) {
                    uuids.add(v.uuidHigh(i), v.uuidLow(i));
                } else {
                    if (count == longs.length) {
                        longs = Arrays.copyOf(longs, 2 * count);
                    }
                    longs[count++] = asLong(v, i);
                }
            }
            holding.set(textBytes + uuids.heapBytes() + (long) Long.BYTES * (longs.length + doubles.length));
        }
        final long[] keptLongs = Arrays.copyOf(longs, asLongs ? count : 0);
        final double[] keptDoubles = Arrays.copyOf(doubles, domain == CdbType.DOUBLE ? count : 0);
        Arrays.sort(keptLongs);
        Arrays.sort(keptDoubles);
        return new InSet(domain, keptDoubles, keptLongs, nullListed, size, texts, uuids);
    }

    /**
     * {@code operand IN} this set, compiled; {@code operand} is of the type the set was read for. The function keeps
     * its own output vector, so each operator compiles its own.
     */
    VectorFn membership(final Bound operand, final long nowMicros) {
        final VectorFn x = Cast.operand(operand, domain, nowMicros);
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        final JsonKeys keys = domain == CdbType.JSON ? new JsonKeys() : null;
        final TextAnswers answers = new TextAnswers();
        final byte ofNull = size == 0 ? 0 : Vector.NULL_BOOLEAN;
        final byte notIn = nullListed ? Vector.NULL_BOOLEAN : 0;
        return page -> {
            final Vector v = x.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                if (v.isNull(i)) {
                    out.setBits(i, ofNull);
                } else {
                    final boolean in = keys != null ? texts.contains(keys.of(v, i)) : contains(v, i, answers);
                    out.setBits(i, in ? 1 : notIn);
                }
            }
            return out;
        };
    }

    @Override
    public String toString() {
        return "InSet[domain=" + domain + ", size=" + size + ']';
    }

    // the bytes text takes in the set, 0 when it was in
    private static long added(final Texts texts, final String text) {
        return texts.add(text) ? ENTRY_BYTES + text.length() : 0L;
    }

    private static long asLong(final Vector v, final int i) {
        return v.type == CdbType.BOOLEAN ? v.getBoolean(i) ? 1 : 0 : v.getLong(i);
    }

    /** {@code d} with -0.0 read as 0.0, as the comparisons read it, so a sorted search finds either. */
    static double byValue(final double d) {
        return d == 0.0 ? 0.0 : d;
    }

    /** Whether the non-NULL value {@code i} of {@code v}, which is no JSON, is in the set. */
    private boolean contains(final Vector v, final int i, final TextAnswers answers) {
        if (domain.isText()) {
            return answers.of(v, i);
        }
        if (domain == CdbType.DOUBLE) {
            return Arrays.binarySearch(doubles, byValue(v.getDouble(i))) >= 0;
        }
        if (domain == CdbType.UUID) {
            return uuids.contains(v.uuidHigh(i), v.uuidLow(i));
        }
        return Arrays.binarySearch(longs, asLong(v, i)) >= 0;
    }

    /**
     * Whether a column's texts are in the set. For a column that repeats the values of a dictionary the answers for the
     * keys met last are kept, one per slot, so a repeated key is not looked up again. Used by one thread at a time.
     */
    private final class TextAnswers {

        // a power of two; the keys of a column of more values that share a slot are looked up again
        private static final int SLOTS = 1024;

        private boolean[] answers;
        private SymbolDictionary dictionary;
        // the key whose answer a slot holds, Vector.NO_KEY for none
        private int[] keys;

        /** Whether the non-NULL text value {@code i} of {@code v} is in the set. */
        boolean of(final Vector v, final int i) {
            final int key = v.symbolKey(i);
            if (key == Vector.NO_KEY) {
                return texts.contains(v, i, v.textHash(i));
            }
            final SymbolDictionary carried = v.symbolDictionary();
            if (carried != dictionary) {
                answers = new boolean[SLOTS];
                keys = new int[SLOTS];
                Arrays.fill(keys, Vector.NO_KEY);
                dictionary = carried;
            }
            final int slot = key & SLOTS - 1;
            if (keys[slot] != key) {
                keys[slot] = key;
                answers[slot] = texts.contains(v, i, v.textHash(i));
            }
            return answers[slot];
        }
    }

    /**
     * A set of texts in one open-addressing table, looked up by a row's bytes without decoding them. Not changed once
     * filled, so several threads may read it.
     */
    static final class Texts {

        private static final int INITIAL_SLOTS = 16;

        // per slot the low half of its text's hash, read only where the slot holds a text
        private int[] hashes = new int[INITIAL_SLOTS];
        private int size;
        // null for an empty slot
        private String[] slots = new String[INITIAL_SLOTS];

        /** Adds {@code text}; false when it was in. */
        boolean add(final String text) {
            final int hash = (int) Hashing.text(text);
            final int at = find(text, hash);
            if (slots[at] != null) {
                return false;
            }
            slots[at] = text;
            hashes[at] = hash;
            // a load factor of at most one half keeps probe runs short
            if (++size > slots.length >>> 1) {
                rehash();
            }
            return true;
        }

        boolean contains(final String text) {
            return slots[find(text, (int) Hashing.text(text))] != null;
        }

        /** Whether the non-NULL text value {@code i} of {@code v}, which hashes to {@code textHash}, is in the set. */
        boolean contains(final Vector v, final int i, final long textHash) {
            final int hash = (int) textHash;
            final int mask = slots.length - 1;
            int at = hash & mask;
            while (slots[at] != null && (hashes[at] != hash || !v.textEquals(i, slots[at]))) {
                at = at + 1 & mask;
            }
            return slots[at] != null;
        }

        // the slot of text, or the empty one it would take
        private int find(final String text, final int hash) {
            final int mask = slots.length - 1;
            int at = hash & mask;
            while (slots[at] != null && (hashes[at] != hash || !slots[at].equals(text))) {
                at = at + 1 & mask;
            }
            return at;
        }

        private void rehash() {
            if (slots.length == 1 << 30) {
                throw new CdbException("cannot hold more texts in a set [size=" + size + ']', -1);
            }
            final int[] oldHashes = hashes;
            final String[] oldSlots = slots;
            hashes = new int[2 * oldSlots.length];
            slots = new String[2 * oldSlots.length];
            final int mask = slots.length - 1;
            for (int i = 0; i < oldSlots.length; i++) {
                if (oldSlots[i] != null) {
                    int at = oldHashes[i] & mask;
                    while (slots[at] != null) {
                        at = at + 1 & mask;
                    }
                    slots[at] = oldSlots[i];
                    hashes[at] = oldHashes[i];
                }
            }
        }
    }
}
