package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [TableWriter#putPage] leaves the table that the same rows put value by value leave, and takes nothing of a page
/// that a put per value could refuse or change.
class PutPageTest {

    private static final long START = micros("2026-11-01T00:00:00Z");
    private static final long HOUR_MICROS = Retention.DAY_MICROS / 24L;
    // no other writer exists in these tests: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;
    private static final int COMMITS = 12;
    // the commits before it stay in the log, those from it on are written as they are
    private static final int DIRECT_FROM = 6;
    private static final List<ColumnDef> COLUMNS = List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("sym", CdbType.SYMBOL),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("n", CdbType.LONG),
            new ColumnDef("x", CdbType.DOUBLE),
            new ColumnDef("flag", CdbType.BOOLEAN),
            new ColumnDef("u", CdbType.UUID),
            new ColumnDef("ns", CdbType.TIMESTAMP_NS),
            new ColumnDef("da", CdbType.DOUBLE_ARRAY),
            new ColumnDef("la", CdbType.LONG_ARRAY),
            new ColumnDef("bin", CdbType.BINARY),
            new ColumnDef("sym2", CdbType.SYMBOL),
            // no page takes a JSON column: left out, it reads NULL
            new ColumnDef("doc", CdbType.JSON));
    private static final int DOC = COLUMNS.size() - 1;
    private static final TableDef REFUSING = new TableDef("t", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("s", CdbType.SYMBOL),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("u", CdbType.UUID),
            new ColumnDef("doc", CdbType.JSON),
            new ColumnDef("n", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0L);

    /// Pages of random rows, their texts by key of one of several dictionaries, as bytes, or both in one column, their
    /// columns in any order and some left out: the table written from pages has the rows, and the column and dictionary
    /// bytes, of the one written value by value, after each commit and after a reopen, whether the commits are logged
    /// or written at once, onto an empty table or one with rows. Replay with `-Dcdb.putpage.seed=<seed>` on the test
    /// JVM.
    @ParameterizedTest
    @EnumSource(Shape.class)
    void pagesLeaveTheTableOfTheirRows(final Shape shape, @TempDir final Path root) throws IOException {
        final long seed = Long.getLong("cdb.putpage.seed", System.nanoTime());
        System.out.println("pagesLeaveTheTableOfTheirRows shape=" + shape + " seed=" + seed);
        final Random random = new Random(seed);
        final TableDef def = new TableDef("t", COLUMNS, shape.timestamp, shape.by, shape.keys, 0L);
        final List<Names> dictionaries = List.of(new Names("a", 40), new Names("b", 300), new Names("a", 40));
        final Path byRow = root.resolve("rows");
        final Path byPage = root.resolve("pages");
        final long liveBefore = RowBlock.liveBytes();
        int commit = 0;
        for (final int until : new int[] {DIRECT_FROM / 2, DIRECT_FROM, COMMITS}) {
            try (final Store rows = Store.open(byRow); final Store pages = Store.open(byPage)) {
                rows.create(def, true);
                pages.create(def, true);
                if (until > DIRECT_FROM) {
                    rows.directRows = 0;
                    pages.directRows = 0;
                }
                assertThat(read(pages)).as("seed=%d reopened before commit %d", seed, commit).isEqualTo(read(rows));
                for (; commit < until; commit++) {
                    try (final TableWriter r = rows.writer("t", WAIT_MILLIS);
                            final TableWriter p = pages.writer("t", WAIT_MILLIS)) {
                        for (int i = random.nextInt(4); i >= 0; i--) {
                            final int[] columns = columns(random, shape);
                            final Object[][] values = values(random, columns);
                            put(r, columns, values);
                            assertThat(p.putPage(page(random, columns, values, dictionaries), columns))
                                    .as("seed=%d commit=%d", seed, commit).isTrue();
                        }
                        r.commit();
                        p.commit();
                    }
                    assertThat(read(pages)).as("seed=%d commit=%d", seed, commit).isEqualTo(read(rows));
                }
                rows.checkpoint("t");
                pages.checkpoint("t");
            }
            assertSameFiles(byRow.resolve("t"), byPage.resolve("t"));
        }
        assertThat(RowBlock.liveBytes()).isEqualTo(liveBefore);
    }

    /// Each page that a put per value refuses, or whose values it converts or checks, is not taken, by a writer that
    /// took a page before: the commit holds the rows of that page and the one row put.
    @Test
    void aPageThatNeedsARowCallIsNotTaken(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(REFUSING, false);
            try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                assertThat(w.putPage(plain(START), new int[] {0, 5})).isTrue();
                final Page nullTimestamp = plain(START);
                nullTimestamp.columns[0].setLong(1, Vector.NULL_LONG);
                assertThat(w.putPage(nullTimestamp, new int[] {0, 5})).as("NULL designated timestamp").isFalse();
                assertThat(w.putPage(plain(START), new int[] {5, 3})).as("no designated timestamp").isFalse();
                final Page plain = plain(START);
                assertThat(w.putPage(new Page(new Vector[] {plain.columns[0], plain.columns[1], plain.columns[1]}, 2),
                        new int[] {0, 5, 5})).as("a column twice").isFalse();
                assertThat(w.putPage(plain, new int[] {0, 6})).as("no such column").isFalse();
                assertThat(w.putPage(plain(START), new int[] {0, 4})).as("LONG for JSON").isFalse();
                assertThat(w.putPage(plain(START), new int[] {0, 1})).as("LONG for SYMBOL").isFalse();
                assertThat(w.putPage(texts(CdbType.JSON, "{}"), new int[] {0, 4})).as("JSON").isFalse();
                assertThat(w.putPage(texts(CdbType.VARCHAR, "{}"), new int[] {0, 4})).as("JSON of text").isFalse();
                assertThat(w.putPage(texts(CdbType.VARCHAR, UuidSamples.MAX.toString()), new int[] {0, 3}))
                        .as("UUID of text").isFalse();
                for (final int column : new int[] {1, 2}) {
                    assertThat(w.putPage(texts(CdbType.VARCHAR, "\ud800"), new int[] {0, column}))
                            .as("a surrogate alone in column %d", column).isFalse();
                    assertThat(w.putPage(keyed("\ud800"), new int[] {0, column}))
                            .as("a surrogate alone by key in column %d", column).isFalse();
                }
                w.newRow(START);
                assertThat(w.putPage(plain(START), new int[] {0, 5})).as("inside a row").isFalse();
                w.endRow();
                w.commit();
            }
            assertThat(read(store)).containsExactly(START + "|null|null|null|null|0", START + "|null|null|null|null|1",
                    START + "|null|null|null|null|null");
        }
    }

    /// A page with a row of a detached partition is not taken: put as a row, it is refused.
    @Test
    void aRowOfADetachedPartitionIsLeftToTheRowCall(@TempDir final Path root) {
        final long day2 = START + Retention.DAY_MICROS;
        try (final Store store = Store.open(root)) {
            store.create(REFUSING, false);
            try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                assertThat(w.putPage(plain(START), new int[] {0, 5})).isTrue();
                assertThat(w.putPage(plain(day2), new int[] {0, 5})).isTrue();
                w.commit();
            }
            try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                assertThat(w.changePartitionMembership(PartitionAction.DETACH, new long[] {START})).isEqualTo(1L);
            }
            try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                assertThat(w.putPage(plain(START), new int[] {0, 5})).isFalse();
                assertThatThrownBy(() -> w.newRow(START)).isInstanceOf(CdbException.class)
                        .hasMessageContaining("refuse row in detached partition [table=t");
                assertThat(w.putPage(plain(day2), new int[] {0, 5})).isTrue();
                w.commit();
            }
            assertThat(read(store)).hasSize(4).allMatch(row -> row.startsWith(Long.toString(day2)));
        }
    }

    /// While the dictionaries hold their share of the heap every row is checked against them, so no page is taken.
    @Test
    void noPageIsTakenWhileTheSymbolBudgetIsFull(@TempDir final Path root) {
        try (final Store store = Store.open(root)) {
            store.create(REFUSING, false);
            store.symbolBudget.limitBytes(-1L);
            try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                assertThat(w.putPage(keyed("new"), new int[] {0, 1})).isFalse();
                w.newRow(START);
                w.putText(1, "new");
                assertThatThrownBy(w::endRow).isInstanceOf(CdbException.class)
                        .hasMessageContaining("refuse new SYMBOL value");
            }
            store.symbolBudget.limitBytes(Long.MAX_VALUE);
            try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                assertThat(w.putPage(keyed("new"), new int[] {0, 1})).isTrue();
                w.commit();
            }
            assertThat(read(store)).containsExactly(START + "|\"new\"|null|null|null|null");
        }
    }

    /// A table with a generated column computes it row by row, so its writer takes no page.
    @Test
    void noPageIsTakenWithAGeneratedColumn(@TempDir final Path root) {
        final ColumnDef generated = new ColumnDef("g", CdbType.LONG)
                .withGenerated(new Generated("doc", JsonPath.parse("$.v"), true));
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                    new ColumnDef("doc", CdbType.JSON), generated, new ColumnDef("n", CdbType.LONG)), 0,
                    PartitionBy.DAY, List.of(), 0L), false);
            try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                assertThat(w.putPage(plain(START), new int[] {0, 3})).isFalse();
                w.commit();
            }
            assertThat(read(store)).isEmpty();
        }
    }

    /// Rows put one by one before, between and after pages keep their places, and those of a truncated transaction
    /// leave with it, though a page after them repeats their dictionary's values.
    @Test
    void pagesAndRowsMixInOneTransaction(@TempDir final Path root) {
        final Names names = new Names("name", 3);
        try (final Store store = Store.open(root)) {
            store.create(REFUSING, false);
            try (final TableWriter w = store.writer("t", WAIT_MILLIS)) {
                assertThat(w.putPage(keyed(names, 0, 1, 2), new int[] {0, 1})).isTrue();
                w.truncate();
                row(w, "one");
                assertThat(w.putPage(keyed(names, 2, 1, 2), new int[] {0, 1})).isTrue();
                row(w, "name-2");
                assertThat(w.putPage(keyed(names, 0), new int[] {0, 1})).isTrue();
                w.commit();
            }
            try (final TableReader r = store.reader("t")) {
                assertThat(rows(r).stream().map(row -> row.split("\\|")[1]).toList()).containsExactly(
                        "\"one\"", "\"name-2\"", "\"name-1\"", "\"name-2\"", "\"name-2\"", "\"name-0\"");
            }
        }
    }

    /// The files of `table` that hold values: of the columns, and of the dictionaries.
    static List<String> files(final Path table) throws IOException {
        try (final Stream<Path> files = Files.walk(table)) {
            return files.filter(Files::isRegularFile).map(file -> table.relativize(file).toString())
                    .filter(name -> name.endsWith(".d") || name.endsWith(".i") || name.endsWith(".sym")).sorted()
                    .toList();
        }
    }

    private static void assertSameFiles(final Path expected, final Path actual) throws IOException {
        final List<String> names = files(expected);
        assertThat(files(actual)).isEqualTo(names);
        for (final String name : names) {
            assertThat(Files.mismatch(expected.resolve(name), actual.resolve(name))).as(name).isEqualTo(-1L);
        }
    }

    // the designated timestamp and most others, in any order
    private static int[] columns(final Random random, final Shape shape) {
        final List<Integer> columns = new ArrayList<>();
        for (int c = 0; c < DOC; c++) {
            if (c == shape.timestamp || random.nextInt(8) > 0) {
                columns.add(c);
            }
        }
        Collections.shuffle(columns, random);
        return columns.stream().mapToInt(Integer::intValue).toArray();
    }

    private static Page keyed(final String value) {
        return keyed(new Names(value, 0), 0);
    }

    // a page of START and the keys of dictionary
    private static Page keyed(final Names dictionary, final int... keys) {
        final Vector ts = Vector.of(CdbType.TIMESTAMP, keys.length);
        final Vector text = Vector.ofKeyed(CdbType.VARCHAR, keys.length);
        for (int i = 0; i < keys.length; i++) {
            ts.setLong(i, START);
            text.setSymbol(i, dictionary, keys[i]);
        }
        return new Page(new Vector[] {ts, text}, keys.length);
    }

    private static Page page(final Random random, final int[] columns, final Object[][] values,
            final List<Names> dictionaries) {
        final Vector[] vectors = new Vector[columns.length];
        for (int i = 0; i < columns.length; i++) {
            final CdbType type = COLUMNS.get(columns[i]).type();
            if (type.isText()) {
                // a SYMBOL column takes VARCHAR, and a VARCHAR one SYMBOL
                vectors[i] = Vector.ofKeyed(random.nextBoolean() ? CdbType.SYMBOL : CdbType.VARCHAR,
                        values.length);
                setTexts(random, vectors[i], i, values, dictionaries.get(random.nextInt(dictionaries.size())));
                continue;
            }
            vectors[i] = Vector.of(type, values.length);
            for (int r = 0; r < values.length; r++) {
                set(vectors[i], r, values[r][i]);
            }
        }
        return new Page(vectors, values.length);
    }

    // two rows of ts and of 0 and 1
    private static Page plain(final long ts) {
        final Vector timestamps = Vector.of(CdbType.TIMESTAMP, 2);
        final Vector longs = Vector.of(CdbType.LONG, 2);
        for (int i = 0; i < 2; i++) {
            timestamps.setLong(i, ts);
            longs.setLong(i, i);
        }
        return new Page(new Vector[] {timestamps, longs}, 2);
    }

    private static void put(final TableWriter w, final int[] columns, final Object[][] values) {
        final int timestamp = w.def().timestampIndex();
        for (final Object[] row : values) {
            long ts = Vector.NULL_LONG;
            for (int i = 0; i < columns.length; i++) {
                if (columns[i] == timestamp) {
                    ts = (Long) row[i];
                }
            }
            w.newRow(ts);
            for (int i = 0; i < columns.length; i++) {
                final int c = columns[i];
                if (c == timestamp || row[i] == null) {
                    continue;
                }
                switch (COLUMNS.get(c).type()) {
                    case LONG, TIMESTAMP, TIMESTAMP_NS -> w.putLong(c, (Long) row[i]);
                    case DOUBLE -> w.putDouble(c, (Double) row[i]);
                    case BOOLEAN -> w.putBoolean(c, (Boolean) row[i]);
                    case SYMBOL, VARCHAR, JSON -> w.putText(c, (String) row[i]);
                    case UUID -> UuidSamples.put(w, c, (UUID) row[i]);
                    case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.put(w, c, row[i]);
                }
            }
            w.endRow();
        }
    }

    private static List<String> read(final Store store) {
        try (final TableReader r = store.reader("t")) {
            return rows(r);
        }
    }

    private static void row(final TableWriter w, final String symbol) {
        w.newRow(START);
        w.putText(1, symbol);
        w.endRow();
    }

    private static void set(final Vector vector, final int row, final Object value) {
        switch (vector.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> vector.setLong(row, value == null ? Vector.NULL_LONG : (Long) value);
            case DOUBLE -> vector.setDouble(row, value == null ? Double.NaN : (Double) value);
            case BOOLEAN -> vector.setBoolean(row, (Boolean) value);
            case UUID -> UuidSamples.set(vector, row, (UUID) value);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.set(vector, row, value);
            case SYMBOL, VARCHAR, JSON -> throw new IllegalArgumentException("text [row=" + row + ']');
        }
    }

    // column i of values: all by key where the dictionary holds the value, all as bytes, or some of each
    private static void setTexts(final Random random, final Vector vector, final int i, final Object[][] values,
            final Names dictionary) {
        final int keyedOfTen = random.nextInt(3) * 5;
        for (int r = 0; r < values.length; r++) {
            final String value = (String) values[r][i];
            final int key = dictionary.keyOf(value);
            if (key >= 0 && random.nextInt(10) < keyedOfTen) {
                vector.setSymbol(r, dictionary, key);
            } else {
                vector.setText(r, value);
            }
        }
    }

    // a page of START and value as a vector of type holds it, no key
    private static Page texts(final CdbType type, final String value) {
        final Vector ts = Vector.of(CdbType.TIMESTAMP, 1);
        ts.setLong(0, START);
        final Vector text = Vector.of(type, 1);
        if (value.startsWith("\ud800")) {
            // the three bytes an unpaired surrogate is held as; String.getBytes would replace it
            text.setText(0, new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80}, 0, 3);
        } else {
            text.setText(0, value);
        }
        return new Page(new Vector[] {ts, text}, 1);
    }

    private static Object value(final Random random, final int column) {
        return switch (COLUMNS.get(column).type()) {
            // days and hours that repeat, in any order, so that a commit meets committed rows and new partitions
            case TIMESTAMP -> START + random.nextInt(30) * HOUR_MICROS + random.nextInt(50);
            case SYMBOL -> random.nextInt(9) == 0 ? null : (random.nextBoolean() ? "a-" : "b-") + random.nextInt(60);
            case VARCHAR -> switch (random.nextInt(5)) {
                case 0 -> null;
                case 1 -> "";
                case 2 -> "\u00e9\u20ac\ud83d\ude00-" + random.nextInt(9);
                default -> "b-" + random.nextInt(400);
            };
            case LONG, TIMESTAMP_NS -> random.nextInt(5) == 0 ? null : random.nextLong();
            case DOUBLE -> random.nextInt(5) == 0 ? null : random.nextGaussian();
            case BOOLEAN -> random.nextBoolean();
            case UUID -> UuidSamples.next(random);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.next(random, COLUMNS.get(column).type());
            case JSON -> throw new IllegalArgumentException("no page takes JSON [column=" + column + ']');
        };
    }

    private static Object[][] values(final Random random, final int[] columns) {
        final int n = switch (random.nextInt(4)) {
            case 0 -> 1;
            case 1 -> Page.CAPACITY;
            default -> random.nextInt(Page.CAPACITY);
        };
        final Object[][] values = new Object[n][columns.length];
        for (final Object[] row : values) {
            for (int i = 0; i < columns.length; i++) {
                row[i] = value(random, columns[i]);
            }
        }
        return values;
    }

    /// How the table splits its rows, its designated timestamp (none is -1) and its dedup keys.
    enum Shape {

        HOUR(PartitionBy.HOUR, 0, List.of()),
        DAY(PartitionBy.DAY, 0, List.of()),
        WHOLE(PartitionBy.NONE, 0, List.of()),
        UNTIMED(PartitionBy.NONE, -1, List.of()),
        HOUR_BY_SYMBOL(PartitionBy.HOUR, 0, List.of("ts", "sym")),
        DAY_BY_TEXT_AND_FLAG(PartitionBy.DAY, 0, List.of("ts", "v", "flag"));

        private final PartitionBy by;
        private final int timestamp;
        private final List<String> keys;

        Shape(final PartitionBy by, final int timestamp, final List<String> keys) {
            this.by = by;
            this.timestamp = timestamp;
            this.keys = keys;
        }
    }

    /// A dictionary of `name-0`, `name-1` and so on, or of `name` alone when it has no count.
    private static final class Names implements SymbolDictionary {

        private final int count;
        private final String name;

        Names(final String name, final int count) {
            this.name = name;
            this.count = count;
        }

        @Override
        public int keyOf(final String value) {
            for (int key = 0; key < size(); key++) {
                if (valueOf(key).equals(value)) {
                    return key;
                }
            }
            return -1;
        }

        @Override
        public int size() {
            return Math.max(1, count);
        }

        @Override
        public String valueOf(final int key) {
            return count == 0 ? name : name + '-' + key;
        }
    }
}
