package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;

/// A table by month or year with rows before the year 0. Earlier releases computed the start of such a partition wrong
/// and named its folder after it; the tests give a table those names, open it, read it, add to it and expire it. The
/// names are those the earlier arithmetic gave: the year and month packed in one number, taken apart with a division
/// that rounds towards zero.
class EarlyCalendarTest {

    private static final String TABLE = "m";
    private static final long WAIT_MILLIS = 1_000L;

    @TempDir
    private Path root;

    // the rows each test wrote, in time order
    private final List<String> expected = new ArrayList<>();

    /// No rows yet.
    @BeforeEach
    void forget() {
        expected.clear();
    }

    /// Each month keeps its own partition: rows late and new join the one of their month, in time order, over a
    /// checkpoint and a reopen.
    @Test
    void monthsOfAnEarlierReleaseTakeRowsOfTheirMonth() throws IOException {
        try (final Store store = Store.open(root)) {
            create(store, PartitionBy.MONTH);
            insert(store, LocalDate.of(-5, 3, 10), LocalDate.of(-1, 11, 10), LocalDate.of(-1, 12, 10),
                    LocalDate.of(0, 1, 10), LocalDate.of(1, 2, 10));
            store.checkpoint(TABLE);
        }
        rename(Map.of("-005-03", "-013-10", "-001-11", "-008-06", "-001-12", "-008-07"));
        try (final Store store = Store.open(root)) {
            assertRows(store, 5);
            insert(store, LocalDate.of(-5, 3, 31), LocalDate.of(-1, 11, 1), LocalDate.of(-1, 12, 31),
                    LocalDate.of(0, 1, 1), LocalDate.of(1, 2, 28));
            assertRows(store, 5);
            store.checkpoint(TABLE);
        }
        try (final Store store = Store.open(root)) {
            assertRows(store, 5);
        }
    }

    /// A TTL of one month drops the months that ended a month or more before the newest row, and no other.
    @Test
    void aTtlDropsTheMonthsOfAnEarlierReleaseThatEnded() throws IOException {
        try (final Store store = Store.open(root)) {
            create(store, PartitionBy.MONTH);
            insert(store, LocalDate.of(-5, 3, 10), LocalDate.of(-1, 11, 10), LocalDate.of(-1, 12, 10));
            store.checkpoint(TABLE);
        }
        rename(Map.of("-005-03", "-013-10", "-001-11", "-008-06", "-001-12", "-008-07"));
        try (final Store store = Store.open(root)) {
            expire(store, -1L);
            // November ends where December starts, less than a month before December's row
            expected.removeFirst();
            assertRows(store, 2);
            insert(store, LocalDate.of(0, 1, 10));
            // now a month and nine days before the newest row
            expected.removeFirst();
            assertRows(store, 2);
        }
    }

    /// A partition an earlier release detached to Parquet keeps its folder name: the table answers without its rows and
    /// takes new ones, and ATTACH brings every row back, over a reopen too.
    @ParameterizedTest
    @EnumSource(value = PartitionBy.class, names = {"MONTH", "YEAR"})
    void aDetachedParquetPartitionOfAnEarlierReleaseComesBack(final PartitionBy unit) throws IOException {
        final boolean months = unit == PartitionBy.MONTH;
        final long[] detached = LongStream.of(LocalDate.of(-5, 3, 10).toEpochDay(), LocalDate.of(-1, 12, 10)
                .toEpochDay()).map(day -> Retention.floor(day * Retention.DAY_MICROS, unit)).toArray();
        final List<String> all;
        try (final Store store = Store.open(root)) {
            create(store, unit);
            insert(store, LocalDate.of(-5, 3, 10), LocalDate.of(-5, 3, 20), LocalDate.of(-1, 12, 10),
                    LocalDate.of(-1, 12, 20), LocalDate.of(1, 2, 10));
            assertThat(membership(store, PartitionAction.DETACH_PARQUET, detached)).isEqualTo(2L);
            store.checkpoint(TABLE);
        }
        rename(months ? Map.of("-005-03", "-013-10", "-001-12", "-008-07") : Map.of("-005", "-004", "-001", "0000"));
        all = List.copyOf(expected);
        expected.subList(0, 4).clear();
        try (final Store store = Store.open(root)) {
            assertRows(store, 1);
            assertThat(store.partitionListing(TABLE).partitions()).extracting(PartitionInfo::format)
                    .containsExactly(PartitionInfo.PARQUET, PartitionInfo.PARQUET, PartitionInfo.NATIVE);
            insert(store, LocalDate.of(1, 2, 20));
            assertRows(store, 1);
            assertThat(membership(store, PartitionAction.ATTACH, detached)).isEqualTo(2L);
            expected.addAll(0, all.subList(0, 4));
            assertRows(store, 3);
        }
        try (final Store store = Store.open(root)) {
            assertRows(store, 3);
        }
    }

