package dev.marregui.cdb.internal.server.wire;

import com.sun.management.ThreadMXBean;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.Random;
import java.util.SplittableRandom;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A DataRow's values written in place into the output buffer are the bytes `PgTypes.text` and `PgTypes.binary`
/// make, for every cdb type in both formats, NULLs and the extremes included; the numbers and timestamps among them
/// are written without allocating. Random values come from a seed printed and replayed through `cdb.pg.seed`.
class PgValueTest {

    private static final String CREATE = "CREATE TABLE probe (ts TIMESTAMP, host SYMBOL, n LONG, x DOUBLE,"
            + " ok BOOLEAN, note VARCHAR, at TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY";
    private static final String SELECT = "select ts, host, n, x, ok, note, at from probe";
    private static final long T0 = Instant.parse("2026-11-14T10:00:00Z").toEpochMilli() * 1_000L;
    /// Enough random rows to meet each branch of each encoding many times; a second or two of appends.
    private static final int RANDOM_ROWS = 5_000;
    private static final int RANDOM_ARRAYS = 40;
    /// Rows of every type: more than two pages of at most 1,024.
    private static final int PAGED_ROWS = 2_500;
    private static final int FLOAT8_ARRAY_OID = 1022;
    /// Enough random timestamps to cross every month, leap day and era boundary of the hand-written calendar.
    private static final int TIMESTAMPS = 200_000;
    private static final long MICROS_YEAR_0 = Instant.parse("0000-01-01T00:00:00Z").getEpochSecond() * 1_000_000L;
    private static final long MICROS_YEAR_10000 = Instant.parse("+10000-01-01T00:00:00Z").getEpochSecond() * 1_000_000L;
    /// Passes over the rows measured; one pass before them grows the buffer and the scratch builder to their size.
    private static final int MEASURED_PASSES = 20;
    /// Measured on an M2 Max at load 6 to 10 (2026-11-19), over the 20 passes: 16.2 MB through an array per value
    /// (`PgTypes.text`, `PgTypes.binary`), 5.6 kB writing in place; the bound sits between, far from both.
    private static final long MAX_ALLOCATED_BYTES = 64 << 10;

    @TempDir
    private Path root;

    private Cdb cdb;

