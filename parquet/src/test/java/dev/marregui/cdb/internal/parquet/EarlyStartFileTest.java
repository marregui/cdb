package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.column.ParquetProperties;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetFileWriter;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.schema.MessageType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.StoreRows;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/// The Parquet file of a month or a year before the year 1, detached by a release before 1.17.0, holds the start that
/// release computed, which was wrong. The table takes such a file back and into a backup, and one with any other start
/// is refused. The tests detach with this build and write the footer anew with the start the release would have given.
class EarlyStartFileTest {

    private static final String TABLE = "t";
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    @TempDir
    private Path folder;
    private Path root;

    /// A store of its own for each test.
    @BeforeEach
    void place() {
        root = folder.resolve("root");
    }

    /// The partition's unit, a day in it, and the start its file holds.
    static Stream<Arguments> partitions() {
        return Stream.of(
                arguments(PartitionBy.YEAR, LocalDate.of(-5, 3, 10), LocalDate.of(-4, 1, 1)),
                arguments(PartitionBy.YEAR, LocalDate.of(-1, 12, 10), LocalDate.of(0, 1, 1)),
                arguments(PartitionBy.YEAR, LocalDate.of(0, 6, 1), LocalDate.of(0, 1, 1)),
                arguments(PartitionBy.MONTH, LocalDate.of(-5, 3, 10), LocalDate.of(-13, 10, 17)),
                arguments(PartitionBy.MONTH, LocalDate.of(-1, 12, 10), LocalDate.of(-8, 7, 18)),
                arguments(PartitionBy.MONTH, LocalDate.of(0, 6, 1), LocalDate.of(0, 6, 1)));
    }

    /// ATTACH brings the rows back, in the store and in a backup of it made while they were detached.
    @ParameterizedTest
    @MethodSource("partitions")
    void aFileWithTheStartOfAnEarlierReleaseComesBack(final PartitionBy unit, final LocalDate day,
            final LocalDate start) throws IOException {
        final List<String> rows = detached(unit, day);
        recordStart(micros(start));
        final Path backup = folder.resolve("backup");
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("BACKUP TO '" + backup + "'");
        }
        for (final Path each : List.of(root, backup)) {
            try (final Store store = Store.open(each)) {
                assertThat(attach(store, unit, day)).isEqualTo(1L);
                assertThat(rows(store)).isEqualTo(rows);
            }
        }
    }

    /// A start a day off is neither this release's nor an earlier one's: the file is another partition's.
    @Test
    void aFileWithAnyOtherStartIsRefused() throws IOException {
        final LocalDate day = LocalDate.of(-5, 3, 10);
        final List<String> rows = detached(PartitionBy.YEAR, day);
        recordStart(micros(LocalDate.of(-4, 1, 2)));
        try (final Store store = Store.open(root)) {
            assertThatThrownBy(() -> attach(store, PartitionBy.YEAR, day)).isInstanceOf(CdbException.class);
            assertThat(rows(store)).isEqualTo(rows.subList(2, 3));
        }
    }

    private static long micros(final LocalDate day) {
        return day.toEpochDay() * Retention.DAY_MICROS;
    }

    // a store whose partition of day, two rows, is a Parquet file, and a row of the year 2 is not; every row
    private List<String> detached(final PartitionBy unit, final LocalDate day) {
        try (final Store store = Store.open(root)) {
            store.create(new TableDef(TABLE, List.of(new ColumnDef("ts", CdbType.TIMESTAMP)), 0, unit, List.of(), 0L),
                    false);
            try (final TableWriter writer = store.writer(TABLE, WAIT_MILLIS)) {
                for (final long micros : new long[] {micros(day), micros(day) + 1L, micros(LocalDate.of(2, 1, 1))}) {
                    writer.newRow(micros);
                    writer.endRow();
                }
                writer.commit();
            }
            final List<String> rows = rows(store);
            assertThat(change(store, PartitionAction.DETACH_PARQUET, unit, day)).isEqualTo(1L);
            return rows;
        }
    }

    private static List<String> rows(final Store store) {
        try (final TableReader reader = store.reader(TABLE)) {
            return StoreRows.rows(reader);
        }
    }

    private static long attach(final Store store, final PartitionBy unit, final LocalDate day) {
        return change(store, PartitionAction.ATTACH, unit, day);
    }

    private static long change(final Store store, final PartitionAction action, final PartitionBy unit,
            final LocalDate day) {
        try (final TableWriter writer = store.writer(TABLE, WAIT_MILLIS)) {
            return writer.changePartitionMembership(action, new long[] {Retention.floor(micros(day), unit)});
        }
    }

    // the store's one Parquet file written anew, its pages as they are, with startMicros in the footer's notes
    private void recordStart(final long startMicros) throws IOException {
        final Path file;
        try (final Stream<Path> files = Files.walk(root)) {
            file = files.filter(path -> path.toString().endsWith(".parquet")).findFirst().orElseThrow();
        }
        final Path written = folder.resolve("written.parquet");
        final LocalInputFile source = new LocalInputFile(file);
        final MessageType schema;
        final Map<String, String> notes;
        try (final ParquetFileReader reader = ParquetFileReader.open(source, ParquetReadOptions.builder().build())) {
            schema = reader.getFileMetaData().getSchema();
            notes = new HashMap<>(reader.getFileMetaData().getKeyValueMetaData());
        }
        assertThat(notes.put("cdb.partition.start", Long.toString(startMicros))).isNotNull();
        try (final ParquetFileWriter writer = new ParquetFileWriter(new LocalOutputFile(written), schema,
                ParquetFileWriter.Mode.CREATE, 1 << 20, 0, null, ParquetProperties.builder().build())) {
            writer.start();
            writer.appendFile(source);
            writer.end(notes);
        }
        Files.move(written, file, StandardCopyOption.REPLACE_EXISTING);
    }
}
