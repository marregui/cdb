package dev.marregui.cdb.internal.catalog;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.stream.LongStream;

import org.apache.parquet.column.ParquetProperties.WriterVersion;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.metadata.BlockMetaData;
import org.apache.parquet.hadoop.metadata.ColumnChunkMetaData;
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

import dev.marregui.cdb.CdbCancel;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Row groups read at once on the query's pool give the rows, the order and the failures one thread gives, and leave
/// no file open and no byte counted however the reading ends.
class ParquetFramesTest {

    private static final String ALL = "SELECT * FROM read_parquet('*.parquet')";
    private static final long DAY_MICROS = 86_400_000_000L;
    private static final String EVERY_FORM = """
            message t {
              optional boolean b;
              optional int32 i;
              optional int32 u (INTEGER(32,false));
              optional int32 day (DATE);
              optional int64 l;
              optional int64 ms (TIMESTAMP(MILLIS,true));
              optional float f;
              optional double d;
              optional int32 d9 (DECIMAL(9,2));
              optional int64 d18 (DECIMAL(18,3));
              optional binary dbin (DECIMAL(30,4));
              optional binary s (STRING);
              optional binary j (JSON);
              optional binary raw;
              optional fixed_len_byte_array(16) id (UUID);
            }
            """;
    // so few values that a writer keeps them in a dictionary
    private static final int NAMES = 40;
    private static final long NOW_MICROS = 1_780_272_000_000_000L;
    private static final String NUMBERS = "message t { required int64 n; }";
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(1L);
    // a row group of a few hundred rows
    private static final long SMALL_GROUP_BYTES = 16L << 10;
    private static final int THREADS = 4;
    // far more than a wait takes on a busy machine, and an end for one that would never
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(20L);

    @TempDir
    private Path dir;
    private Path files;
    private Store store;

    /// Opens a store with an empty files folder.
    @BeforeEach
    void open() throws IOException {
        files = Files.createDirectory(dir.resolve("files"));
        store = Store.open(dir.resolve("root"), new CdbOptions(0L, 0L, files));
    }

    /// Closes the store.
    @AfterEach
    void close() {
        store.close();
    }

    /// Files of many row groups, of one and of none come in the order of their names, each row once, whether one thread
    /// reads them or several, and whether the reader may stop early or not.
    @ParameterizedTest
    @CsvSource({"0, true", "1, true", "4, true", "0, false", "4, false"})
    void rowsComeInTheOrderOfTheFiles(final int threads, final boolean whole) throws IOException {
        final int[] sizes = {9_000, 10, 0, 700, 1, 20_000, 1_024, 3};
        int from = 0;
        for (int f = 0; f < 3 * sizes.length; f++) {
            from = numbers("f%02d.parquet".formatted(f), from, sizes[f % sizes.length]);
        }
        try (final QueryPool pool = QueryPool.of(threads)) {
            final List<Long> found = new ArrayList<>();
            try (final Cursor rows = cursor(whole, pool, null)) {
                drain(rows, found);
            }
            assertThat(found).isEqualTo(range(0, from));
        }
        assertThat(openFiles()).isZero();
    }

    /// Every type cdb reads comes back by value from pages of dictionary indexes and from pages of plain values, an
    /// absent value as NULL.
    @ParameterizedTest
    @CsvSource({"0, PARQUET_1_0", "4, PARQUET_1_0", "0, PARQUET_2_0", "4, PARQUET_2_0"})
    void everyTypeIsReadFromBothKindsOfPages(final int threads, final WriterVersion version) throws IOException {
        final int rows = 12_000;
        final Path file = files.resolve("all.parquet");
        FileFixture.parquet(file, EVERY_FORM, CompressionCodecName.UNCOMPRESSED, version, 64L << 10, rows,
                ParquetFramesTest::fill);
        try (final QueryPool pool = QueryPool.of(threads)) {
            final List<List<Object>> found = Rows.drain(cursor(true, pool, null));
            assertThat(found).hasSize(rows);
            for (int i = 0; i < rows; i++) {
                assertThat(found.get(i)).as("row %d", i).isEqualTo(expected(i));
            }
        }
    }

