package dev.marregui.cdb.internal.parquet;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.format.PageHeader;
import org.apache.parquet.format.Util;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.metadata.BlockMetaData;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.io.OutputFile;
import org.apache.parquet.io.PositionOutputStream;
import org.apache.parquet.schema.GroupType;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.PrimitiveType;
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName;
import org.apache.parquet.schema.Type;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.json.JsonSchema;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.partition.ParquetFormat;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Apache Parquet files produced by CDB, with data spanning row groups and safety checks against corrupt archives.
class ParquetPartitionCodecTest {

    private static final ParquetPartitionCodec CODEC = new ParquetPartitionCodec();
    private static final long DAY_MICROS = micros("2026-11-14T00:00:00Z");
    private static final int PAYLOAD_BYTES = 6144;
    // The high-entropy fixture spans many row groups and exercises page decoding across them.
    private static final int ROWS = 4096;
    private static final long SEED = Long.getLong("cdb.parquet.codec.seed", 74L);
    private static final TableDef TABLE = new TableDef("probe", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP), new ColumnDef("note", CdbType.VARCHAR)),
            0, PartitionBy.DAY, List.of(), 0L);
    // At 2 MiB per row, the full partition is larger than the child's heap.
    private static final int WIDE_BYTES = 2 * 1024 * 1024;
    private static final int WIDE_ROWS = 110;

    /// Entry point of the constrained JVM in [#wideRowsFitInAConstrainedJvm(Path)].
    public static void main(final String[] args) {
        try (final Cdb cdb = Cdb.open(Path.of(args[0]))) {
            assertThat(cdb.run("ALTER TABLE probe DETACH PARTITION LIST '2026-11-14' TO PARQUET").updateCount())
                    .isEqualTo(1);
            assertThat(cdb.run("SELECT count() FROM probe").getLong(0, 0)).isZero();
            assertThat(cdb.run("ALTER TABLE probe ATTACH PARTITION LIST '2026-11-14'").updateCount()).isEqualTo(1);
            assertThat(cdb.run("SELECT count() FROM probe").getLong(0, 0)).isEqualTo(WIDE_ROWS);
        }
    }

    // the Parquet file of a day of three rows of def, a table of booleans: true, false and no value in each column
    private static Path booleanFile(final Path root, final TableDef def) throws IOException {
        final Path file = root.resolve("data.parquet");
        try (final Store store = Store.open(root.resolve("store"))) {
            store.create(def, false);
            // The timeout bounds fixture failures. Only this test owns the writer.
            try (final TableWriter writer = store.writer(def.name(), 5_000L)) {
                for (int i = 0; i < 3; i++) {
                    writer.newRow(DAY_MICROS + i);
                    for (int c = 1; i < 2 && c < def.columns().size(); c++) {
                        writer.putBoolean(c, i == 0);
                    }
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

    private static TableDef booleans(final ColumnDef... columns) {
        final List<ColumnDef> all = new ArrayList<>(List.of(new ColumnDef("ts", CdbType.TIMESTAMP)));
        all.addAll(List.of(columns));
        return new TableDef("flags", all, 0, PartitionBy.DAY, List.of(), 0L);
    }

    private static ParquetFormat.Rows openBooleans(final Path file, final TableDef def) throws IOException {
        return CODEC.open(file, def, DAY_MICROS, 3, DAY_MICROS, DAY_MICROS + 2, ParquetPartition.Origin.CDB);
    }

    /// Converts the same wide partition in both directions inside a heap smaller than its native files.
    @Test
    void wideRowsFitInAConstrainedJvm(@TempDir final Path root) throws Exception {
        final Path data = root.resolve("store");
        final String text = "x".repeat(WIDE_BYTES);
        try (final Store store = Store.open(data)) {
            store.create(TABLE, false);
            // Only this test owns the writer. The timeout bounds fixture failures.
            try (final TableWriter writer = store.writer(TABLE.name(), 5_000L)) {
                for (int i = 0; i < WIDE_ROWS; i++) {
                    writer.newRow(DAY_MICROS + i);
                    writer.putText(1, text);
                    writer.endRow();
                    if ((i + 1) % 8 == 0) {
                        writer.commit();
                    }
                }
                writer.commit();
            }
        }
        final Path log = root.resolve("child.log");
        final String java = ProcessHandle.current().info().command().orElseThrow();
        final Process child = new ProcessBuilder(java, "-Xmx128m", "--enable-native-access=ALL-UNNAMED",
                "-Dslf4j.provider=org.slf4j.jul.JULServiceProvider", "-cp",
                System.getProperty("java.class.path"), ParquetPartitionCodecTest.class.getName(), data.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            // The archive normally finishes in seconds. Leave room for a loaded CI runner.
            assertThat(child.waitFor(90L, TimeUnit.SECONDS)).as("child output %s", Files.readString(log)).isTrue();
            final String output = Files.readString(log);
            assertThat(child.exitValue()).as("child output %s", output).isZero();
            assertThat(output).contains("changed partition membership")
                    .doesNotContain("CodecPool getCompressor", "CodecPool getDecompressor",
                            "NativeCodeLoader <clinit>", "Too much memory used");
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(10L, TimeUnit.SECONDS);
            }
        }
        try (final Store store = Store.open(data); final TableReader reader = store.reader(TABLE.name())) {
            final PartitionReader partition = reader.partitions().getFirst();
            final String[] actual = new String[1];
            for (int i = 0; i < WIDE_ROWS; i++) {
                partition.texts(1, i, 1, actual);
                assertThat(text.equals(actual[0])).as("restored text at row %s", i).isTrue();
            }
        }
    }

    /// A UUID is a fixed 16-byte value under the UUID logical type, its bytes in the order of its text.
    @Test
    void writesUuidsAsTheirLogicalType(@TempDir final Path root) throws IOException {
        final TableDef def = new TableDef("ids", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("u", CdbType.UUID)), 0, PartitionBy.DAY, List.of(), 0L);
        final Path file = root.resolve("data.parquet");
        final UUID value = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff");
        try (final Store store = Store.open(root.resolve("store"))) {
            store.create(def, false);
            // The timeout bounds fixture failures. Only this test owns the writer.
            try (final TableWriter writer = store.writer(def.name(), 5_000L)) {
                writer.newRow(DAY_MICROS);
                UuidSamples.put(writer, 1, value);
                writer.endRow();
                writer.newRow(DAY_MICROS + 1);
                writer.endRow();
                writer.commit();
            }
            try (final TableReader reader = store.backupReader(def.name())) {
                CODEC.write(file, def, reader.partitions().getFirst());
            }
        }
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file),
                ParquetReadOptions.builder().build())) {
            final PrimitiveType type = reader.getFileMetaData().getSchema().getType("u").asPrimitiveType();
            assertThat(type.getPrimitiveTypeName()).isEqualTo(PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY);
            assertThat(type.getTypeLength()).isEqualTo(16);
            assertThat(type.getLogicalTypeAnnotation()).isEqualTo(LogicalTypeAnnotation.uuidType());
            final byte[] smallest = reader.getFooter().getBlocks().getFirst().getColumns().get(1).getStatistics()
                    .getMinBytes();
            assertThat(HexFormat.of().formatHex(smallest)).isEqualTo("00112233445566778899aabbccddeeff");
        }
        try (final ParquetFormat.Rows rows = CODEC.open(file, def, DAY_MICROS, 2, DAY_MICROS, DAY_MICROS + 1,
                ParquetPartition.Origin.IMPORTED)) {
            assertThat(rows.next()).isTrue();
            assertThat(new UUID(rows.uuidHigh(1), rows.uuidLow(1))).isEqualTo(value);
            assertThat(rows.next()).isTrue();
            assertThat(new UUID(rows.uuidHigh(1), rows.uuidLow(1))).isEqualTo(UuidSamples.NULL);
            assertThat(rows.next()).isFalse();
        }
    }

    /// In one file, a BOOLEAN column made before NULL is required, as the releases that made it wrote it and still
    /// demand, and reads false for a value it misses; one that can be NULL is optional and keeps NULL. Each kind of
    /// column the file does not hold reads what a missing value of it reads.
    @Test
    void writesEachBooleanColumnByItsNullRule(@TempDir final Path root) throws IOException {
        final TableDef def = booleans(new ColumnDef("old", CdbType.BOOLEAN).asNullAsFalse(),
                new ColumnDef("fresh", CdbType.BOOLEAN));
        final Path file = booleanFile(root, def);

        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file),
                ParquetReadOptions.builder().build())) {
            final MessageType schema = reader.getFileMetaData().getSchema();
            assertThat(schema.getType("old").getRepetition()).isEqualTo(Type.Repetition.REQUIRED);
            assertThat(schema.getType("fresh").getRepetition()).isEqualTo(Type.Repetition.OPTIONAL);
        }
        final TableDef grown = booleans(def.columns().get(1), def.columns().get(2),
                new ColumnDef("old_later", CdbType.BOOLEAN).asNullAsFalse(),
                new ColumnDef("fresh_later", CdbType.BOOLEAN));
        try (final ParquetFormat.Rows rows = openBooleans(file, grown)) {
            final byte[][] expected = {{1, 1}, {0, 0}, {0, Vector.NULL_BOOLEAN}};
            for (final byte[] row : expected) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.booleanValue(1)).isEqualTo(row[0]);
                assertThat(rows.booleanValue(2)).isEqualTo(row[1]);
                assertThat(rows.booleanValue(3)).isZero();
                assertThat(rows.booleanValue(4)).isEqualTo(Vector.NULL_BOOLEAN);
            }
            assertThat(rows.next()).isFalse();
        }
    }

    /// A file whose BOOLEAN column follows the other NULL rule than the table's is refused, either way round: no
    /// release writes one, and an optional column read as false would hide that the file is another table's.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void refusesABooleanColumnOfTheOtherNullRule(final boolean oldFile, @TempDir final Path root) throws IOException {
        final ColumnDef fresh = new ColumnDef("b", CdbType.BOOLEAN);
        final ColumnDef old = fresh.asNullAsFalse();
        final ColumnDef value = new ColumnDef("other", CdbType.BOOLEAN);
        final Path file = booleanFile(root, booleans(oldFile ? old : fresh, value));

        assertThatThrownBy(() -> openBooleans(file, booleans(oldFile ? fresh : old, value)).close())
                .isInstanceOf(IOException.class).hasMessageContaining("invalid detached Parquet schema");
        openBooleans(file, booleans(oldFile ? old : fresh, value)).close();
    }

    /// An array is a LIST of optional numbers in the three levels the format asks for, the element NULL where cdb's is,
    /// so NULL, an empty array and an array of one NULL stay apart.
    @Test
    void writesArraysAsLists(@TempDir final Path root) throws IOException {
        final TableDef def = new TableDef("lists", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("d", CdbType.DOUBLE_ARRAY), new ColumnDef("l", CdbType.LONG_ARRAY)), 0, PartitionBy.DAY,
                List.of(), 0L);
        final Path file = root.resolve("data.parquet");
        final double[][] doubles = {null, {}, {Double.NaN}, {1.5, Double.NaN, -0.0}};
        final long[][] longs = {{}, {Long.MIN_VALUE, 7L}, null, {Long.MAX_VALUE}};
        try (final Store store = Store.open(root.resolve("store"))) {
            store.create(def, false);
            // The timeout bounds fixture failures. Only this test owns the writer.
            try (final TableWriter writer = store.writer(def.name(), 5_000L)) {
                for (int i = 0; i < doubles.length; i++) {
                    writer.newRow(DAY_MICROS + i);
                    writer.putDoubleArray(1, doubles[i]);
                    writer.putLongArray(2, longs[i]);
                    writer.endRow();
                }
                writer.commit();
            }
            try (final TableReader reader = store.backupReader(def.name())) {
                CODEC.write(file, def, reader.partitions().getFirst());
            }
        }
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file),
                ParquetReadOptions.builder().build())) {
            final MessageType schema = reader.getFileMetaData().getSchema();
            for (final String column : List.of("d", "l")) {
                final GroupType list = schema.getType(column).asGroupType();
                assertThat(list.getLogicalTypeAnnotation()).isEqualTo(LogicalTypeAnnotation.listType());
                final PrimitiveType element = schema.getType(column, "list", "element").asPrimitiveType();
                assertThat(element.getPrimitiveTypeName())
                        .isEqualTo(column.equals("d") ? PrimitiveTypeName.DOUBLE : PrimitiveTypeName.INT64);
            }
            // a NULL array, an empty one and a NULL element are no element: 2 doubles are, in 6 entries, 2 longs in 5
            final List<ColumnChunkMetaData> chunks = reader.getFooter().getBlocks().getFirst().getColumns();
            assertThat(chunks.get(1).getStatistics().getNumNulls()).isEqualTo(4L);
            assertThat(chunks.get(2).getStatistics().getNumNulls()).isEqualTo(3L);
        }
        final Vector values = Vector.of(CdbType.DOUBLE_ARRAY, 1);
        final Vector numbers = Vector.of(CdbType.LONG_ARRAY, 1);
        try (final ParquetFormat.Rows rows = CODEC.open(file, def, DAY_MICROS, doubles.length, DAY_MICROS,
                DAY_MICROS + doubles.length - 1, ParquetPartition.Origin.IMPORTED)) {
            for (int i = 0; i < doubles.length; i++) {
                assertThat(rows.next()).isTrue();
                store(values, rows.arrayValue(1));
                store(numbers, rows.arrayValue(2));
                assertThat(values.doubleArrayAt(0)).as("row %d", i).isEqualTo(doubles[i]);
                assertThat(numbers.longArrayAt(0)).as("row %d", i).isEqualTo(longs[i]);
            }
            assertThat(rows.next()).isFalse();
        }
    }

    /// The footer declares both timestamp units, and the catalogue bounds are in the designated unit.
    @Test
    void writesNanosecondsAsAnInt64Timestamp(@TempDir final Path root) throws IOException {
        final TableDef def = new TableDef("nano", List.of(new ColumnDef("ts", CdbType.TIMESTAMP_NS),
                new ColumnDef("legacy", CdbType.TIMESTAMP)), 0, PartitionBy.DAY, List.of(), 0L);
        final Path file = root.resolve("data.parquet");
        final long firstNanos = Timestamps.nanosExact(DAY_MICROS) + 1;
        try (final Store store = Store.open(root.resolve("store"))) {
            store.create(def, false);
            // The timeout bounds fixture failures. Only this test owns the writer.
            try (final TableWriter writer = store.writer(def.name(), 5_000L)) {
                writer.newRow(firstNanos);
                writer.putLong(1, DAY_MICROS);
                writer.endRow();
                writer.newRow(firstNanos + 1);
                writer.endRow();
                writer.commit();
            }
            try (final TableReader reader = store.backupReader(def.name())) {
                CODEC.write(file, def, reader.partitions().getFirst());
            }
        }
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file),
                ParquetReadOptions.builder().build())) {
            final MessageType schema = reader.getFileMetaData().getSchema();
            assertThat(schema.getType("ts").asPrimitiveType().getPrimitiveTypeName())
                    .isEqualTo(PrimitiveTypeName.INT64);
            assertThat(schema.getType("ts").getLogicalTypeAnnotation())
                    .isEqualTo(LogicalTypeAnnotation.timestampType(true, LogicalTypeAnnotation.TimeUnit.NANOS));
            assertThat(schema.getType("legacy").getLogicalTypeAnnotation())
                    .isEqualTo(LogicalTypeAnnotation.timestampType(true, LogicalTypeAnnotation.TimeUnit.MICROS));
        }
        try (final ParquetFormat.Rows rows = CODEC.open(file, def, DAY_MICROS, 2,
                firstNanos, firstNanos + 1, ParquetPartition.Origin.IMPORTED)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.longValue(0)).isEqualTo(firstNanos);
            assertThat(rows.next()).isTrue();
            assertThat(rows.longValue(0)).isEqualTo(firstNanos + 1);
            assertThat(rows.next()).isFalse();
        }
    }

    /// Reads all rows across row groups, then detects a changed checksum even though the compressed bytes are intact.
    @Test
    void streamsAcrossRowGroupsAndDetectsDamagedPage(@TempDir final Path root) throws IOException {
        final Path file = root.resolve("data.parquet");
        write(file, root.resolve("store"), ROWS);
        final long pageOffset;
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file),
                ParquetReadOptions.builder().build())) {
            assertThat(reader.getRowGroups().size()).isGreaterThan(1);
            pageOffset = reader.getRowGroups().getLast().getColumns().getFirst().getFirstDataPageOffset();
        }
        try (final ParquetFormat.Rows rows = open(file, TABLE, ROWS, DAY_MICROS)) {
            final Random random = new Random(SEED);
            final byte[] payload = new byte[PAYLOAD_BYTES];
            assertThat(rows.columnCount()).isEqualTo(2);
            for (int i = 0; i < ROWS; i++) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.longValue(0)).isEqualTo(DAY_MICROS + i);
                assertThat(rows.textValue(1)).isEqualTo(nextText(random, payload));
            }
            assertThat(rows.next()).isFalse();
        }
        try (final FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
             final ByteArrayOutputStream changed = new ByteArrayOutputStream()) {
            channel.position(pageOffset);
            final PageHeader header = Util.readPageHeader(Channels.newInputStream(channel));
            assertThat(header.isSetCrc()).isTrue();
            final long headerBytes = channel.position() - pageOffset;
            header.setCrc(header.getCrc() ^ 1);
            Util.writePageHeader(header, changed);
            assertThat(headerBytes).isEqualTo(changed.size());
            final ByteBuffer buffer = ByteBuffer.wrap(changed.toByteArray());
            channel.position(pageOffset);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
        }
        assertThatThrownBy(() -> drain(file, TABLE, ROWS, DAY_MICROS)).isInstanceOf(IOException.class);
    }

    /// The file alone cannot override the expected table schema, row count or observed timestamp range.
    @Test
    void checksCatalogueAndFooterIndependently(@TempDir final Path root) throws IOException {
        final Path file = root.resolve("data.parquet");
        write(file, root.resolve("store"), 3);
        final TableDef different = new TableDef("probe", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP), new ColumnDef("other", CdbType.VARCHAR)),
                0, PartitionBy.DAY, List.of(), 0L);
        assertThatThrownBy(() -> drain(file, different, 3, DAY_MICROS)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> drain(file, TABLE, 4, DAY_MICROS)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> drain(file, TABLE, 3, DAY_MICROS + 1)).isInstanceOf(IOException.class);
        try (final FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 1);
        }
        assertThatThrownBy(() -> drain(file, TABLE, 3, DAY_MICROS)).isInstanceOf(IOException.class);
    }

    /// An imported archive with malformed JSON names the offending byte, row and column.
    @Test
    void malformedJsonNamesItsByteOffset(@TempDir final Path root) throws IOException {
        final Path file = root.resolve("data.parquet");
        final TableDef json = new TableDef("probe", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP), new ColumnDef("note", CdbType.JSON)),
                0, PartitionBy.DAY, List.of(), 0L);
        try (final Store store = Store.open(root.resolve("store"))) {
            store.create(TABLE, false);
            // Fixture preparation owns its only writer. The timeout bounds fixture failures.
            try (final TableWriter writer = store.writer(TABLE.name(), 5_000L)) {
                writer.newRow(DAY_MICROS);
                writer.putText(1, "[?]");
                writer.endRow();
                writer.commit();
            }
            try (final TableReader reader = store.backupReader(TABLE.name())) {
                final PartitionReader source = reader.partitions().getFirst();
                CODEC.write(file, json, source);
            }
        }
        assertThatThrownBy(() -> drain(file, json, 1, DAY_MICROS)).isInstanceOf(IOException.class)
                .hasMessageContaining("row=0, column=note, at=1");
    }

    /// A file the table wrote is read back without a JSON check; the same file imported from outside is checked.
    @Test
    void checksJsonOnlyInImportedFiles(@TempDir final Path root) throws IOException {
        final Path file = root.resolve("data.parquet");
        final TableDef plain = new TableDef("probe", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP), new ColumnDef("note", CdbType.JSON)),
                0, PartitionBy.DAY, List.of(), 0L);
        try (final Store store = Store.open(root.resolve("store"))) {
            store.create(plain, false);
            // Fixture preparation owns its only writer. The timeout bounds fixture failures.
            try (final TableWriter writer = store.writer(plain.name(), 5_000L)) {
                writer.newRow(DAY_MICROS);
                writer.putText(1, "{\"id\":\"x\"}");
                writer.endRow();
                writer.commit();
            }
            try (final TableReader reader = store.backupReader(plain.name())) {
                CODEC.write(file, plain, reader.partitions().getFirst());
            }
        }
        final JsonSchema integerId = JsonSchema.compile("{\"properties\":{\"id\":{\"type\":\"integer\"}}}");
        final TableDef strict = plain.withColumnSchema(1, plain.columns().get(1).withSchema(integerId, false));
        drain(file, strict, 1, DAY_MICROS, ParquetPartition.Origin.CDB);
        assertThatThrownBy(() -> drain(file, strict, 1, DAY_MICROS, ParquetPartition.Origin.IMPORTED))
                .isInstanceOf(IOException.class).hasMessageContaining("row=0, column=note, violation=");
    }

    /// Only SYMBOL uses a dictionary. Repeated symbols and missing values decode in their original row order.
    @Test
    void encodesSymbolsWithADictionary(@TempDir final Path root) throws IOException {
        final TableDef def = new TableDef("probe", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("station", CdbType.SYMBOL), new ColumnDef("note", CdbType.VARCHAR)),
                0, PartitionBy.DAY, List.of(), 0L);
        final String[] stations = {"north", "south", null};
        final int count = 300;
        final Path file = root.resolve("data.parquet");
        try (final Store store = Store.open(root.resolve("store"))) {
            store.create(def, false);
            // Fixture preparation owns its only writer. The timeout bounds fixture failures.
            try (final TableWriter writer = store.writer(def.name(), 5_000L)) {
                for (int i = 0; i < count; i++) {
                    writer.newRow(DAY_MICROS + i);
                    writer.putText(1, stations[i % stations.length]);
                    writer.putText(2, "repeat");
                    writer.endRow();
                }
                writer.commit();
            }
            try (final TableReader reader = store.backupReader(def.name())) {
                CODEC.write(file, def, reader.partitions().getFirst());
            }
        }
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file),
                ParquetReadOptions.builder().build())) {
            assertThat(reader.getRowGroups()).isNotEmpty();
            for (final BlockMetaData group : reader.getRowGroups()) {
                assertThat(group.getColumns().get(1).hasDictionaryPage()).isTrue();
                assertThat(group.getColumns().get(2).hasDictionaryPage()).isFalse();
            }
        }
        try (final ParquetFormat.Rows rows = open(file, def, count, DAY_MICROS)) {
            for (int i = 0; i < count; i++) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.textValue(1)).isEqualTo(stations[i % stations.length]);
                assertThat(rows.textValue(2)).isEqualTo("repeat");
            }
            assertThat(rows.next()).isFalse();
        }
    }

    /// An I/O error after the header reaches the caller and closes the stream even when Parquet aborts.
    @Test
    void closesOutputAfterAWriteFailure(@TempDir final Path root) throws IOException {
        final Path file = root.resolve("data.parquet");
        final AtomicBoolean closed = new AtomicBoolean();
        final IOException failure = new IOException("injected Parquet write failure");
        final OutputFile output = new LocalOutputFile(file) {
            @Override
            public PositionOutputStream create(final long sizeHint) throws IOException {
                final PositionOutputStream delegate = super.create(sizeHint);
                return new PositionOutputStream() {
                    @Override
                    public long getPos() throws IOException {
                        return delegate.getPos();
                    }

                    @Override
                    public void write(final int value) throws IOException {
                        // The file magic is four bytes. Fail once the writer has started a column chunk.
                        if (delegate.getPos() >= 4L) {
                            throw failure;
                        }
                        delegate.write(value);
                    }

                    @Override
                    public void close() throws IOException {
                        delegate.close();
                        assertThat(closed.getAndSet(true)).isFalse();
                    }
                };
            }
        };
        assertThatThrownBy(() -> write(file, root.resolve("store"), 3, output)).isSameAs(failure);
        assertThat(closed.get()).isTrue();
    }

    private static void drain(
            final Path file,
            final TableDef table,
            final int count,
            final long minMicros
    ) throws IOException {
        drain(file, table, count, minMicros, ParquetPartition.Origin.IMPORTED);
    }

    private static void drain(
            final Path file,
            final TableDef table,
            final int count,
            final long minMicros,
            final ParquetPartition.Origin origin
    ) throws IOException {
        try (final ParquetFormat.Rows rows = CODEC.open(file, table, DAY_MICROS, count,
                minMicros, DAY_MICROS + count - 1, origin)) {
            while (rows.next()) {
                // Validation includes the final timestamp at EOF.
            }
        }
    }

    private static ParquetFormat.Rows open(
            final Path file,
            final TableDef table,
            final int count,
            final long minMicros
    ) throws IOException {
        return CODEC.open(file, table, DAY_MICROS, count, minMicros, DAY_MICROS + count - 1,
                ParquetPartition.Origin.IMPORTED);
    }

    private static String nextText(final Random random, final byte[] payload) {
        random.nextBytes(payload);
        return Base64.getEncoder().encodeToString(payload);
    }

    // the array column files keep as bytes, as value 0 of vector
    private static void store(final Vector vector, final byte[] elements) {
        if (elements == null) {
            vector.setNull(0);
        } else {
            vector.setBytes(0, MemorySegment.ofArray(elements), 0L, elements.length);
        }
    }

    private static void write(final Path file, final Path root, final int count) throws IOException {
        write(file, root, count, new LocalOutputFile(file));
    }

    private static void write(
            final Path file,
            final Path root,
            final int count,
            final OutputFile output
    ) throws IOException {
        System.out.println("ParquetPartitionCodecTest seed=" + SEED + " (replay with CDB_PARQUET_CODEC_SEED)");
        try (final Store store = Store.open(root)) {
            store.create(TABLE, false);
            // A single writer owns this test table. The timeout bounds fixture failures.
            try (final TableWriter writer = store.writer(TABLE.name(), 5_000L)) {
                final Random random = new Random(SEED);
                final byte[] payload = new byte[PAYLOAD_BYTES];
                for (int i = 0; i < count; i++) {
                    writer.newRow(DAY_MICROS + i);
                    writer.putText(1, nextText(random, payload));
                    writer.endRow();
                }
                writer.commit();
            }
            try (final TableReader reader = store.backupReader(TABLE.name())) {
                CODEC.write(file, TABLE, reader.partitions().getFirst(), output);
            }
        }
    }
}
