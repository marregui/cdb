package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.Retention;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// Array columns on disk: the metadata format they need, the bytes of tables without one, and their values through
/// the log, a crash, a rewrite, Parquet and a backup.
class ArrayStoreTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final int DAYS = 3;
    private static final long NOW_MICROS = DAY1 + DAYS * Retention.DAY_MICROS;
    private static final int LARGE = 100_000;
    private static final int COMMITS = 24;
    private static final int COMMIT_ROWS = 40;

    /// An `UPDATE` of another column writes that column's file anew and shares the array's two files, elements and
    /// ends, with the version before (the same inodes); an `UPDATE` of the array writes them anew.
    @Test
    void anUpdateOfAnotherColumnSharesTheArrayFiles(@TempDir final Path root) throws IOException {
        final SplittableRandom random = DestructiveSchedules.random("anUpdateOfAnotherColumnSharesTheArrayFiles");
        try (final Store store = Store.open(root)) {
            sql(store, "CREATE TABLE m (ts TIMESTAMP, n LONG, da DOUBLE[], la LONG[]) TIMESTAMP(ts) PARTITION BY DAY");
            append(store, new ArrayList<>(), random, false);
            store.checkpoint("m");
            final Path table = root.resolve("m");
            final Set<Object> numbers = inodes(table, "n.d");
            final Set<Object> elements = inodes(table, "da.d");
            final Set<Object> ends = inodes(table, "da.i");

            sql(store, "UPDATE m SET n = n + 1");
            assertThat(difference(inodes(table, "n.d"), numbers)).isNotEmpty();
            assertThat(difference(inodes(table, "da.d"), elements)).isEmpty();
            assertThat(difference(inodes(table, "da.i"), ends)).isEmpty();

            sql(store, "UPDATE m SET da = NULL");
            assertThat(difference(inodes(table, "da.i"), ends)).isNotEmpty();
        }
    }

    /// A table's metadata is in the array format only while it has an array column; before and after, and in the tables
    /// beside it, every byte is what older releases write.
    @Test
    void onlyAnArrayColumnRaisesTheFormat(@TempDir final Path root) throws IOException {
        final String plain = """
                format=2
                name=plain
                partitionBy=DAY
                timestamp=0
                ttl=0
                dedup=
                col=ts:TIMESTAMP
                col=v:LONG
                """;
        final String uuids = """
                format=5
                name=uuids
                partitionBy=DAY
                timestamp=0
                ttl=0
                dedup=
                col=ts:TIMESTAMP
                col=u:UUID
                """;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE plain (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE uuids (ts TIMESTAMP, u UUID) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE beside (ts TIMESTAMP, d DOUBLE[], l LONG[]) TIMESTAMP(ts) PARTITION BY DAY");
            assertMeta(root, "plain", plain);
            assertMeta(root, "uuids", uuids);
            assertThat(Files.readString(meta(root, "beside"))).startsWith("format=6\n")
                    .contains("col=d:DOUBLE_ARRAY\ncol=l:LONG_ARRAY\n");
            cdb.run("INSERT INTO plain VALUES (0, 7)");
            cdb.run("ALTER TABLE plain ADD COLUMN a DOUBLE[]");
            assertThat(Files.readString(meta(root, "plain"))).startsWith("format=6\n");
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("plain").longColumn("v", 8L).doubleArrayColumn("a", new double[]{1.5}).at(1L);
            }
        }
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult rows = cdb.run("SELECT a FROM plain ORDER BY ts");
            assertThat(rows.isNull(0, 0)).isTrue();
            assertThat(rows.getDoubleArray(1, 0)).containsExactly(1.5);
            cdb.run("ALTER TABLE plain DROP COLUMN a");
            assertMeta(root, "plain", plain);
            assertMeta(root, "uuids", uuids);
        }
    }

    /// Random arrays (NULL, empty, short, of 100,000 elements, with NULL elements), appended out of order, are the ones
    /// a plain list of the rows holds after each step: commits, a crash with commits still in the log, an `UPDATE`, a
    /// `DELETE`, a day kept as Parquet and attached again, and a backup.
    @Test
    void everyStepKeepsEveryArray(@TempDir final Path root) throws IOException {
        final SplittableRandom random = DestructiveSchedules.random("everyStepKeepsEveryArray");
        final List<Row> model = new ArrayList<>();
        try (final Store store = Store.open(root.resolve("store"))) {
            sql(store, "CREATE TABLE m (ts TIMESTAMP, n LONG, da DOUBLE[], la LONG[]) TIMESTAMP(ts) PARTITION BY DAY");
            for (int commit = 0; commit < COMMITS; commit++) {
                append(store, model, random, commit % 8 == 0);
                if (commit % 6 == 5) {
                    store.checkpoint("m");
                }
            }
            assertRows(store, model);

            store.applierPaused = true;
            append(store, model, random, true);
            append(store, model, random, false);
            final Path crashed = root.resolve("crashed");
            copyTree(root.resolve("store"), crashed);
            try (final Store replayed = Store.open(crashed)) {
                assertRows(replayed, model);
            }
            store.applierPaused = false;
            store.checkpoint("m");
            assertRows(store, model);

            final long updated = random.nextInt(model.size());
            sql(store, "UPDATE m SET da = NULL WHERE n < " + updated);
            model.replaceAll(row -> row.n < updated ? new Row(row.ts, row.n, null, row.longs) : row);
            sql(store, "UPDATE m SET n = n + 1000000 WHERE n >= " + updated);
            model.replaceAll(row -> row.n >= updated ? new Row(row.ts, row.n + 1_000_000L, row.doubles, row.longs)
                    : row);
            assertRows(store, model);
            final long deleted = random.nextInt(model.size() / 2);
            sql(store, "DELETE FROM m WHERE n < " + deleted);
            model.removeIf(row -> row.n < deleted);
            assertRows(store, model);

            assertThat(sql(store, "ALTER TABLE m DETACH PARTITION LIST '2026-11-02' TO PARQUET")).isEqualTo(1);
            assertRows(store, model.stream().filter(row -> day(row) != 1).toList());
            assertThat(sql(store, "ALTER TABLE m ATTACH PARTITION LIST '2026-11-02'")).isEqualTo(1);
            assertRows(store, model);

            sql(store, "BACKUP TO '" + root.resolve("backup") + "'");
        }
        for (final String copy : List.of("store", "backup")) {
            try (final Store store = Store.open(root.resolve(copy))) {
                assertRows(store, model);
            }
        }
    }

    /// Arrays written through the embedded appender read back through a query, on the same handle and after a reopen:
    /// a NULL array, an empty one and a NULL element are three different values. A column not named reads NULL, and
    /// `table_columns()` names each type as SQL writes it.
    @Test
    void theAppenderWritesWhatAQueryReads(@TempDir final Path root) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE a (ts TIMESTAMP, d DOUBLE[], l LONG[]) TIMESTAMP(ts) PARTITION BY DAY");
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("a").doubleArrayColumn("d", new double[]{1.5, Double.NaN, -0.0})
                        .longArrayColumn("l", new long[]{Long.MAX_VALUE, Long.MIN_VALUE}).at(0L);
                appender.table("a").doubleArrayColumn("d", new double[0]).longArrayColumn("l", new long[0]).at(1L);
                appender.table("a").doubleArrayColumn("d", null).longArrayColumn("l", null).at(2L);
                appender.table("a").longArrayColumn("l", new long[]{7L}).at(3L);
            }
            assertEmbedded(cdb);
            final CdbResult columns = cdb.run("SELECT \"column\", type FROM table_columns('a')");
            final List<String> types = new ArrayList<>();
            for (int row = 0; row < columns.rowCount(); row++) {
                types.add(columns.getText(row, 0) + ' ' + columns.getText(row, 1));
            }
            assertThat(types).containsExactly("ts TIMESTAMP", "d DOUBLE[]", "l LONG[]");
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertEmbedded(cdb);
        }
    }

    private static void append(final Store store, final List<Row> model, final SplittableRandom random,
            final boolean large) {
        // This test owns the only writer. The timeout bounds fixture failures.
        try (final TableWriter writer = store.writer("m", 1_000)) {
            for (int i = 0; i < COMMIT_ROWS; i++) {
                // no two rows share a timestamp, so the order of the rows is the model's alone
                final long n = model.size();
                final long ts = DAY1 + random.nextInt(DAYS) * Retention.DAY_MICROS
                        + random.nextInt(1_000) * 1_000_000L + n;
                final boolean first = large && i == 0;
                final Row row = new Row(ts, n,
                        first ? ArraySamples.of(random, CdbType.DOUBLE_ARRAY, LARGE)
                                : ArraySamples.next(random, CdbType.DOUBLE_ARRAY),
                        first ? ArraySamples.of(random, CdbType.LONG_ARRAY, LARGE)
                                : ArraySamples.next(random, CdbType.LONG_ARRAY));
                writer.newRow(ts);
                writer.putLong(1, n);
                ArraySamples.put(writer, 2, row.doubles);
                ArraySamples.put(writer, 3, row.longs);
                writer.endRow();
                model.add(row);
            }
            writer.commit();
        }
    }

    private static void assertEmbedded(final Cdb cdb) {
        final CdbResult rows = cdb.run("SELECT d, l FROM a ORDER BY ts");
        assertThat(rows.rowCount()).isEqualTo(4);
        assertThat(rows.type(0)).isEqualTo(CdbType.DOUBLE_ARRAY);
        assertThat(rows.type(1)).isEqualTo(CdbType.LONG_ARRAY);
        assertThat(rows.getDoubleArray(0, 0)).containsExactly(1.5, Double.NaN, -0.0);
        assertThat(rows.getLongArray(0, 1)).containsExactly(Long.MAX_VALUE, Long.MIN_VALUE);
        assertThat(rows.isNull(1, 0)).isFalse();
        assertThat(rows.getDoubleArray(1, 0)).isEmpty();
        assertThat(rows.getLongArray(1, 1)).isEmpty();
        assertThat(rows.isNull(2, 0)).isTrue();
        assertThat(rows.getDoubleArray(2, 0)).isNull();
        assertThat(rows.getLongArray(2, 1)).isNull();
        assertThat(rows.isNull(3, 0)).isTrue();
        assertThat(rows.getLongArray(3, 1)).containsExactly(7L);
    }

    private static void assertMeta(final Path root, final String table, final String expected) throws IOException {
        assertThat(Files.readAllBytes(meta(root, table))).containsExactly(expected.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertRows(final Store store, final List<Row> model) {
        final List<String> expected = model.stream().sorted(Comparator.comparingLong(Row::ts)).map(Row::text).toList();
        try (final TableReader reader = store.reader("m")) {
            final List<String> actual = rows(reader);
            assertThat(actual).hasSameSizeAs(expected);
            for (int i = 0; i < expected.size(); i++) {
                // a failure prints the row's number, not megabytes of elements
                assertThat(actual.get(i).equals(expected.get(i))).as("row %d of %d", i, expected.size()).isTrue();
            }
        }
    }

    private static void copyTree(final Path from, final Path to) throws IOException {
        try (final Stream<Path> paths = Files.walk(from)) {
            for (final Path path : paths.toList()) {
                Files.copy(path, to.resolve(from.relativize(path)));
            }
        }
    }

    private static long day(final Row row) {
        return (row.ts - DAY1) / Retention.DAY_MICROS;
    }

    private static Set<Object> difference(final Set<Object> all, final Set<Object> known) {
        final Set<Object> rest = new HashSet<>(all);
        rest.removeAll(known);
        return rest;
    }

    // the inodes of the files called name in every version folder of table
    private static Set<Object> inodes(final Path table, final String name) throws IOException {
        final Set<Object> inodes = new HashSet<>();
        try (final Stream<Path> paths = Files.walk(table)) {
            for (final Path path : paths.filter(p -> p.endsWith(name)).toList()) {
                inodes.add(Files.readAttributes(path, BasicFileAttributes.class).fileKey());
            }
        }
        assertThat(inodes).isNotEmpty();
        return inodes;
    }

    private static Path meta(final Path root, final String table) {
        return root.resolve(table).resolve(TableFiles.META);
    }

    // runs sql as a client's statement runs; its update count
    private static long sql(final Store store, final String sql) {
        final Plan plan = Planner.plan(Parser.parse(sql), store::def, NOW_MICROS);
        return Executor.execute((Plan.Change) plan, store, NOW_MICROS);
    }

    /// A row of the model: its arrays a `double[]` and a `long[]`, null for NULL.
    private record Row(long ts, long n, Object doubles, Object longs) {

        /// The row as [StoreRows] prints it.
        private String text() {
            return ts + "|" + n + '|' + ArraySamples.text(doubles) + '|' + ArraySamples.text(longs);
        }
    }
}
