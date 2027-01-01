package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.format.RowGroup;
import org.apache.parquet.format.SizeStatistics;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.SilentRecorder;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.partition.ParquetFormat;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/// A day detached to Parquet: what its reader refuses, what it gives of a table that has changed, and a detach that
/// fails on the disk, which leaves the day where it was.
class ParquetDetachedTest {

    private static final ParquetPartitionCodec CODEC = new ParquetPartitionCodec();
    private static final long DAY_MICROS = micros("2026-11-14T00:00:00Z");
    private static final long NEXT_DAY_MICROS = micros("2026-11-15T00:00:00Z");
    private static final ColumnDef TS = new ColumnDef("ts", CdbType.TIMESTAMP);
    private static final String SCHEMA = "{\"type\":\"object\",\"required\":[\"rpm\"]}";

    @TempDir
    private Path dir;

    /// Takes the recorder off, whatever a test left.
    @AfterEach
    void restore() {
        StoreFiles.recorder = null;
    }

    /// Each write and force of a detach fails in turn. Until the new checkpoint has its name
    /// the statement fails and the day stays in the table with every row; from then on it is detached, its durability
    /// in doubt. Either way every row is there, with its time and its value, once the store is opened again, attached
    /// back where the day was detached.
    @Test
    void aFailedDetachKeepsEveryRow() throws IOException {
        final Steps whole = new Steps(-1);
        detach(dir.resolve("whole"), whole);
        assertThat(whole.made).isPositive();

        for (int i = 0; i < whole.made; i++) {
            detach(dir.resolve("failed" + i), new Steps(i));
        }
    }

    /// A file is refused when the table or the catalogue's entry for it says another thing than it holds.
    @ParameterizedTest(name = "{0}")
    @MethodSource("entries")
    void refusesAFileItsEntryDoesNotDescribe(final Entry entry) throws IOException {
        final Path file = written(table(TS, new ColumnDef("x", CdbType.LONG)), 3, (_, _) -> {
        });

        assertThatThrownBy(() -> {
            try (final ParquetFormat.Rows _ = CODEC.open(file, entry.table(), entry.lowerBound(), entry.rows(),
                    entry.min(), entry.max(), ParquetPartition.Origin.CDB)) {
                assertThat(file).exists();
            }
        }).isInstanceOf(IOException.class).hasMessageContaining(entry.message());
    }

