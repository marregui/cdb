package dev.marregui.cdb.store;

/**
 * One committed partition listed by {@link Store#partitionListing(String)}. The name depends on its partition unit
 * ({@code 2026-11-01} by day). It carries the range of its rows' designated timestamps, the row count, the bytes
 * of its column files and whether it is detached. The newest attached partition is active. Timestamps are
 * {@code Long.MIN_VALUE} for a table without a designated timestamp.
 */
public record PartitionInfo(String name, long minTimestampMicros, long maxTimestampMicros, long rows, long diskBytes,
        boolean active, boolean detached) {

    /** Creates an attached partition entry, preserving the original constructor contract. */
    public PartitionInfo(final String name, final long minTimestampMicros, final long maxTimestampMicros,
            final long rows, final long diskBytes, final boolean active) {
        this(name, minTimestampMicros, maxTimestampMicros, rows, diskBytes, active, false);
    }
}
