package dev.marregui.cdb.internal.expr;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The values of an IN subquery, read once into a set in the type its operand meets them in ({@link Cast#common}), so
 * that {@code in_query} answers as {@code in} over the same values written out: a NULL operand is in the set only when
 * the set holds a NULL, as two NULLs compare equal; doubles are equal by value, so -0.0 is 0.0; texts are equal by
 * their characters, a SYMBOL's and a VARCHAR's alike; JSON values are equal by value, held as their
 * {@link JsonKeys}. Not changed once read, so the functions compiled over it on several threads share it.
 */
public final class InSet {

    // a text in the set: its String and bytes, the hash table's entry and slot, on a 64-bit JVM
    private static final int ENTRY_BYTES = 80;

    private final CdbType domain;
    // DOUBLE values, sorted, -0.0 read as 0.0
    private final double[] doubles;
    // LONG, TIMESTAMP and BOOLEAN (as 0 or 1) values, sorted
    private final long[] longs;
    private final boolean nullListed;
    // the rows read, NULLs and repeats included
    private final long size;
    private final Set<String> texts;
    // UUID values
    private final UuidSet uuids;

    private InSet(
            final CdbType domain,
            final double[] doubles,
            final long[] longs,
            final boolean nullListed,
            final long size,
            final Set<String> texts,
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
        // the binder made the operand JSON where either side is, but left JSON against a TIMESTAMP as it was
        final boolean json = operandType == CdbType.JSON && valueType != CdbType.TIMESTAMP;
        final CdbType domain = json ? CdbType.JSON : Cast.common(operandType, valueType);
        final Bound column = new Bound.Column(0, valueType);
        final VectorFn values = json && valueType != CdbType.JSON ? JsonFns.scalar(column, nowMicros)
                : Cast.operand(column, domain, nowMicros);
        final boolean text = domain.isText();
        final Set<String> texts = new HashSet<>();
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
        return page -> {
            final Vector v = x.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                final boolean json = keys != null && !v.isNull(i);
                out.setBoolean(i, json ? texts.contains(keys.of(v, i)) : contains(v, i));
            }
            return out;
        };
    }

    @Override
    public String toString() {
        return "InSet[domain=" + domain + ", size=" + size + ']';
    }

    // the bytes text takes in the set, 0 when it was in: a hash table's entry and slot, the String and its bytes
    private static long added(final Set<String> texts, final String text) {
        return texts.add(text) ? ENTRY_BYTES + text.length() : 0L;
    }

    private static long asLong(final Vector v, final int i) {
        return v.type == CdbType.BOOLEAN ? v.getBoolean(i) ? 1 : 0 : v.getLong(i);
    }

    /** {@code d} with -0.0 read as 0.0, as the comparisons read it, so a sorted search finds either. */
    private static double byValue(final double d) {
        return d == 0.0 ? 0.0 : d;
    }

    private boolean contains(final Vector v, final int i) {
        if (v.isNull(i)) {
            return nullListed;
        }
        if (domain.isText()) {
            return texts.contains(v.textAt(i));
        }
        if (domain == CdbType.DOUBLE) {
            return Arrays.binarySearch(doubles, byValue(v.getDouble(i))) >= 0;
        }
        if (domain == CdbType.UUID) {
            return uuids.contains(v.uuidHigh(i), v.uuidLow(i));
        }
        return Arrays.binarySearch(longs, asLong(v, i)) >= 0;
    }
}
