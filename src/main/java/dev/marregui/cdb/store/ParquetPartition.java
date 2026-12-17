package dev.marregui.cdb.store;

import java.nio.file.Path;

/**
 * A detached partition kept as Parquet, as a backup reader shows it: its file stays in place until the reader is
 * closed. {@code columns} is the number of leading columns of the table's definition the file holds; a column added
 * after it was written reads as NULL.
 */
public record ParquetPartition(
        long lowerBoundMicros,
        Path file,
        long rows,
        long minTimestampMicros,
        long maxTimestampMicros,
        int columns
) {
}
