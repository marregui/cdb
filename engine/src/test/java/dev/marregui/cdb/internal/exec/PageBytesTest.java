package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;

/// Texts and arrays of 32,000 bytes through every operator that fills pages: a page ends at the first row that takes
/// their bytes to `Page.TEXT_BYTES`, and the answer is the one-thread answer, value for value.
class PageBytesTest {

    private static final long DAY_MICROS = 86_400_000_000L;
    private static final long START_MICROS = 1_793_491_200_000_000L;
    private static final long NOW_MICROS = START_MICROS + 10 * DAY_MICROS;
    private static final long WAIT_MILLIS = 1_000L;
    private static final int TEXT_CHARS = 32_000;
    // six pages of one text column, over three partitions
    private static final int ROWS = 200;
    private static final int FEW_ROWS = 4;
    private static final int MID_ELEMENTS = 300;
    private static final int DOCS = 4;
    private static final int ELEMENTS = 40;
    private static final int LONG_ELEMENTS = 1_500;

    @TempDir
    static Path root;

    private static Store store;
    private static String[] mid;
    private static String[] longer;
    private static QueryPool one;
    private static QueryPool many;

    /// Writes `t`, `few` with rows of the same shape, `docs`, whose arrays hold long texts, `mid`, whose arrays hold
    /// short ones, `long`, of the same shape and longer than a page's bound, `wide`, whose middle text is longer than
    /// that bound, and `arrays`, whose arrays take the bytes of the texts of `t`.
    @BeforeAll
    static void writeTables() {
        one = QueryPool.of(1);
        many = QueryPool.of(11);
        store = Store.open(root);
        write("t", ROWS);
        write("few", FEW_ROWS);
        writeArrays();
        mid = docs("mid", 2, MID_ELEMENTS);
        longer = docs("long", 2, LONG_ELEMENTS);
        store.create(new TableDef("docs", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("doc", CdbType.JSON)), 0, PartitionBy.DAY, List.of(), 0L), false);
        try (final TableWriter writer = store.writer("docs", WAIT_MILLIS)) {
            for (int d = 0; d < DOCS; d++) {
                final StringBuilder doc = new StringBuilder("[");
                for (int e = 0; e < ELEMENTS; e++) {
                    doc.append(e == 0 ? "" : ",").append("{\"a\":\"").append(text(d * ELEMENTS + e)).append("\"}");
                }
                writer.newRow(START_MICROS + d);
                writer.putText(1, doc.append(']').toString());
                writer.endRow();
            }
            writer.commit();
        }
        store.create(new TableDef("wide", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("s", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0L), false);
        try (final TableWriter writer = store.writer("wide", WAIT_MILLIS)) {
            for (int r = 0; r < 3; r++) {
                writer.newRow(START_MICROS + r);
                writer.putText(1, r == 1 ? "w".repeat(Page.TEXT_BYTES + 1) : "short");
                writer.endRow();
            }
            writer.commit();
        }
    }

    /// Closes the pools and the store.
    @AfterAll
    static void close() {
        many.close();
        one.close();
        store.close();
    }

