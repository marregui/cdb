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
import dev.marregui.cdb.internal.store.schema.PartitionAction;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// BINARY columns on disk: the metadata format they need, the bytes of tables without one, and their values through
/// the log, a crash, a rewrite and a backup.
class BinaryStoreTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final int DAYS = 3;
    private static final long NOW_MICROS = DAY1 + DAYS * Retention.DAY_MICROS;
    private static final int LARGE = 1_500_000;
    private static final int COMMITS = 24;
    private static final int COMMIT_ROWS = 40;

    /// An `UPDATE` of another column writes that column's file anew and shares the BINARY column's two files, bytes
    /// and ends, with the version before (the same inodes); an `UPDATE` of the BINARY column writes them anew.
    @Test
    void anUpdateOfAnotherColumnSharesTheBinaryFiles(@TempDir final Path root) throws IOException {
        final SplittableRandom random = DestructiveSchedules.random("anUpdateOfAnotherColumnSharesTheBinaryFiles");
        try (final Store store = Store.open(root)) {
            sql(store, "CREATE TABLE m (ts TIMESTAMP, n LONG, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
            append(store, new ArrayList<>(), random, false);
            store.checkpoint("m");
            final Path table = root.resolve("m");
            final Set<Object> numbers = inodes(table, "n.d");
            final Set<Object> bytes = inodes(table, "b.d");
            final Set<Object> ends = inodes(table, "b.i");

            sql(store, "UPDATE m SET n = n + 1");
            assertThat(difference(inodes(table, "n.d"), numbers)).isNotEmpty();
            assertThat(difference(inodes(table, "b.d"), bytes)).isEmpty();
            assertThat(difference(inodes(table, "b.i"), ends)).isEmpty();

            sql(store, "UPDATE m SET b = NULL");
            assertThat(difference(inodes(table, "b.i"), ends)).isNotEmpty();
        }
    }

    /// A table's metadata is in the BINARY format only while it has a BINARY column; before and after, and in the
    /// tables beside it, an array one among them, every byte is what older releases write.
    @Test
    void onlyABinaryColumnRaisesTheFormat(@TempDir final Path root) throws IOException {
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
        final String arrays = """
                format=6
                name=arrays
                partitionBy=DAY
                timestamp=0
                ttl=0
                dedup=
                col=ts:TIMESTAMP
                col=d:DOUBLE_ARRAY
                """;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE plain (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE arrays (ts TIMESTAMP, d DOUBLE[]) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE beside (ts TIMESTAMP, d DOUBLE[], b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
            assertMeta(root, "plain", plain);
            assertMeta(root, "arrays", arrays);
            assertThat(Files.readString(meta(root, "beside"))).startsWith("format=8\n")
                    .contains("col=d:DOUBLE_ARRAY\ncol=b:BINARY\n");
            cdb.run("INSERT INTO plain VALUES (0, 7)");
            cdb.run("ALTER TABLE plain ADD COLUMN b BYTEA");
            assertThat(Files.readString(meta(root, "plain"))).startsWith("format=8\n");
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("plain").longColumn("v", 8L).binaryColumn("b", new byte[]{0, -1}).at(1L);
            }
        }
        try (final Cdb cdb = Cdb.open(root)) {
            final CdbResult rows = cdb.run("SELECT b FROM plain ORDER BY ts");
            assertThat(rows.isNull(0, 0)).isTrue();
            assertThat(rows.getBinary(1, 0)).containsExactly(0, -1);
            cdb.run("ALTER TABLE plain DROP COLUMN b");
            assertMeta(root, "plain", plain);
            assertMeta(root, "arrays", arrays);
        }
    }

    /// Random values (NULL, empty, short, of 1.5 million bytes), appended out of order, are the ones a plain list of
    /// the rows holds after each step: commits, a crash with commits still in the log, an `UPDATE`, a `DELETE`, two
    /// days kept as Parquet and attached again, and a backup.
    @Test
    void everyStepKeepsEveryValue(@TempDir final Path root) throws IOException {
        final SplittableRandom random = DestructiveSchedules.random("everyStepKeepsEveryValue");
        final List<Row> model = new ArrayList<>();
        try (final Store store = Store.open(root.resolve("store"))) {
            sql(store, "CREATE TABLE m (ts TIMESTAMP, n LONG, b BINARY) TIMESTAMP(ts) PARTITION BY DAY");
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
            sql(store, "UPDATE m SET b = '\\x00ff'::BINARY WHERE n < " + updated);
            model.replaceAll(row -> row.n < updated ? new Row(row.ts, row.n, new byte[]{0, -1}) : row);
            sql(store, "UPDATE m SET n = n + 1000000 WHERE n >= " + updated);
            model.replaceAll(row -> row.n >= updated ? new Row(row.ts, row.n + 1_000_000L, row.bytes) : row);
            assertRows(store, model);
            final long deleted = random.nextInt(model.size() / 2);
            sql(store, "DELETE FROM m WHERE n < " + deleted);
            model.removeIf(row -> row.n < deleted);
            assertRows(store, model);

            final long[] days = {DAY1, DAY1 + Retention.DAY_MICROS};
            final long rest = days[1] + Retention.DAY_MICROS;
            changeMembership(store, PartitionAction.DETACH_PARQUET, days);
            assertRows(store, model.stream().filter(row -> row.ts >= rest).toList());
            changeMembership(store, PartitionAction.ATTACH, days);
            assertRows(store, model);

            sql(store, "BACKUP TO '" + root.resolve("backup") + "'");
        }
        for (final String copy : List.of("store", "backup")) {
            try (final Store store = Store.open(root.resolve(copy))) {
                assertRows(store, model);
            }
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
                final Row row = new Row(ts, n, (byte[]) (large && i == 0
                        ? ArraySamples.of(random, CdbType.BINARY, LARGE) : ArraySamples.next(random, CdbType.BINARY)));
                writer.newRow(ts);
                writer.putLong(1, n);
                writer.putBinary(2, row.bytes);
                writer.endRow();
                model.add(row);
            }
            writer.commit();
        }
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
                // a failure prints the row's number, not megabytes of digits
                assertThat(actual.get(i).equals(expected.get(i))).as("row %d of %d", i, expected.size()).isTrue();
            }
        }
    }

    private static void changeMembership(final Store store, final PartitionAction action, final long[] days) {
        try (final TableWriter writer = store.writer("m", 1_000)) {
            writer.changePartitionMembership(action, days);
        }
    }

    private static void copyTree(final Path from, final Path to) throws IOException {
        try (final Stream<Path> paths = Files.walk(from)) {
            for (final Path path : paths.toList()) {
                Files.copy(path, to.resolve(from.relativize(path)));
            }
        }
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

    /// A row of the model: its bytes null for NULL.
    private record Row(long ts, long n, byte[] bytes) {

        /// The row as [StoreRows] prints it.
        private String text() {
            return ts + "|" + n + '|' + ArraySamples.text(bytes);
        }
    }
}
