package dev.marregui.cdb.store;

/** A change to a table's partition membership. */
public enum PartitionAction {
    DROP,
    DETACH,
    ATTACH,
    DROP_DETACHED,
    /**
     * Detaches the named attached partitions and keeps each as one Parquet file; a named partition already detached
     * in column files is converted in place. Attaching one restores column files.
     */
    DETACH_PARQUET
}
