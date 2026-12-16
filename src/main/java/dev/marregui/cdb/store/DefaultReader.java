package dev.marregui.cdb.store;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** A snapshot reader: holds the versions of one committed transaction until closed. */
final class DefaultReader implements TableReader {

    private final TableState state;
    private final TableState.Snapshot snapshot;
    private final List<PartitionReader> partitions;
    private final boolean includeDetached;
    private final AtomicBoolean closed = new AtomicBoolean();

    DefaultReader(final TableState state, final TableState.Snapshot snapshot) {
        this(state, snapshot, false);
    }

    DefaultReader(final TableState state, final TableState.Snapshot snapshot, final boolean includeDetached) {
        this.state = state;
        this.snapshot = snapshot;
        this.includeDetached = includeDetached;
        this.partitions = List.copyOf(includeDetached ? snapshot.orderedVersions() : snapshot.partitions());
    }

    @Override
    public TableDef def() {
        return snapshot.def();
    }

    @Override
    public List<PartitionReader> partitions() {
        return partitions;
    }

    @Override
    public List<PartitionReader> detachedPartitions() {
        return includeDetached ? List.copyOf(snapshot.detached()) : List.of();
    }

    @Override
    public long rowCount() {
        return includeDetached ? partitions.stream().mapToLong(PartitionReader::rowCount).sum() : snapshot.rowCount();
    }

    /** The transaction this snapshot shows. */
    long txn() {
        return snapshot.txn();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            state.release(snapshot, includeDetached);
        }
    }
}
