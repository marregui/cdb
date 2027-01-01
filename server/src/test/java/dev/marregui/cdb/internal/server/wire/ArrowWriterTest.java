package dev.marregui.cdb.internal.server.wire;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.server.FakeRows;

import static org.assertj.core.api.Assertions.assertThat;

/// The Arrow stream of a query's batches, read back by a decoder of its own: the types, the NULLs, the lengths and the
/// padding, for batches of any size.
class ArrowWriterTest {

    /// A column of each type, named after it.
    private static final List<Object> EVERY_TYPE = List.of("long", CdbType.LONG, "double", CdbType.DOUBLE,
            "boolean", CdbType.BOOLEAN, "micros", CdbType.TIMESTAMP, "nanos", CdbType.TIMESTAMP_NS,
            "varchar", CdbType.VARCHAR, "symbol", CdbType.SYMBOL, "json", CdbType.JSON, "uuid", CdbType.UUID);
    private static final List<ArrowReader.Column> EVERY_COLUMN = List.of(
            new ArrowReader.Column("long", CdbType.LONG), new ArrowReader.Column("double", CdbType.DOUBLE),
            new ArrowReader.Column("boolean", CdbType.BOOLEAN), new ArrowReader.Column("micros", CdbType.TIMESTAMP),
            new ArrowReader.Column("nanos", CdbType.TIMESTAMP_NS), new ArrowReader.Column("varchar", CdbType.VARCHAR),
            new ArrowReader.Column("symbol", CdbType.VARCHAR), new ArrowReader.Column("json", CdbType.JSON),
            new ArrowReader.Column("uuid", CdbType.UUID));
    private static final int COLUMNS = EVERY_COLUMN.size();
    /// The rows of an engine's page, the most a batch with a dictionary takes.
    private static final int PAGE_ROWS = 1_024;

    /// Every type's plain, extreme and NULL values come back as they went in, a text past ASCII and a UUID whose high
    /// bit is set included.
    @Test
    void everyTypeReadsBack() throws IOException {
        final List<List<Object>> rows = List.of(
                List.of(1L, 1.5, true, 1_700_000_000_000_001L, 1_700_000_000_000_000_001L, "grüß 🌍", "a", "{\"a\":1}",
                        UUID.fromString("ffeeddcc-bbaa-9988-7766-554433221100")),
                Collections.nCopies(COLUMNS, null),
                List.of(Long.MAX_VALUE, Double.POSITIVE_INFINITY, false, -1L, -1L, "", "", "[]", new UUID(0L, 1L)),
                List.of(Long.MIN_VALUE + 1L, -0.0, true, Long.MAX_VALUE, Long.MAX_VALUE, "x".repeat(300), "é",
                        "null", new UUID(-1L, -1L)));

        final ArrowReader.Stream read = ArrowReader.read(written(FakeRows.query(3, EVERY_TYPE, rows)));

        assertThat(read.columns()).isEqualTo(EVERY_COLUMN);
        assertThat(read.batchRows()).containsExactly(4);
        assertThat(read.rows()).isEqualTo(rows);
    }

    /// A column without a NULL in the batch sends no validity bits, and one of NULLs alone reads back as such.
    @Test
    void validityIsSentOnlyForNulls() throws IOException {
        final List<List<Object>> rows = List.of(Arrays.asList(1L, null), Arrays.asList(2L, null));

        final ArrowReader.Stream read = ArrowReader.read(written(
                FakeRows.query(-1, List.of("n", CdbType.LONG, "s", CdbType.VARCHAR), rows)));

        assertThat(read.validityBytes()).containsExactly(0, 1);
        assertThat(read.rows()).isEqualTo(rows);
    }

    /// A query without rows is its schema and the end marker, with no record batch.
    @Test
    void noRowsAreTheSchemaAlone() throws IOException {
        final ArrowReader.Stream read = ArrowReader.read(written(FakeRows.query(3, EVERY_TYPE, List.of())));

        assertThat(read.columns()).isEqualTo(EVERY_COLUMN);
        assertThat(read.batchRows()).isEmpty();
    }

