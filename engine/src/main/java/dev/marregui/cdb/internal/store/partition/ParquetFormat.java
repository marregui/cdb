package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.file.Path;

import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Writes and reads the Parquet file of a detached partition. The store finds it on the classpath
 * ({@link ParquetFormats}), so a program that keeps no Parquet partition needs none of Parquet's libraries. The caller
 * owns staging, forcing and publishing the file.
 */
public interface ParquetFormat {

    /**
     * Opens the original file once and validates the independent CDB catalogue data against its footer. JSON values
     * are checked against {@code def} only for an {@link ParquetPartition.Origin#IMPORTED} file. {@code minTimestamp}
     * and {@code maxTimestamp} are in the designated column's unit; {@code lowerBoundMicros} is in microseconds.
     */
    Rows open(
            Path file,
            TableDef def,
            long lowerBoundMicros,
            long rows,
            long minTimestamp,
            long maxTimestamp,
            ParquetPartition.Origin origin
    ) throws IOException;

    /** The bytes {@code file}'s values take decoded. */
    long decodedBytes(Path file) throws IOException;

    /** The reader of Parquet files that are no partition of a table. */
    ExternalParquet external();

    /** Writes a candidate and compares every decoded row to the pinned source before it may be published. */
    void write(Path file, TableDef def, PartitionReader source) throws IOException;

    /** Sequential access in original row order. Consume through EOF before committing a reconstruction. */
    interface Rows extends AutoCloseable {

        /** An array's elements, 8 little-endian bytes each; null for NULL. */
        byte[] arrayValue(int column);

        /**
         * 1 for true, 0 for false, {@link Vector#NULL_BOOLEAN} for NULL; 0 for NULL in a column that keeps false for it
         * ({@link ColumnDef#nullAsFalse}).
         */
        byte booleanValue(int column);

        @Override
        void close() throws IOException;

        /** The footer's column count, before any columns added to the CDB table are filled with null or false. */
        int columnCount();

        /** NaN for NULL. */
        double doubleValue(int column);

        /** {@link Long#MIN_VALUE} for NULL. */
        long longValue(int column);

        /** Moves to the next row; false past the last. */
        boolean next() throws IOException;

        /** Null for NULL. */
        String textValue(int column);

        /** The high half of a UUID, {@link Long#MIN_VALUE} in it and in the low one for NULL. */
        long uuidHigh(int column);

        /** See {@link #uuidHigh}. */
        long uuidLow(int column);
    }
}
