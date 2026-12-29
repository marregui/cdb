package dev.marregui.cdb.internal.store;

import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.WriteFrames;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Page;

/**
 * The one writer of a table: rows appended in any timestamp order, invisible to readers until {@link #commit()}, which
 * publishes them atomically (sorted into their partitions, deduplicated on the table's upsert keys, the last row of a
 * key winning, and the table's TTL applied). A crash before the commit's last step leaves the previous transaction.
 * One thread at a time; {@link Store#writer} hands out one writer per table and waits for it to be closed.
 */
public interface TableWriter extends AutoCloseable {

    TableDef def();

    /**
     * Adds {@code column} at the end of the table; existing rows read it as NULL. A generated column must read a JSON
     * column of the table that is not generated itself, and is refused with rows pending or partitions detached; the
     * caller computes it for the rows already there, by {@link #replaceColumns} or by appending them again. Returns its
     * index.
     */
    int addColumn(ColumnDef column);

    /**
     * Sets the table's TTL to {@code ttlMicrosOrMonths}, as {@link TableDef#ttlMicrosOrMonths} holds it; the commit
     * stores it and drops what it expires.
     */
    void setTtl(long ttlMicrosOrMonths);

    /**
     * Sets whether the store compresses the table's partitions by itself, as {@link TableDef#compressed} says; the
     * commit stores it, and changes no partition.
     */
    default void setCompressed(final boolean compressed) {
        throw new UnsupportedOperationException("compression is unsupported");
    }

    /** Sets when a materialized view is refreshed, as its {@code REFRESH} says; the commit changes no partition. */
    default void setRefresh(final RefreshPolicy refresh) {
        throw new UnsupportedOperationException("a refresh policy is unsupported");
    }

    /**
     * Drops the column {@code name} as the table names it (any case), not the designated timestamp nor one a generated
     * column reads: from the next commit, one direct transaction, the table has no such column; a reader holding an
     * older snapshot reads it on.
     * Without a truncate, the commit gives each partition a new version whose files are the kept columns' files,
     * shared: no row is written.
     */
    void dropColumn(String name);

    /**
     * Renames the column {@code from} (any case) to {@code to}, a name no other column has: from the next commit, one
     * direct transaction; a reader holding an older snapshot reads the old name. Without a truncate, the commit gives
     * each partition a new version whose files are the old ones under the new name, shared: no row is written.
     */
    void renameColumn(String from, String to);

    /** Null drops the schema. A schema for new writes skips history; otherwise existing JSON must pass at commit. */
    default void setJsonSchema(final String name, final JsonSchema schema, final boolean pending) {
        throw new UnsupportedOperationException("JSON schema changes are unsupported");
    }

    /**
     * Starts a row with a timestamp in the designated column's unit, as {@link TableDef} defines
     * {@code columnUnitTimestamp}. Unset columns read as NULL.
     */
    void newRow(long columnUnitTimestamp);

    /** LONG, TIMESTAMP and TIMESTAMP_NS columns. */
    void putLong(int column, long value);

    /** Both halves {@link Long#MIN_VALUE} for NULL. */
    void putUuid(int column, long high, long low);

    void putDouble(int column, double value);

    void putBoolean(int column, boolean value);

    /** BINARY columns: copies {@code value}, null for NULL. */
    void putBinary(int column, byte[] value);

    /** DOUBLE_ARRAY columns: copies {@code value}, null for NULL. */
    void putDoubleArray(int column, double[] value);

    /** LONG_ARRAY columns: copies {@code value}, null for NULL. */
    void putLongArray(int column, long[] value);

    /** SYMBOL, VARCHAR and JSON columns, a JSON value checked; null for NULL. */
    void putText(int column, String value);

    /**
     * {@link #putText} of the text whose UTF-8 bytes are {@code utf8[from, from + length)}, as a vector holds them,
     * copied without making a String of them. False, with nothing written, when the column or the bytes need the
     * String: the caller then puts that. Correct as a default for a writer that takes Strings only.
     */
    default boolean putUtf8(final int column, final byte[] utf8, final int from, final int length) {
        return false;
    }

    /** Copies an unchanged JSON value from a snapshot during a rewrite or backup. */
    default void copyJson(final int column, final String value) {
        putText(column, value);
    }

    /** Ends the row started by {@link #newRow}, whose generated columns are computed here and take no value before. */
    void endRow();

