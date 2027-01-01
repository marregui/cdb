package dev.marregui.cdb.internal.server.wire;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

import dev.marregui.cdb.CdbType;

/**
 * The answer to one statement, or a batch of its rows, as the JSON and Arrow writers read it:
 * {@link dev.marregui.cdb.CdbResult}'s accessors, its designated timestamp's column among them, plus what QuestDB's
 * JSON shows and the result does not carry: whether the statement was DDL. Values follow {@link CdbType}'s NULL
 * sentinels.
 */
public interface Rows {

    int columnCount();

    String columnName(int column);

    CdbType type(int column);

    int rowCount();

    /** The rows changed by a statement that changes the store; -1 for a query. */
    long updateCount();

    /** True for a statement that changed the schema (CREATE TABLE), answered {@code {"ddl":"OK"}}. */
    boolean isDdl();

    /** The column of the designated timestamp, -1 when the result has none. */
    int timestampIndex();

    boolean isNull(int row, int column);

    long getLong(int row, int column);

    double getDouble(int row, int column);

    boolean getBoolean(int row, int column);

    String getText(int row, int column);

    /** The elements of a {@code DOUBLE[]}, a NULL one as NaN; null for a NULL array. */
    double[] getDoubleArray(int row, int column);

    /** The elements of a {@code LONG[]}, a NULL one as {@link Long#MIN_VALUE}; null for a NULL array. */
    long[] getLongArray(int row, int column);

    /** The bytes of a {@code BINARY} value; null for a NULL one. */
    byte[] getBinary(int row, int column);

    long getUuidHigh(int row, int column);

    long getUuidLow(int row, int column);

    /** Writes the UTF-8 bytes of a text to {@code out}, nothing for NULL; an unpaired surrogate goes as {@code ?}. */
    default void writeText(final int row, final int column, final OutputStream out) throws IOException {
        final String text = getText(row, column);
        if (text != null) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