    /// Columns whose dictionary grows too large part way through a row group are plain from there on, and read on.
    @ParameterizedTest
    @ValueSource(ints = {0, THREADS})
    void aDictionaryGivenUpInsideARowGroupIsReadOn(final int threads) throws IOException {
        final int rows = 200_000;
        final Path file = files.resolve("mixed.parquet");
        FileFixture.parquet(file, "message t { required int64 n; optional binary s (STRING); }", rows, (group, i) -> {
            group.append("n", 3L * value(i, rows));
            if (i % 7 != 0) {
                group.append("s", "name " + value(i, rows));
            }
        });
        for (final ColumnChunkMetaData column : blocks(file).getFirst().getColumns()) {
            assertThat(column.getEncodingStats().hasDictionaryEncodedPages()).isTrue();
            assertThat(column.getEncodingStats().hasNonDictionaryEncodedPages()).isTrue();
        }
        try (final QueryPool pool = QueryPool.of(threads)) {
            final List<List<Object>> found = Rows.drain(cursor(true, pool, null));
            assertThat(found).hasSize(rows);
            for (int i = 0; i < rows; i++) {
                assertThat(found.get(i)).as("row %d", i).isEqualTo(
                        Arrays.asList(3L * value(i, rows), i % 7 == 0 ? null : "name " + value(i, rows)));
            }
        }
    }

    /// Row groups a range excludes are not read when several are read at once: all of them are overwritten here.
    @Test
    void excludedRowGroupsAreNotRead() throws IOException {
        numbers("n.parquet", 0, 60_000);
        final Path file = files.resolve("n.parquet");
        final List<BlockMetaData> blocks = blocks(file);
        final int first = blocks.size() / 4;
        final int end = blocks.size() / 4 * 3;
        long from = 0;
        for (int b = 0; b < first; b++) {
            from += blocks.get(b).getRowCount();
        }
        long to = from;
        for (int b = first; b < end; b++) {
            to += blocks.get(b).getRowCount();
        }
        spoil(file, 0, first);
        spoil(file, end, blocks.size());
        try (final QueryPool pool = QueryPool.of(THREADS)) {
            final List<Long> found = new ArrayList<>();
            try (final Cursor rows =
                    Executor.open(plan(ALL + " WHERE n >= " + from + " AND n < " + to), store, NOW_MICROS,
                    new QueryContext(null, pool))) {
                drain(rows, found);
            }
            assertThat(found).isEqualTo(range(from, to));
        }
    }

    /// Damaged row groups end the statement at the first of them in the order of the rows, with the rows before it and
    /// the message one thread gives.
    @Test
    void theFirstDamagedRowGroupEndsTheReading() throws IOException {
        numbers("a.parquet", 0, 20_000);
        numbers("b.parquet", 20_000, 20_000);
        final Path file = files.resolve("a.parquet");
        final List<BlockMetaData> blocks = blocks(file);
        assertThat(blocks).hasSizeGreaterThan(5);
        spoil(file, 2, 3);
        spoil(file, 4, 5);
        final String serial = failure(0, blocks.get(0).getRowCount() + blocks.get(1).getRowCount());
        assertThat(serial).contains("a.parquet");
        assertThat(failure(THREADS, blocks.get(0).getRowCount() + blocks.get(1).getRowCount())).isEqualTo(serial);
    }

    /// A file replaced while its row groups are read ahead ends the statement with its name.
    @Test
    void aFileReplacedDuringTheReadingEndsIt() throws IOException {
        numbers("n.parquet", 0, 100_000);
        final Path file = files.resolve("n.parquet");
        try (final QueryPool pool = QueryPool.of(THREADS); final Cursor rows = cursor(true, pool, null)) {
            assertThat(rows.next()).isNotNull();
            final byte[] same = Files.readAllBytes(file);
            final FileTime modified = Files.getLastModifiedTime(file);
            Files.delete(file);
            Files.write(file, same);
            Files.setLastModifiedTime(file, modified);
            assertThatThrownBy(() -> drain(rows, new ArrayList<>())).isInstanceOf(CdbException.class)
                    .hasMessageContaining("changed during the statement [file=n.parquet]");
            assertThat(openFiles()).isZero();
        }
    }

