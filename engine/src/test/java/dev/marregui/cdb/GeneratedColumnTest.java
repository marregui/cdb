package dev.marregui.cdb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Generated columns against the query they stand for: after every way a row is written, moved or rewritten, each
/// stored value is what `CAST(<lookup> AS <type>)` gives on the row's stored document.
class GeneratedColumnTest {

    private static final long SEED = Long.getLong("cdb.generated.seed", System.nanoTime());
    private static final String CONTEXT = "-Dcdb.generated.seed=" + SEED;
    private static final long DAY_MICROS = 86_400_000_000L;
    private static final int ROWS = 400;
    private static final String BY_DAY = "TIMESTAMP(ts) PARTITION BY DAY";

    @TempDir
    private Path root;

    /// INSERT with and without a column list, INSERT from a query and the embedded appender, over a partitioned table,
    /// one without partitions and one without a timestamp.
    @ParameterizedTest
    @ValueSource(strings = {BY_DAY, "TIMESTAMP(ts) PARTITION BY NONE", ""})
    void everyWriteFills(final String options) {
        final List<String> documents = documents();
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String table : List.of("listed", "bare", "copied", "embedded")) {
                GeneratedSamples.create(cdb, table, options);
            }
            insert(cdb, "listed (ts, n, doc)", documents);
            insert(cdb, "bare", documents);
            cdb.run("INSERT INTO copied (n, doc, ts) SELECT n, doc, ts FROM listed");
            if (!options.isEmpty()) {
                append(cdb, "embedded", documents);
            }
            for (final String table : List.of("listed", "bare", "copied", "embedded")) {
                assertThat(count(cdb, table)).isEqualTo(options.isEmpty() && table.equals("embedded") ? 0L : ROWS);
                GeneratedSamples.assertFilled(cdb, table, "doc", CONTEXT);
            }
            // the samples hold values of every type, so the comparison is not one of NULLs
            for (final GeneratedSamples.Column column : GeneratedSamples.COLUMNS) {
                assertThat(new HashSet<>(GeneratedSamples.values(cdb.run("SELECT " + column.name() + " FROM bare"))))
                        .as("%s [%s]", column.name(), CONTEXT).hasSizeGreaterThan(1);
            }
        }
    }

    /// An UPDATE of the document fills its columns again, in the rows it changes and in no other; one of another
    /// column leaves them.
    @ParameterizedTest
    @ValueSource(strings = {BY_DAY, "TIMESTAMP(ts) PARTITION BY NONE", ""})
    void anUpdateOfTheDocumentFillsAgain(final String options) {
        final List<String> documents = documents();
        try (final Cdb cdb = Cdb.open(root)) {
            GeneratedSamples.create(cdb, "t", options);
            insert(cdb, "t", documents);
            final List<String> others = GeneratedSamples.documents(new Random(SEED + 1), 5);
            for (int i = 0; i < others.size(); i++) {
                cdb.run("UPDATE t SET doc = " + GeneratedSamples.literal(others.get(i)) + " WHERE n % 7 = " + i);
                GeneratedSamples.assertFilled(cdb, "t", "doc", CONTEXT);
            }
            cdb.run("UPDATE t SET doc = json_set(doc, '$.v', n) WHERE n % 7 = 6 AND doc ->> 'z' IS NOT NULL");
            GeneratedSamples.assertFilled(cdb, "t", "doc", CONTEXT);
            assertThat(GeneratedSamples.values(cdb.run("SELECT l1 FROM t WHERE n = 6"))).containsExactly(6L);
            cdb.run("UPDATE t SET doc = NULL WHERE n < 20");
            GeneratedSamples.assertFilled(cdb, "t", "doc", CONTEXT);
            cdb.run("UPDATE t SET n = n + 1 WHERE n > 100");
            GeneratedSamples.assertFilled(cdb, "t", "doc", CONTEXT);
        }
    }

    /// Columns added to a table that has rows are filled in all of them, one ALTER for each or one for all, beside a
    /// plain column and the document they read added by the same statement; rows written after are filled too.
    @ParameterizedTest
    @ValueSource(strings = {BY_DAY, "TIMESTAMP(ts) PARTITION BY NONE", ""})
    void anAddedColumnFillsTheRowsThere(final String options) {
        final List<String> documents = documents();
        try (final Cdb cdb = Cdb.open(root)) {
            for (final String table : List.of("apart", "together")) {
                cdb.run("CREATE TABLE " + table + " (ts TIMESTAMP, n LONG, doc JSON) " + options);
                insert(cdb, table, documents);
            }
            final List<String> declarations = new ArrayList<>();
            for (final GeneratedSamples.Column column : GeneratedSamples.COLUMNS) {
                cdb.run("ALTER TABLE apart ADD COLUMN " + column.declaration());
                declarations.add(column.declaration());
            }
            cdb.run("ALTER TABLE together ADD COLUMN plain LONG, " + String.join(", ", declarations)
                    + ", later JSON, z LONG GENERATED ALWAYS AS (later ->> 'z') STORED");
            for (final String table : List.of("apart", "together")) {
                GeneratedSamples.assertFilled(cdb, table, "doc", CONTEXT);
                assertThat(count(cdb, table)).isEqualTo(ROWS);
                insert(cdb, table + " (ts, n, doc)", documents);
                GeneratedSamples.assertFilled(cdb, table, "doc", CONTEXT);
                assertThat(count(cdb, table)).isEqualTo(2L * ROWS);
            }
            assertThat(GeneratedSamples.values(cdb.run("SELECT count(*) FROM together WHERE plain IS NULL"
                    + " AND later IS NULL AND z IS NULL"))).containsExactly(2L * ROWS);
            cdb.run("UPDATE together SET later = '{\"z\":5}' WHERE n = 3");
            assertThat(GeneratedSamples.values(cdb.run("SELECT z FROM together WHERE n = 3")))
                    .containsExactly(5L, 5L);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            GeneratedSamples.assertFilled(cdb, "apart", "doc", CONTEXT);
            GeneratedSamples.assertFilled(cdb, "together", "doc", CONTEXT);
        }
    }

    /// A DOUBLE column goes on reading the numbers only Java writes, as in the rows it has; a cast in a query does not.
    @Test
    void aDoubleOfAJavaNumberStaysOne() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE j (doc JSON, d DOUBLE GENERATED ALWAYS AS ((doc ->> 'd')::DOUBLE) STORED)");
            cdb.run("INSERT INTO j VALUES ('{\"d\":\"1f\"}')");
            final CdbResult row = cdb.run("SELECT d, (doc ->> 'd')::DOUBLE FROM j");
            assertThat(row.getDouble(0, 0)).isEqualTo(1.0);
            assertThat(row.isNull(0, 1)).isTrue();
        }
    }

    /// A table holds arrays beside generated columns, in either order of coming, through a reopen and an UPDATE of
    /// each; an array column itself cannot be generated, in a new table or an old one.
    @Test
    void arraysStandBesideGeneratedColumns() {
        final String refused = "cannot generate an array column [column=g, type=DOUBLE[]]";
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, doc JSON, v LONG GENERATED ALWAYS AS (doc ->> 'v') STORED) "
                    + BY_DAY);
            cdb.run("INSERT INTO t VALUES (1, '{\"v\":4}')");
            cdb.run("ALTER TABLE t ADD COLUMN a DOUBLE[]");
            cdb.run("INSERT INTO t (ts, doc, a) VALUES (2, '{\"v\":5}', ARRAY[1.5, NULL])");
            assertThatThrownBy(() -> cdb.run("ALTER TABLE t ADD COLUMN g DOUBLE[]"
                    + " GENERATED ALWAYS AS (doc ->> 'v') STORED")).isInstanceOf(CdbException.class)
                    .hasMessage(refused);
            assertThatThrownBy(() -> cdb.run("CREATE TABLE u (doc JSON, g DOUBLE[]"
                    + " GENERATED ALWAYS AS (CAST(doc -> 'v' AS DOUBLE[])) STORED)")).isInstanceOf(CdbException.class)
                    .hasMessage(refused);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("INSERT INTO t (ts, doc, a) VALUES (3, '{\"v\":6}', ARRAY[2.5])");
            cdb.run("UPDATE t SET a = ARRAY[3.5] WHERE v = 4");
            cdb.run("UPDATE t SET doc = '{\"v\":7}' WHERE v = 6");
            final CdbResult rows = cdb.run("SELECT v, a FROM t ORDER BY ts");
            assertThat(List.of(rows.getLong(0, 0), rows.getLong(1, 0), rows.getLong(2, 0))).containsExactly(4L, 5L, 7L);
            assertThat(List.of(ArraySamples.at(rows, 0, 1), ArraySamples.at(rows, 1, 1), ArraySamples.at(rows, 2, 1)))
                    .containsExactly("[3.5]", "[1.5, NaN]", "[2.5]");
        }
    }

    /// An empty table takes the column and fills what comes after.
    @Test
    void anEmptyTableTakesTheColumn() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, doc JSON) " + BY_DAY);
            cdb.run("ALTER TABLE t ADD COLUMN v LONG GENERATED ALWAYS AS (doc ->> 'v') STORED");
            cdb.run("INSERT INTO t VALUES (1, '{\"v\":4}')");
            assertThat(GeneratedSamples.values(cdb.run("SELECT v FROM t"))).containsExactly(4L);
        }
    }

    /// The files of an open store, copied after its commits, open as a crash would leave them: the rows come back
    /// from the log, or from a checkpoint, with the same values.
    @Test
    void aCrashKeepsTheValues() throws Exception {
        final List<String> documents = documents();
        try (final Cdb cdb = Cdb.open(root.resolve("live"))) {
            GeneratedSamples.create(cdb, "t", BY_DAY);
            insert(cdb, "t", documents);
            append(cdb, "t", documents);
            copy(root.resolve("live"), root.resolve("crashed"));
        }
        for (final String store : List.of("crashed", "live")) {
            try (final Cdb cdb = Cdb.open(root.resolve(store))) {
                assertThat(count(cdb, "t")).as(store).isEqualTo(2L * ROWS);
                GeneratedSamples.assertFilled(cdb, "t", "doc", store + ' ' + CONTEXT);
            }
        }
    }

    /// A generated deduplication key decides which row a later one replaces, within a commit and across commits.
    @ParameterizedTest
    @ValueSource(strings = {"SYMBOL", "LONG", "VARCHAR"})
    void aGeneratedKeyDeduplicates(final String type) {
        final Random random = new Random(SEED);
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG, doc JSON, k " + type
                    + " GENERATED ALWAYS AS (doc ->> 'k') STORED, w LONG GENERATED ALWAYS AS (doc ->> 'w') STORED) "
                    + BY_DAY + " DEDUP UPSERT KEYS(ts, k)");
            final Set<String> keys = new HashSet<>();
            int written = 0;
            for (int commit = 0; commit < 20; commit++) {
                final StringBuilder sql = new StringBuilder("INSERT INTO t VALUES ");
                for (int row = 0; row < 20; row++) {
                    final int ts = random.nextInt(10);
                    final int key = random.nextInt(5);
                    keys.add(ts + "|" + key);
                    sql.append(row == 0 ? "(" : ", (").append(ts).append(", ").append(written)
                            .append(", '{\"k\":\"").append(key).append("\",\"w\":").append(written++).append("}')");
                }
                cdb.run(sql.toString());
            }
            assertThat(count(cdb, "t")).as(CONTEXT).isEqualTo(keys.size());
            assertThat(GeneratedSamples.values(cdb.run("SELECT w FROM t ORDER BY n"))).as(CONTEXT)
                    .isEqualTo(GeneratedSamples.values(cdb.run("SELECT n FROM t ORDER BY n")));
            assertThat(GeneratedSamples.values(cdb.run("SELECT k::VARCHAR FROM t"))).as(CONTEXT)
                    .isEqualTo(GeneratedSamples.values(cdb.run("SELECT doc ->> 'k' FROM t")));
            assertThat(GeneratedSamples.values(cdb.run("SELECT max(n) FROM t"))).containsExactly(written - 1L);
        }
    }

    /// The samples written twice under a deduplicating table keep their values.
    @Test
    void aDeduplicatingWriteFills() {
        final List<String> documents = documents();
        try (final Cdb cdb = Cdb.open(root)) {
            GeneratedSamples.create(cdb, "t", BY_DAY + " DEDUP UPSERT KEYS(ts, n)");
            insert(cdb, "t", documents);
            insert(cdb, "t", documents.reversed());
            assertThat(count(cdb, "t")).isEqualTo(ROWS);
            GeneratedSamples.assertFilled(cdb, "t", "doc", CONTEXT);
        }
    }

    /// A backup opens with the same values and still fills, and so does a partition detached in either format and
    /// attached again.
    @ParameterizedTest
    @ValueSource(strings = {"", " TO PARQUET"})
    void survivesBackupDetachAndAttach(final String format) {
        final List<String> documents = documents();
        final Path backup = root.resolve("backup");
        try (final Cdb cdb = Cdb.open(root.resolve("live"))) {
            GeneratedSamples.create(cdb, "t", BY_DAY);
            insert(cdb, "t", documents);
            final String everything = "SELECT * FROM t ORDER BY n";
            final List<String> before = text(cdb.run(everything));
            assertThat(cdb.run("ALTER TABLE t DETACH PARTITION LIST '1970-01-01'" + format).updateCount()).isOne();
            assertThat(count(cdb, "t")).isLessThan(ROWS);
            GeneratedSamples.assertFilled(cdb, "t", "doc", CONTEXT);
            cdb.run("BACKUP TO '" + backup + '\'');
            assertThat(cdb.run("ALTER TABLE t ATTACH PARTITION LIST '1970-01-01'").updateCount()).isOne();
            GeneratedSamples.assertFilled(cdb, "t", "doc", CONTEXT);
            assertThat(text(cdb.run(everything))).as(CONTEXT).isEqualTo(before);
        }
        try (final Cdb cdb = Cdb.open(backup)) {
            GeneratedSamples.assertFilled(cdb, "t", "doc", CONTEXT);
            cdb.run("ALTER TABLE t ATTACH PARTITION LIST '1970-01-01'");
            insert(cdb, "t", documents);
            assertThat(count(cdb, "t")).isEqualTo(2L * ROWS);
            GeneratedSamples.assertFilled(cdb, "t", "doc", CONTEXT);
        }
    }

    /// A renamed document keeps its columns, which fill from it under its new name, after a reopen too; a renamed
    /// generated column keeps filling, and a dropped one leaves the document free to go.
    @Test
    void aRenameCarriesOver() {
        final List<String> documents = documents();
        try (final Cdb cdb = Cdb.open(root)) {
            GeneratedSamples.create(cdb, "t", BY_DAY);
            insert(cdb, "t", documents);
            cdb.run("ALTER TABLE t RENAME COLUMN doc TO body");
            GeneratedSamples.assertFilled(cdb, "t", "body", CONTEXT);
            insert(cdb, "t", documents);
            GeneratedSamples.assertFilled(cdb, "t", "body", CONTEXT);
        }
        try (final Cdb cdb = Cdb.open(root)) {
            insert(cdb, "t", documents);
            assertThat(count(cdb, "t")).isEqualTo(3L * ROWS);
            GeneratedSamples.assertFilled(cdb, "t", "body", CONTEXT);
            cdb.run("UPDATE t SET body = '{\"v\":\"77\"}' WHERE n = 1");
            GeneratedSamples.assertFilled(cdb, "t", "body", CONTEXT);
            cdb.run("ALTER TABLE t RENAME COLUMN l1 TO total");
            cdb.run("INSERT INTO t (ts, n, body) VALUES (5, 5000, '{\"v\":12}')");
            assertThat(GeneratedSamples.values(cdb.run("SELECT total FROM t WHERE n = 5000"))).containsExactly(12L);
            for (final GeneratedSamples.Column column : GeneratedSamples.COLUMNS) {
                cdb.run("ALTER TABLE t DROP COLUMN " + (column.name().equals("l1") ? "total" : column.name()));
            }
            cdb.run("ALTER TABLE t DROP COLUMN body");
            assertThat(count(cdb, "t")).isEqualTo(3L * ROWS + 1L);
        }
    }

    /// A filter on a generated column selects in the scan as on any column, which the lookup it stands for does not.
    @Test
    void aFilterSelectsInTheScan() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, doc JSON, v LONG GENERATED ALWAYS AS (doc ->> 'v') STORED) "
                    + BY_DAY);
            assertThat(cdb.explain("SELECT ts FROM t WHERE v = 3")).contains("terms [$2 = 3]")
                    .contains("selects on [v]");
            assertThat(cdb.explain("SELECT ts FROM t WHERE (doc ->> 'v')::LONG = 3")).doesNotContain("[$2");
        }
    }

    private static List<String> documents() {
        System.out.println("GeneratedColumnTest seed: " + CONTEXT);
        final List<String> documents = GeneratedSamples.documents(new Random(SEED), ROWS - 4);
        // a NULL document and ones that are no object
        documents.add(null);
        documents.add("null");
        documents.add("[1,{\"v\":2}]");
        documents.add("\"v\"");
        return documents;
    }

    // four days, so that a day detached is not the newest
    private static long micros(final int n) {
        return n % 4 * DAY_MICROS + n;
    }

    private static void insert(final Cdb cdb, final String target, final List<String> documents) {
        final StringBuilder sql = new StringBuilder("INSERT INTO ").append(target).append(" VALUES ");
        for (int n = 0; n < documents.size(); n++) {
            sql.append(n == 0 ? "(" : ", (").append(micros(n)).append(", ").append(n).append(", ")
                    .append(GeneratedSamples.literal(documents.get(n))).append(')');
        }
        cdb.run(sql.toString());
    }

    private static void append(final Cdb cdb, final String table, final List<String> documents) {
        try (final CdbAppender appender = cdb.appender()) {
            for (int n = 0; n < documents.size(); n++) {
                appender.table(table).longColumn("n", n);
                if (documents.get(n) != null) {
                    appender.stringColumn("doc", documents.get(n));
                }
                appender.at(micros(n));
            }
        }
    }

    private static long count(final Cdb cdb, final String table) {
        return cdb.run("SELECT count(*) FROM " + table).getLong(0, 0);
    }

    // every row, its values as text
    private static List<String> text(final CdbResult result) {
        final List<String> rows = new ArrayList<>();
        for (int row = 0; row < result.rowCount(); row++) {
            final StringBuilder line = new StringBuilder();
            for (int column = 0; column < result.columnCount(); column++) {
                line.append('|').append(result.isNull(row, column) ? null : switch (result.type(column)) {
                    case BOOLEAN -> Boolean.toString(result.getBoolean(row, column));
                    case LONG, TIMESTAMP, TIMESTAMP_NS -> Long.toString(result.getLong(row, column));
                    case DOUBLE -> Double.toString(result.getDouble(row, column));
                    case SYMBOL, VARCHAR, JSON -> result.getText(row, column);
                    case DOUBLE_ARRAY, LONG_ARRAY, BINARY ->
                            throw new IllegalArgumentException("no column of arrays or of BINARY is generated");
                    case UUID -> result.getUuid(row, column).toString();
                });
            }
            rows.add(line.toString());
        }
        return rows;
    }

    private static void copy(final Path from, final Path to) throws IOException {
        final List<Path> paths;
        try (final Stream<Path> walk = Files.walk(from)) {
            paths = walk.toList();
        }
        for (final Path path : paths) {
            Files.copy(path, to.resolve(from.relativize(path)));
        }
    }
}
