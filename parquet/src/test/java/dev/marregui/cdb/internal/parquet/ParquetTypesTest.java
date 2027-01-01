package dev.marregui.cdb.internal.parquet;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.column.ParquetProperties;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.io.api.Binary;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.MessageTypeParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Every type `read_parquet` reads gives the same rows through plain pages, through dictionary pages and through a read
/// that skips row groups, with NULLs and the smallest and largest value of the type.
class ParquetTypesTest {

    // rows in each of the two row groups: enough repeats for a writer to keep its dictionary
    private static final int GROUP_ROWS = 300;
    private static final long MICROS_PER_DAY = 86_400_000_000L;
    private static final long LAST_DAY = Long.MAX_VALUE / MICROS_PER_DAY;
    private static final long LAST_MILLI = Long.MAX_VALUE / 1_000L;

    @TempDir
    private Path dir;
    private Path files;
    private Cdb cdb;

    /// Opens a store with an empty files folder beside it.
    @BeforeEach
    void open() throws IOException {
        files = Files.createDirectory(dir.resolve("files"));
        cdb = Cdb.open(dir.resolve("root"), new CdbOptions(0L, 0L, files));
    }

    /// Closes the store.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// The first row group holds the smaller values and the second the larger, each with a NULL. All rows read back; a
    /// condition that only the second group meets gives its rows, and gives them with the first group's page damaged
    /// exactly where the type's bounds are trusted.
    @ParameterizedTest(name = "{0}, dictionary={1}")
    @MethodSource("types")
    void readsTheSameRowsOnEveryPath(final Case type, final boolean hasDictionary) throws IOException {
        final Path file = files.resolve("f.parquet");
        write(file, type, hasDictionary);
        if (hasDictionary && type.isDictionaryEncoded()) {
            assertThat(chunk(file).hasDictionaryPage()).isTrue();
        }
        final List<Object> all = new ArrayList<>();
        final List<Object> upper = new ArrayList<>();
        for (int i = 0; i < 2 * GROUP_ROWS; i++) {
            final Object value = type.expected(i);
            all.add(value);
            if (i >= GROUP_ROWS && value != null) {
                upper.add(value);
            }
        }

        assertThat(values("SELECT v FROM read_parquet('f.parquet') ORDER BY n")).isEqualTo(all);
        final String filtered = "SELECT v FROM read_parquet('f.parquet') WHERE " + type.condition() + " ORDER BY n";
        assertThat(values(filtered)).isEqualTo(upper);

        damageFirstGroup(file);
        assertThatThrownBy(() -> cdb.run("SELECT v FROM read_parquet('f.parquet') ORDER BY n"))
                .isInstanceOf(CdbException.class).hasMessageContaining("file=f.parquet");
        // a list's condition is on n, whose bounds skip the group
        if (type.isBounded() || type.isList()) {
            assertThat(values(filtered)).isEqualTo(upper);
        } else {
            assertThatThrownBy(() -> cdb.run(filtered)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("file=f.parquet");
        }
    }

    private static Stream<Arguments> types() {
        final String zero = "v > 0";
        final String epoch = "v > '1970-01-01T00:00:00Z'";
        // a list has no condition of its own on its elements: the rows of the second group are named
        final String listed = "n >= 300 AND v IS NOT NULL";
        final UUID low = new UUID(0L, 0L);
        final UUID high = new UUID(-1L, -1L);
        final List<Case> cases = List.of(
                new Case("boolean", "boolean", "v = true", false, false, true, true, false,
                        v -> v),
                new Case("int32", "int32", zero, Integer.MIN_VALUE, -1, 1, Integer.MAX_VALUE, true,
                        v -> (long) (int) v),
                new Case("int8", "int32 (INTEGER(8,true))", zero, -128, -1, 1, 127, true, v -> (long) (int) v),
                new Case("uint32", "int32 (INTEGER(32,false))", "v > 100", 0, 1, 101, -1, false,
                        v -> Integer.toUnsignedLong((int) v)),
                new Case("date", "int32 (DATE)", epoch, (int) -LAST_DAY, -1, 1, (int) LAST_DAY, true,
                        v -> (int) v * MICROS_PER_DAY),
                new Case("int64", "int64", zero, Long.MIN_VALUE + 1, -1L, 1L, Long.MAX_VALUE, true, v -> v),
                new Case("millis", "int64 (TIMESTAMP(MILLIS,true))", epoch, -LAST_MILLI, -1L, 1L, LAST_MILLI, true,
                        v -> (long) v * 1_000L),
                new Case("micros", "int64 (TIMESTAMP(MICROS,true))", epoch, Long.MIN_VALUE + 1, -1L, 1L,
                        Long.MAX_VALUE, true, v -> v),
                new Case("nanos", "int64 (TIMESTAMP(NANOS,true))", epoch, Long.MIN_VALUE + 1, -1L, 1L,
                        Long.MAX_VALUE, true, v -> v),
                new Case("float", "float", "v > 0.5", -Float.MAX_VALUE, -1f, 1f, Float.MAX_VALUE, true,
                        v -> (double) (float) v),
                new Case("double", "double", "v > 0.5", -Double.MAX_VALUE, -1.0, 1.0, Double.MAX_VALUE, true, v -> v),
                new Case("decimal32", "int32 (DECIMAL(9,2))", zero, -999_999_999, -1, 1, 999_999_999, false,
                        v -> (int) v / 100.0),
                new Case("decimal64", "int64 (DECIMAL(18,2))", zero, -999_999_999_999_999_999L, -1L, 1L,
                        999_999_999_999_999_999L, false, v -> (long) v / 100.0),
                new Case("decimalBinary", "binary (DECIMAL(9,2))", zero, unscaled(-999_999_999), unscaled(-1),
                        unscaled(1), unscaled(999_999_999), false, ParquetTypesTest::hundredths),
                new Case("decimalFixed", "fixed_len_byte_array(4) (DECIMAL(9,2))", zero, unscaled(-999_999_999),
                        unscaled(-1), unscaled(1), unscaled(999_999_999), false, ParquetTypesTest::hundredths),
                new Case("string", "binary (STRING)", "v > 'm'", "", "a", "n", "z\uDBFF\uDFFF", true, v -> v),
                new Case("enum", "binary (ENUM)", "v > 'm'", "", "A", "n", "zz", true, v -> v),
                new Case("json", "binary (JSON)", "v::VARCHAR > '5'", "0", "1", "8", "9", false, v -> v),
                new Case("binary", "binary", "v = '\\xff'::BINARY", bytes(0), bytes(1), bytes(0xff), bytes(0xff),
                        false, v -> HexFormat.of().formatHex(((Binary) v).getBytes())),
                new Case("uuid", "fixed_len_byte_array(16) (UUID)", "v = 'ffffffff-ffff-ffff-ffff-ffffffffffff'",
                        uuid(low), uuid(new UUID(1L, 0L)), uuid(high), uuid(high), true,
                        ParquetTypesTest::uuid),
                new Case("doubles", "double", listed, -Double.MAX_VALUE, -1.0, 1.0, Double.MAX_VALUE, false, v -> v),
                new Case("longs", "int64", listed, Long.MIN_VALUE + 1, -1L, 1L, Long.MAX_VALUE, false, v -> v));
        return cases.stream().flatMap(c -> Stream.of(Arguments.of(c, false), Arguments.of(c, true)));
    }

    private static Binary bytes(final int value) {
        return Binary.fromConstantByteArray(new byte[] {(byte) value});
    }

    private static Binary unscaled(final int value) {
        return Binary.fromConstantByteArray(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
    }

    private static Object hundredths(final Object value) {
        return ((Binary) value).toByteBuffer().getInt() / 100.0;
    }

    private static Binary uuid(final UUID value) {
        return Binary.fromConstantByteArray(ByteBuffer.allocate(16).putLong(value.getMostSignificantBits())
                .putLong(value.getLeastSignificantBits()).array());
    }

    private static Object uuid(final Object value) {
        final ByteBuffer bytes = ((Binary) value).toByteBuffer();
        return new UUID(bytes.getLong(), bytes.getLong());
    }

    private static void write(final Path file, final Case type, final boolean hasDictionary) throws IOException {
        final String column = type.isList()
                ? "optional group v (LIST) { repeated group list { optional " + type.physical() + " element; } }"
                : "optional " + type.physical().replace(" (", " v (") + (type.physical().contains(" (") ? ";" : " v;");
        final MessageType schema = MessageTypeParser.parseMessageType("message t { required int64 n; " + column + " }");
        final SimpleGroupFactory groups = new SimpleGroupFactory(schema);
        try (final ParquetWriter<Group> writer = ExampleParquetWriter.builder(new LocalOutputFile(file))
                .withConf(new PlainParquetConfiguration())
                .withType(schema)
                .withDictionaryEncoding(hasDictionary)
                .withWriterVersion(type.version())
                .withRowGroupRowCountLimit(GROUP_ROWS)
                .build()) {
            for (int i = 0; i < 2 * GROUP_ROWS; i++) {
                final Group group = groups.newGroup().append("n", (long) i);
                final Object value = type.stored(i);
                if (value != null) {
                    if (type.isList()) {
                        append(group.addGroup("v").addGroup("list"), "element", value);
                    } else {
                        append(group, "v", value);
                    }
                }
                writer.write(group);
            }
        }
    }

    private static void append(final Group group, final String name, final Object value) {
        switch (value) {
            case final Boolean b -> group.append(name, b.booleanValue());
            case final Integer i -> group.append(name, i.intValue());
            case final Long l -> group.append(name, l.longValue());
            case final Float f -> group.append(name, f.floatValue());
            case final Double d -> group.append(name, d.doubleValue());
            case final String s -> group.append(name, s);
            case final Binary b -> group.append(name, b);
            default -> throw new IllegalArgumentException("no such value [value=" + value + ']');
        }
    }

    private static ColumnChunkMetaData chunk(final Path file) throws IOException {
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file),
                ParquetReadOptions.builder().build())) {
            assertThat(reader.getRowGroups()).hasSize(2);
            return reader.getRowGroups().getFirst().getColumns().get(1);
        }
    }

    // the last byte of the first group's chunk of v is part of a page, which its checksum no longer matches
    private void damageFirstGroup(final Path file) throws IOException {
        final ColumnChunkMetaData chunk = chunk(file);
        final byte[] bytes = Files.readAllBytes(file);
        bytes[Math.toIntExact(chunk.getStartingPos() + chunk.getTotalSize() - 1L)] ^= 0x55;
        final Path changed = dir.resolve("changed.parquet");
        Files.write(changed, bytes);
        Files.move(changed, file, StandardCopyOption.REPLACE_EXISTING);
    }

    private List<Object> values(final String sql) {
        final CdbResult rows = cdb.run(sql);
        final List<Object> values = new ArrayList<>();
        for (int i = 0; i < rows.rowCount(); i++) {
            values.add(rows.isNull(i, 0) ? null : switch (rows.type(0)) {
                case BOOLEAN -> rows.getBoolean(i, 0);
                case LONG, TIMESTAMP, TIMESTAMP_NS -> rows.getLong(i, 0);
                case DOUBLE -> rows.getDouble(i, 0);
                case VARCHAR, JSON, SYMBOL -> rows.getText(i, 0);
                case BINARY -> HexFormat.of().formatHex(rows.getBinary(i, 0));
                case UUID -> rows.getUuid(i, 0);
                case DOUBLE_ARRAY -> Arrays.stream(rows.getDoubleArray(i, 0)).boxed().toList();
                case LONG_ARRAY -> Arrays.stream(rows.getLongArray(i, 0)).boxed().toList();
            });
        }
        return values;
    }

    /// One type: the column's declaration, a condition only the second row group meets, its smallest value, one more of
    /// the first group, one of the second, its largest, whether a condition on it skips a row group, and cdb's value of
    /// a stored one.
    private record Case(
            String name,
            String physical,
            String condition,
            Object smallest,
            Object small,
            Object large,
            Object largest,
            boolean isBounded,
            Function<Object, Object> read
    ) {

        private boolean isList() {
            return name.equals("doubles") || name.equals("longs");
        }

        // a BOOLEAN has no dictionary
        private boolean isDictionaryEncoded() {
            return !physical.startsWith("boolean");
        }

        // a fixed length array has a dictionary only in the format's second version
        private ParquetProperties.WriterVersion version() {
            return physical.startsWith("fixed") ? ParquetProperties.WriterVersion.PARQUET_2_0
                    : ParquetProperties.WriterVersion.PARQUET_1_0;
        }

        private Object stored(final int row) {
            final boolean isSecond = row >= GROUP_ROWS;
            return switch (row % 3) {
                case 0 -> isSecond ? large : smallest;
                case 1 -> isSecond ? largest : small;
                default -> null;
            };
        }

        private Object expected(final int row) {
            final Object value = stored(row);
            if (value == null) {
                return null;
            }
            return isList() ? List.of(read.apply(value)) : read.apply(value);
        }

        @Override
        public String toString() {
            return name;
        }
    }
}