    /// A file replaced before the reading comes to it ends the statement with its name, after every row of the file
    /// before it, also when its row groups are planned ahead.
    @ParameterizedTest
    @ValueSource(ints = {0, THREADS})
    void aFileReplacedBeforeItsTurnEndsTheReadingThere(final int threads) throws IOException {
        numbers("a.parquet", 0, 100_000);
        numbers("b.parquet", 100_000, 2_000);
        final List<Long> found = new ArrayList<>();
        try (final QueryPool pool = QueryPool.of(threads); final Cursor rows = cursor(true, pool, null)) {
            final Page first = rows.next();
            for (int r = 0; r < first.size; r++) {
                found.add(first.columns[0].getLong(r));
            }
            Files.delete(files.resolve("b.parquet"));
            numbers("b.parquet", 0, 1_000);

            assertThatThrownBy(() -> drain(rows, found)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("changed during the statement [file=b.parquet]");
            assertThat(openFiles()).isZero();
        }
        assertThat(found).isEqualTo(range(0, 100_000));
    }

    /// A cancel while files are read ahead ends the reading and closes every file.
    @Test
    void aCancelClosesTheFilesReadAhead() throws IOException {
        manyFiles();
        final CdbCancel cancel = new CdbCancel();
        try (final QueryPool pool = QueryPool.of(THREADS); final Cursor rows = cursor(true, pool, cancel)) {
            assertThat(rows.next()).isNotNull();
            assertThat(openFiles()).isGreaterThan(1);
            cancel.cancel();
            assertThatThrownBy(rows::next)
                    .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isCancellation()).isTrue());
            assertThat(openFiles()).isZero();
        }
    }

    /// A reader that stops early closes every file read ahead of it, gives their memory back, and may close twice.
    @Test
    void anEarlyCloseClosesTheFilesReadAhead() throws IOException {
        manyFiles();
        final QueryMemory.Budget budget = new QueryMemory.Budget(64L << 20);
        try (final QueryPool pool = QueryPool.of(THREADS)) {
            QueryMemory.scoped(budget, () -> {
                final Cursor rows = cursor(true, pool, null);
                assertThat(rows.next()).isNotNull();
                assertThat(openFiles()).isGreaterThan(1);
                rows.close();
                assertThat(openFiles()).isZero();
                // before the statement ends, which gives back whatever it still counts
                assertThat(budget.usedBytes()).isZero();
                rows.close();
                assertThat(rows.next()).isNull();
                return null;
            });
        }
    }

    /// A reader that may stop early opens one file for its first pages, so a small LIMIT reads nothing it does not
    /// need; one that reads on has the next files read ahead.
    @Test
    void aSmallLimitReadsNothingAhead() throws IOException {
        manyFiles();
        try (final QueryPool pool = QueryPool.of(THREADS)) {
            final QueryContext ctx = new QueryContext(null, pool);
            try (final Cursor rows = Executor.open(plan(ALL + " LIMIT 10"), store, NOW_MICROS, ctx)) {
                assertThat(rows.next().size).isEqualTo(10);
                assertThat(openFiles()).isLessThanOrEqualTo(1);
            }
            try (final Cursor rows = cursor(false, pool, null)) {
                rows.next();
                assertThat(openFiles()).isOne();
                for (int page = 0; page < 5; page++) {
                    rows.next();
                }
                assertThat(openFiles()).isGreaterThan(1);
            }
        }
        assertThat(openFiles()).isZero();
    }

    /// With room for little more than the row group it has come to, a statement reads no group ahead and still answers;
    /// nothing stays counted.
    @ParameterizedTest
    @ValueSource(longs = {64L << 10, 256L << 10, 1L << 20, 64L << 20})
    void littleMemoryStillAnswers(final long bytes) throws IOException {
        final int rows = numbers("n.parquet", 0, 100_000);
        final QueryMemory.Budget budget = new QueryMemory.Budget(bytes);
        try (final QueryPool pool = QueryPool.of(THREADS)) {
            final List<Long> found = new ArrayList<>();
            QueryMemory.scoped(budget, () -> {
                try (final Cursor cursor = cursor(true, pool, null)) {
                    drain(cursor, found);
                    assertThat(budget.usedBytes()).isZero();
                }
                return null;
            });
            assertThat(found).isEqualTo(range(0, rows));
        }
    }

    /// The texts of a dictionary stay counted while a page read ahead may hold them, up to the last page of the row
    /// group, and are given back once however the reading ends after it.
    @ParameterizedTest
    @ValueSource(strings = {"drained", "closed", "cancelled", "failed"})
    void aDictionaryIsCountedUntilItsLastPageIsTaken(final String ending) throws IOException {
        names("a.parquet", 10);
        names("b.parquet", 3 * Page.CAPACITY);
        if (ending.equals("failed")) {
            names("c.parquet", 10);
            spoil(files.resolve("c.parquet"), 0, 1);
        }
        final CdbCancel cancel = new CdbCancel();
        final QueryMemory.Budget budget = new QueryMemory.Budget(64L << 20);
        try (final QueryPool pool = QueryPool.of(THREADS)) {
            QueryMemory.scoped(budget, () -> {
                try (final Cursor rows = FileCursor.whole(scan(), new boolean[]{true}, new boolean[]{true},
                        new QueryContext(cancel, pool))) {
                    assertThat(rows.next().size).isEqualTo(10);
                    for (int page = 0; page < 3; page++) {
                        assertThat(rows.next().size).isEqualTo(Page.CAPACITY);
                        assertThat(budget.usedBytes()).as("page %d", page).isPositive();
                    }
                    switch (ending) {
                        case "drained" -> {
                            assertThat(rows.next()).isNull();
                            assertThat(budget.usedBytes()).isZero();
                        }
                        case "closed" -> {
                            // by the end of the block
                        }
                        case "cancelled" -> {
                            cancel.cancel();
                            assertThatThrownBy(rows::next).isInstanceOf(CdbException.class);
                        }
                        default -> assertThatThrownBy(rows::next).isInstanceOf(CdbException.class)
                                .hasMessageContaining("c.parquet");
                    }
                }
                // before the statement ends, which gives back whatever it still counts
                assertThat(budget.usedBytes()).isZero();
                assertThat(openFiles()).isZero();
                return null;
            });
        }
    }

    /// The values made from a dictionary count beside the row group while it is read: each number has a place in
    /// Parquet's array and one in cdb's.
    @Test
    void theValuesOfADictionaryAreCountedWithItsRowGroup() throws IOException {
        final int distinct = 25_000;
        final Path file = files.resolve("n.parquet");
        FileFixture.parquet(file, NUMBERS, 4 * distinct, (group, i) -> group.append("n", (long) i / 4));
        final ColumnChunkMetaData column = blocks(file).getFirst().getColumns().getFirst();
        assertThat(column.getEncodingStats().hasNonDictionaryEncodedPages()).isFalse();
        try (final QueryPool pool = QueryPool.of(0)) {
            QueryMemory.scoped(new QueryMemory.Budget(64L << 20), () -> {
                try (final Cursor rows = cursor(true, pool, null)) {
                    assertThat(rows.next()).isNotNull();
                    assertThat(QueryMemory.current().heldBytes())
                            .isGreaterThanOrEqualTo(column.getTotalSize() + 2L * Long.BYTES * distinct);
                }
                return null;
            });
        }
    }

    /// Row groups read at once take together no more than one alone may, also where no query's memory is counted: of
    /// groups that each say they take two fifths of the limit, two are read ahead and the workers left have no work.
    @Test
    void theRowGroupsReadAtOnceShareTheLimitOfOne() throws Exception {
        numbers("n.parquet", 0, 60_000);
        // the limit is half the heap
        final long claimedBytes = Runtime.getRuntime().maxMemory() / 5;
        FileFixture.changeFooter(files.resolve("n.parquet"), footer -> footer.getRow_groups().stream().skip(1)
                .forEach(group -> group.getColumns().getFirst().getMeta_data().setTotal_compressed_size(claimedBytes)));
        final Thread consumer = Thread.currentThread();
        final AtomicInteger started = new AtomicInteger();
        final CountDownLatch two = new CountDownLatch(2);
        final CountDownLatch idle = new CountDownLatch(THREADS - 2);
        final CountDownLatch end = new CountDownLatch(1);
        final List<Field> fields = scan().fields();
        final Supplier<Page> blank = () -> {
            if (Thread.currentThread() != consumer) {
                started.incrementAndGet();
                two.countDown();
                isOpened(end);
                // the group is not there to be read
                throw new CdbException("end read of a false row group", -1);
            }
            return Page.allocate(fields);
        };
        try (final QueryPool pool = QueryPool.of(THREADS); final ParquetFrames rows = frames(blank, pool)) {
            try {
                assertThat(rows.next()).isNotNull();
                assertThat(isOpened(two)).isTrue();
                // the pool takes the oldest work first, so these run at once only when no other group waits for a
                // worker
                try (final Job<Boolean> others = pool.submit(THREADS - 2, _ -> {
                    idle.countDown();
                    return isOpened(idle);
                }, new QueryContext(null, pool))) {
                    assertThat(isOpened(idle)).isTrue();
                    assertThat(others.await(0)).isTrue();
                }
                assertThat(started).hasValue(2);
            } finally {
                end.countDown();
            }
        }
    }

    /// A row over the limit of a row's texts is refused after the rows before it, so the first row's refusal is given.
    @Test
    void aRowOverTheLimitDoesNotHideARefusedTextBeforeIt() throws IOException {
        final int columns = 9;
        final byte[] large = new byte[(int) (Runtime.getRuntime().maxMemory() / 8 / (columns - 1))];
        Arrays.fill(large, (byte) 'a');
        final Binary text = Binary.fromConstantByteArray(large);
        final Binary refused = Binary.fromConstantByteArray(new byte[]{(byte) 0xFF});
        final StringBuilder schema = new StringBuilder("message t {");
        for (int c = 0; c < columns; c++) {
            schema.append(" required binary c").append(c).append(" (STRING);");
        }
        FileFixture.parquet(files.resolve("p.parquet"), schema.append(" }").toString(), 2, (group, i) -> {
            for (int c = 0; c < columns; c++) {
                group.append("c" + c, i == 0 ? refused : text);
            }
        });
        // outside a query's memory, which the large row alone may pass
        try (final QueryPool pool = QueryPool.of(0); final Cursor rows = cursor(true, pool, null)) {
            assertThatThrownBy(rows::next).isInstanceOf(CdbException.class).hasMessageContaining("p.parquet")
                    .hasMessageContaining("column=c0");
        }
    }

    /// Row groups there was no room to read ahead do not end the reading ahead: once there is, workers read again.
    @Test
    void readingAheadGoesOnOnceThereIsRoom() throws IOException {
        numbers("n.parquet", 0, 200_000);
        final Thread consumer = Thread.currentThread();
        final AtomicBoolean room = new AtomicBoolean();
        final AtomicInteger ahead = new AtomicInteger();
        final List<Field> fields = scan().fields();
        final Supplier<Page> blank = () -> {
            if (Thread.currentThread() != consumer) {
                if (!room.get()) {
                    throw new CdbException("cannot read ahead in a test", -1);
                }
                ahead.incrementAndGet();
            }
            return Page.allocate(fields);
        };
        long rows = 0L;
        try (final QueryPool pool = QueryPool.of(THREADS); final ParquetFrames frames = frames(blank, pool)) {
            for (Page page = frames.next(); page != null; page = frames.next()) {
                rows += page.size;
                if (rows > 100_000L) {
                    room.set(true);
                }
            }
        }
        assertThat(rows).isEqualTo(200_000L);
        assertThat(ahead.get()).isPositive();
    }

    /// An interrupt while the consumer waits for a row group a worker reads ends the reading as one thread ends it,
    /// with the name of the file, and the interrupt is kept.
    @Test
    void anInterruptEndsTheReadingWithTheNameOfTheFile() throws IOException {
        numbers("a.parquet", 0, 10);
        numbers("b.parquet", 10, 10);
        final Thread consumer = Thread.currentThread();
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        final List<Field> fields = scan().fields();
        final Supplier<Page> blank = () -> {
            if (Thread.currentThread() != consumer) {
                reading.countDown();
                // the worker goes on once the consumer stopped waiting: it then clears its interrupt to end the frame
                if (isOpened(interrupted)) {
                    final long startNanos = System.nanoTime();
                    while (consumer.isInterrupted() && System.nanoTime() - startNanos < WAIT_NANOS) {
                        LockSupport.parkNanos(POLL_NANOS);
                    }
                }
            }
            return Page.allocate(fields);
        };
        try (final QueryPool pool = QueryPool.of(THREADS); final ParquetFrames rows = frames(blank, pool)) {
            assertThat(rows.next().size).isEqualTo(10);
            assertThat(isOpened(reading)).isTrue();
            consumer.interrupt();
            interrupted.countDown();
            assertThatThrownBy(rows::next).isInstanceOf(CdbException.class)
                    .hasMessage("cannot read Parquet file [file=b.parquet]");
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            // for the tests after this one when it fails
            Thread.interrupted();
        }
        assertThat(openFiles()).isZero();
    }

    /// Of the texts refused in one page the first row's is named, though a column before it has one in a later row.
    @ParameterizedTest
    @CsvSource({"0, true", "4, true", "0, false", "4, false"})
    void theFirstRowWithARefusedTextEndsTheReading(final int threads, final boolean repeats) throws IOException {
        final Binary refused = Binary.fromConstantByteArray(new byte[]{(byte) 0xFF, 1});
        final int first = 2 * Page.CAPACITY + 2;
        FileFixture.parquet(files.resolve("t.parquet"), """
                message t {
                  required int64 n;
                  required binary a (STRING);
                  required binary b (STRING);
                }
                """, 5_000, (group, i) -> {
            final Binary text = Binary.fromString("name " + (repeats ? i % NAMES : i));
            group.append("n", (long) i).append("a", i == first + 1 ? refused : text)
                    .append("b", i == first ? refused : text);
        });
        assertThat(failure(threads, 2L * Page.CAPACITY)).contains("t.parquet", "column=b");
    }

    private static List<BlockMetaData> blocks(final Path file) throws IOException {
        try (final ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(file))) {
            return reader.getFooter().getBlocks();
        }
    }

    private static void drain(final Cursor cursor, final List<Long> into) {
        for (Page page = cursor.next(); page != null; page = cursor.next()) {
            for (int r = 0; r < page.size; r++) {
                into.add(page.columns[0].getLong(r));
            }
        }
    }

    private static List<Object> expected(final int i) {
        if (i % 7 == 0) {
            return Collections.nCopies(15, null);
        }
        final long v = value(i, 12_000);
        return List.of(v % 2 == 0, -v, 0xFFFF_FFFFL - v, v * DAY_MICROS, v * 10_000_000_000L, v * 1_000L,
                (double) (v * 0.1f), v / 3.0, v / 100.0, v / 1_000.0, v / 10_000.0, "name " + v, "{\"v\": " + v + "}",
                "\\x" + HexFormat.of().toHexDigits(v), new UUID(v, -v));
    }

    private static void fill(final Group group, final int i) {
        if (i % 7 == 0) {
            return;
        }
        final long v = value(i, 12_000);
        group.append("b", v % 2 == 0)
                .append("i", (int) -v)
                .append("u", (int) (0xFFFF_FFFFL - v))
                .append("day", (int) v)
                .append("l", v * 10_000_000_000L)
                .append("ms", v)
                .append("f", v * 0.1f)
                .append("d", v / 3.0)
                .append("d9", (int) v)
                .append("d18", v)
                .append("dbin", Binary.fromConstantByteArray(BigInteger.valueOf(v).toByteArray()))
                .append("s", "name " + v)
                .append("j", "{\"v\": " + v + "}")
                .append("raw", Binary.fromConstantByteArray(ByteBuffer.allocate(Long.BYTES).putLong(v).array()))
                .append("id", Binary.fromConstantByteArray(
                        ByteBuffer.allocate(2 * Long.BYTES).putLong(v).putLong(-v).array()));
    }

    // whether latch opened within the longest wait
    private static boolean isOpened(final CountDownLatch latch) {
        try {
            return latch.await(WAIT_NANOS, TimeUnit.NANOSECONDS);
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static List<Long> range(final long from, final long to) {
        return LongStream.range(from, to).boxed().toList();
    }

    private static void spoil(final Path file, final int firstGroup, final int endGroup) throws IOException {
        final List<BlockMetaData> blocks = blocks(file);
        for (int b = firstGroup; b < endGroup; b++) {
            FileFixture.overwrite(file, blocks.get(b).getStartingPos(), blocks.get(b).getCompressedSize());
        }
    }

    // one of a few values in the first tenth of the rows, another one in each row after it
    private static long value(final int i, final int rows) {
        return i < rows / 10 ? i % NAMES + 1 : i;
    }

    // a cursor over every row of the folder's files: one that may read ahead at once when whole
    private Cursor cursor(final boolean whole, final QueryPool pool, final CdbCancel cancel) {
        final QueryContext ctx = new QueryContext(cancel, pool);
        if (!whole) {
            return Executor.open(plan(ALL), store, NOW_MICROS, ctx);
        }
        final Plan.FileScan scan = scan();
        final boolean[] needed = new boolean[scan.fields().size()];
        Arrays.fill(needed, true);
        return FileCursor.whole(scan, needed, new boolean[needed.length], ctx);
    }

    // the message the reading ends with after rowsBefore rows, every file closed and nothing counted
    private String failure(final int threads, final long rowsBefore) {
        final QueryMemory.Budget budget = new QueryMemory.Budget(64L << 20);
        final List<Long> found = new ArrayList<>();
        final String[] message = new String[1];
        try (final QueryPool pool = QueryPool.of(threads)) {
            QueryMemory.scoped(budget, () -> {
                try (final Cursor rows = cursor(true, pool, null)) {
                    assertThatThrownBy(() -> drain(rows, found)).isInstanceOfSatisfying(CdbException.class,
                            e -> message[0] = e.getMessage());
                    assertThat(openFiles()).isZero();
                    assertThat(budget.usedBytes()).isZero();
                }
                return null;
            });
        }
        assertThat(found).isEqualTo(range(0, rowsBefore));
        return message[0];
    }

    // the pages of the files' one column, for a reader of all of them, outside a query
    private ParquetFrames frames(final Supplier<Page> blank, final QueryPool pool) {
        return new ParquetFrames(scan(), new boolean[]{true}, new boolean[1], blank, true,
                new QueryContext(null, pool));
    }

    private void manyFiles() throws IOException {
        int from = 0;
        for (int f = 0; f < 20; f++) {
            from = numbers("f%02d.parquet".formatted(f), from, 1_500);
        }
    }

    // a file of one row group whose texts are kept in a dictionary
    private void names(final String name, final int rows) throws IOException {
        FileFixture.parquet(files.resolve(name), "message t { required binary s (STRING); }", rows,
                (group, i) -> group.append("s", "name " + i % NAMES));
    }

    // a file of the numbers from on, in small row groups; returns the number after the last
    private int numbers(final String name, final int from, final int rows) throws IOException {
        FileFixture.parquet(files.resolve(name), NUMBERS, CompressionCodecName.UNCOMPRESSED,
                WriterVersion.PARQUET_1_0, SMALL_GROUP_BYTES, rows, (group, i) -> group.append("n", (long) from + i));
        return from + rows;
    }

    private long openFiles() {
        return store.externalFiles().openFiles();
    }

    private Plan plan(final String sql) {
        return Planner.planned(Parser.parse(sql), store.plannedDefs(), NOW_MICROS).plan();
    }

    private Plan.FileScan scan() {
        final Plan plan = plan(ALL);
        return (Plan.FileScan) (plan instanceof final Plan.Project p ? p.child() : plan);
    }
}
