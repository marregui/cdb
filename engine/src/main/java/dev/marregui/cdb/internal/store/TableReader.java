package dev.marregui.cdb.internal.store;

import java.util.List;

import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.TableDef;

/**
 * A snapshot of one table at the transaction committed when it was opened: commits after that are not seen, and the
 * files it reads are kept until it is closed. Any number of readers per table, on any threads. One reader may be read
 * by several threads at once (a query's frames share their segment's reader), so an implementation keeps its reads
 * safe for concurrent use; it is closed once, after every thread reading it is done.
 */
public interface TableReader extends AutoCloseable {

    /** The definition at the snapshot's transaction. */
    TableDef def();

    /** The snapshot's partitions in time order. */
    List<PartitionReader> partitions();

    /** The detached subset kept in column files, available only to a backup reader. */
    default List<PartitionReader> detachedPartitions() {
        return List.of();
    }

    /**
     * The detached partitions kept as Parquet, in time order, available only to a backup reader: neither
     * {@link #partitions()} nor {@link #detachedPartitions()} lists them, as their rows are read through their files.
     */
    default List<ParquetPartition> parquetPartitions() {
        return List.of();
    }

    /** The sum of the row counts of {@link #partitions()}; a Parquet partition's rows are not in it. */
    long rowCount();

    /** Releases the snapshot's files; idempotent. */
    @Override
    void close();
}
