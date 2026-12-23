package dev.marregui.cdb;

/**
 * Writes a row as a table name, its symbols and fields by name, and a timestamp.
 * A missing table or column is created (a new table has a designated timestamp
 * {@code timestamp}, partitioned by DAY; a symbol column SYMBOL, a string field VARCHAR, an integer LONG, a float
 * DOUBLE, a boolean BOOLEAN). The embedded writer creates a TIMESTAMP_NS designated column for
 * {@link #atNanos(long)}. Rows are visible to readers after {@link #flush()}, which commits every table touched.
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
