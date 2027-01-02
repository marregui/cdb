package dev.marregui.cdb.internal.catalog;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.apache.parquet.column.ParquetProperties.WriterVersion;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.format.ColumnChunk;
import org.apache.parquet.format.ColumnMetaData;
import org.apache.parquet.format.CompressionCodec;
import org.apache.parquet.format.Encoding;
import org.apache.parquet.format.FileMetaData;
import org.apache.parquet.format.KeyValue;
import org.apache.parquet.format.PageHeader;
import org.apache.parquet.format.Statistics;
import org.apache.parquet.format.Util;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.metadata.BlockMetaData;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.api.Binary;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `read_parquet` answers the values Parquet's own writer and cdb's archive wrote, reads only what a statement needs
/// and refuses what it cannot read by name.
class ReadParquetTest {

    private static final long DAY_MICROS = 86_400_000_000L;
    /// The column `raw` of [#EVERY_TYPE].
    private static final int RAW = 6;
    private static final long START_MICROS = 1_780_272_000_000_000L;
    private static final int NULL_EVERY = 7;
    private static final String EVERY_TYPE = """
            message t {
              optional boolean b;
              optional int32 i;
              optional int64 l;
              optional float f;
              optional double d;
              optional binary s (STRING);
              optional binary raw;
              optional binary j (JSON);
              optional int64 ms (TIMESTAMP(MILLIS,true));
              optional int64 us (TIMESTAMP(MICROS,true));
              optional int64 ns (TIMESTAMP(NANOS,false));
              optional int32 day (DATE);
              optional int32 d9 (DECIMAL(9,2));
              optional int64 d18 (DECIMAL(18,3));
              optional binary dbin (DECIMAL(30,4));
              optional fixed_len_byte_array(16) dfix (DECIMAL(38,2));
              required int32 u (INTEGER(32,false));
            }
            """;
    private static final String GROUPS = """
            message t {
              required int64 l;
              required double d;
              required binary s (STRING);
              required int64 ts (TIMESTAMP(MICROS,true));
            }
            """;
    private static final Binary NOT_UTF8 = Binary.fromConstantByteArray(new byte[] {(byte) 0xFF});
    private static final String TEXTS = "message t { required binary a (STRING); required binary b (STRING); }";

    /// Every type, in every codec and both page versions, comes back value by value, an absent value as NULL; a binary
    /// column without an annotation is BINARY and keeps its bytes.
    @ParameterizedTest
    @CsvSource({
            "UNCOMPRESSED,PARQUET_1_0", "GZIP,PARQUET_1_0", "SNAPPY,PARQUET_1_0", "ZSTD,PARQUET_1_0",
            "UNCOMPRESSED,PARQUET_2_0", "GZIP,PARQUET_2_0", "SNAPPY,PARQUET_2_0", "ZSTD,PARQUET_2_0",
    })
    void everyTypeInEveryCodecComesBackValueByValue(final CompressionCodecName codec, final WriterVersion version)
            throws IOException {
        final int rows = 5_000;
        FileFixture.parquet(files.resolve("all.parquet"), EVERY_TYPE, codec, version, 64L << 10, rows,
                ReadParquetTest::fill);
        final CdbResult result = cdb.run("SELECT * FROM read_parquet('all.parquet')");
        assertThat(result.rowCount()).isEqualTo(rows);
        assertThat(Stream.iterate(0, c -> c + 1).limit(result.columnCount()).map(result::type)).containsExactly(
                CdbType.BOOLEAN, CdbType.LONG, CdbType.LONG, CdbType.DOUBLE, CdbType.DOUBLE, CdbType.VARCHAR,
                CdbType.BINARY, CdbType.JSON, CdbType.TIMESTAMP, CdbType.TIMESTAMP, CdbType.TIMESTAMP_NS,
                CdbType.TIMESTAMP, CdbType.DOUBLE, CdbType.DOUBLE, CdbType.DOUBLE, CdbType.DOUBLE, CdbType.LONG);
        final List<String> found = FileFixture.rows(result);
        for (int i = 0; i < rows; i++) {
            assertThat(found.get(i)).as("row %d", i).isEqualTo(expected(i));
            assertThat(result.getBinary(i, RAW)).as("row %d", i).isEqualTo(i % NULL_EVERY == 0 ? null : raw(i));
        }
    }
    /// A column of a shape cdb has no type for is left out of a statement that does not name it; naming it, or taking
    /// every column, is refused with its name.
    @ParameterizedTest
    @ValueSource(strings = {
            "optional group odd (LIST) { repeated group list { optional int32 element; } }",
            "optional group odd { optional int64 inner; }",
            "repeated int32 odd;",
            "optional int96 odd;",
            "optional int32 odd (TIME(MILLIS,true));",
            "optional int64 odd (INTEGER(64,false));",
            "optional fixed_len_byte_array(16) odd;",
    })
    void aColumnCdbCannotReadIsRefusedOnlyWhenNamed(final String column) throws IOException {
        FileFixture.parquet(files.resolve("odd.parquet"), "message t { required int64 n; " + column + " }", 3,
                (group, i) -> group.append("n", (long) i));
        assertThat(cdb.run("SELECT sum(n) FROM read_parquet('odd.parquet')").getLong(0, 0)).isEqualTo(3L);
        for (final String query : List.of("SELECT *", "SELECT odd", "SELECT n, f.odd", "SELECT f.*")) {
            assertThatThrownBy(() -> cdb.run(query + " FROM read_parquet('odd.parquet') f"))
                    .as(query).isInstanceOf(CdbException.class).hasMessageContaining("column=odd");
        }
        assertThatThrownBy(() -> cdb.run("SELECT n FROM read_parquet('odd.parquet') WHERE odd = 1"))
                .isInstanceOf(CdbException.class).hasMessageContaining("column=odd");
    }