    /// A fresh cdb with the probe table.
    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
        cdb.run(CREATE);
    }

    /// Closes the cdb.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// Every type, NULLs, non-ASCII and four-byte text, `Long.MIN_VALUE + 1` and `Long.MAX_VALUE`, NaN, both
    /// infinities, -0.0, the smallest and largest doubles, timestamps before the epoch and beyond year 9999, then
    /// random rows: each DataRow is byte for byte the one built from `PgTypes.text` and `PgTypes.binary`.
    @Test
    void writesEveryValueAsTheArrayEncodingWrites() throws IOException {
        final long seed = Long.getLong("cdb.pg.seed", System.nanoTime());
        System.out.println("PgValueTest.writesEveryValueAsTheArrayEncodingWrites seed=" + seed);
        final SplittableRandom random = new SplittableRandom(seed);
        final long[] longs = {Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE, 0L, -1L, 1L, 1_000_000_007L};
        final double[] doubles = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.0, 0.0,
                Double.MIN_VALUE, Double.MAX_VALUE, -Double.MIN_NORMAL, 1e-3, 1e-4, 1e7, 9_999_999.0, 0.1 + 0.2};
        final long[] timestamps = {Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE, 0L, -1L, 1L,
                MICROS_YEAR_0, MICROS_YEAR_0 - 1, MICROS_YEAR_10000, MICROS_YEAR_10000 - 1, T0 + 123_456};
        final String[] texts = {null, "", "plain", "héllo 'quoted'", "日本語", "😀 emoji", "a" + (char) 0 + "b"};
        try (final CdbAppender appender = cdb.appender()) {
            for (int i = 0; i < longs.length * doubles.length; i++) {
                append(appender, i, texts[i % texts.length], longs[i % longs.length], doubles[i % doubles.length],
                        i % 2 == 0, texts[(i + 3) % texts.length], timestamps[i % timestamps.length]);
            }
            for (int i = 0; i < RANDOM_ROWS; i++) {
                append(appender, longs.length * doubles.length + i, randomText(random), random.nextLong(),
                        Double.longBitsToDouble(random.nextLong()), random.nextBoolean(), randomText(random),
                        randomTimestamp(random));
            }
        }
        final CdbResult result = cdb.run(SELECT);
        assertThat(result.rowCount()).isEqualTo(longs.length * doubles.length + RANDOM_ROWS);
        for (int format = 0; format <= 1; format++) {
            for (int row = 0; row < result.rowCount(); row++) {
                assertThat(written(result, row, format)).as("seed=%d, row %d, format %d", seed, row, format)
                        .isEqualTo(expected(result, row, format));
            }
        }
    }

    /// Arrays of both types, NULL, empty, with NULL elements, the infinities and the edges of each type, then random
    /// ones up to a thousand elements: in place, the bytes a second encoding makes.
    @Test
    void writesArraysAsTheArrayEncodingWrites() throws IOException {
        final long seed = Long.getLong("cdb.pg.seed", System.nanoTime());
        System.out.println("PgValueTest.writesArraysAsTheArrayEncodingWrites seed=" + seed);
        final Random random = new Random(seed);
        cdb.run("CREATE TABLE arrays (ts TIMESTAMP, d DOUBLE[], l LONG[]) TIMESTAMP(ts) PARTITION BY DAY");
        try (final CdbAppender appender = cdb.appender()) {
            appender.table("arrays").doubleArrayColumn("d", new double[0]).at(T0);
            appender.table("arrays").longArrayColumn("l", new long[0]).at(T0 + 1);
            appender.table("arrays").doubleArrayColumn("d", new double[] {Double.NaN, Double.POSITIVE_INFINITY,
                    Double.NEGATIVE_INFINITY, -0.0, Double.MIN_VALUE, Double.MAX_VALUE})
                    .longArrayColumn("l", new long[] {Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE, 0L})
                    .at(T0 + 2);
            for (int i = 0; i < RANDOM_ARRAYS; i++) {
                appender.table("arrays")
                        .doubleArrayColumn("d", (double[]) ArraySamples.of(random, CdbType.DOUBLE_ARRAY,
                                random.nextInt(1_000)))
                        .longArrayColumn("l", (long[]) ArraySamples.of(random, CdbType.LONG_ARRAY,
                                random.nextInt(1_000)))
                        .at(T0 + 3 + i);
            }
        }
        final CdbResult result = cdb.run("SELECT d, l FROM arrays");
        assertThat(result.rowCount()).isEqualTo(3 + RANDOM_ARRAYS);
        for (int format = 0; format <= 1; format++) {
            for (int row = 0; row < result.rowCount(); row++) {
                assertThat(written(result, row, format)).as("seed=%d, row %d, format %d", seed, row, format)
                        .isEqualTo(expected(result, row, format));
            }
        }
        assertThat(new String(PgTypes.text(result, 2, 0), StandardCharsets.UTF_8))
                .isEqualTo("{NULL,Infinity,-Infinity,-0.0,4.9E-324,1.7976931348623157E308}");
    }

    /// Every type, NULL in every third row, over several pages: one reader moved from row to row writes in both formats
    /// the bytes of the array encoding, and the length -1 for the NULLs.
    @Test
    void writesNullsOfEveryTypeOverSeveralPages() throws IOException {
        final Map<CdbType, String> values = new EnumMap<>(CdbType.class);
        values.put(CdbType.BOOLEAN, "x % 2 = 0");
        values.put(CdbType.LONG, "x");
        values.put(CdbType.DOUBLE, "x / 8.0");
        values.put(CdbType.TIMESTAMP, "(x * 1000003)::TIMESTAMP");
        values.put(CdbType.TIMESTAMP_NS, "(x * 1000003)::TIMESTAMP_NS");
        values.put(CdbType.SYMBOL, "('host-' || (x % 7))::SYMBOL");
        values.put(CdbType.VARCHAR, "'é日😀' || x");
        values.put(CdbType.JSON, "'[1]'::JSON");
        values.put(CdbType.UUID, "rnd_uuid4()");
        values.put(CdbType.DOUBLE_ARRAY, "ARRAY[1.5, 2.5]");
        values.put(CdbType.LONG_ARRAY, "ARRAY[1, 2]");
        values.put(CdbType.BINARY, "'\\x01'::BINARY");
        assertThat(values).containsOnlyKeys(CdbType.values());
        for (final Map.Entry<CdbType, String> value : values.entrySet()) {
            final CdbResult result = cdb.run("SELECT CASE WHEN x % 3 = 0 THEN NULL ELSE " + value.getValue()
                    + " END AS v FROM long_sequence(" + PAGED_ROWS + ')');
            assertThat(result.type(0)).isEqualTo(value.getKey());
            assertThat(result.rowCount()).isEqualTo(PAGED_ROWS);
            for (int format = 0; format <= 1; format++) {
                final CdbResult.Reader reader = result.reader();
                for (int row = 0; row < PAGED_ROWS; row++) {
                    assertThat(result.isNull(row, 0)).isEqualTo((row + 1) % 3 == 0);
                    assertThat(written(result, reader, row, format)).as("%s, row %d, format %d", value.getKey(), row,
                            format).isEqualTo(expected(result, row, format));
                }
            }
        }
    }

    /// A binary array parameter is the text its cast reads; one of more dimensions, of another lower bound, of other
    /// elements than its type's, and one cut at any byte is refused by name.
    @Test
    void readsBinaryArrayParameters() {
        final byte[] array = binaryArray(1, PgTypes.FLOAT8, 1);
        assertThat(PgTypes.literal(FLOAT8_ARRAY_OID, 1, array)).isEqualTo("('[1.5,null]'::DOUBLE[])");
        assertThatThrownBy(() -> PgTypes.literal(FLOAT8_ARRAY_OID, 1, binaryArray(2, PgTypes.FLOAT8, 1)))
                .isInstanceOf(CdbException.class)
                .hasMessage("refuse array of more than one dimension [type=DOUBLE[]]");
        assertThatThrownBy(() -> PgTypes.literal(FLOAT8_ARRAY_OID, 1, binaryArray(1, PgTypes.FLOAT8, 0)))
                .isInstanceOf(CdbException.class)
                .hasMessage("refuse array whose lower bound is not 1 [type=DOUBLE[], lowerBound=0]");
        assertThatThrownBy(() -> PgTypes.literal(FLOAT8_ARRAY_OID, 1, binaryArray(1, PgTypes.FLOAT8, 2)))
                .isInstanceOf(CdbException.class)
                .hasMessage("refuse array whose lower bound is not 1 [type=DOUBLE[], lowerBound=2]");
        assertThatThrownBy(() -> PgTypes.literal(FLOAT8_ARRAY_OID, 1, binaryArray(1, PgTypes.INT8, 1)))
                .isInstanceOf(CdbException.class).hasMessage("refuse array of other elements than its type's "
                        + "[type=DOUBLE[], elementOid=20, expected=701]");
        for (int length = 0; length < array.length; length++) {
            final byte[] cut = Arrays.copyOf(array, length);
            assertThatThrownBy(() -> PgTypes.literal(FLOAT8_ARRAY_OID, 1, cut)).as("cut at %d", length)
                    .isInstanceOf(CdbException.class).hasMessageStartingWith("invalid array parameter [type=DOUBLE[]");
        }
        assertThatThrownBy(() -> PgTypes.literal(FLOAT8_ARRAY_OID, 1, Arrays.copyOf(array, array.length + 1)))
                .isInstanceOf(CdbException.class).hasMessageStartingWith("invalid array parameter [type=DOUBLE[]");
    }

    /// The text has nine fractional digits and the binary representation floors a negative value.
    @Test
    void writesNanosecondTimestampEncodings() throws IOException {
        final CdbResult result = cdb.run("SELECT (-1)::TIMESTAMP_NS, 999::TIMESTAMP_NS");
        assertThat(new String(PgTypes.text(result, 0, 0), StandardCharsets.UTF_8))
                .isEqualTo("1969-12-31 23:59:59.999999999");
        assertThat(new String(PgTypes.text(result, 0, 1), StandardCharsets.UTF_8))
                .isEqualTo("1970-01-01 00:00:00.000000999");
        assertThat(ByteBuffer.wrap(PgTypes.binary(result, 0, 0)).getLong()).isEqualTo(-PgTypes.PG_EPOCH_MICROS - 1);
        assertThat(ByteBuffer.wrap(PgTypes.binary(result, 0, 1)).getLong()).isEqualTo(-PgTypes.PG_EPOCH_MICROS);
        assertThat(written(result, 0, 0)).isEqualTo(expected(result, 0, 0));
        assertThat(written(result, 0, 1)).isEqualTo(expected(result, 0, 1));
    }

    /// Timestamps over the whole range of a long, and densely over the years 0 to 9999, are appended as
    /// `PgTypes.timestampText(long)` formats them.
    @Test
    void appendsTimestampsAsTheFormatterWrites() {
        final long seed = Long.getLong("cdb.pg.seed", System.nanoTime());
        System.out.println("PgValueTest.appendsTimestampsAsTheFormatterWrites seed=" + seed);
        final SplittableRandom random = new SplittableRandom(seed);
        final StringBuilder sink = new StringBuilder();
        for (int i = 0; i < TIMESTAMPS; i++) {
            final long micros = randomTimestamp(random);
            sink.setLength(0);
            assertThat(PgTypes.timestampText(sink, micros).toString()).as("seed=%d, micros=%d", seed, micros)
                    .isEqualTo(PgTypes.timestampText(micros));
        }
    }

    /// Numbers, booleans and timestamps written as DataRows in text and in binary allocate nothing once the buffer
    /// has grown to a send's size: no array per value, no String per number.
    @Test
    void writesNumbersAndTimestampsWithoutAllocating() throws IOException {
        try (final CdbAppender appender = cdb.appender()) {
            for (int i = 0; i < 1_000; i++) {
                append(appender, i, "h", i * 7_919L - 3_000_000L, i / 7.0, i % 3 == 0, null, T0 + i * 1_001_001L);
            }
        }
        final CdbResult result = cdb.run("select n, x, ok, at from probe");
        final PgOutput out = new PgOutput(OutputStream.nullOutputStream());
        final ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        encode(out, result);
        final long before = threads.getCurrentThreadAllocatedBytes();
        for (int pass = 0; pass < MEASURED_PASSES; pass++) {
            encode(out, result);
        }
        final long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertThat(allocated).as("bytes allocated over %d passes", MEASURED_PASSES)
                .isLessThan(MAX_ALLOCATED_BYTES);
    }

    private static void append(
            final CdbAppender appender,
            final int i,
            final String host,
            final long n,
            final double x,
            final boolean ok,
            final String note,
            final long at
    ) {
        appender.table("probe").symbol("host", host).longColumn("n", n).doubleColumn("x", x).booleanColumn("ok", ok)
                .stringColumn("note", note).timestampColumn("at", at).at(T0 + i * 1_000_000L);
    }

    // two elements, 1.5 and NULL, behind a header that says what it is told to
    private static byte[] binaryArray(final int dimensions, final int elementOid, final int lowerBound) {
        return ByteBuffer.allocate(7 * Integer.BYTES + Double.BYTES).putInt(dimensions).putInt(1).putInt(elementOid)
                .putInt(2).putInt(lowerBound).putInt(Long.BYTES).putDouble(1.5).putInt(-1).array();
    }

    private static void encode(final PgOutput out, final CdbResult result) throws IOException {
        for (int format = 0; format <= 1; format++) {
            final CdbResult.Reader reader = result.reader();
            for (int row = 0; row < result.rowCount(); row++) {
                reader.moveTo(row);
                out.begin('D').int16(result.columnCount());
                for (int column = 0; column < result.columnCount(); column++) {
                    PgTypes.value(out, reader, column, format);
                }
                out.end();
            }
        }
        out.flush();
    }

    private static byte[] written(final CdbResult result, final int row, final int format) throws IOException {
        return written(result, result.reader(), row, format);
    }

    private static byte[] written(final CdbResult result, final CdbResult.Reader reader, final int row,
            final int format) throws IOException {
        final ByteArrayOutputStream socket = new ByteArrayOutputStream();
        final PgOutput out = new PgOutput(socket);
        reader.moveTo(row);
        out.begin('D').int16(result.columnCount());
        for (int column = 0; column < result.columnCount(); column++) {
            PgTypes.value(out, reader, column, format);
        }
        out.end();
        out.flush();
        return socket.toByteArray();
    }

    // the DataRow as the row path built it before it wrote in place: an array per value, then its length and bytes
    private static byte[] expected(final CdbResult result, final int row, final int format) throws IOException {
        final ByteArrayOutputStream socket = new ByteArrayOutputStream();
        final PgOutput out = new PgOutput(socket);
        out.begin('D').int16(result.columnCount());
        for (int column = 0; column < result.columnCount(); column++) {
            final byte[] value = format == 0 ? PgTypes.text(result, row, column) : PgTypes.binary(result, row, column);
            if (value == null) {
                out.int32(-1);
            } else {
                out.int32(value.length).bytes(value);
            }
        }
        out.end();
        out.flush();
        return socket.toByteArray();
    }

    private static String randomText(final SplittableRandom random) {
        if (random.nextInt(8) == 0) {
            return null;
        }
        final StringBuilder text = new StringBuilder();
        final int length = random.nextInt(16);
        for (int i = 0; i < length; i++) {
            switch (random.nextInt(4)) {
                case 0 -> text.append((char) random.nextInt(0x20, 0x7F));
                case 1 -> text.append((char) random.nextInt(0xA0, 0x800));
                case 2 -> text.append((char) random.nextInt(0x800, 0xD800));
                default -> text.appendCodePoint(random.nextInt(0x10000, 0x110000));
            }
        }
        return text.toString();
    }

    // a third over a long's whole range, a third within the years 0 to 9999, a third a few days around a boundary
    private static long randomTimestamp(final SplittableRandom random) {
        return switch (random.nextInt(3)) {
            case 0 -> random.nextLong();
            case 1 -> random.nextLong(MICROS_YEAR_0, MICROS_YEAR_10000);
            default -> {
                final long[] edges = {MICROS_YEAR_0, MICROS_YEAR_10000, 0L, T0};
                yield edges[random.nextInt(edges.length)] + random.nextLong(-5 * 86_400_000_000L, 5 * 86_400_000_000L);
            }
        };
    }
}