    /// A column of empty texts has no data, and each text is empty rather than NULL.
    @Test
    void emptyTextsAreNotNull() throws IOException {
        final List<List<Object>> rows = Collections.nCopies(9, List.of("", "", ""));

        final ArrowReader.Stream read = ArrowReader.read(written(FakeRows.query(-1,
                List.of("v", CdbType.VARCHAR, "s", CdbType.SYMBOL, "j", CdbType.JSON), rows)));

        assertThat(read.rows()).isEqualTo(rows);
    }

    /// A batch of any size reads back, those about a byte of validity, a page and one row included, each followed by
    /// another of one row in the same stream, whose values do not mix with the ones before.
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 7, 8, 9, 63, 64, 65, 1_023, 1_024})
    void aBatchOfAnySizeReadsBack(final int count) throws IOException {
        final Random random = new Random(count);
        final List<List<Object>> first = random(random, count);
        final List<List<Object>> second = random(random, 1);

        final ArrowReader.Stream read = ArrowReader.read(written(FakeRows.query(3, EVERY_TYPE, first),
                FakeRows.query(3, EVERY_TYPE, second)));

        assertThat(read.batchRows()).containsExactly(count, 1);
        assertThat(read.rows().subList(0, count)).isEqualTo(first);
        assertThat(read.rows().subList(count, count + 1)).isEqualTo(second);
    }

    /// Column names of every length up to 17, one past ASCII and an empty one keep the metadata's padding right.
    @Test
    void namesOfAnyLengthReadBack() throws IOException {
        final List<Object> columns = new ArrayList<>();
        final List<Object> row = new ArrayList<>();
        for (int length = 0; length <= 17; length++) {
            columns.add("n".repeat(length));
            columns.add(CdbType.LONG);
            row.add((long) length);
        }
        columns.add("größe");
        columns.add(CdbType.LONG);
        row.add(18L);

        final ArrowReader.Stream read = ArrowReader.read(written(FakeRows.query(-1, columns, List.of(row))));

        assertThat(read.columns()).extracting(ArrowReader.Column::name).hasSize(19).startsWith("", "n", "nn")
                .endsWith("größe");
        assertThat(read.rows()).containsExactly(row);
    }

    /// Arrays of both types come back element by element, a NULL array, an empty one and a NULL element told apart,
    /// between columns of other types; the validity of elements is sent only where one is NULL.
    @Test
    void arraysReadBack() throws IOException {
        final List<Object> columns = List.of("n", CdbType.LONG, "d", CdbType.DOUBLE_ARRAY, "l", CdbType.LONG_ARRAY,
                "s", CdbType.VARCHAR);
        final List<List<Object>> rows = List.of(
                List.of(1L, new double[] {1.5, Double.NaN, -0.0, Double.POSITIVE_INFINITY}, new long[] {7L}, "a"),
                Arrays.asList(null, null, null, null),
                List.of(3L, new double[0], new long[] {Long.MAX_VALUE, Long.MIN_VALUE + 1L}, ""),
                Arrays.asList(4L, new double[] {2.5}, null, "b"));

        final byte[] stream = written(FakeRows.query(-1, columns, rows),
                FakeRows.query(-1, columns, rows.subList(2, 3)));
        final ArrowReader.Stream read = ArrowReader.read(stream);

        assertThat(read.columns()).extracting(ArrowReader.Column::type).containsExactly(CdbType.LONG,
                CdbType.DOUBLE_ARRAY, CdbType.LONG_ARRAY, CdbType.VARCHAR);
        assertThat(read.rows()).containsExactly(
                List.of(1L, Arrays.asList(1.5, null, -0.0, Double.POSITIVE_INFINITY), List.of(7L), "a"),
                Arrays.asList(null, null, null, null),
                List.of(3L, List.of(), List.of(Long.MAX_VALUE, Long.MIN_VALUE + 1L), ""),
                Arrays.asList(4L, List.of(2.5), null, "b"),
                List.of(3L, List.of(), List.of(Long.MAX_VALUE, Long.MIN_VALUE + 1L), ""));
    }

    /// Random arrays in batches of random sizes read back; the seed is printed and is replayed with CDB_ARROW_SEED.
    @Test
    void randomArraysReadBack() throws IOException {
        final long seed = Long.getLong("cdb.arrow.seed", System.nanoTime());
        System.out.println("ArrowWriterTest.randomArraysReadBack seed=" + seed);
        final Random random = new Random(seed);
        final List<Rows> batches = new ArrayList<>();
        final List<List<Object>> expected = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            final List<List<Object>> rows = new ArrayList<>();
            for (int r = 1 + random.nextInt(100); r > 0; r--) {
                final Object doubles = ArraySamples.next(random, CdbType.DOUBLE_ARRAY);
                final Object longs = ArraySamples.next(random, CdbType.LONG_ARRAY);
                rows.add(Arrays.asList(doubles, longs));
                expected.add(Arrays.asList(elements(doubles), elements(longs)));
            }
            batches.add(FakeRows.query(-1, List.of("d", CdbType.DOUBLE_ARRAY, "l", CdbType.LONG_ARRAY), rows));
        }

        final ArrowReader.Stream read = ArrowReader.read(written(batches.toArray(new Rows[0])));

        assertThat(read.rows()).as("seed %d", seed).isEqualTo(expected);
    }

    /// The validity of an array's elements counts in what a batch takes, a bit for each, and in the bytes above which
    /// the buffers are let go; it is let go with them.
    @Test
    void elementValidityCounts() throws IOException {
        final int elements = 1_024;
        final int rowBits = elements * (Long.SIZE + 1) + Integer.SIZE + 1;
        final int full = Math.ceilDiv(8 * ArrowWriter.SPLIT_BYTES, rowBits);

        final ArrowReader.Stream read = ArrowReader.read(written(FakeRows.query(-1, List.of("l", CdbType.LONG_ARRAY),
                Collections.nCopies(2 * full, List.of(new long[elements])))));

        assertThat(full).isLessThan(Math.ceilDiv(8 * ArrowWriter.SPLIT_BYTES, rowBits - elements));
        assertThat(read.batchRows()).containsExactly(full, full);

        // the text and the elements stay below two batches' bytes by half of what the elements' validity takes
        final int count = ArrowWriter.SPLIT_BYTES / Long.BYTES;
        final long[] nulls = new long[count];
        Arrays.fill(nulls, Long.MIN_VALUE);
        final String text = "t".repeat(ArrowWriter.SPLIT_BYTES - count / Byte.SIZE / 2);
        final List<Object> columns = List.of("l", CdbType.LONG_ARRAY, "v", CdbType.VARCHAR);
        final Rows large = FakeRows.query(-1, columns, List.of(List.of(nulls, text)));
        final Rows small = FakeRows.query(-1, columns, List.of(List.of(new long[] {Long.MIN_VALUE}, "")));

        assertThat(heldAfter(large)).isGreaterThan(2L * ArrowWriter.SPLIT_BYTES)
                .isLessThan(2L * ArrowWriter.SPLIT_BYTES + count / Byte.SIZE);
        assertThat(heldAfter(large, small)).isEqualTo(heldAfter(small));
    }

    /// A page of long arrays goes out as several batches, a longer array than a batch whole, and its buffers are let
    /// go.
    @Test
    void longArraysSplitAPage() throws IOException {
        final int half = ArrowWriter.SPLIT_BYTES / 2 / Long.BYTES;
        final List<List<Object>> rows = List.of(
                List.of(new long[half]), List.of(new long[half]), List.of(new long[4 * half]), List.of(new long[1]));
        final Rows page = FakeRows.query(-1, List.of("l", CdbType.LONG_ARRAY), rows);

        final ArrowReader.Stream read = ArrowReader.read(written(page));

        assertThat(read.batchRows()).containsExactly(2, 1, 1);
        assertThat(read.rows()).extracting(row -> ((List<?>) row.getFirst()).size())
                .containsExactly(half, half, 4 * half, 1);
        QueryMemory.<Void, IOException>scoped(() -> {
            final ArrowWriter writer = new ArrowWriter(OutputStream.nullOutputStream());
            for (int from = 0; from < rows.size();) {
                from = writer.batch(page, from);
            }
            assertThat(QueryMemory.current().heldBytes()).isLessThan(2L * ArrowWriter.SPLIT_BYTES);
            return null;
        });
    }

    /// A page whose texts together pass the split's bytes goes out as several batches, whichever column is the long
    /// one, and no row is lost or sent twice.
    @Test
    void longTextsSplitAPage() throws IOException {
        final String half = "y".repeat(ArrowWriter.SPLIT_BYTES / 2);
        final List<List<Object>> rows = List.of(
                List.of(0L, "a", half),
                List.of(1L, half, half),
                List.of(2L, half, "b"),
                Arrays.asList(3L, null, "c"),
                List.of(4L, half + half + half, "d"),
                List.of(5L, "e", ""));

        final ArrowReader.Stream read = ArrowReader.read(written(FakeRows.query(-1,
                List.of("n", CdbType.LONG, "v", CdbType.VARCHAR, "w", CdbType.VARCHAR), rows)));

        assertThat(read.rows()).isEqualTo(rows);
        assertThat(read.batchRows()).containsExactly(2, 3, 1);
    }

    /// A page of many columns without a text is split by what its values take, each type's as many bytes as it has.
    @Test
    void manyColumnsSplitAPage() throws IOException {
        final int rows = 1_024;
        for (final CdbType type : List.of(CdbType.LONG, CdbType.UUID, CdbType.BOOLEAN, CdbType.VARCHAR)) {
            final Object value = switch (type) {
                case LONG -> 7L;
                case UUID -> new UUID(7L, 7L);
                case BOOLEAN -> true;
                default -> "";
            };
            // a value's bits, and one of validity
            final int bits = 1 + switch (type) {
                case LONG -> 64;
                case UUID -> 128;
                case BOOLEAN -> 1;
                default -> 32;
            };
            final int columns = 2_000;
            final List<Object> names = new ArrayList<>();
            for (int c = 0; c < columns; c++) {
                names.add("c" + c);
                names.add(type);
            }

            final ArrowReader.Stream read = ArrowReader.read(written(FakeRows.query(-1, names,
                    Collections.nCopies(rows, Collections.nCopies(columns, value)))));

            final int full = (int) Math.ceilDiv(8L * ArrowWriter.SPLIT_BYTES, (long) columns * bits);
            assertThat(read.batchRows().getFirst()).as(type.name()).isEqualTo(Math.min(rows, full));
            assertThat(read.batchRows()).as(type.name()).hasSize(Math.ceilDiv(rows, full));
            assertThat(read.batchRows().stream().mapToInt(Integer::intValue).sum()).isEqualTo(rows);
        }
    }

    /// A stream of long texts holds little more than one batch's bytes, whichever column has them, and lets go of the
    /// buffers of a text longer than a batch.
    @Test
    void theBuffersHoldABatch() throws IOException {
        final String kilobytes = "k".repeat(4_000);
        final String long1 = "l".repeat(8 * ArrowWriter.SPLIT_BYTES);
        final Rows page = FakeRows.query(-1, List.of("v", CdbType.VARCHAR, "w", CdbType.VARCHAR),
                Collections.nCopies(1_024, List.of(kilobytes, kilobytes)));
        final Rows single = FakeRows.query(-1, List.of("v", CdbType.VARCHAR, "w", CdbType.VARCHAR),
                List.of(List.of(long1, "")));

        QueryMemory.<Void, IOException>scoped(() -> {
            final ArrowWriter writer = new ArrowWriter(OutputStream.nullOutputStream());
            for (final Rows rows : List.of(page, single, page)) {
                for (int from = 0; from < rows.rowCount();) {
                    from = writer.batch(rows, from);
                    assertThat(QueryMemory.current().heldBytes()).as("row %d of %d", from, rows.rowCount())
                            .isLessThan((rows == single ? 9L : 2L) * ArrowWriter.SPLIT_BYTES);
                }
            }
            return null;
        });
    }

    /// The buffers are counted in the query's memory while it runs and given back as it ends.
    @Test
    void theBuffersAreCounted() throws IOException {
        final QueryMemory.Budget budget = QueryMemory.budget();
        final long before = budget.usedBytes();

        final long held = QueryMemory.<Long, IOException>scoped(() -> {
            final ArrowWriter writer = new ArrowWriter(new ByteArrayOutputStream());
            writer.batch(FakeRows.query(-1, List.of("v", CdbType.VARCHAR), List.of(List.of("z".repeat(3 << 20)))), 0);
            return QueryMemory.current().heldBytes();
        });

        assertThat(held).isGreaterThanOrEqualTo(3L << 20);
        assertThat(budget.usedBytes()).isEqualTo(before);
    }

    /// Random batches of every type read back; the seed is printed and is replayed with CDB_ARROW_SEED.
    @Test
    void randomBatchesReadBack() throws IOException {
        final long seed = Long.getLong("cdb.arrow.seed", System.nanoTime());
        System.out.println("ArrowWriterTest seed=" + seed);
        final Random random = new Random(seed);
        final List<List<Object>> rows = new ArrayList<>();
        final List<Rows> batches = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            final List<List<Object>> batch = random(random, 1 + random.nextInt(200));
            batches.add(FakeRows.query(3, EVERY_TYPE, batch));
            rows.addAll(batch);
        }

        final ArrowReader.Stream read = ArrowReader.read(written(batches.toArray(new Rows[0])));

        assertThat(read.batchRows()).as("seed %d", seed).hasSize(50);
        assertThat(read.rows()).as("seed %d", seed).isEqualTo(rows);
    }

    /// A symbol column sent with dictionaries reads back row by row, NULLs included; each batch carries the symbols of
    /// its own rows once, in the order they come, and the stream is smaller than the one without.
    @Test
    void fewSymbolsAreSentOnceABatch() throws IOException {
        final List<List<Object>> rows = new ArrayList<>();
        for (int i = 0; i < 2 * PAGE_ROWS + 5; i++) {
            rows.add(Arrays.asList(i % 5 == 4 ? null : "host-" + i / PAGE_ROWS + '-' + i % 3, (long) i));
        }
        final Rows page = FakeRows.query(-1, List.of("s", CdbType.SYMBOL, "n", CdbType.LONG), rows);

        final byte[] encoded = written(true, page);
        final ArrowReader.Stream read = ArrowReader.read(encoded);

        assertThat(read.rows()).isEqualTo(rows);
        assertThat(read.batchRows()).containsExactly(PAGE_ROWS, PAGE_ROWS, 5);
        assertThat(read.dictionaries()).containsExactly(List.of("host-0-0", "host-0-1", "host-0-2"),
                List.of("host-1-2", "host-1-0", "host-1-1"), List.of("host-2-2", "host-2-1", "host-2-0"));
        assertThat(encoded.length).isLessThan(written(false, page).length);
    }

    /// A page without rows after one with some adds nothing to the stream.
    @Test
    void anEmptyPageAfterTheFirstWritesNothing() throws IOException {
        final Rows page = symbols(List.of("a", "b"));

        assertThat(written(page, symbols(List.of()))).isEqualTo(written(page));
    }

    /// A full first page of symbols that do not repeat rules dictionaries out: that stream and every later batch of it
    /// are byte for byte the ones of plain text. A page with fewer values than half its rows, or a short first batch,
    /// is no evidence, and keeps them.
    @Test
    void symbolsThatDoNotRepeatAreSentPlain() throws IOException {
        final Rows distinct = symbols(distinct(PAGE_ROWS, PAGE_ROWS));
        final Rows repeated = symbols(Collections.nCopies(PAGE_ROWS, "the same text in every row"));

        assertThat(written(true, distinct, repeated)).isEqualTo(written(false, distinct, repeated));
        final ArrowReader.Stream half = ArrowReader.read(written(true, symbols(distinct(PAGE_ROWS, PAGE_ROWS / 2))));
        assertThat(half.dictionaries()).isEmpty();
        final List<String> sparse = distinct(PAGE_ROWS, PAGE_ROWS / 2 - 1);
        final ArrowReader.Stream kept = ArrowReader.read(written(true, symbols(sparse), repeated));
        assertThat(kept.dictionaries()).extracting(List::size).containsExactly(PAGE_ROWS / 2 - 1, 1);
        assertThat(texts(kept).subList(0, PAGE_ROWS)).isEqualTo(sparse);
        final ArrowReader.Stream shortFirst = ArrowReader.read(written(true, symbols(distinct(9, 9)), repeated));
        assertThat(shortFirst.dictionaries()).extracting(List::size).containsExactly(9, 1);
    }

    /// Symbols chosen to share one hash code are each sent once and read back as they were, and so are the batches
    /// before and after them.
    @Test
    void symbolsOfOneHashCodeReadBack() throws IOException {
        final List<String> colliding = new ArrayList<>(List.of(""));
        // "Aa" and "BB" have one hash code, and so has every text of as many of them: 128 of seven pairs
        for (int pair = 0; pair < 7; pair++) {
            final List<String> longer = new ArrayList<>();
            for (final String text : colliding) {
                longer.add(text + "BB");
                longer.add(text + "Aa");
            }
            colliding.clear();
            colliding.addAll(longer);
        }
        assertThat(colliding).hasSize(128).extracting(String::hashCode).containsOnly(colliding.getFirst().hashCode());
        final List<String> cells = new ArrayList<>();
        for (int i = 0; i < PAGE_ROWS; i++) {
            // 37 shares no factor with 128: every text, in an order that is not the sorted one
            cells.add(colliding.get(i * 37 % colliding.size()));
        }
        final List<String> plain = List.of("a", "b", "a");

        final ArrowReader.Stream read =
                ArrowReader.read(written(true, symbols(plain), symbols(cells), symbols(plain)));

        assertThat(read.dictionaries()).containsExactly(List.of("a", "b"), cells.subList(0, colliding.size()),
                List.of("a", "b"));
        final List<String> expected = new ArrayList<>(plain);
        expected.addAll(cells);
        expected.addAll(plain);
        assertThat(texts(read)).isEqualTo(expected);
    }

    /// Half of a surrogate pair has no UTF-8 and is sent as `?`: two different halves and a `?` of its own are one
    /// entry of the dictionary, as a reader may take two equal entries for an error; a whole pair stays as it is.
    @Test
    void textsEqualOnceSentAreOneEntry() throws IOException {
        final String high = String.valueOf((char) 0xD83C);
        final String low = String.valueOf((char) 0xDF0D);

        final ArrowReader.Stream read = ArrowReader.read(written(true,
                symbols(List.of("a" + high, "a" + low, "a?", high + low, "a" + high, high + low)),
                symbols(List.of("a?", "a" + low))));

        assertThat(read.dictionaries()).containsExactly(List.of("a?", high + low), List.of("a?"));
        assertThat(texts(read)).containsExactly("a?", "a?", "a?", high + low, "a?", high + low, "a?", "a?");
    }

    /// A symbol as long as a batch may be ends the batch it is in, and the rows after it go in the next, each with its
    /// own dictionary.
    @Test
    void aSymbolAsLongAsABatchEndsIt() throws IOException {
        final String long1 = "l".repeat(ArrowWriter.SPLIT_BYTES);
        final List<String> cells = List.of("a", long1, "a", "b", long1);

        final ArrowReader.Stream read = ArrowReader.read(written(true, symbols(cells)));

        assertThat(read.batchRows()).containsExactly(2, 3);
        assertThat(read.dictionaries()).containsExactly(List.of("a", long1), List.of("a", "b", long1));
        assertThat(texts(read)).isEqualTo(cells);
    }

    /// What a dictionary holds is counted in the query's memory, and a batch far over the split's size leaves nothing
    /// of it behind in the next ones.
    @Test
    void aDictionaryLetsGoOfALongSymbol() throws IOException {
        final Rows small = symbols(List.of("a", "b"));
        final Rows large = symbols(List.of("l".repeat(3 * ArrowWriter.SPLIT_BYTES)));

        assertThat(heldAfter(true, small, large)).isGreaterThanOrEqualTo(3L * ArrowWriter.SPLIT_BYTES);
        assertThat(heldAfter(true, large, small)).isLessThan(ArrowWriter.SPLIT_BYTES);
    }

    /// Random pages of symbols, drawn from a few or from many texts, read back with dictionaries as they do without,
    /// and no dictionary has a text twice; the seed is printed and is replayed through `cdb.arrow.seed`.
    @Test
    void randomSymbolsReadBack() throws IOException {
        final long seed = Long.getLong("cdb.arrow.seed", System.nanoTime());
        System.out.println("ArrowWriterTest.randomSymbolsReadBack seed=" + seed);
        final Random random = new Random(seed);
        for (int stream = 0; stream < 20; stream++) {
            final Rows[] pages = new Rows[1 + random.nextInt(4)];
            for (int p = 0; p < pages.length; p++) {
                final List<String> pool = new ArrayList<>();
                for (int left = 1 + random.nextInt(random.nextBoolean() ? 20 : 3_000); left > 0; left--) {
                    pool.add(text(random));
                }
                final List<String> cells = new ArrayList<>();
                for (int left = 1 + random.nextInt(3 * PAGE_ROWS); left > 0; left--) {
                    cells.add(random.nextInt(6) == 0 ? null : pool.get(random.nextInt(pool.size())));
                }
                pages[p] = symbols(cells);
            }

            final ArrowReader.Stream read = ArrowReader.read(written(true, pages));

            assertThat(texts(read)).as("seed %d, stream %d", seed, stream)
                    .isEqualTo(texts(ArrowReader.read(written(false, pages))));
            assertThat(read.dictionaries()).as("seed %d, stream %d", seed, stream)
                    .allSatisfy(texts -> assertThat(texts).doesNotHaveDuplicates());
        }
    }

    // `values` different texts of about twenty characters, NULL in the rows after them
    private static List<String> distinct(final int rows, final int values) {
        final List<String> cells = new ArrayList<>();
        for (int i = 0; i < rows; i++) {
            cells.add(i < values ? "a symbol of its own " + i : null);
        }
        return cells;
    }

    // the elements of an array as a stream read gives them, null for NULL
    private static List<Object> elements(final Object array) {
        return switch (array) {
            case null -> null;
            case double[] doubles -> Arrays.stream(doubles)
                    .mapToObj(value -> Double.isNaN(value) ? null : (Object) value).toList();
            case long[] longs -> Arrays.stream(longs)
                    .mapToObj(value -> value == Long.MIN_VALUE ? null : (Object) value).toList();
            default -> throw new IllegalArgumentException("unexpected array [value=" + array + ']');
        };
    }

    // what a writer's buffers hold once it wrote these pages, a batch each
    private static long heldAfter(final Rows... pages) throws IOException {
        return heldAfter(false, pages);
    }

    private static long heldAfter(final boolean symbolDictionary, final Rows... pages) throws IOException {
        return QueryMemory.<Long, IOException>scoped(() -> {
            final ArrowWriter writer = new ArrowWriter(OutputStream.nullOutputStream(), symbolDictionary);
            for (final Rows page : pages) {
                writer.batch(page, 0);
            }
            return QueryMemory.current().heldBytes();
        });
    }

    // rows of EVERY_TYPE, about one cell in five NULL
    private static List<List<Object>> random(final Random random, final int count) {
        final List<List<Object>> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            final List<Object> row = new ArrayList<>(Arrays.asList(random.nextLong(), random.nextGaussian(),
                    random.nextBoolean(), random.nextLong(), random.nextLong(), text(random), text(random),
                    "{\"t\":" + random.nextInt() + '}', new UUID(random.nextLong(), random.nextLong())));
            for (int c = 0; c < COLUMNS; c++) {
                if (random.nextInt(5) == 0) {
                    row.set(c, null);
                }
            }
            rows.add(row);
        }
        return rows;
    }

    private static Rows symbols(final List<String> cells) {
        return FakeRows.query(-1, List.of("s", CdbType.SYMBOL),
                cells.stream().map(cell -> Collections.<Object>singletonList(cell)).toList());
    }

    private static String text(final Random random) {
        final StringBuilder text = new StringBuilder();
        for (int left = random.nextInt(20); left > 0; left--) {
            text.appendCodePoint(switch (random.nextInt(4)) {
                case 0 -> 0xE0 + random.nextInt(0x1F);
                case 1 -> 0x4E00 + random.nextInt(0x100);
                case 2 -> 0x1F300 + random.nextInt(0x100);
                default -> 'a' + random.nextInt(26);
            });
        }
        return text.toString();
    }

    // the cells of a stream of one text column
    private static List<String> texts(final ArrowReader.Stream read) {
        final List<String> texts = new ArrayList<>();
        read.rows().forEach(row -> texts.add((String) row.getFirst()));
        return texts;
    }

    private static byte[] written(final Rows... batches) throws IOException {
        return written(false, batches);
    }

    private static byte[] written(final boolean symbolDictionary, final Rows... batches) throws IOException {
        return QueryMemory.<byte[], IOException>scoped(() -> {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final ArrowWriter writer = new ArrowWriter(out, symbolDictionary);
            for (final Rows batch : batches) {
                int from = 0;
                do {
                    from = writer.batch(batch, from);
                } while (from < batch.rowCount());
            }
            writer.end();
            return out.toByteArray();
        });
    }
}
