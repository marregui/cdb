package dev.marregui.cdb.internal.store.schema;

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
    DETACH_PARQUET,
    /**
     * Writes the named partitions compressed, each where it is, attached or detached; one compressed already, or kept
     * as Parquet, stays as it is.
     */
    COMPRESS,
    /** Writes the named compressed partitions as plain column files again, each where it is. */
    DECOMPRESS
}