    /**
     * The durability of this writer's last answered commit ({@link ForceTicket#DONE} before any): what a durable
     * request waits on. Correct as a default for a store that forces each commit.
     */
    default ForceTicket ticket() {
        return ForceTicket.DONE;
    }

    /** Drops every row, committed and pending, at the next commit: with appends after it, a rewrite of the table. */
    void truncate();

    /**
     * Drops, at the next commit, every committed partition whose whole range lies in {@code [fromMicros, toMicros)},
     * and the pending rows that fall in such a range: the rows appended after the call stay, in new partitions.
     */
    void dropPartitions(long fromMicros, long toMicros);

    /**
     * Marks the next commit's truncate or partition drops, and the rows appended after them, as a DELETE: the rows are
     * rows the table held, without those removed, so the commit frees space and the storage check passes it, as it
     * passes a commit that only drops. Without the mark, such a commit is checked by the rows it appends. No effect on
     * a commit without a truncate or a drop; cleared once a commit succeeds, by a partition membership change or an
     * import called with nothing pending, whatever its outcome, and by the rollback, so a failed commit
     * keeps it for its retry. Correct as a default for a store with no storage check.
     */
    default void markDelete() {
    }

    /**
     * Drops, at the next commit, the committed partition starting at {@code lowerBound} and the pending rows that fall
     * in it, as {@link #dropPartitions} over that partition's range: the rows appended after the call stay.
     */
    default void dropPartition(final long lowerBound) {
        throw new UnsupportedOperationException("partition drops by lower bound are unsupported");
    }

    /**
     * Refuses a change of the rows in {@code [fromMicros, toMicros)}, {@link Long#MAX_VALUE} the open end, when a
     * detached partition's range touches it. Correct as a default for a store without detached partitions.
     */
    default void refuseDetached(final long fromMicros, final long toMicros) {
    }

    /**
     * Replaces, at the next commit, the values of {@code columns} in the committed partition starting at
     * {@code lowerBound} with those of the rows pending: exactly that partition's rows, in its order, each with its
     * designated timestamp; their other columns are ignored. The partition's other columns keep their files, shared
     * with the version before, so the commit writes the replaced columns alone. Refused for the designated timestamp, a
     * dedup key, rows of another count, or with another change pending except columns added; the replacement keeps the
     * columns the commit writes and lets go of the rows pending, and the commit refuses rows appended after it. The
     * commit is direct.
     */
    default void replaceColumns(final long lowerBound, final int[] columns) {
        throw new UnsupportedOperationException("column replacement is unsupported");
    }

    /**
     * Commits a change to the named partitions, identified by their exact lower bounds. Only matching source
     * partitions move or drop. Returns the number changed. The writer must have no other pending changes.
     * If the checkpoint's durability is in doubt, the new snapshot is published and further commits are refused.
     */
    default long changePartitionMembership(final PartitionAction action, final long[] startsMicros) {
        throw new UnsupportedOperationException("partition membership changes are unsupported");
    }

    /**
     * Commits a copy of {@code source}, a detached Parquet partition of another table of this definition (a backup's
     * source), as a detached Parquet partition of this table, after reading every row of it back. Refused when this
     * table has a partition at its lower bound or the file holds more columns than this definition. The writer must
     * have no other pending changes. JSON values are checked only when {@code origin} is
     * {@link ParquetPartition.Origin#IMPORTED}. Returns its row count.
     */
    default long importDetachedParquet(final ParquetPartition source, final ParquetPartition.Origin origin) {
        throw new UnsupportedOperationException("Parquet partition imports are unsupported");
    }

    /**
     * Appends every row of {@code page}, {@code columns[i]} the table's column that {@code page.columns[i]} fills and
     * the others NULL, with the rows, refusals and pending state that {@link #newRow}, a put per value and
     * {@link #endRow} give. The page is read, not kept. False, with nothing appended, when these rows need the calls
     * per row, whose refusal names the row's value: the caller then makes them. Correct as a default for a writer that
     * takes rows only.
     */
    default boolean putPage(final Page page, final int[] columns) {
        return false;
    }

    /** Publishes every pending change as one transaction. */
    void commit();

    /**
     * {@link #commit()}, the files it writes shared out by {@code frames} where they are independent. Correct as a
     * default for a writer that writes them one after another.
     */
    default void commit(final WriteFrames frames) {
        commit();
    }

    /** Drops every change since the last commit. */
    void rollback();

    /** Rolls back what is pending and releases the table. */
    @Override
    void close();
}