    /// The years -1 and 0, one partition of an earlier release, stay one: rows of either year join it in time order,
    /// next to a year whose folder has the name the joined partition has now.
    @Test
    void theYearsAroundTheYearZeroStayOnePartition() throws IOException {
        try (final Store store = Store.open(root)) {
            create(store, PartitionBy.YEAR);
            insert(store, LocalDate.of(-2, 6, 1), LocalDate.of(-1, 6, 1), LocalDate.of(0, 6, 1),
                    LocalDate.of(1, 6, 1));
            store.checkpoint(TABLE);
        }
        rename(Map.of("-001", "0000", "-002", "-001"));
        try (final Store store = Store.open(root)) {
            assertRows(store, 3);
            insert(store, LocalDate.of(-2, 12, 31), LocalDate.of(-1, 1, 1), LocalDate.of(0, 12, 31),
                    LocalDate.of(1, 1, 1));
            assertRows(store, 3);
            store.checkpoint(TABLE);
        }
        try (final Store store = Store.open(root)) {
            assertRows(store, 3);
            // the joined partition ends with the year 0, five months before the newest row
            expire(store, -6L);
            expected.subList(0, 2).clear();
            assertRows(store, 2);
            expire(store, -5L);
            expected.subList(0, 4).clear();
            assertRows(store, 1);
        }
    }

    // the rows in time order, each partition after the one before
    private void assertRows(final Store store, final int partitions) {
        try (final TableReader reader = store.reader(TABLE)) {
            assertThat(StoreRows.rows(reader)).containsExactlyElementsOf(expected);
            assertThat(reader.partitions()).hasSize(partitions);
        }
    }

    private static void create(final Store store, final PartitionBy unit) {
        store.create(new TableDef(TABLE, List.of(new ColumnDef("ts", CdbType.TIMESTAMP)), 0, unit, List.of(), 0L),
                false);
    }

    private static void expire(final Store store, final long ttlMicrosOrMonths) {
        try (final TableWriter writer = store.writer(TABLE, WAIT_MILLIS)) {
            writer.setTtl(ttlMicrosOrMonths);
            writer.commit();
        }
    }

    private void insert(final Store store, final LocalDate... days) {
        try (final TableWriter writer = store.writer(TABLE, WAIT_MILLIS)) {
            for (final LocalDate day : days) {
                final long micros = day.toEpochDay() * Retention.DAY_MICROS;
                writer.newRow(micros);
                writer.endRow();
                expected.add(Long.toString(micros));
            }
            writer.commit();
        }
        expected.sort((a, b) -> Long.compare(Long.parseLong(a), Long.parseLong(b)));
    }

    private static long membership(final Store store, final PartitionAction action, final long[] lowerBounds) {
        try (final TableWriter writer = store.writer(TABLE, WAIT_MILLIS)) {
            return writer.changePartitionMembership(action, lowerBounds);
        }
    }

    // gives the partitions the folder names `names` maps theirs to, in the checkpoint too
    private void rename(final Map<String, String> names) throws IOException {
        final Path dir = root.resolve(TABLE);
        final Path file = dir.resolve(TableFiles.TXN);
        final TableFiles.Txn txn = TableFiles.decodeTxn(Files.readString(file), file.toString());
        final List<TableFiles.Entry> renamed = new ArrayList<>();
        final List<String> moved = new ArrayList<>();
        // from the newest partition on: a name is free before the partition before it takes it
        for (final TableFiles.Entry entry : txn.partitions().reversed()) {
            final int dot = entry.folder().indexOf('.');
            final String name = names.get(entry.folder().substring(0, dot));
            final String folder = name == null ? entry.folder() : name + entry.folder().substring(dot);
            if (name != null) {
                Files.move(dir.resolve(entry.folder()), dir.resolve(folder));
                moved.add(name);
            }
            renamed.addFirst(new TableFiles.Entry(folder, entry.rows(), entry.columns(), entry.detached(),
                    entry.parquet(), entry.minTimestamp(), entry.maxTimestamp(), entry.packed()));
        }
        assertThat(moved).containsExactlyInAnyOrderElementsOf(names.values());
        Files.writeString(file, TableFiles.encodeTxn(new TableFiles.Txn(txn.number(), renamed, txn.columns(),
                txn.ttlMicrosOrMonths(), txn.symbolBytes())));
    }
}
