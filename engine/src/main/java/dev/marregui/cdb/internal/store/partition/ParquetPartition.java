package dev.marregui.cdb.internal.store.partition;

import java.nio.file.Path;

/**
 * A detached partition kept as Parquet, as a backup reader shows it: its file stays in place until the reader is
 * closed. {@code columns} is the number of leading columns of the table's definition the file holds; a column added
 * after it was written reads as NULL. The lower bound is in microseconds; the min and max timestamps are in the
 * designated column's unit: microseconds, or nanoseconds for a {@code TIMESTAMP_NS} column.
 */
public record ParquetPartition(
        long lowerBoundMicros,
        Path file,
        long rows,
        long minTimestamp,
        long maxTimestamp,
        int columns
) {

    /** Who wrote a Parquet file, which decides whether its JSON values are checked when it is read. */
    public enum Origin {
        /**
         * Written by a table of this definition, which checked its rows against the same schema (or held them under a
         * pending one) when they were written, or a copy of such a file. A table refuses schema changes while it holds
         * detached partitions, so those checks still hold.
         */
        CDB,
        /** Supplied from outside, as a restored backup is: every JSON value is checked against the table's schema. */
        IMPORTED
    }
}
