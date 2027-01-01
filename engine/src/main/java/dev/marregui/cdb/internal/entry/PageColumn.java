package dev.marregui.cdb.internal.entry;

import java.io.IOException;
import java.io.OutputStream;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * One column of a {@link RowPage}, for a writer that takes many values at once. Each method reads the types its comment
 * names, and fails or answers another value on a column of another one. NULL is the type's own value ({@link CdbType}).
 */
public final class PageColumn {

    /** {@link #symbolKey} of a value that has none. */
    public static final int NO_KEY = Vector.NO_KEY;

    private final Vector values;

    PageColumn(final Vector values) {
        this.values = values;
    }

    /** See {@link Vector#copyTo(byte[], int, int, int)}. */
    public void copyTo(final byte[] target, final int at, final int from, final int count) {
        values.copyTo(target, at, from, count);
    }

    /** How many of the {@code count} values from row {@code from} on are NULL, of any type. */
    public int nullCount(final int from, final int count) {
        return values.nullCount(from, count);
    }

    /** Of any type. */
    public boolean isNull(final int row) {
        return values.isNull(row);
    }

    /** BOOLEAN; false for NULL. */
    public boolean getBoolean(final int row) {
        return values.getBoolean(row);
    }

    /** BINARY: a copy of the bytes, null for NULL. */
    public byte[] getBinary(final int row) {
        return values.arrayBytes(row);
    }

    /** DOUBLE[]: a copy of the elements, NaN for a NULL one; null for a NULL array. */
    public double[] getDoubleArray(final int row) {
        return values.doubleArrayAt(row);
    }

    /** LONG[]: a copy of the elements, {@link Long#MIN_VALUE} for a NULL one; null for a NULL array. */
    public long[] getLongArray(final int row) {
        return values.longArrayAt(row);
    }

    /** SYMBOL, VARCHAR and JSON; null for NULL. */
    public String getText(final int row) {
        return values.textAt(row);
    }

    /** See {@link Vector#writeText}. */
    public void writeText(final int row, final OutputStream out) throws IOException {
        values.writeText(row, out);
    }

    /**
     * The key that stands for a SYMBOL's text among the values of one {@link #symbols}, from 0 up; {@link #NO_KEY} for
     * NULL and for a text the page holds itself.
     */
    public int symbolKey(final int row) {
        return values.symbolKey(row);
    }

    /** What the keys of this column belong to: the same object for two pages whose keys mean the same texts. */
    public Object symbols() {
        return values.symbolDictionary();
    }
}
