package dev.marregui.cdb.internal.server.wire;

import dev.marregui.cdb.CdbType;

/**
 * The answer to one statement as the JSON writer reads it: {@link dev.marregui.cdb.CdbResult}'s accessors, plus
 * what QuestDB's JSON shows and the result does not carry: the designated timestamp's column and whether the
 * statement was DDL. Values follow {@link CdbType}'s NULL sentinels.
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

    long getUuidHigh(int row, int column);

    long getUuidLow(int row, int column);
}
