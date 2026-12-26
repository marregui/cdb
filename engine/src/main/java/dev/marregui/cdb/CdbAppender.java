package dev.marregui.cdb;

import java.util.UUID;

/**
 * Writes a row as a table name, its symbols and fields by name, and a timestamp.
 * A missing table or column is created (a new table has a designated timestamp
 * {@code timestamp}, partitioned by DAY; a symbol column SYMBOL, a string field VARCHAR, an integer LONG, a float
 * DOUBLE, a boolean BOOLEAN, a UUID UUID, an array DOUBLE[] or LONG[], bytes BINARY). A string field of a UUID column
 * is read as a UUID, and the row refused when it is none. The embedded writer creates a TIMESTAMP_NS designated column
 * for {@link #atNanos(long)}. Rows are visible to readers after {@link #flush()}, which commits every table touched.
 * One appender per thread; not thread-safe.
 */
public interface CdbAppender extends AutoCloseable {

    /** Starts a row of {@code table}: the values set next are its, until {@code at} ends it. */
    CdbAppender table(String table);

    /** Sets a SYMBOL column of the current row. */
    CdbAppender symbol(String column, String value);

    /** Sets a VARCHAR column of the current row. */
    CdbAppender stringColumn(String column, String value);

    /** Sets a LONG column of the current row. */
    CdbAppender longColumn(String column, long value);

    /** Sets a DOUBLE column of the current row. */
    CdbAppender doubleColumn(String column, double value);

    /** Sets a BOOLEAN column of the current row. */
    CdbAppender booleanColumn(String column, boolean value);

    /** Sets a TIMESTAMP column (not the designated one) of the current row, in microseconds. */
    CdbAppender timestampColumn(String column, long micros);

    /**
     * Sets a TIMESTAMP_NS field, in nanoseconds. A microsecond-only appender rounds down to microseconds.
     */
    default CdbAppender timestampNanosColumn(final String column, final long nanos) {
        return timestampColumn(column, Timestamps.microsFloor(nanos));
    }

    /** Sets a UUID column of the current row, null for NULL. */
    default CdbAppender uuidColumn(final String column, final UUID value) {
        return value == null
                ? uuidColumn(column, Uuids.NULL_HALF, Uuids.NULL_HALF)
                : uuidColumn(column, value.getMostSignificantBits(), value.getLeastSignificantBits());
    }

    /**
     * Sets a UUID column of the current row from its halves, {@link Long#MIN_VALUE} in both for NULL. An appender
     * without the type sets the UUID's text, nothing for NULL.
     */
    default CdbAppender uuidColumn(final String column, final long high, final long low) {
        return Uuids.isNull(high, low) ? this : stringColumn(column, Uuids.text(high, low));
    }

    /**
     * Sets a DOUBLE[] column of the current row to a copy of {@code value}: null for a NULL array, which an empty one
     * is not, and NaN for a NULL element. An appender without the type refuses it.
     */
    default CdbAppender doubleArrayColumn(final String column, final double[] value) {
        throw new CdbException("refuse DOUBLE[] column, unsupported by this appender [column=" + column + ']', -1);
    }

    /**
     * Sets a LONG[] column of the current row to a copy of {@code value}: null for a NULL array, which an empty one is
     * not, and {@link Long#MIN_VALUE} for a NULL element. An appender without the type refuses it.
     */
    default CdbAppender longArrayColumn(final String column, final long[] value) {
        throw new CdbException("refuse LONG[] column, unsupported by this appender [column=" + column + ']', -1);
    }

    /**
     * Sets a BINARY column of the current row to a copy of {@code value}: null for NULL, which an empty value is not.
     * An appender without the type refuses it.
     */
    default CdbAppender binaryColumn(final String column, final byte[] value) {
        throw new CdbException("refuse BINARY column, unsupported by this appender [column=" + column + ']', -1);
    }

    /** Ends the current row at {@code micros}, its designated timestamp. */
    void at(long micros);

    /**
     * Ends the current row at {@code nanos}. A microsecond-only appender rounds down to microseconds.
     */
    default void atNanos(final long nanos) {
        at(Timestamps.microsFloor(nanos));
    }

    /** Commits every table this appender wrote since the last flush. */
    void flush();

    /** Drops every row written since the last flush, in every table, and the current row; the appender stays open. */
    void discard();

    /**
     * Waits at most {@code timeoutMillis} until every row flushed so far is durable, for a request that asked for it;
     * true once it is. Under the force per commit a flushed row already is. Fails with a {@link CdbException} when a
     * force failed and the rows are in doubt.
     */
    boolean awaitDurable(long timeoutMillis) throws InterruptedException;

    /** Flushes, then releases the tables' writers. */
    @Override
    void close();
}