    /// Each operator's answer comes in more than one page, none past the bound by more than its last row, at one
    /// thread and at eleven, and both answers are the same.
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT * FROM t",
        "SELECT s FROM t WHERE n > 20",
        "SELECT s FROM t WHERE n % 3 <> 0",
        "SELECT s FROM t WHERE n % 100 < 99 AND length(s) > 5",
        "SELECT s, v FROM t LIMIT 10, 150",
        "SELECT s FROM t LIMIT -120",
        "SELECT s FROM (SELECT * FROM t ORDER BY n DESC) LIMIT 3, 120",
        "SELECT * FROM t ORDER BY n DESC LIMIT 150",
        "SELECT * FROM t WHERE n > 20 ORDER BY n",
        "SELECT * FROM t ORDER BY k, n",
        "SELECT s FROM t ORDER BY s DESC",
        "SELECT s FROM t ORDER BY s LIMIT 150",
        "SELECT s, count() c FROM t GROUP BY s",
        "SELECT n, max(s) m FROM t GROUP BY n",
        "SELECT s, count() c FROM t WHERE n % 100 < 99 GROUP BY s",
        "SELECT ts, s, count() c FROM t SAMPLE BY 1d",
        "SELECT ts, last(s) l FROM t SAMPLE BY 1m",
        "SELECT * FROM t LATEST ON ts PARTITION BY s",
        "SELECT * FROM t LATEST ON ts PARTITION BY n",
        "SELECT e.value FROM docs d CROSS JOIN json_each(d.doc) e",
        "SELECT e.a FROM docs d CROSS JOIN json_each(d.doc COLUMNS(a VARCHAR)) e",
        "SELECT x.s, y.n FROM t x JOIN t y ON x.n = y.n",
        "SELECT x.n, y.s FROM few x JOIN t y ON x.k = y.k",
        "SELECT x.s, y.s z FROM t x LEFT JOIN few y ON x.n = y.n",
        "SELECT x.n, y.s FROM few x JOIN t y ON x.n < y.n",
        "SELECT x.s, y.n FROM few x JOIN t y ON x.n < y.n",
        "SELECT x.s, y.s z FROM t x LEFT JOIN few y ON x.n < y.n",
        "SELECT x.s, y.s z FROM t x ASOF JOIN few y ON (k)",
        "SELECT DISTINCT s FROM t",
        "SELECT s FROM t UNION ALL SELECT v FROM t",
        "SELECT s FROM t EXCEPT SELECT s FROM few",
        "SELECT s, row_number() OVER (ORDER BY n DESC) r FROM t",
        "SELECT a FROM arrays",
        "SELECT a, c FROM arrays WHERE n % 3 <> 0",
        "SELECT a FROM arrays WHERE n % 100 < 99 AND a[1] >= 0",
        "SELECT c FROM arrays LIMIT 10, 150",
        "SELECT * FROM arrays ORDER BY n DESC",
        "SELECT * FROM arrays ORDER BY n DESC LIMIT 150",
        "SELECT ts, last(a) l FROM arrays SAMPLE BY 1m",
        "SELECT * FROM arrays LATEST ON ts PARTITION BY n",
        "SELECT x.n, y.a FROM few x JOIN arrays y ON x.k = y.k",
        "SELECT x.n, y.a FROM few x JOIN arrays y ON x.n < y.n",
        "SELECT x.a, y.n FROM arrays x ASOF JOIN few y ON (k)",
        "SELECT a FROM arrays UNION ALL SELECT a FROM arrays",
        "SELECT a + a b FROM arrays"
    })
    void aPageEndsAtItsBytes(final String sql) {
        final Bounded serial = new Bounded(cursor(sql, one));
        final ParallelRows.Answer expected = ParallelRows.drain(serial);
        assertThat(serial.pages).as("more rows than fit one page: %s", sql).isGreaterThan(1);
        assertThat(ParallelRows.drain(new Bounded(cursor(sql, many))).differenceFrom(expected, false)).as(sql)
                .isNull();
    }

    /// Every row a scan reads comes once, in order, with the text written, whichever page it lands in.
    @Test
    void aScanLosesNoRowBetweenPages() {
        final List<String> read = new ArrayList<>();
        try (final Cursor rows = cursor("SELECT s FROM t", many)) {
            for (Page page = rows.next(); page != null; page = rows.next()) {
                for (int r = 0; r < page.size; r++) {
                    read.add(page.columns[0].textAt(r));
                }
            }
        }
        final List<String> written = new ArrayList<>();
        for (int r = 0; r < ROWS; r++) {
            written.add(text(r));
        }
        assertThat(read.equals(written)).as("the texts written, in order").isTrue();
    }

    /// A column the query does not read does not count: rows with long texts elsewhere still fill one page a partition.
    @Test
    void anUnreadTextDoesNotCount() {
        final Bounded rows = new Bounded(cursor("SELECT n FROM t WHERE n >= 0", one));
        assertThat(ParallelRows.drain(rows).rows()).isEqualTo(ROWS);
        assertThat(rows.pages).as("pages, at most one a partition").isLessThanOrEqualTo(3);
    }

    /// A text longer than the bound passes, as the last row of its page.
    @Test
    void aTextLongerThanTheBoundPasses() {
        final Bounded rows = new Bounded(cursor("SELECT s FROM wide", one));
        assertThat(ParallelRows.drain(rows).rows()).isEqualTo(3);
        assertThat(rows.pages).isEqualTo(2);
    }

    /// The rows of a document longer than the bound share it: a page closes at its row count, or at the copy of the
    /// next document, and holds each document once, at any count of threads.
    @Test
    void aLongDocumentIsCopiedOnceAPage() {
        for (final QueryPool pool : List.of(one, many)) {
            final Shared rows = Shared.of(cursor("SELECT d.doc u, e.value v FROM long d CROSS JOIN json_each(d.doc) e",
                    pool), longer, LONG_ELEMENTS);
            assertThat(rows.pages()).as("pages of up to 1,024 rows").isLessThanOrEqualTo(6);
            // two documents of 1.2 MB, a page's texts, and the room a growing array leaves
            assertThat(rows.mostHeapBytes()).as("the largest page").isLessThan(8L * Page.TEXT_BYTES);
        }
    }

    /// A filter that leaves rows out and a `LIMIT` that starts within a page copy the rows they keep: these share the
    /// document as before, so they come in few pages, each with its document once.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            WHERE e.pos % 3 <> 0      | 3 | 0 | 3000
            WHERE e.pos % 2 <> 0      | 2 | 0 | 3000
            WHERE e.pos % 700 = 7     | -700 | 0 | 3000
            LIMIT 1, 2900             | 0 | 1 | 2900
            """)
    void keptRowsShareALongDocument(final String clause, final int left, final int from, final int to) {
        final String sql = "SELECT d.doc u, e.value v FROM long d CROSS JOIN json_each(d.doc) e " + clause;
        final List<Integer> expected = new ArrayList<>();
        for (int r = from; r < to; r++) {
            final int element = r % LONG_ELEMENTS;
            if (left == 0 || (left < 0 ? element % -left == 7 : element % left != 0)) {
                expected.add(r);
            }
        }
        for (final QueryPool pool : List.of(one, many)) {
            final List<Integer> read = new ArrayList<>();
            int pages = 0;
            try (final Cursor rows = cursor(sql, pool)) {
                for (Page page = rows.next(); page != null; page = rows.next()) {
                    pages++;
                    assertThat(page.heapBytes()).as("page %d", pages).isLessThan(8L * Page.TEXT_BYTES);
                    long documents = 1L;
                    for (int r = 0; r < page.size; r++) {
                        documents += r > 0 && !page.columns[0].textEquals(r, page.columns[0].textAt(r - 1)) ? 1 : 0;
                        final int row = Integer.parseInt(page.columns[1].textAt(r).substring(1, 6));
                        assertThat(page.columns[0].textEquals(r, longer[row / LONG_ELEMENTS])).as("doc %d", row)
                                .isTrue();
                        read.add(row);
                    }
                    // each document once, the values, and some 20 KiB for the numbers of both columns
                    assertThat(page.usedBytes()).as("bytes of page %d", pages)
                            .isLessThan(documents * longer[0].length() + Page.TEXT_BYTES + (32L << 10));
                }
            }
            assertThat(read).isEqualTo(expected);
            assertThat(pages).as("pages: %s", sql).isLessThanOrEqualTo(8);
        }
    }

    /// The rows copied from a page filled again are its new ones, though they share bytes where the old ones lay.
    @Test
    void aPageFilledAgainIsReadAnew() {
        final List<Field> fields = List.of(new Field("s", CdbType.VARCHAR));
        final Page in = Page.allocate(fields);
        final RowsPacker packer = new RowsPacker(fields);
        for (final String text : List.of("old", "new")) {
            in.clear();
            in.columns[0].setText(0, text);
            in.columns[0].copy(in.columns[0], 0, 1);
            in.size = 2;
            packer.read(in);
            assertThat(packer.append("old".equals(text) ? 0 : 1, 1)).isEqualTo(1);
        }
        final Page out = packer.flush();
        assertThat(List.of(out.columns[0].textAt(0), out.columns[0].textAt(1))).containsExactly("old", "new");
    }

    /// A text its rows share is left out of a page's size until the next input page comes: a page that holds more than
    /// its bytes of it is full then, before a row of the new page.
    @Test
    void theNextInputPageEndsAPageOfOneLongText() {
        final List<Field> fields = List.of(new Field("s", CdbType.VARCHAR));
        final RowsPacker packer = new RowsPacker(fields);
        final Page in = Page.allocate(fields);
        in.columns[0].setText(0, "d".repeat(Page.TEXT_BYTES + 1));
        in.columns[0].copy(in.columns[0], 0, 1);
        in.size = 2;
        assertThat(packer.read(in)).isFalse();
        assertThat(packer.append(0, 2)).isEqualTo(2);
        assertThat(packer.full()).isNull();
        final Page next = Page.allocate(fields);
        next.columns[0].setText(0, "short");
        next.size = 1;
        assertThat(packer.read(next)).isTrue();
        assertThat(packer.full().size).isEqualTo(2);
        assertThat(packer.append(0, 1)).isEqualTo(1);
        assertThat(packer.flush().columns[0].textAt(0)).isEqualTo("short");
    }

    /// A function of a document that `json_each` repeats writes its answer once per document, not once per row.
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT lower(d.doc) u, e.value v FROM mid d CROSS JOIN json_each(d.doc) e",
        "SELECT replace(d.doc, '#', '') u, e.value v FROM mid d CROSS JOIN json_each(d.doc) e",
        "SELECT u, v FROM (SELECT lower(d.doc) u, e.value v FROM mid d CROSS JOIN json_each(d.doc) e) "
                + "WHERE length(u) > 5"
    })
    void aFunctionOfASharedDocumentIsWrittenOnce(final String sql) {
        assertThat(Shared.of(cursor(sql, one), mid, MID_ELEMENTS).mostHeapBytes()).as("the largest page")
                .isLessThan(8L * Page.TEXT_BYTES);
    }

    /// A nested loop holds one left text at a time beside the right's rows: a text of three quarters of the query's
    /// memory joins, where two would be refused.
    @Test
    void aNestedLoopHoldsOneLeftTextAtATime() {
        final int chars = 6 << 20;
        store.create(new TableDef("huge", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("n", CdbType.LONG),
                new ColumnDef("s", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0L), false);
        try (final TableWriter writer = store.writer("huge", WAIT_MILLIS)) {
            for (int r = 0; r < 3; r++) {
                writer.newRow(START_MICROS + r);
                writer.putLong(1, r);
                writer.putText(2, r + "h".repeat(chars));
                writer.endRow();
            }
            writer.commit();
        }
        final long rows = QueryMemory.scoped(new QueryMemory.Budget(8L << 20), () -> ParallelRows.drain(
                cursor("SELECT x.s, y.n FROM huge x JOIN few y ON x.n < y.n", one)).rows());
        assertThat(rows).isEqualTo(3L + 2L + 1L);
    }

    /// An `UPDATE` of some rows of each page, reading long texts, changes those rows and no others.
    @Test
    void anUpdateReadsEveryRowItChanges() {
        write("u", ROWS);
        final String sql = "UPDATE u SET v = s WHERE n % 3 = 0";
        assertThat(Executor.execute((Plan.Change) ParallelRows.plan(store, sql, NOW_MICROS), store, NOW_MICROS))
                .isEqualTo((ROWS + 2) / 3);
        final ParallelRows.Answer expected = ParallelRows.drain(
                cursor("SELECT CASE WHEN n % 3 = 0 THEN s ELSE v END v, s FROM t", one));
        assertThat(ParallelRows.drain(cursor("SELECT v, s FROM u", one)).differenceFrom(expected, false)).isNull();
    }

    /// The lines of an `EXPLAIN` over a query with long texts in it end their pages the same way.
    @Test
    void explainLinesEndAPageAtTheirBytes() {
        final StringBuilder sql = new StringBuilder("EXPLAIN ");
        for (int i = 0; i < 80; i++) {
            sql.append(i == 0 ? "" : " UNION ALL ").append("SELECT n FROM t WHERE v = '").append(text(i)).append('\'');
        }
        final Bounded rows = new Bounded(cursor(sql.toString(), one));
        assertThat(ParallelRows.drain(rows).rows()).isGreaterThan(80);
        assertThat(rows.pages).isGreaterThan(1);
    }

    private static Cursor cursor(final String sql, final QueryPool pool) {
        final Plan plan = ParallelRows.plan(store, sql, NOW_MICROS);
        return Executor.open(plan, store, NOW_MICROS, new QueryContext(null, pool));
    }

    // documents that are arrays of texts of 800 characters, no two the same
    private static String[] docs(final String table, final int docs, final int elements) {
        final String[] written = new String[docs];
        store.create(new TableDef(table, List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("doc", CdbType.JSON)), 0, PartitionBy.DAY, List.of(), 0L), false);
        try (final TableWriter writer = store.writer(table, WAIT_MILLIS)) {
            for (int d = 0; d < docs; d++) {
                final StringBuilder doc = new StringBuilder("[");
                for (int e = 0; e < elements; e++) {
                    doc.append(e == 0 ? "" : ",").append('"').append(text(d * elements + e), 0, 800).append('"');
                }
                writer.newRow(START_MICROS + d);
                written[d] = doc.append(']').toString();
                writer.putText(1, written[d]);
                writer.endRow();
            }
            writer.commit();
        }
        return written;
    }

    // a text of its own for each i, ordered as i is
    private static String text(final int i) {
        return String.format("%05d", i) + "x".repeat(TEXT_CHARS - 5);
    }

    // rows as write's, with an array of each type whose first elements tell the row
    private static void writeArrays() {
        store.create(new TableDef("arrays", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("n", CdbType.LONG),
                new ColumnDef("k", CdbType.SYMBOL),
                new ColumnDef("a", CdbType.DOUBLE_ARRAY),
                new ColumnDef("c", CdbType.LONG_ARRAY)), 0, PartitionBy.DAY, List.of(), 0L), false);
        try (final TableWriter writer = store.writer("arrays", WAIT_MILLIS)) {
            for (int r = 0; r < ROWS; r++) {
                final double[] doubles = new double[TEXT_CHARS / Double.BYTES];
                final long[] longs = new long[TEXT_CHARS / Long.BYTES];
                doubles[0] = r;
                longs[0] = -r;
                writer.newRow(START_MICROS + r * (3 * DAY_MICROS / ROWS));
                writer.putLong(1, r);
                writer.putText(2, "k" + r % 2);
                writer.putDoubleArray(3, doubles);
                writer.putLongArray(4, longs);
                writer.endRow();
            }
            writer.commit();
        }
    }

    private static void write(final String table, final int rows) {
        store.create(new TableDef(table, List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("n", CdbType.LONG),
                new ColumnDef("k", CdbType.SYMBOL),
                new ColumnDef("s", CdbType.VARCHAR),
                new ColumnDef("v", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0L), false);
        try (final TableWriter writer = store.writer(table, WAIT_MILLIS)) {
            for (int r = 0; r < rows; r++) {
                writer.newRow(START_MICROS + r * (3 * DAY_MICROS / rows));
                writer.putLong(1, r);
                writer.putText(2, "k" + r % 2);
                writer.putText(3, text(r));
                writer.putText(4, "v" + r);
                writer.endRow();
            }
            writer.commit();
        }
    }

    /// The rows of a cursor, each page held to the bound as it passes: its texts and arrays without the last
    /// row's are under it.
    private static final class Bounded implements Cursor {

        private final Cursor rows;
        private int pages;

        Bounded(final Cursor rows) {
            this.rows = rows;
        }

        @Override
        public void close() {
            rows.close();
        }

        @Override
        public List<Field> fields() {
            return rows.fields();
        }

        @Override
        public Page next() {
            final Page page = rows.next();
            if (page != null) {
                pages++;
                long bytes = 0L;
                for (int r = 0; r < page.size - 1; r++) {
                    for (int c = 0; c < page.columns.length; c++) {
                        // every text here is one byte a character
                        final CdbType type = fields().get(c).type();
                        final String text = type.isText() ? page.columns[c].textAt(r) : null;
                        bytes += text == null ? 0 : text.length();
                        bytes += type.isArray() ? 8L * Math.max(0, page.columns[c].arrayLength(r)) : 0L;
                    }
                }
                assertThat(bytes).as("bytes before the last row of page %d", pages).isLessThan(Page.TEXT_BYTES);
            }
            return page;
        }
    }

    /// What passed of a cursor over documents and their elements: how many pages, and the heap of the largest.
    private record Shared(int pages, long mostHeapBytes) {

        // closes the rows, having checked that each document stands beside each of its elements, in order
        static Shared of(final Cursor rows, final String[] docs, final int elements) {
            int pages = 0;
            int row = 0;
            long most = 0L;
            try (rows) {
                for (Page page = rows.next(); page != null; page = rows.next()) {
                    pages++;
                    most = Math.max(most, page.heapBytes());
                    for (int r = 0; r < page.size; r++, row++) {
                        final String value = '"' + text(row).substring(0, 800) + '"';
                        assertThat(page.columns[0].textEquals(r, docs[row / elements])).as("doc %d", row).isTrue();
                        assertThat(page.columns[1].textEquals(r, value)).as("value %d", row).isTrue();
                    }
                }
            }
            assertThat(row).as("rows").isEqualTo(docs.length * elements);
            return new Shared(pages, most);
        }
    }
}
