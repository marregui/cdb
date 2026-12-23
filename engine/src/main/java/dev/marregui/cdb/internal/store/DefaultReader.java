package dev.marregui.cdb.internal.store;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.partition.Version;
import dev.marregui.cdb.internal.store.schema.TableDef;

/**
 * A snapshot reader: holds the versions of one committed transaction until closed. A backup reader also holds the
 * detached versions; those kept as Parquet are listed apart, as their rows are read through their files.
 */
final class DefaultReader implements TableReader {

    private final TableState state;
    private final TableState.Snapshot snapshot;
    private final List<PartitionReader> partitions;
    private final List<PartitionReader> detached;
    private final List<ParquetPartition> parquet;
    private final boolean includeDetached;
    private final AtomicBoolean closed = new AtomicBoolean();

    DefaultReader(final TableState state, final TableState.Snapshot snapshot) {
        this(state, snapshot, false);
    }

    DefaultReader(final TableState state, final TableState.Snapshot snapshot, final boolean includeDetached) {
        this.state = state;
        this.snapshot = snapshot;
        this.includeDetached = includeDetached;
        if (!includeDetached) {
            this.partitions = List.copyOf(snapshot.partitions());
            this.detached = List.of();
            this.parquet = List.of();
            return;
        }
        final List<PartitionReader> ordered = new ArrayList<>();
        final List<PartitionReader> nativeDetached = new ArrayList<>();
        final List<ParquetPartition> files = new ArrayList<>();
        for (final Version v : snapshot.orderedVersions()) {
            if (v.isParquet()) {
                files.add(new ParquetPartition(v.lowerBound(), v.parquetFile, v.rowCount(), v.minTimestamp(),
                        v.maxTimestamp(), v.fileColumns));
            } else {
                ordered.add(v);
            }
        }
        for (final Version v : snapshot.detached()) {
            if (!v.isParquet()) {
                nativeDetached.add(v);
            }
        }
        this.partitions = List.copyOf(ordered);
        this.detached = List.copyOf(nativeDetached);
        this.parquet = List.copyOf(files);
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
        return detached;
    }

    @Override
    public List<ParquetPartition> parquetPartitions() {
        return parquet;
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
