package dev.marregui.cdb.internal.store.schema;

/** How a table's rows are split into partitions by their designated timestamp, in UTC. */
public enum PartitionBy {
    NONE,
    HOUR,
    DAY,
    WEEK,
    MONTH,
    YEAR
}
