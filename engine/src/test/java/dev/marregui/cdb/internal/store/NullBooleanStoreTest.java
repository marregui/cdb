package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Generated;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;

/// A BOOLEAN column keeps NULL through every write and move of its rows; one made before BOOLEAN had a NULL keeps
/// false for it, alone or beside a new one. A damaged byte in either reads as true and stays out of other logs.
class NullBooleanStoreTest {

    // any definition change that is not one of columns: it checkpoints the table
    private static final String CHECKPOINT = "ALTER TABLE t SET TTL 5000 DAYS";
    private static final String ALL = "SELECT * FROM t ORDER BY ts";
    private static final long NEXT_DAY = 86_400_000_000L;

    @TempDir
    private Path dir;

    /// NULL stands after an append, a merge out of order, a checkpoint, an update, a column added, renamed and
    /// dropped, a detach and attach, a kill, a backup and a truncate, in plain and in compressed partitions.
    @ParameterizedTest
    @ValueSource(strings = {"OFF", "ON"})
    void aNewColumnKeepsNull(final String compression) throws IOException {
        final Path live = dir.resolve("live");
        final Path killed = dir.resolve("killed");
        final Path backup = dir.resolve("backup");
        final List<String> expected = List.of("0|0|null|null", "5|3|null|null", "10|1|false|null", "15|4|null|null",
                "20|2|null|null", "25|6|true|null", NEXT_DAY + "|5|true|null");
        try (final Cdb cdb = Cdb.open(live)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG, f BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY COMPRESSION "
                    + compression);
            cdb.run("INSERT INTO t VALUES (0, 0, true), (10, 1, false), (20, 2, NULL)");
            cdb.run("INSERT INTO t (ts, v) VALUES (5, 3)");
            assertThat(rows(cdb, ALL)).containsExactly("0|0|true", "5|3|null", "10|1|false", "20|2|null");
            cdb.run(CHECKPOINT);
            cdb.run("INSERT INTO t VALUES (15, 4, NULL), (" + NEXT_DAY + ", 5, true)");
            cdb.run(CHECKPOINT);
            cdb.run("ALTER TABLE t ADD COLUMN g BOOLEAN");
            cdb.run("ALTER TABLE t RENAME COLUMN f TO h");
            cdb.run("UPDATE t SET h = NULL WHERE v = 0");
            cdb.run("ALTER TABLE t DETACH PARTITION LIST '1970-01-01'");
            cdb.run("ALTER TABLE t ATTACH PARTITION LIST '1970-01-01'");
            cdb.run("INSERT INTO t VALUES (25, 6, true, NULL)");
            assertThat(rows(cdb, ALL)).isEqualTo(expected);
            copy(live, killed);
            cdb.run("BACKUP TO '" + backup + '\'');
        }
        for (final Path root : List.of(live, killed, backup)) {
            try (final Cdb cdb = Cdb.open(root)) {
                assertThat(rows(cdb, ALL)).as("%s", root).isEqualTo(expected);
                cdb.run("ALTER TABLE t DROP COLUMN g");
                cdb.run("CREATE TABLE u (ts TIMESTAMP, v LONG, h BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY");
                cdb.run("INSERT INTO u SELECT * FROM t");
                assertThat(rows(cdb, "SELECT v FROM u WHERE h IS NULL ORDER BY ts")).containsExactly("0", "3", "4",
                        "2");
                cdb.run("TRUNCATE TABLE t");
                cdb.run("INSERT INTO t (ts, v) VALUES (1, 1)");
                assertThat(rows(cdb, ALL)).containsExactly("1|1|null");
            }
            assertThat(meta(root)).startsWith("format=11\n").contains("\ncol=h:BOOLEAN:nullable\n");
        }
    }

    /// False, true and NULL are three keys of a DEDUP table, against rows of the same write, of the log and of a
    /// partition; in a column that keeps false for NULL they are two.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nullIsAKeyOfItsOwn(final boolean old) {
        create(List.of(old ? flag("f").asNullAsFalse() : flag("f")), List.of("ts", "f"));
        final String missing = old ? "false" : "null";
        try (final Cdb cdb = Cdb.open(dir)) {
            cdb.run("INSERT INTO t VALUES (1, 1, true), (1, 2, false), (1, 3, NULL), (1, 4, NULL)");
            assertThat(rows(cdb, "SELECT * FROM t ORDER BY v"))
                    .isEqualTo(old ? List.of("1|1|true", "1|4|false") : List.of("1|1|true", "1|2|false", "1|4|null"));
            cdb.run(CHECKPOINT);
            cdb.run("INSERT INTO t VALUES (1, 5, NULL)");
            cdb.run(CHECKPOINT);
            cdb.run("INSERT INTO t VALUES (1, 6, true)");
            assertThat(rows(cdb, "SELECT * FROM t ORDER BY v")).isEqualTo(old
                    ? List.of("1|5|" + missing, "1|6|true") : List.of("1|2|false", "1|5|" + missing, "1|6|true"));
        }
    }

    /// Beside a new column, one made before and a generated one made before read false for a value inserted or updated
    /// as NULL, from the log, after a kill, a checkpoint, a merge and a rename.
    @Test
    void anOldColumnKeepsFalseBesideANewOne() throws IOException {
        final Path live = dir.resolve("live");
        final Path killed = dir.resolve("killed");
        final ColumnDef made = flag("made").withGenerated(new Generated("doc", JsonPath.parse("$.a"), true));
        create(live, List.of(flag("old").asNullAsFalse(), flag("fresh"), new ColumnDef("doc", CdbType.JSON),
                made.asNullAsFalse()), List.of());
        final String answers = "SELECT v, old, fresh, made FROM t ORDER BY v";
        try (final Cdb cdb = Cdb.open(live)) {
            cdb.run("INSERT INTO t (ts, v, old, fresh, doc) VALUES (10, 1, NULL, NULL, NULL), "
                    + "(20, 2, true, true, '{\"a\":true}'), (30, 3, true, true, '{\"b\":1}')");
            cdb.run("INSERT INTO t (ts, v) VALUES (5, 4)");
            copy(live, killed);
        }
        for (final Path root : List.of(live, killed)) {
            try (final Cdb cdb = Cdb.open(root)) {
                assertThat(rows(cdb, answers)).as("%s", root).containsExactly("1|false|null|false", "2|true|true|true",
                        "3|true|true|false", "4|false|null|false");
                cdb.run(CHECKPOINT);
                cdb.run("UPDATE t SET old = NULL, fresh = NULL WHERE v = 3");
                cdb.run("INSERT INTO t (ts, v) VALUES (7, 5)");
                cdb.run(CHECKPOINT);
                cdb.run("ALTER TABLE t RENAME COLUMN old TO older");
                cdb.run("INSERT INTO t (ts, v, older) VALUES (8, 6, NULL)");
                assertThat(rows(cdb, answers.replace("old", "older"))).as("%s", root).containsExactly(
                        "1|false|null|false", "2|true|true|true", "3|false|null|false", "4|false|null|false",
                        "5|false|null|false", "6|false|null|false");
                assertThat(rows(cdb, "SELECT v FROM t WHERE older IS NULL OR made IS NULL")).isEmpty();
            }
            assertThat(meta(root)).contains("\ncol=older:BOOLEAN\n", "\ncol=fresh:BOOLEAN:nullable\n",
                    "\ncol=made:BOOLEAN:generated=");
        }
    }

    /// A partition without the file of a column added later reads NULL there, or false for a column added before
    /// BOOLEAN had a NULL, also once a merge has written the file.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMergeFillsAColumnWithoutAFile(final boolean old) throws IOException {
        try (final Cdb cdb = Cdb.open(dir)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO t VALUES (10, 1), (20, 2)");
            cdb.run(CHECKPOINT);
            cdb.run("ALTER TABLE t ADD COLUMN f BOOLEAN");
        }
        if (old) {
            // as the release before wrote it
            Files.writeString(dir.resolve("t").resolve(TableFiles.META),
                    meta(dir).replace("format=11\n", "format=2\n").replace(":nullable", ""));
        }
        final String missing = old ? "false" : "null";
        try (final Cdb cdb = Cdb.open(dir)) {
            assertThat(rows(cdb, ALL)).containsExactly("10|1|" + missing, "20|2|" + missing);
            cdb.run("INSERT INTO t VALUES (15, 3, true), (16, 4, NULL)");
            cdb.run(CHECKPOINT);
            assertThat(rows(cdb, ALL)).containsExactly("10|1|" + missing, "15|3|true", "16|4|" + missing,
                    "20|2|" + missing);
        }
    }

    /// A column that keeps false for NULL, added while the table is open as the replay of an earlier release's log adds
    /// it, reads false in the partitions opened before it, then in the ones a merge writes.
    @Test
    void anOldColumnAddedToAnOpenTableReadsFalse() {
        create(List.of(), List.of());
        try (final Store store = Store.open(dir)) {
            put(store, 10L, NEXT_DAY);
        }
        // opened again, so that its partitions are there before the column
        try (final Store store = Store.open(dir)) {
            try (final TableWriter writer = store.writer("t", 0L)) {
                writer.addColumn(flag("old").asNullAsFalse());
                writer.commit();
            }
            try (final TableReader reader = store.reader("t")) {
                assertThat(StoreRows.rows(reader)).containsExactly("10|null|false", NEXT_DAY + "|null|false");
            }
            put(store, 5L);
            try (final TableReader reader = store.reader("t")) {
                assertThat(StoreRows.rows(reader)).containsExactly("5|null|false", "10|null|false",
                        NEXT_DAY + "|null|false");
            }
        }
    }

    /// A byte no BOOLEAN has, in a partition's file, reads as true and is copied to another table as true, whose log
    /// replays after a kill.
    @ParameterizedTest
    @CsvSource({"2,false", "255,false", "2,true", "3,true", "255,true"})
    void aDamagedByteStaysOutOfAnotherLog(final int damage, final boolean old) throws IOException {
        final Path live = dir.resolve("live");
        final Path killed = dir.resolve("killed");
        create(live, List.of(old ? flag("f").asNullAsFalse() : flag("f")), List.of());
        try (final Cdb cdb = Cdb.open(live)) {
            cdb.run("CREATE TABLE u (ts TIMESTAMP, v LONG, f BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO t VALUES (1, 1, false), (2, 2, false), (3, 3, true)");
            cdb.run(CHECKPOINT);
        }
        final List<Path> files;
        try (final Stream<Path> walk = Files.walk(live.resolve("t"))) {
            files = walk.filter(file -> file.endsWith("f.d")).toList();
        }
        assertThat(files).hasSize(1);
        final byte[] bytes = Files.readAllBytes(files.getFirst());
        bytes[1] = (byte) damage;
        Files.write(files.getFirst(), bytes);
        final List<String> expected = List.of("1|1|false", "2|2|true", "3|3|true");
        try (final Cdb cdb = Cdb.open(live)) {
            assertThat(rows(cdb, ALL)).isEqualTo(expected);
            assertThat(rows(cdb, "SELECT v FROM t WHERE f ORDER BY v")).containsExactly("2", "3");
            assertThat(rows(cdb, "SELECT v FROM t WHERE NOT f")).containsExactly("1");
            cdb.run("INSERT INTO u SELECT * FROM t");
            copy(live, killed);
        }
        try (final Cdb cdb = Cdb.open(killed)) {
            assertThat(rows(cdb, "SELECT * FROM u ORDER BY ts")).isEqualTo(expected);
        }
    }

    private void create(final List<ColumnDef> flags, final List<String> keys) {
        create(dir, flags, keys);
    }

    // a table of a timestamp, a LONG and the columns given, as no statement makes one that keeps false for NULL
    private static void create(final Path root, final List<ColumnDef> flags, final List<String> keys) {
        final List<ColumnDef> columns = new ArrayList<>(List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("v", CdbType.LONG)));
        columns.addAll(flags);
        try (final Store store = Store.open(root)) {
            store.create(new TableDef("t", columns, 0, PartitionBy.DAY, keys, 0L), false);
        }
    }

    // a row at each instant, its other columns left out
    private static void put(final Store store, final long... instants) {
        try (final TableWriter writer = store.writer("t", 0L)) {
            for (final long instant : instants) {
                writer.newRow(instant);
                writer.endRow();
            }
            writer.commit();
        }
    }

    private static ColumnDef flag(final String name) {
        return new ColumnDef(name, CdbType.BOOLEAN);
    }

    private static List<String> rows(final Cdb cdb, final String sql) {
        final CdbResult result = cdb.run(sql);
        final List<String> rows = new ArrayList<>();
        for (int r = 0; r < result.rowCount(); r++) {
            final List<String> cells = new ArrayList<>();
            for (int c = 0; c < result.columnCount(); c++) {
                if (result.isNull(r, c)) {
                    cells.add("null");
                } else if (result.type(c) == CdbType.BOOLEAN) {
                    cells.add(Boolean.toString(result.getBoolean(r, c)));
                } else {
                    cells.add(Long.toString(result.getLong(r, c)));
                }
            }
            rows.add(String.join("|", cells));
        }
        return rows;
    }

    private static String meta(final Path root) throws IOException {
        return Files.readString(root.resolve("t").resolve(TableFiles.META));
    }

    // copied while open, as a kill leaves it: a close would empty the logs
    private static void copy(final Path source, final Path target) throws IOException {
        final List<Path> paths;
        try (final Stream<Path> entries = Files.walk(source)) {
            paths = entries.sorted().toList();
        }
        for (final Path path : paths) {
            Files.copy(path, target.resolve(source.relativize(path).toString()));
        }
    }
}