    /// A date a dictionary holds and cdb cannot fails the row that has it, as one stored in the row does.
    @Test
    void aDictionarysDateOutOfRangeFailsItsRow() throws IOException {
        FileFixture.parquet(files.resolve("far.parquet"), "message t { required int32 day (DATE); }", 4_000,
                (group, i) -> group.append("day", i % 2 == 0 ? 20_000 : 200_000_000));
        assertThatThrownBy(() -> cdb.run("SELECT max(day), min(day) FROM read_parquet('far.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("column=day");
    }

    /// Row groups the WHERE range excludes are never read: with every row group but the last overwritten, a range on
    /// the last answers, and one that needs the others fails. EXPLAIN shows the file, the columns and the range.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "l >= 19990; 10", "l > 19989 AND l < 19995; 5", "l = 19999; 1", "d >= 9995.0; 10", "s >= 's019990'; 10",
            "ts >= '2026-06-01T05:33:10Z'; 10",
    })
    void rowGroupsOutsideTheRangeAreNotRead(final String where, final long count) throws IOException {
        final Path file = files.resolve("g.parquet");
        writeGroups(file, 20_000);
        final String sql = "SELECT count(), max(l) FROM read_parquet('g.parquet') WHERE " + where;
        assertThat(cdb.run(sql).getLong(0, 0)).isEqualTo(count);
        final String plan = cdb.explain(sql);
        assertThat(plan).contains("FileScan read_parquet[g.parquet] terms [").contains(" reads [")
                .contains("], row groups on the pool");
        spoilAllButTheLastRowGroup(file);
        assertThat(cdb.run(sql).getLong(0, 0)).isEqualTo(count);
        assertThatThrownBy(() -> cdb.run("SELECT max(l) FROM read_parquet('g.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("g.parquet");
    }
    private Cdb cdb;
    @TempDir
    private Path dir;
    private Path files;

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

    /// A partition cdb archived reads as the attached rows did: the same columns, types, values and order, and its
    /// designated timestamp, so the clauses that need one work on the file.
    @Test
    void anArchivedPartitionReadsAsItsAttachedRows() throws IOException {
        archive("trades", 1, 3_000);
        final CdbResult attached = cdb.run("SELECT * FROM trades");
        final String byHour = " SAMPLE BY 1h";
        final List<String> sampled = FileFixture.rows(cdb.run("SELECT ts, count(), sum(l) FROM trades" + byHour));
        final List<String> latest = FileFixture.rows(cdb.run("SELECT * FROM trades LATEST ON ts PARTITION BY sym"));
        final List<String> grouped = FileFixture.rows(cdb.run("SELECT sym, count() FROM trades ORDER BY sym"));
        copyArchive("trades", 1, "day.parquet");
        final CdbResult read = cdb.run("SELECT * FROM read_parquet('day.parquet')");
        assertThat(read.rowCount()).isEqualTo(3_000);
        for (int c = 0; c < attached.columnCount(); c++) {
            assertThat(read.columnName(c)).isEqualTo(attached.columnName(c));
            assertThat(read.type(c)).as(read.columnName(c)).isEqualTo(attached.type(c));
        }
        assertThat(read.timestampIndex()).isEqualTo(attached.timestampIndex());
        assertThat(FileFixture.rows(read)).isEqualTo(FileFixture.rows(attached));
        final String from = " FROM read_parquet('day.parquet')";
        assertThat(FileFixture.rows(cdb.run("SELECT ts, count(), sum(l)" + from + byHour))).isEqualTo(sampled);
        assertThat(FileFixture.rows(cdb.run("SELECT *" + from + " LATEST ON ts PARTITION BY sym"))).isEqualTo(latest);
        assertThat(FileFixture.rows(cdb.run("SELECT sym, count()" + from + " ORDER BY sym"))).isEqualTo(grouped);
    }

    /// An absent BOOLEAN is NULL to every condition on the file, in row groups that hold no value and in ones that hold
    /// all three.
    @ParameterizedTest
    @CsvSource({
            "b IS NULL,13333", "b IS NOT NULL,6667", "b,3334", "NOT b,3333", "b = true,3334", "b = false,3333",
            "b != true,3333", "b != false,3334", "b IS DISTINCT FROM true,16666", "b IS DISTINCT FROM false,16667",
    })
    void anAbsentBooleanIsNullToEveryCondition(final String condition, final long count) throws IOException {
        final Path file = files.resolve("b.parquet");
        final int rows = 20_000;
        FileFixture.parquet(file, "message t { required int64 n; optional boolean b; }",
                CompressionCodecName.UNCOMPRESSED, WriterVersion.PARQUET_1_0, 16L << 10, rows, (group, i) -> {
                    group.append("n", (long) i);
                    // no value in the first half; true, false and none in turn in the second
                    if (i >= rows / 2 && i % 3 != 0) {
                        group.append("b", i % 3 == 1);
                    }
                });
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file))) {
            assertThat(reader.getFooter().getBlocks()).hasSizeGreaterThan(2);
        }
        assertThat(cdb.run("SELECT count() FROM read_parquet('b.parquet') WHERE " + condition).getLong(0, 0))
                .isEqualTo(count);
    }

    /// Archived days joined by a pattern keep the designated timestamp when their names follow their times, and are one
    /// table without one when they do not.
    @Test
    void archivedDaysKeepTheirTimestampOnlyInOrder() throws IOException {
        archive("trades", 2, 2_000);
        final List<String> attached = FileFixture.rows(cdb.run("SELECT * FROM trades"));
        copyArchive("trades", 2, "day.parquet");
        final List<Path> days = parquetFiles(files);
        assertThat(days).hasSize(2);
        final CdbResult ordered = cdb.run("SELECT * FROM read_parquet('*day.parquet')");
        assertThat(FileFixture.rows(ordered)).isEqualTo(attached);
        assertThat(ordered.type(ordered.timestampIndex())).isEqualTo(CdbType.TIMESTAMP);
        final String sampled = "SELECT ts, count() FROM read_parquet('*.parquet') SAMPLE BY 1d";
        assertThat(cdb.run(sampled).rowCount()).isEqualTo(2);
        Files.move(days.getFirst(), files.resolve("z.parquet"));
        assertThat(cdb.run("SELECT * FROM read_parquet('*.parquet')").rowCount()).isEqualTo(attached.size());
        assertThatThrownBy(() -> cdb.run(sampled)).isInstanceOf(CdbException.class);
    }

    /// An archived file says which column orders its rows. One whose rows are in another order, or have no time, is
    /// refused while it is read, as the statement relies on the order.
    @Test
    void anArchiveWithRowsOutOfOrderIsRefused() throws IOException {
        archive("trades", 1, 10);
        copyArchive("trades", 1, "day.parquet");
        final List<KeyValue> archived = new ArrayList<>();
        FileFixture.changeFooter(files.resolve("day.parquet"), footer -> {
            archived.addAll(footer.getKey_value_metadata());
            archived.stream().filter(entry -> entry.getKey().equals("cdb.timestamp.index"))
                    .forEach(entry -> entry.setValue("0"));
        });
        final Long[][] orders = {{10L, 5L}, {null, 5L}, {5L, 10L}};
        for (int i = 0; i < orders.length; i++) {
            final Long[] times = orders[i];
            final Path file = files.resolve("times" + i + ".parquet");
            FileFixture.parquet(file, "message t { optional int64 ts (TIMESTAMP(MICROS,true)); }", times.length,
                    (group, row) -> {
                        if (times[row] != null) {
                            group.append("ts", times[row]);
                        }
                    });
            FileFixture.changeFooter(file, footer -> footer.setKey_value_metadata(archived));
        }

        for (int i = 0; i < 2; i++) {
            final String name = "times" + i + ".parquet";
            assertThatThrownBy(() -> cdb.run("SELECT ts FROM read_parquet('" + name + "')"))
                    .isInstanceOf(CdbException.class)
                    .hasMessage("cannot read file with rows out of timestamp order [file=" + name + ']');
        }
        final CdbResult ordered = cdb.run("SELECT ts FROM read_parquet('times2.parquet')");
        assertThat(ordered.timestampIndex()).isZero();
        assertThat(ordered.rowCount()).isEqualTo(2);
    }

    /// A file works wherever a table does: joined to live rows, in a sub-query, in WITH, and as the source of an
    /// INSERT.
    @Test
    void aFileReadsAsATableInEveryClause() throws IOException {
        FileFixture.parquet(files.resolve("p.parquet"), GROUPS, 100, ReadParquetTest::fillGroup);
        cdb.run("CREATE TABLE live (l LONG, name VARCHAR, ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO live VALUES (3, 'three', '2026-06-01T00:00:00Z'), (500, 'none', '2026-06-01T00:00:01Z')");
        assertThat(FileFixture.rows(cdb.run("SELECT live.name, p.s FROM live JOIN read_parquet('p.parquet') p"
                + " ON p.l = live.l"))).containsExactly("three|s000003");
        assertThat(FileFixture.rows(cdb.run("SELECT live.name, p.s FROM live LEFT JOIN read_parquet('p.parquet') p"
                + " ON p.l = live.l ORDER BY live.l"))).containsExactly("three|s000003", "none|null");
        assertThat(cdb.run("SELECT max(m) FROM (SELECT l AS m FROM read_parquet('p.parquet') WHERE l < 50)")
                .getLong(0, 0)).isEqualTo(49L);
        assertThat(cdb.run("WITH f AS (SELECT * FROM read_parquet('p.parquet')) SELECT count() FROM f WHERE l >= 90")
                .getLong(0, 0)).isEqualTo(10L);
        assertThat(cdb.run("SELECT count() FROM live WHERE l IN (SELECT l FROM read_parquet('p.parquet'))")
                .getLong(0, 0)).isEqualTo(1L);
        assertThat(cdb.run("INSERT INTO live SELECT l, s, ts FROM read_parquet('p.parquet')").updateCount())
                .isEqualTo(100L);
        assertThat(cdb.run("SELECT count() FROM live").getLong(0, 0)).isEqualTo(102L);
        assertThat(cdb.describe("SELECT s FROM read_parquet('p.parquet')").columnName(0)).isEqualTo("s");
    }

    /// Several files read in name order as one table; one with another type or another column is refused, naming the
    /// file and the column.
    @Test
    void severalFilesAreOneTableOfOneSetOfColumns() throws IOException {
        for (final String name : List.of("b1.parquet", "a2.parquet", "a1.parquet")) {
            FileFixture.parquet(files.resolve(name), "message t { required binary s (STRING); required int64 n; }", 2,
                    (group, i) -> group.append("s", name).append("n", (long) i));
        }
        FileFixture.parquet(files.resolve("a3.parquet"),
                "message t { required int64 n; required binary s (STRING); }", 1,
                (group, i) -> group.append("n", (long) i).append("s", "swapped"));
        assertThat(FileFixture.rows(cdb.run("SELECT * FROM read_parquet('a*.parquet')"))).containsExactly(
                "a1.parquet|0", "a1.parquet|1", "a2.parquet|0", "a2.parquet|1", "swapped|0");
        FileFixture.parquet(files.resolve("a4.parquet"),
                "message t { required double n; required binary s (STRING); }", 1,
                (group, _) -> group.append("n", 1.5).append("s", "x"));
        assertThatThrownBy(() -> cdb.run("SELECT * FROM read_parquet('a*.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("file=a4.parquet, column=n, type=DOUBLE");
        Files.delete(files.resolve("a4.parquet"));
        FileFixture.parquet(files.resolve("a4.parquet"), "message t { required int64 n; }", 1,
                (group, _) -> group.append("n", 1L));
        assertThatThrownBy(() -> cdb.run("SELECT n FROM read_parquet('a*.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("file=a4.parquet, column=s, type=none");
    }

    /// Whatever the comparison, a file answers what a table of the same rows answers.
    @Test
    void everyComparisonAnswersAsATableDoes() throws IOException {
        writeGroups(files.resolve("g.parquet"), 5_000);
        cdb.run("CREATE TABLE g (l LONG, d DOUBLE, s VARCHAR, ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO g SELECT * FROM read_parquet('g.parquet')");
        final String[][] values = {
                {"l", "-1", "0", "1", "2499", "4999", "5000"},
                {"d", "-0.5", "0", "0.5", "1249.5", "2499.5", "2500"},
                {"s", "''", "'s000000'", "'s002499'", "'s0025'", "'s004999'", "'t'"},
                {"ts", "'2026-06-01T00:00:00Z'", "'2026-06-01T00:41:39Z'", "'2026-06-01T01:23:19Z'", "'2027-01-01'"},
        };
        for (final String[] column : values) {
            for (int v = 1; v < column.length; v++) {
                for (final String op : List.of("=", "!=", "<", "<=", ">", ">=")) {
                    final String where = " WHERE " + column[0] + ' ' + op + ' ' + column[v];
                    assertThat(FileFixture.rows(cdb.run("SELECT * FROM read_parquet('g.parquet')" + where)))
                            .as(where).isEqualTo(FileFixture.rows(cdb.run("SELECT * FROM g" + where)));
                }
            }
        }
    }

    /// UUIDs another program wrote come back, an absent one and QuestDB's pattern for NULL as NULL; a lookup of one
    /// reads only the row groups whose smallest and largest value leave room for it, in the unsigned order files keep.
    @ParameterizedTest
    @ValueSource(strings = {"PARQUET_1_0", "PARQUET_2_0"})
    void uuidsOfAnotherProgramAreRead(final WriterVersion version) throws IOException {
        final Path file = files.resolve("ids.parquet");
        final int rows = 30_000;
        // from half of the unsigned range up, so a signed order would turn them round
        FileFixture.parquet(file, "message t { required int64 n; optional fixed_len_byte_array(16) id (UUID); }",
                CompressionCodecName.UNCOMPRESSED, version, 16L << 10, rows, (group, i) -> {
                    group.append("n", (long) i);
                    if (i != 1) {
                        final long half = i == 2 ? Long.MIN_VALUE : (i - rows / 2) * (1L << 40);
                        group.append("id", Binary.fromConstantByteArray(ByteBuffer.allocate(2 * Long.BYTES)
                                .putLong(i == 2 ? half : half ^ Long.MIN_VALUE).putLong(half).array()));
                    }
                });
        final CdbResult read = cdb.run("SELECT id FROM read_parquet('ids.parquet')");
        assertThat(read.type(0)).isEqualTo(CdbType.UUID);
        for (int i = 0; i < rows; i++) {
            final long half = (i - rows / 2) * (1L << 40);
            assertThat(read.isNull(i, 0)).as("row %d", i).isEqualTo(i == 1 || i == 2);
            if (i != 1 && i != 2) {
                assertThat(read.getUuid(i, 0)).as("row %d", i).isEqualTo(new UUID(half ^ Long.MIN_VALUE, half));
            }
        }
        final long last = (rows - 1 - rows / 2) * (1L << 40);
        final String lookup = "SELECT n FROM read_parquet('ids.parquet') WHERE id = '"
                + new UUID(last ^ Long.MIN_VALUE, last) + '\'';
        assertThat(cdb.run(lookup).getLong(0, 0)).isEqualTo(rows - 1L);
        spoilAllButTheLastRowGroup(file);
        assertThat(cdb.run(lookup).getLong(0, 0)).isEqualTo(rows - 1L);
    }

    /// The shapes other programs write a list of numbers in, its element in a group of its own or repeated itself,
    /// come back as arrays: an absent list NULL, an empty one empty, an absent element NULL, over several row groups.
    @ParameterizedTest
    @ValueSource(strings = {"PARQUET_1_0", "PARQUET_2_0"})
    void listsOfAnotherProgramAreRead(final WriterVersion version) throws IOException {
        final int rows = 20_000;
        FileFixture.parquet(files.resolve("lists.parquet"), """
                message t {
                  required int64 n;
                  optional group d (LIST) { repeated group list { optional double element; } }
                  required group l (LIST) { repeated group array { required int64 item; } }
                  optional group r (LIST) { repeated int64 element; }
                }
                """, CompressionCodecName.SNAPPY, version, 16L << 10, rows, (group, i) -> {
                    group.append("n", (long) i);
                    if (i % 5 != 0) {
                        final Group list = group.addGroup("d");
                        for (int k = 0; k < i % 4; k++) {
                            final Group entry = list.addGroup("list");
                            if (k != 1) {
                                entry.append("element", i + k / 2.0);
                            }
                        }
                    }
                    final Group longs = group.addGroup("l");
                    for (int k = 0; k < i % 3; k++) {
                        longs.addGroup("array").append("item", (long) i * k);
                    }
                    if (i % 7 != 0) {
                        group.addGroup("r").append("element", (long) i);
                    }
                });
        final CdbResult read = cdb.run("SELECT d, l, r FROM read_parquet('lists.parquet')");
        assertThat(read.rowCount()).isEqualTo(rows);
        assertThat(List.of(read.type(0), read.type(1), read.type(2)))
                .containsExactly(CdbType.DOUBLE_ARRAY, CdbType.LONG_ARRAY, CdbType.LONG_ARRAY);
        for (int i = 0; i < rows; i++) {
            final double[] d = new double[i % 4];
            for (int k = 0; k < d.length; k++) {
                d[k] = k == 1 ? Double.NaN : i + k / 2.0;
            }
            final long[] l = new long[i % 3];
            for (int k = 0; k < l.length; k++) {
                l[k] = (long) i * k;
            }
            assertThat(read.getDoubleArray(i, 0)).as("row %d", i).isEqualTo(i % 5 == 0 ? null : d);
            assertThat(read.getLongArray(i, 1)).as("row %d", i).isEqualTo(l);
            assertThat(read.getLongArray(i, 2)).as("row %d", i).isEqualTo(i % 7 == 0 ? null : new long[]{i});
        }
        // the lists of rows a filter passes over are passed whole
        final CdbResult one = cdb.run("SELECT d FROM read_parquet('lists.parquet') WHERE n = 19999");
        assertThat(one.rowCount()).isEqualTo(1);
        assertThat(one.getDoubleArray(0, 0)).containsExactly(19_999.0, Double.NaN, 20_000.0);
    }

    /// An entry count that a list column's footer states wrong is refused: too few for the rows of its row group, or
    /// fewer than its pages hold.
    @ParameterizedTest
    @ValueSource(longs = {2L, 5L})
    void aFalseCountOfListEntriesIsRefused(final long claimed) throws IOException {
        final Path file = files.resolve("short.parquet");
        FileFixture.parquet(file, "message t { required group l (LIST) { repeated int64 element; } }", 3,
                (group, i) -> group.addGroup("l").append("element", (long) i).append("element", (long) i));
        assertThat(cdb.run("SELECT l FROM read_parquet('short.parquet')").rowCount()).isEqualTo(3);
        FileFixture.changeFooter(file, footer -> footer.getRow_groups().getFirst().getColumns().getFirst()
                .getMeta_data().setNum_values(claimed));
        assertThatThrownBy(() -> cdb.run("SELECT l FROM read_parquet('short.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("file=short.parquet");
    }

    /// A list whose elements outgrow what a page may hold is refused as a text is, before the heap is.
    @Test
    void aListOverTheLimitIsRefused() throws IOException {
        final int elements = Math.toIntExact(Runtime.getRuntime().maxMemory() / 64 + 1);
        FileFixture.parquet(files.resolve("long.parquet"), "message t { required group l (LIST) {"
                + " repeated int64 element; } }", CompressionCodecName.SNAPPY, WriterVersion.PARQUET_2_0, 1L << 20, 1,
                (group, _) -> {
                    final Group list = group.addGroup("l");
                    for (int k = 0; k < elements; k++) {
                        list.append("element", 1L);
                    }
                });
        assertThatThrownBy(() -> cdb.run("SELECT l FROM read_parquet('long.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("over the limit")
                .hasMessageContaining("file=long.parquet");
    }

    /// A bound a file stores cut short is no UUID: its row group is read, not refused or left out.
    @Test
    void aUuidBoundCutShortKeepsItsRowGroup() throws IOException {
        final Path file = files.resolve("cut.parquet");
        FileFixture.parquet(file, "message t { required fixed_len_byte_array(16) id (UUID); }", 3,
                (group, i) -> group.append("id", Binary.fromConstantByteArray(
                        ByteBuffer.allocate(2 * Long.BYTES).putLong(i).putLong(i).array())));
        FileFixture.changeFooter(file, footer -> {
            final Statistics bounds = footer.getRow_groups().getFirst().getColumns().getFirst().getMeta_data()
                    .getStatistics();
            bounds.setMin_value(Arrays.copyOf(bounds.getMin_value(), Long.BYTES));
            bounds.setMax_value(Arrays.copyOf(bounds.getMax_value(), Long.BYTES));
        });
        assertThat(cdb.run("SELECT id FROM read_parquet('cut.parquet') WHERE id = '" + new UUID(2L, 2L) + '\'')
                .rowCount()).isEqualTo(1);
    }

    /// Zero has two spellings; a row group whose only value is one of them holds the other for a comparison.
    @Test
    void negativeZeroIsZeroForTheRowGroupFilter() throws IOException {
        FileFixture.parquet(files.resolve("z.parquet"), "message t { required double d; }", 4,
                (group, _) -> group.append("d", -0.0));
        assertThat(cdb.run("SELECT count() FROM read_parquet('z.parquet') WHERE d = 0").getLong(0, 0)).isEqualTo(4L);
        assertThat(cdb.run("SELECT count() FROM read_parquet('z.parquet') WHERE d >= 0").getLong(0, 0)).isEqualTo(4L);
        assertThat(cdb.run("SELECT count() FROM read_parquet('z.parquet') WHERE d < 0").getLong(0, 0)).isZero();
    }

    /// A date past the last timestamp is refused when it is read, and never makes a filter skip its row group: the rows
    /// beside it would be missing from the answer.
    @Test
    void aDateOutOfRangeDoesNotHideItsRowGroup() throws IOException {
        FileFixture.parquet(files.resolve("far.parquet"), "message t { required int64 n; required int32 day (DATE); }",
                2, (group, i) -> group.append("n", (long) i).append("day", i == 0 ? 20_000 : 200_000_000));
        for (final String where : List.of("day > '2021-01-01'", "day < '2021-01-01'", "day = '2024-10-04'")) {
            assertThatThrownBy(() -> cdb.run("SELECT n FROM read_parquet('far.parquet') WHERE " + where)).as(where)
                    .isInstanceOf(CdbException.class).hasMessageContaining("file=far.parquet, column=day");
        }
    }

    /// 1,024 rows that share one text of 900,000 characters: a small file, whose texts are larger than this JVM's heap.
    @Test
    void aTextRepeatedByADictionaryIsReadInParts() throws IOException {
        assertThat(Runtime.getRuntime().maxMemory()).isLessThan(1_024L * 900_000);
        final String text = "a".repeat(900_000);
        final Path file = files.resolve("same.parquet");
        FileFixture.parquet(file, "message t { required int64 n; required binary s (STRING); }", 1_024,
                (group, i) -> group.append("n", (long) i).append("s", text));
        assertThat(Files.size(file)).isLessThan(2L << 20);
        final CdbResult result = cdb.run("SELECT count(), sum(n), sum(length(s)) FROM read_parquet('same.parquet')");
        assertThat(result.getLong(0, 0)).isEqualTo(1_024L);
        assertThat(result.getLong(0, 1)).isEqualTo(1_023L * 512);
        assertThat(result.getLong(0, 2)).isEqualTo(1_024L * 900_000);
    }

    /// A footer that gives a row group fewer than no rows is damage, not a number to add up.
    @Test
    void aNegativeRowCountIsRefused() throws IOException {
        final Path file = files.resolve("g.parquet");
        writeGroups(file, 5_000);
        FileFixture.changeFooter(file, footer -> footer.getRow_groups().getFirst().setNum_rows(-1L));
        for (final String columns : List.of("count()", "sum(l)")) {
            assertThatThrownBy(() -> cdb.run("SELECT " + columns + " FROM read_parquet('g.parquet')")).as(columns)
                    .isInstanceOf(CdbException.class).hasMessageContaining("file=g.parquet");
        }
    }

    /// A codec cdb has no decoder for, a row group whose chunks take more than half the heap, and one row whose text
    /// takes more than an eighth of it are refused with the file's name and what to do about it.
    @Test
    void whatDoesNotFitIsRefusedByName() throws IOException {
        final Path codec = files.resolve("codec.parquet");
        writeGroups(codec, 100);
        FileFixture.changeFooter(codec, footer -> footer.getRow_groups().getFirst().getColumns().getFirst()
                .getMeta_data().setCodec(CompressionCodec.BROTLI));
        assertThatThrownBy(() -> cdb.run("SELECT sum(l) FROM read_parquet('codec.parquet')"))
                .isInstanceOf(CdbException.class)
                .hasMessageContaining("unsupported codec [file=codec.parquet, column=l, codec=BROTLI]");
        final Path group = files.resolve("group.parquet");
        writeGroups(group, 100);
        FileFixture.changeFooter(group, footer -> footer.getRow_groups().getFirst().getColumns().getFirst()
                .getMeta_data().setTotal_compressed_size(Runtime.getRuntime().maxMemory()));
        assertThatThrownBy(() -> cdb.run("SELECT sum(l) FROM read_parquet('group.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("row group over the limit")
                .hasMessageContaining("file=group.parquet");
        final String text = "a".repeat(Math.toIntExact(Runtime.getRuntime().maxMemory() / 8 + 1));
        FileFixture.parquet(files.resolve("row.parquet"), "message t { required binary s (STRING); }", 1,
                (row, _) -> row.append("s", text));
        assertThatThrownBy(() -> cdb.run("SELECT length(s) FROM read_parquet('row.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("texts over the limit")
                .hasMessageContaining("file=row.parquet");
    }

    /// A text that is not UTF-8 is what the statement reports, though a code in a later row is past its dictionary,
    /// also where the codes go to the table as keys.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT max(a), max(b) FROM read_parquet('d.parquet')",
            "INSERT INTO m SELECT a, b FROM read_parquet('d.parquet')",
    })
    void aRefusedTextIsReportedBeforeADamagedCodeAfterIt(final String sql) throws IOException {
        final Path file = files.resolve("d.parquet");
        FileFixture.parquetWithoutChecksums(file, TEXTS, 240, (group, i) -> group.append("a", "name-of-" + i % 3)
                .append("b", i == 0 ? NOT_UTF8 : Binary.fromString("fine")));
        // codes of two bits in 30 groups of eight, 0, 1 and 2 in turn: the second becomes 3
        damage(file, new byte[] {2, 0x3D, 0x24, 0x49, (byte) 0x92, 0x24}, 2, 0x2C);
        cdb.run("CREATE TABLE m (a VARCHAR, b VARCHAR)");
        assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class)
                .hasMessageContaining("cannot read value of Parquet column").hasMessageContaining("column=b");
    }

    /// A text that is not UTF-8 is what the statement reports, though the length of a text in a later row, of its
    /// column or another, is damaged: texts are read ahead, and the first row that fails counts.
    @ParameterizedTest
    @ValueSource(strings = {"a", "b"})
    void aRefusedTextIsReportedBeforeADamagedLengthAfterIt(final String refused) throws IOException {
        final Path file = files.resolve("d.parquet");
        FileFixture.parquetWithoutChecksums(file, TEXTS, 2, (group, i) -> {
            for (final String column : List.of("a", "b")) {
                final Binary text = Binary.fromString(i == 1 && column.equals("a") ? "ZZZZZZZZ" : "fine");
                group.append(column, i == 0 && column.equals(refused) ? NOT_UTF8 : text);
            }
        });
        damage(file, new byte[] {8, 0, 0, 0, 'Z', 'Z', 'Z', 'Z', 'Z', 'Z', 'Z', 'Z'}, 2, 0x7F);
        assertThatThrownBy(() -> cdb.run("SELECT max(a), max(b) FROM read_parquet('d.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("cannot read value of Parquet column")
                .hasMessageContaining("column=" + refused);
    }

    /// The pages of the row group being read are in the budget all queries share: over it the statement is refused, and
    /// within it nothing stays counted at the end.
    @Test
    void aRowGroupIsInTheQueryMemory() throws IOException {
        FileFixture.parquet(files.resolve("big.parquet"), "message t { required binary s (STRING); }", 100,
                (group, i) -> group.append("s", i + "a".repeat(40_000)));
        final String sql = "SELECT count(s) FROM read_parquet('big.parquet')";
        final QueryMemory.Budget small = new QueryMemory.Budget(2L << 20);
        assertThatThrownBy(() -> QueryMemory.scoped(small, () -> cdb.run(sql)))
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOverMemory()).isTrue());
        assertThat(small.usedBytes()).isZero();
        final QueryMemory.Budget enough = new QueryMemory.Budget(8L << 20);
        assertThat(QueryMemory.scoped(enough, () -> cdb.run(sql)).getLong(0, 0)).isEqualTo(100L);
        assertThat(enough.usedBytes()).isZero();
    }

    /// A dictionary that claims more values than the heap has room for is refused before an array is made for them.
    @ParameterizedTest
    @ValueSource(ints = {500_000_000, Integer.MAX_VALUE, -1})
    void aFalseDictionarySizeIsRefused(final int claimed) throws IOException {
        final Path file = files.resolve("d.parquet");
        FileFixture.parquet(file, "message t { required binary s (STRING); }", 1_000,
                (group, i) -> group.append("s", "v" + i % 3));
        final String sql = "SELECT max(s) FROM read_parquet('d.parquet')";
        assertThat(cdb.run(sql).getText(0, 0)).isEqualTo("v2");
        final byte[] whole = Files.readAllBytes(file);
        final int end = FileFixture.footerStart(whole);
        final FileMetaData footer = Util.readFileMetaData(new ByteArrayInputStream(whole, end, whole.length - end));
        final ColumnMetaData column = footer.getRow_groups().getFirst().getColumns().getFirst().getMeta_data();
        final int at = Math.toIntExact(column.getDictionary_page_offset());
        final ByteArrayInputStream in = new ByteArrayInputStream(whole, at, end - at);
        final PageHeader header = Util.readPageHeader(in);
        header.getDictionary_page_header().setNum_values(claimed);
        final int body = end - in.available();
        final ByteArrayOutputStream pages = new ByteArrayOutputStream();
        pages.write(whole, 0, at);
        Util.writePageHeader(header, pages);
        final int moved = pages.size() - body;
        pages.write(whole, body, end - body);
        column.setData_page_offset(column.getData_page_offset() + moved);
        column.setTotal_compressed_size(column.getTotal_compressed_size() + moved);
        FileFixture.writeWithFooter(file, pages.toByteArray(), footer);
        assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class)
                .hasMessageContaining("file=d.parquet");
    }

    /// A page that claims far more values than it holds makes Parquet's reader ask for an array larger than this JVM's
    /// heap: in a run of dictionary indexes and in a DELTA page the statement ends naming the file, and the next one
    /// runs.
    @Test
    void aFalseValueCountInAPageIsRefused() throws IOException {
        assertThat(Runtime.getRuntime().maxMemory()).isLessThan(4L << 28);
        FileFixture.parquet(files.resolve("run.parquet"), "message t { required binary v (STRING); }", 100,
                (group, i) -> group.append("v", "v" + i % 3));
        // indexes of 2 bits, in 2^25 groups of 8
        changeFirstPage(files.resolve("run.parquet"), Encoding.PLAIN_DICTIONARY, 2, 1 << 26 | 1);
        FileFixture.parquet(files.resolve("delta.parquet"), "message t { required int64 v; }", 100,
                (group, i) -> group.append("v", (long) i));
        // blocks of 128 values in 4 parts, 500,000,000 values, the first 0
        changeFirstPage(files.resolve("delta.parquet"), Encoding.DELTA_BINARY_PACKED, 128, 4, 500_000_000, 0);
        for (final String name : List.of("run.parquet", "delta.parquet")) {
            assertThatThrownBy(() -> cdb.run("SELECT max(v) FROM read_parquet('" + name + "')")).as(name)
                    .isInstanceOf(CdbException.class).hasMessageContaining("file=" + name)
                    .hasCauseInstanceOf(OutOfMemoryError.class);
        }
        writeGroups(files.resolve("whole.parquet"), 100);
        assertThat(cdb.run("SELECT sum(l) FROM read_parquet('whole.parquet')").getLong(0, 0)).isEqualTo(4_950L);
    }

    /// Chunk sizes that are negative, or add up past the largest long, are refused rather than summed under the limit,
    /// and leave nothing counted in the query memory.
    @ParameterizedTest
    @CsvSource({
            "4611686018427387904,-4611686018427387904,negative size", "-1,1,negative size",
            "9223372036854775807,9223372036854775807,row group over the limit",
    })
    void falseChunkSizesAreRefused(final long first, final long second, final String reason) throws IOException {
        final Path file = files.resolve("sizes.parquet");
        writeGroups(file, 100);
        FileFixture.changeFooter(file, footer -> {
            final List<ColumnChunk> chunks = footer.getRow_groups().getFirst().getColumns();
            chunks.get(0).getMeta_data().setTotal_compressed_size(first);
            chunks.get(1).getMeta_data().setTotal_compressed_size(second);
        });
        final QueryMemory.Budget budget = new QueryMemory.Budget(8L << 20);
        assertThatThrownBy(() -> QueryMemory.scoped(budget,
                () -> cdb.run("SELECT sum(l), sum(d) FROM read_parquet('sizes.parquet')")))
                .isInstanceOf(CdbException.class).hasMessageContaining("file=sizes.parquet")
                .hasStackTraceContaining(reason);
        assertThat(budget.usedBytes()).isZero();
    }

    /// Only the columns a statement uses are decoded: with the text column's pages overwritten, the others still read.
    @Test
    void onlyTheColumnsUsedAreDecoded() throws IOException {
        final Path file = files.resolve("c.parquet");
        FileFixture.parquet(file, GROUPS, 1_000, ReadParquetTest::fillGroup);
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file))) {
            final BlockMetaData block = reader.getFooter().getBlocks().getFirst();
            FileFixture.overwrite(file, block.getColumns().get(2).getStartingPos(),
                    block.getColumns().get(2).getTotalSize());
        }
        assertThat(cdb.run("SELECT sum(l) FROM read_parquet('c.parquet')").getLong(0, 0)).isEqualTo(499_500L);
        assertThatThrownBy(() -> cdb.run("SELECT max(s) FROM read_parquet('c.parquet')"))
                .isInstanceOf(CdbException.class).hasMessageContaining("c.parquet");
    }

    /// A file that is no Parquet, or is cut short, is refused by name.
    @Test
    void aFileThatIsNotReadableParquetIsRefusedByName() throws IOException {
        Files.writeString(files.resolve("text.parquet"), "not a parquet file at all, only text");
        Files.writeString(files.resolve("empty.parquet"), "");
        FileFixture.parquet(files.resolve("whole.parquet"), GROUPS, 100, ReadParquetTest::fillGroup);
        final byte[] whole = Files.readAllBytes(files.resolve("whole.parquet"));
        Files.write(files.resolve("cut.parquet"), Arrays.copyOf(whole, whole.length / 2));
        for (final String name : List.of("text.parquet", "empty.parquet", "cut.parquet")) {
            assertThatThrownBy(() -> cdb.run("SELECT * FROM read_parquet('" + name + "')"))
                    .isInstanceOf(CdbException.class).hasMessageContaining(name);
        }
    }

    // gives the file's one column a single data page: each number as a varint, then 64 zero bytes
    private static void changeFirstPage(final Path file, final Encoding encoding, final int... numbers)
            throws IOException {
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (final int number : numbers) {
            int left = number;
            while (left > 0x7F) {
                body.write(left & 0x7F | 0x80);
                left >>>= 7;
            }
            body.write(left);
        }
        body.write(new byte[64]);
        final byte[] whole = Files.readAllBytes(file);
        final int end = FileFixture.footerStart(whole);
        final FileMetaData footer = Util.readFileMetaData(new ByteArrayInputStream(whole, end, whole.length - end));
        final ColumnMetaData column = footer.getRow_groups().getFirst().getColumns().getFirst().getMeta_data();
        final int at = Math.toIntExact(column.getData_page_offset());
        final PageHeader header = Util.readPageHeader(new ByteArrayInputStream(whole, at, end - at));
        header.setCompressed_page_size(body.size());
        header.setUncompressed_page_size(body.size());
        header.unsetCrc();
        header.getData_page_header().setEncoding(encoding);
        final ByteArrayOutputStream pages = new ByteArrayOutputStream();
        pages.write(whole, 0, at);
        Util.writePageHeader(header, pages);
        body.writeTo(pages);
        final long from = column.isSetDictionary_page_offset() ? column.getDictionary_page_offset() : at;
        column.setTotal_compressed_size(pages.size() - from);
        FileFixture.writeWithFooter(file, pages.toByteArray(), footer);
    }

    // sets the byte `at` of the first place in the file that holds `stored`
    private static void damage(final Path file, final byte[] stored, final int at, final int value)
            throws IOException {
        final byte[] bytes = Files.readAllBytes(file);
        int from = 0;
        while (!Arrays.equals(bytes, from, from + stored.length, stored, 0, stored.length)) {
            from++;
        }
        bytes[from + at] = (byte) value;
        Files.write(file, bytes);
    }

    private static String expected(final int i) {
        if (i % NULL_EVERY == 0) {
            return "null|null|null|null|null|null|null|null|null|null|null|null|null|null|null|null|"
                    + Integer.toUnsignedLong(-i);
        }
        final long sign = i % 2 == 0 ? 1L : -1L;
        return (i % 3 == 0) + "|" + sign * i + '|' + sign * i * 10_000_000_000L + '|' + (double) (i * 0.1f) + '|'
                + i / 3.0 + "|text " + i + "|\\x" + HexFormat.of().formatHex(raw(i)) + "|{\"i\": " + i + "}|"
                + i * 1_000L + '|'
                + (START_MICROS + i) + '|' + (START_MICROS * 1_000L + i) + '|'
                + LocalDate.of(2026, 1, 1).plusDays(i).toEpochDay() * DAY_MICROS + '|'
                + new BigDecimal(BigInteger.valueOf(sign * i), 2).doubleValue() + '|'
                + new BigDecimal(BigInteger.valueOf(sign * i * 1_000_001L), 3).doubleValue() + '|'
                + new BigDecimal(BigInteger.valueOf(sign * i).multiply(BigInteger.TEN.pow(20)), 4).doubleValue() + '|'
                + new BigDecimal(BigInteger.valueOf(sign * i), 2).doubleValue() + '|' + Integer.toUnsignedLong(-i);
    }

    private static void fill(final Group group, final int i) {
        group.append("u", -i);
        if (i % NULL_EVERY == 0) {
            return;
        }
        final long sign = i % 2 == 0 ? 1L : -1L;
        final byte[] fixed = new byte[16];
        final byte[] number = BigInteger.valueOf(sign * i).toByteArray();
        Arrays.fill(fixed, (byte) (sign < 0 ? -1 : 0));
        System.arraycopy(number, 0, fixed, fixed.length - number.length, number.length);
        group.append("b", i % 3 == 0)
                .append("i", (int) sign * i)
                .append("l", sign * i * 10_000_000_000L)
                .append("f", i * 0.1f)
                .append("d", i / 3.0)
                .append("s", "text " + i)
                .append("raw", Binary.fromConstantByteArray(raw(i)))
                .append("j", "{\"i\": " + i + "}")
                .append("ms", (long) i)
                .append("us", START_MICROS + i)
                .append("ns", START_MICROS * 1_000L + i)
                .append("day", (int) LocalDate.of(2026, 1, 1).plusDays(i).toEpochDay())
                .append("d9", (int) sign * i)
                .append("d18", sign * i * 1_000_001L)
                .append("dbin", Binary.fromConstantByteArray(
                        BigInteger.valueOf(sign * i).multiply(BigInteger.TEN.pow(20)).toByteArray()))
                .append("dfix", Binary.fromConstantByteArray(fixed));
    }

    private static void fillGroup(final Group group, final int i) {
        group.append("l", (long) i).append("d", i / 2.0).append("s", "s%06d".formatted(i))
                .append("ts", START_MICROS + i * 1_000_000L);
    }

    private static List<Path> parquetFiles(final Path folder) throws IOException {
        try (final Stream<Path> found = Files.walk(folder)) {
            return found.filter(path -> path.toString().endsWith(".parquet")).sorted().toList();
        }
    }

    private static byte[] raw(final int i) {
        return ("raw\u00e9" + i).getBytes(StandardCharsets.UTF_8);
    }

    private static void spoilAllButTheLastRowGroup(final Path file) throws IOException {
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file))) {
            final List<BlockMetaData> blocks = reader.getFooter().getBlocks();
            assertThat(blocks).hasSizeGreaterThan(2);
            final long from = blocks.getFirst().getStartingPos();
            FileFixture.overwrite(file, from, blocks.getLast().getStartingPos() - from);
        }
    }

    private static void writeGroups(final Path file, final int rows) throws IOException {
        FileFixture.parquet(file, GROUPS, CompressionCodecName.UNCOMPRESSED, WriterVersion.PARQUET_1_0, 16L << 10, rows,
                ReadParquetTest::fillGroup);
    }

    private void archive(final String table, final int days, final int rowsPerDay) {
        cdb.run("CREATE TABLE " + table + " (sym SYMBOL, l LONG, d DOUBLE, v VARCHAR, ok BOOLEAN, doc JSON,"
                + " u UUID, ns TIMESTAMP_NS, ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY");
        for (int day = 0; day < days; day++) {
            final StringBuilder insert = new StringBuilder("INSERT INTO " + table + " VALUES ");
            for (int i = 0; i < rowsPerDay; i++) {
                final String at = Instant.EPOCH.plus(START_MICROS + day * DAY_MICROS + i * 20_000_000L,
                        ChronoUnit.MICROS).toString();
                insert.append(i == 0 ? "" : ", ").append(i % NULL_EVERY == 0
                        ? "(NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, '" + at + "')"
                        : "('S" + i % 5 + "', " + i + ", " + i / 8.0 + ", 'text " + i + "', " + (i % 2 == 0)
                                + ", '{\"i\": " + i + "}', '" + new UUID(-i, i) + "', '" + at + "', '" + at + "')");
            }
            cdb.run(insert.toString());
        }
    }

    // each archived partition's file, its day before the name
    private void copyArchive(final String table, final int days, final String name) throws IOException {
        cdb.run("ALTER TABLE " + table + " DETACH PARTITION LIST '2026-06-01'"
                + (days == 1 ? "" : ", '2026-06-02'") + " TO PARQUET");
        final List<Path> found = parquetFiles(dir.resolve("root"));
        assertThat(found).isNotEmpty();
        for (int i = 0; i < found.size(); i++) {
            Files.copy(found.get(i), files.resolve((found.size() == 1 ? "" : i + "-") + name));
        }
    }
}
