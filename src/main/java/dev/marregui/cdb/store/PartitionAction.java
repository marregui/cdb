package dev.marregui.cdb.store;

/** A change to a table's partition membership. */
public enum PartitionAction {
    DROP,
    DETACH,
    ATTACH,
    DROP_DETACHED
}
