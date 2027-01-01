package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A table of three days, one detached in its column files, one detached as Parquet and one attached: what the reader
/// of a backup shows of them, and an attach of a Parquet file that does not hold the rows recorded for it.
class DetachedPartitionReadTest {

    private static final long[] DAYS = {micros("2026-11-01T00:00:00Z"), micros("2026-11-02T00:00:00Z"),
            micros("2026-11-03T00:00:00Z")};
    private static final String TABLE = "t";
    private static final long WAIT_MILLIS = 10_000L;

    @TempDir
    Path root;

    /// A backup's reader has the attached day and the detached ones, each in its own form; a query's the attached one.
    @Test
    void aBackupReadsDetachedPartitions() {
        try (final Store store = Store.open(root)) {
            fill(store);
            change(store, PartitionAction.DETACH, DAYS[0]);
            change(store, PartitionAction.DETACH_PARQUET, DAYS[1]);
            try (final TableReader reader = store.backupReader(TABLE, new HashMap<>())) {
                assertThat(reader.partitions()).extracting(PartitionReader::lowerBound)
                        .containsExactly(DAYS[0], DAYS[2]);
                assertThat(reader.detachedPartitions()).extracting(PartitionReader::lowerBound)
                        .containsExactly(DAYS[0]);
                assertThat(reader.parquetPartitions()).extracting(ParquetPartition::rows).containsExactly(2L);
                assertThat(reader.rowCount()).isEqualTo(4L);
            }
            try (final TableReader reader = store.reader(TABLE)) {
                assertThat(reader.detachedPartitions()).isEmpty();
                assertThat(reader.parquetPartitions()).isEmpty();
                assertThat(reader.rowCount()).isEqualTo(3L);
            }
        }
    }

    /// A detached Parquet file with more or fewer rows than its partition is not attached and changes nothing; with
    /// its own file back, the partition comes back whole, in a reopened store too.
    @Test
    void aParquetFileOfOtherRowsIsNotAttached() throws IOException {
        final List<String> all;
        try (final Store store = Store.open(root)) {
            fill(store);
            all = read(store);
            change(store, PartitionAction.DETACH_PARQUET, DAYS[0]);
            change(store, PartitionAction.DETACH_PARQUET, DAYS[1]);
            swapFiles();
            for (final long day : new long[] {DAYS[0], DAYS[1]}) {
                assertThatThrownBy(() -> change(store, PartitionAction.ATTACH, day)).isInstanceOf(CdbException.class)
                        .hasMessageContaining("invalid detached Parquet schema");
            }
            assertThat(read(store)).containsExactlyElementsOf(all.subList(3, 6));
            swapFiles();
            change(store, PartitionAction.ATTACH, DAYS[0]);
            change(store, PartitionAction.ATTACH, DAYS[1]);
            assertThat(read(store)).containsExactlyElementsOf(all);
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).containsExactlyElementsOf(all);
        }
    }

    private static void change(final Store store, final PartitionAction action, final long lowerBound) {
        try (final TableWriter writer = store.writer(TABLE, WAIT_MILLIS)) {
            assertThat(writer.changePartitionMembership(action, new long[] {lowerBound})).isOne();
        }
    }

    // one row on the first day, two on the second, three on the third
    private static void fill(final Store store) {
        store.create(new TableDef(TABLE, List.of(new ColumnDef("n", CdbType.LONG),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 1, PartitionBy.DAY, List.of(), 0L), false);
        try (final TableWriter writer = store.writer(TABLE, WAIT_MILLIS)) {
            for (int day = 0; day < DAYS.length; day++) {
                for (int row = 0; row <= day; row++) {
                    writer.newRow(DAYS[day] + row);
                    writer.putLong(0, 10L * day + row);
                    writer.endRow();
                }
            }
            writer.commit();
        }
    }

    private static List<String> read(final Store store) {
        try (final TableReader reader = store.reader(TABLE)) {
            return rows(reader);
        }
    }

    // exchanges the two Parquet files of the table
    private void swapFiles() throws IOException {
        final List<Path> files;
        try (final Stream<Path> found = Files.walk(root)) {
            files = found.filter(path -> path.endsWith(TableFiles.PARQUET_FILE)).toList();
        }
        assertThat(files).hasSize(2);
        final Path aside = root.resolve("aside");
        Files.move(files.getFirst(), aside);
        Files.move(files.getLast(), files.getFirst());
        Files.move(aside, files.getLast());
    }
}