    /// Rows out of order, before the first time, after the last or with no time are refused where they are read.
    @ParameterizedTest
    @CsvSource({"5 1, 5, 9", "1, 0, 9", "0 9, 0, 3", "none, 0, 9"})
    void refusesRowsThatAreNotInTheirPlace(final String offsets, final long first, final long last)
            throws IOException {
        final TableDef def = table(TS);
        final Path codecs = written(def, 1, (_, _) -> {
        });
        final Path file = dir.resolve("other.parquet");
        final String[] times = offsets.split(" ");
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(codecs),
                ParquetReadOptions.builder().build());
             final ParquetWriter<Group> writer = ExampleParquetWriter.builder(new LocalOutputFile(file))
                     .withConf(new PlainParquetConfiguration())
                     .withType(reader.getFileMetaData().getSchema())
                     .withExtraMetaData(reader.getFileMetaData().getKeyValueMetaData())
                     .build()) {
            final SimpleGroupFactory groups = new SimpleGroupFactory(reader.getFileMetaData().getSchema());
            for (final String time : times) {
                writer.write(groups.newGroup()
                        .append("ts", "none".equals(time) ? Long.MIN_VALUE : DAY_MICROS + Long.parseLong(time)));
            }
        }

        try (final ParquetFormat.Rows rows = CODEC.open(file, def, DAY_MICROS, times.length, DAY_MICROS + first,
                DAY_MICROS + last, ParquetPartition.Origin.CDB)) {
            assertThatThrownBy(() -> {
                while (rows.next()) {
                    assertThat(rows.longValue(0)).isNotEqualTo(Long.MIN_VALUE);
                }
            }).isInstanceOf(IOException.class).hasMessageContaining("invalid detached Parquet rows");
        }
    }

    /// Row groups whose lengths add up to the file's rows, one of them longer than all, are refused.
    @Test
    void refusesARowGroupLongerThanTheFile() throws IOException {
        final TableDef def = table(TS);
        final Path file = written(def, 3, (_, _) -> {
        });
        Files.write(file, ParquetFooters.changed(Files.readAllBytes(file), footer -> {
            final RowGroup group = footer.getRow_groups().getFirst();
            final RowGroup other = group.deepCopy();
            group.setNum_rows(4L);
            other.setNum_rows(-1L);
            footer.addToRow_groups(other);
        }));

        try (final ParquetFormat.Rows rows = open(file, def, 3)) {
            assertThatThrownBy(rows::next).isInstanceOf(IOException.class)
                    .hasMessageContaining("invalid detached Parquet row group");
        }
    }

    /// A column the table gained since the day was detached is NULL in every row of it.
    @Test
    void readsNullForAColumnAddedSince() throws IOException {
        final Path file = written(table(TS), 1, (_, _) -> {
        });
        final TableDef grown = table(TS, new ColumnDef("b", CdbType.BINARY), new ColumnDef("xs", CdbType.LONG_ARRAY),
                new ColumnDef("x", CdbType.LONG));

        try (final ParquetFormat.Rows rows = open(file, grown, 1)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.arrayValue(1)).isNull();
            assertThat(rows.arrayValue(2)).isNull();
            assertThat(rows.longValue(3)).isEqualTo(Long.MIN_VALUE);
        }
    }

    /// An array of a row may be asked for again, and a reader may be closed again.
    @Test
    void givesAnArrayAsOftenAsItIsAsked() throws IOException {
        final TableDef def = table(TS, new ColumnDef("xs", CdbType.LONG_ARRAY));
        final Path file = written(def, 1, (writer, _) -> writer.putLongArray(1, new long[] {7L, 8L}));

        final ParquetFormat.Rows rows = open(file, def, 1);
        try (rows) {
            assertThat(rows.next()).isTrue();
            final byte[] first = rows.arrayValue(1);
            assertThat(first).isNotEmpty();
            assertThat(rows.arrayValue(1)).isEqualTo(first);
        }
        rows.close();
    }

    /// Every symbol of a day reads back: more of them than the writer keeps encoded, and one too long to be kept.
    @Test
    void keepsEverySymbol() throws IOException {
        final TableDef def = table(TS, new ColumnDef("s", CdbType.SYMBOL));
        final List<String> symbols = new ArrayList<>();
        symbols.add("x".repeat(200));
        for (int i = 0; i < 1_100; i++) {
            symbols.add("s" + i);
        }
        symbols.add("s1099");
        final Path file = written(def, symbols.size(), (writer, row) -> writer.putText(1, symbols.get(row)));

        try (final ParquetFormat.Rows rows = open(file, def, symbols.size())) {
            for (final String symbol : symbols) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.textValue(1)).isEqualTo(symbol);
            }
        }
    }

    /// A day from before a BOOLEAN column that cannot be NULL was added reads false in it.
    @Test
    void readsFalseForABooleanAddedSince() throws IOException {
        final TableDef def = table(TS, new ColumnDef("old", CdbType.BOOLEAN).asNullAsFalse());
        final Path file = dir.resolve("data.parquet");
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(table(TS), false);
            // the timeout bounds a fixture failure, as only this test owns the writer
            try (final TableWriter writer = store.writer("probe", 5_000L)) {
                writer.newRow(DAY_MICROS);
                writer.endRow();
                writer.commit();
                writer.addColumn(def.columns().get(1));
                writer.commit();
            }
            try (final TableReader reader = store.backupReader("probe")) {
                CODEC.write(file, def, reader.partitions().getFirst());
            }
        }

        try (final ParquetFormat.Rows rows = open(file, def, 1)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.booleanValue(1)).isZero();
        }
    }

    /// An imported day's JSON is checked against its column's schema, unless the schema is for new writes alone.
    @ParameterizedTest
    @ValueSource(strings = {"held", "broken", "new writes"})
    void checksImportedJsonAgainstTheSchema(final String kind) throws IOException {
        final TableDef plain = table(TS, new ColumnDef("doc", CdbType.JSON));
        final Path file = written(plain, 1,
                (writer, _) -> writer.putText(1, kind.equals("held") ? "{\"rpm\":1}" : "{}"));
        final TableDef checked = table(TS, new ColumnDef("doc", CdbType.JSON, 0, false, false, 0,
                JsonSchema.compile(SCHEMA), kind.equals("new writes"), null, false));

        try (final ParquetFormat.Rows rows = CODEC.open(file, checked, DAY_MICROS, 1, DAY_MICROS, DAY_MICROS,
                ParquetPartition.Origin.IMPORTED)) {
            if (kind.equals("broken")) {
                assertThatThrownBy(rows::next).isInstanceOf(IOException.class)
                        .hasMessageContaining("refuse detached Parquet JSON value");
            } else {
                assertThat(rows.next()).isTrue();
            }
        }
    }

    /// A footer that does not list its data pages' encodings, as an older writer's, has its texts read and counted in
    /// their UTF-8 bytes, NULL ones as nothing.
    @Test
    void sizesTheTextsOfAFooterWithoutDataEncodings() throws IOException {
        final TableDef def = table(TS, new ColumnDef("v", CdbType.VARCHAR), new ColumnDef("s", CdbType.SYMBOL));
        final Path file = written(def, 3, (writer, row) -> {
            if (row > 0) {
                writer.putText(1, "h\u00e9");
                writer.putText(2, "abcd");
            }
        });
        final long times;
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file),
                ParquetReadOptions.builder().build())) {
            final ColumnChunkMetaData ts = reader.getRowGroups().getFirst().getColumns().getFirst();
            times = ts.getTotalUncompressedSize();
        }
        Files.write(file, ParquetFooters.changed(Files.readAllBytes(file), footer -> footer.getRow_groups()
                .forEach(group -> group.getColumns()
                        .forEach(column -> column.getMeta_data().unsetEncoding_stats()))));

        final int text = "h\u00e9".getBytes(StandardCharsets.UTF_8).length;
        assertThat(CODEC.decodedBytes(file)).isEqualTo(times + 2L * (text + 4));
    }

    /// An array's footer whose counts per level are not the column's is counted entry by entry.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sizesEveryEntryWhereTheLevelCountsAreNotTheColumns(final boolean isEmpty) throws IOException {
        final TableDef def = table(TS, new ColumnDef("xs", CdbType.LONG_ARRAY));
        final Path file = written(def, 2, (writer, row) -> {
            if (row == 0) {
                writer.putLongArray(1, new long[] {1L, 2L});
            }
        });
        final long counted = CODEC.decodedBytes(file);
        final Consumer<SizeStatistics> change = sizes -> {
            if (isEmpty) {
                sizes.unsetDefinition_level_histogram();
            } else {
                sizes.setDefinition_level_histogram(List.of(3L));
            }
        };
        Files.write(file, ParquetFooters.changed(Files.readAllBytes(file), footer -> change.accept(
                footer.getRow_groups().getFirst().getColumns().get(1).getMeta_data().getSize_statistics())));

        assertThat(CODEC.decodedBytes(file)).isEqualTo(counted + Long.BYTES);
    }

    private static TableDef table(final ColumnDef... columns) {
        return new TableDef("probe", List.of(columns), 0, PartitionBy.DAY, List.of(), 0L);
    }

    // a day of that many rows, a microsecond apart, detached by the codec
    private Path written(final TableDef def, final int count, final Values values) throws IOException {
        final Path file = dir.resolve("data.parquet");
        try (final Store store = Store.open(dir.resolve("store"))) {
            store.create(def, false);
            // the timeout bounds a fixture failure, as only this test owns the writer
            try (final TableWriter writer = store.writer(def.name(), 5_000L)) {
                for (int i = 0; i < count; i++) {
                    writer.newRow(DAY_MICROS + i);
                    values.put(writer, i);
                    writer.endRow();
                }
                writer.commit();
            }
            try (final TableReader reader = store.backupReader(def.name())) {
                CODEC.write(file, def, reader.partitions().getFirst());
            }
        }
        return file;
    }

    private static ParquetFormat.Rows open(final Path file, final TableDef def, final int rows) throws IOException {
        return CODEC.open(file, def, DAY_MICROS, rows, DAY_MICROS, DAY_MICROS + rows - 1L,
                ParquetPartition.Origin.CDB);
    }

    // detaches the first of two days, the recorder failing its step
    private static void detach(final Path root, final Steps steps) throws IOException {
        final String[] all = {"2026-11-14T00:00:00Z a", "2026-11-14T01:00:00Z b", "2026-11-15T00:00:00Z c"};
        final String[] left;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v VARCHAR) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO t VALUES ('2026-11-14T00:00:00Z', 'a'), ('2026-11-14T01:00:00Z', 'b'),"
                    + " ('2026-11-15T00:00:00Z', 'c')");
            final String sql = "ALTER TABLE t DETACH PARTITION LIST '2026-11-14' TO PARQUET";
            StoreFiles.recorder = steps;
            try {
                final Throwable thrown = catchThrowable(() -> cdb.run(sql));
                if (thrown != null) {
                    assertThat(thrown).as("step %d", steps.failing).hasStackTraceContaining(Steps.FAILED);
                } else if (steps.failing >= 0) {
                    assertThat(steps.isPublished).as("step %d passed over", steps.failing).isTrue();
                }
            } finally {
                StoreFiles.recorder = null;
            }
            left = steps.failing < 0 || steps.isPublished ? new String[]{all[2]} : all;
            assertThat(rows(cdb)).as("step %d", steps.failing).containsExactly(left);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(rows(cdb)).as("step %d opened again", steps.failing).containsExactly(left);
            if (left.length == 1) {
                cdb.run("ALTER TABLE t ATTACH PARTITION LIST '2026-11-14'");
                assertThat(rows(cdb)).as("step %d attached back", steps.failing).containsExactly(all);
            }
        }
    }

    // the table's rows in time order, each its time and its value
    private static List<String> rows(final Cdb cdb) {
        final CdbResult result = cdb.run("SELECT ts, v FROM t ORDER BY ts");
        final List<String> rows = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            final Instant time = Instant.EPOCH.plus(result.getLong(row, 0), ChronoUnit.MICROS);
            rows.add(time + " " + result.getText(row, 1));
        }
        return rows;
    }

    private static Stream<Arguments> entries() {
        final TableDef same = table(TS, new ColumnDef("x", CdbType.LONG));
        final TableDef later = new TableDef("probe", List.of(new ColumnDef("a", CdbType.LONG),
                new ColumnDef("b", CdbType.LONG), TS), 2, PartitionBy.DAY, List.of(), 0L);
        final String schema = "invalid detached Parquet schema";
        final String range = "invalid detached Parquet catalogue range";
        final long last = DAY_MICROS + 2L;
        return Stream.of(
                new Entry("fewer columns", table(TS), DAY_MICROS, 3L, DAY_MICROS, last, schema),
                new Entry("timestamp past the file", later, DAY_MICROS, 3L, DAY_MICROS, last, schema),
                new Entry("another day", same, NEXT_DAY_MICROS, 3L, DAY_MICROS, last, schema),
                new Entry("no rows", same, DAY_MICROS, 0L, DAY_MICROS, last, range),
                new Entry("more rows", same, DAY_MICROS, 4L, DAY_MICROS, last, range),
                new Entry("ends before it starts", same, DAY_MICROS, 3L, last, DAY_MICROS, range),
                new Entry("no first time", same, DAY_MICROS, 3L, Long.MIN_VALUE, last, range),
                new Entry("starts the day before", same, DAY_MICROS, 3L, DAY_MICROS - 1L, last, range),
                new Entry("ends the day after", same, DAY_MICROS, 3L, DAY_MICROS, NEXT_DAY_MICROS, range))
                .map(Arguments::of);
    }

    // counts the writes and forces of the store, and fails the one of a given number
    private static final class Steps extends SilentRecorder {

        private static final String FAILED = "disk step failed by the test";

        private final int failing;
        private int made;
        private boolean isPublished;

        private Steps(final int failing) {
            this.failing = failing;
        }

        @Override
        public void wrote(final Path file, final long position, final ByteBuffer bytes) throws IOException {
            step();
        }

        @Override
        public void forcing(final Path file) throws IOException {
            step();
        }

        @Override
        public void folderForcing(final Path folder) throws IOException {
            step();
        }

        @Override
        public void moved(final Path from, final Path to) {
            isPublished |= from.endsWith("_txn.tmp");
        }

        private void step() throws IOException {
            if (made++ == failing) {
                throw new IOException(FAILED);
            }
        }
    }

    private interface Values {

        void put(TableWriter writer, int row);
    }

    private record Entry(
            String name,
            TableDef table,
            long lowerBound,
            long rows,
            long min,
            long max,
            String message
    ) {

        @Override
        public String toString() {
            return name;
        }
    }
}
