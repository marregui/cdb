package dev.marregui.cdb.internal.store;

/**
 * One committed partition listed by {@link Store#partitionListing(String)}. The name depends on its partition unit
 * ({@code 2026-11-01} by day). It carries the range of its rows' designated timestamps, the row count, the bytes
 * of its files, whether it is detached and its storage format: {@link #NATIVE} column files,
 * {@link #COMPRESSED} ones, all of them, or {@link #PARQUET} for a detached partition kept as one Parquet file.
 * The newest attached partition is active. Timestamps are
 * {@code Long.MIN_VALUE} for a table without a designated timestamp.
 */
public record PartitionInfo(String name, long minTimestampMicros, long maxTimestampMicros, long rows, long diskBytes,
        boolean active, boolean detached, String format) {

    /** The format of a partition kept as cdb's own column files. */
    public static final String NATIVE = "native";

    /** The format of a partition whose column files are compressed. */
    public static final String COMPRESSED = "compressed";

    /** The format of a detached partition kept as one Parquet file. */
    public static final String PARQUET = "parquet";

    /** Creates an attached partition entry, preserving the original constructor contract. */
    public PartitionInfo(final String name, final long minTimestampMicros, final long maxTimestampMicros,
            final long rows, final long diskBytes, final boolean active) {
        this(name, minTimestampMicros, maxTimestampMicros, rows, diskBytes, active, false, NATIVE);
    }

    /** Creates a partition entry in the native format, preserving the detached-flag constructor contract. */
    public PartitionInfo(final String name, final long minTimestampMicros, final long maxTimestampMicros,
            final long rows, final long diskBytes, final boolean active, final boolean detached) {
        this(name, minTimestampMicros, maxTimestampMicros, rows, diskBytes, active, detached, NATIVE);
    }
}
