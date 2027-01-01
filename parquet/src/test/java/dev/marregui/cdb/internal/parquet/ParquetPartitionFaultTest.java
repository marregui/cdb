package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.partition.ParquetFormat;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A detached partition that does not hold what its catalogue says is refused while its rows are read, and one read in
/// part is read to its end.
class ParquetPartitionFaultTest {

    private static final ParquetPartitionCodec CODEC = new ParquetPartitionCodec();
    private static final long DAY_MICROS = micros("2026-11-14T00:00:00Z");
    private static final int ROWS = 3;
    private static final TableDef TABLE = new TableDef("probe", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP), new ColumnDef("xs", CdbType.LONG_ARRAY)),
            0, PartitionBy.DAY, List.of(), 0L);

    @TempDir
    private Path dir;
    private Path file;

    /// Writes a day of three rows, their arrays of two elements, NULL and empty.
    @BeforeEach
    void write() throws IOException {
        file = dir.resolve("data.parquet");
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(TABLE, false);
            // the timeout bounds a fixture failure, as only this test owns the writer
            try (final TableWriter writer = store.writer(TABLE.name(), 5_000L)) {
                for (int i = 0; i < ROWS; i++) {
                    writer.newRow(DAY_MICROS + i);
                    writer.putLongArray(1, i == 0 ? new long[] {1L, 2L} : i == 1 ? null : new long[0]);
                    writer.endRow();
                }
                writer.commit();
            }
            try (final TableReader reader = store.backupReader(TABLE.name())) {
                CODEC.write(file, TABLE, reader.partitions().getFirst());
            }
        }
    }

    /// Rows whose array is never asked for are passed to the last, and a closed reader gives no more.
    @Test
    void passesArraysThatAreNotReadAndRefusesToReadOnceClosed() throws IOException {
        final ParquetFormat.Rows rows = open(ROWS, DAY_MICROS + ROWS - 1L);
        try (rows) {
            for (int i = 0; i < ROWS; i++) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.longValue(0)).isEqualTo(DAY_MICROS + i);
            }
            assertThat(rows.next()).isFalse();
        }
        assertThatThrownBy(rows::next).isInstanceOf(IllegalStateException.class).hasMessageContaining("closed");
    }

    /// A file whose last row is not at the time the catalogue has is refused at its end.
    @Test
    void refusesAFileThatEndsAtAnotherTime() throws IOException {
        try (final ParquetFormat.Rows rows = open(ROWS, DAY_MICROS + ROWS)) {
            for (int i = 0; i < ROWS; i++) {
                assertThat(rows.next()).isTrue();
            }
            assertThatThrownBy(rows::next).isInstanceOf(IOException.class);
        }
    }

    /// A row group that states another number of rows than its columns hold is refused at the first row.
    @ParameterizedTest
    @ValueSource(longs = {-1L, 2L, 4L})
    void refusesARowGroupOfAnotherLength(final long stated) throws IOException {
        Files.write(file, ParquetFooters.changed(Files.readAllBytes(file), footer -> {
            footer.getRow_groups().getFirst().setNum_rows(stated);
            footer.setNum_rows(stated);
        }));

        assertThatThrownBy(() -> {
            try (final ParquetFormat.Rows rows = open(stated, DAY_MICROS + ROWS - 1L)) {
                rows.next();
            }
        }).isInstanceOf(IOException.class);
    }

    /// An array column counts 8 bytes an element; a footer without counts per level counts every entry, the NULL and
    /// the empty array too.
    @Test
    void sizesEveryEntryOfAnArrayWhereTheFooterCountsNoLevels() throws IOException {
        final long counted = CODEC.decodedBytes(file);
        Files.write(file, ParquetFooters.changed(Files.readAllBytes(file),
                footer -> footer.getRow_groups().getFirst().getColumns().get(1).getMeta_data().unsetSize_statistics()));

        assertThat(CODEC.decodedBytes(file)).isEqualTo(counted + 2L * Long.BYTES);
    }

    /// `read_parquet` takes the designated timestamp a file records only where its column and the times of its first
    /// and last row groups bear it out.
    @ParameterizedTest
    @ValueSource(strings = {"kept", "another column", "no statistics"})
    void takesARecordedTimestampOnlyWhereTheFileBearsItOut(final String kind) throws IOException {
        final Path files = Files.createDirectory(dir.resolve("files"));
        Files.write(files.resolve("f.parquet"), ParquetFooters.changed(Files.readAllBytes(file), footer -> {
            if (kind.equals("another column")) {
                footer.getKey_value_metadata().stream()
                        .filter(entry -> entry.getKey().equals(ParquetPartitionCodec.TIMESTAMP_INDEX))
                        .forEach(entry -> entry.setValue("1"));
            } else if (kind.equals("no statistics")) {
                footer.getRow_groups().getFirst().getColumns().getFirst().getMeta_data().unsetStatistics();
            }
        }));
        try (final Cdb cdb = Cdb.open(dir.resolve("root"), new CdbOptions(0L, 0L, files))) {
            final String sampled = "SELECT ts, count(*) FROM read_parquet('f.parquet') SAMPLE BY 1d";
            if (kind.equals("kept")) {
                assertThat(cdb.run(sampled).getLong(0, 1)).isEqualTo(ROWS);
            } else {
                assertThatThrownBy(() -> cdb.run(sampled)).isInstanceOf(CdbException.class)
                        .hasMessageContaining("timestamp");
            }
        }
    }

    /// A file cut short has no size, and its failure names it.
    @Test
    void refusesToSizeAFileCutShort() throws IOException {
        final byte[] bytes = Files.readAllBytes(file);
        Files.write(file, Arrays.copyOf(bytes, bytes.length - 6));

        assertThatThrownBy(() -> CODEC.decodedBytes(file))
                .isInstanceOf(IOException.class).hasMessageContaining(file.toString());
    }

    private ParquetFormat.Rows open(final long rows, final long maxTimestamp) throws IOException {
        return CODEC.open(file, TABLE, DAY_MICROS, rows, DAY_MICROS, maxTimestamp, ParquetPartition.Origin.CDB);
    }
}
