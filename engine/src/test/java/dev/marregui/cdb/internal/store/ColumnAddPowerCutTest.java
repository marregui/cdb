package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.wal.Wal;

import static dev.marregui.cdb.internal.store.PowerCuts.delete;
import static dev.marregui.cdb.internal.store.PowerCuts.fingerprint;
import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/// A table whose change of columns was refused, or cut by a power cut, opens again with every row it answered, also
/// when that change's checkpoint was the table's first and its rows were in the log alone; so does one whose `SET TTL`
/// was refused, which would delete them. The class sets
/// [StoreFiles#recorder], a static: cdb's tests run no two classes at once in one JVM, and every test that sets it
/// resets it.
class ColumnAddPowerCutTest {

    private static final String ADD = "ALTER TABLE b ADD COLUMN w LONG";
    // any definition change that is not one of columns: it checkpoints the table
    private static final String CHECKPOINT = "ALTER TABLE b SET TTL 5000 DAYS";
    // expires the first two of the four rows
    private static final String EXPIRING = "ALTER TABLE b SET TTL 1 DAY";
    // the full run opens the image of every operation; the default one, which has to stay under a minute, that of every
    // twelfth and of each from the definition's rename to the transaction's, where a table is in two states
    private static final boolean FULL = Boolean.getBoolean("cdb.powercut.full");
    private static final int STRIDE = FULL ? 1 : 12;
    private static final List<Long> LOGGED = List.of(1L, 2L, 3L, 4L);
    private static final List<Long> UNEXPIRED = List.of(3L, 4L);
    private static final List<Long> LOGGED_AND_APPENDED = List.of(1L, 2L, 3L, 4L, 5L);

    @TempDir
    private Path dir;

    /// A store that holds such a table already, its `_meta` with one column more than the records of its log and no
    /// `_meta.prev` beside it, opens with the rows and without the column, which can then be added for good: with the
    /// `_txn` of its `CREATE TABLE`, which names no columns, and with none.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDefinitionAheadOfTheLogOpensWithTheLoggedRows(final boolean txnPresent) throws IOException {
        final Path left = dir.resolve("left");
        final Path table = leaveDefinitionAhead(left);
        final Path txn = table.resolve(TableFiles.TXN);
        assertThat(TableFiles.decodeTxn(Files.readString(txn), txn.toString()).checkpointed()).isFalse();
        if (!txnPresent) {
            Files.delete(txn);
        }
        assertThat(table.resolve(TableFiles.META_PREV)).doesNotExist();
        assertThat(Wal.firstColumns(table)).isEqualTo(4);

        try (final Cdb cdb = Cdb.open(left)) {
            assertThat(longs(cdb, "SELECT v FROM b ORDER BY ts")).isEqualTo(LOGGED);
            final Path meta = table.resolve(TableFiles.META);
            assertThat(TableFiles.decodeMeta(Files.readString(meta), meta.toString()).columnIndex("w")).isNegative();
            cdb.run(ADD);
        }
        try (final Cdb cdb = Cdb.open(left)) {
            assertThat(longs(cdb, "SELECT v FROM b ORDER BY ts")).isEqualTo(LOGGED);
            assertThat(longs(cdb, "SELECT count(w) FROM b")).containsExactly(0L);
        }
    }

    /// A log of a format this build does not know tells no definition, and is left to the open of the log to refuse.
    @Test
    void aLogOfAnUnknownFormatTellsNoColumns() throws IOException {
        final Path table = leaveDefinitionAhead(dir.resolve("left"));
        final Path log = table.resolve(Wal.FILE);
        final byte[] bytes = Files.readAllBytes(log);
        // the header is the magic, then the version
        bytes[Integer.BYTES] = 99;
        Files.write(log, bytes);

        assertThat(Wal.firstColumns(table)).isEqualTo(-1);
        assertThatExceptionOfType(CdbException.class).isThrownBy(() -> Wal.open(table));
    }

    /// A power cut after any operation of a change of columns leaves a table that opens with its rows, and with the
    /// added column once the change was answered.
    @ParameterizedTest
    @EnumSource
    void aPowerCutLeavesATableThatOpens(final Change change) throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final int from;
        final int answered;
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            create(cdb);
            if (change == Change.ADD_AFTER_CHECKPOINT) {
                cdb.run(CHECKPOINT);
            }
            from = model.operations();
            switch (change) {
                case ADD, ADD_AFTER_CHECKPOINT -> cdb.run(ADD);
                case DROP -> cdb.run("ALTER TABLE b DROP COLUMN u");
                case RENAME_SYMBOL -> cdb.run("ALTER TABLE b RENAME COLUMN s TO z");
                case ADD_BY_APPENDER -> {
                    try (final CdbAppender appender = cdb.appender()) {
                        appender.table("b").longColumn("v", 5L).longColumn("w", 1L)
                                .at(micros("2026-11-05T01:00:00Z"));
                        appender.flush();
                    }
                }
            }
            answered = model.operations();
            cdb.run(CHECKPOINT);
        } finally {
            StoreFiles.recorder = null;
        }
        assertThat(answered).isGreaterThan(from);
        final List<String> wrong = new ArrayList<>();
        final Set<String> opened = new HashSet<>();
        for (final int k : cuts(model, from)) {
            for (final boolean strict : new boolean[] {true, false}) {
                // any seed gives an image a power cut can leave; one of the cut point's own replays
                final SortedMap<String, byte[]> files = strict ? model.at(k).strictImage()
                        : model.at(k).adversarialImage(k * 31L);
                if (!opened.add((k >= answered) + ":" + fingerprint(files))) {
                    continue;
                }
                final Path image = dir.resolve("image-" + k + '-' + strict);
                DiskModel.write(image, files);
                final String problem = problem(image, change, k >= answered);
                if (problem != null) {
                    wrong.add("k=" + k + " strict=" + strict + " after=" + model.describe(k - 1) + ": " + problem);
                }
                delete(image);
            }
        }
        assertThat(wrong).isEmpty();
    }

    /// An `ADD COLUMN` refused, or left in doubt, by one failed force, of the new text of `_meta` or `_txn` or of the
    /// folder after its rename, leaves a table that opens with its rows once the store was closed.
    @ParameterizedTest
    @CsvSource({"_meta,false", "_txn,false", "_meta,true", "_txn,true"})
    void aRefusedAddLeavesATableThatOpens(final String name, final boolean folderForce) {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            create(cdb);
            if (folderForce) {
                model.afterMove(moved -> {
                    if (moved.equals(root.resolve("b").resolve(name))) {
                        model.failFolderForce(folder -> folder.equals(moved.getParent()));
                    }
                });
            } else {
                model.failForce(file -> file.getFileName().toString().startsWith(name));
            }
            assertThatExceptionOfType(CdbException.class).isThrownBy(() -> cdb.run(ADD));
            model.afterMove(_ -> {
            });
            model.failForce(_ -> false);
            model.failFolderForce(_ -> false);
        } finally {
            StoreFiles.recorder = null;
        }
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(longs(cdb, "SELECT v FROM b ORDER BY ts")).isEqualTo(LOGGED);
        }
    }

    /// A `SET TTL` refused by one failed force deletes no row, whatever is left of it on the disk: the first or the
    /// second new `_txn` of the statement or its `_meta`, its text or the folder after its rename. The second `_txn` in
    /// place names the TTL, so a failed force of the folder then leaves the statement in doubt: whole or not there.
    @ParameterizedTest
    @CsvSource({"_txn,1,false", "_txn,1,true", "_meta,1,false", "_meta,1,true", "_txn,2,false", "_txn,2,true"})
    void aRefusedTtlDeletesNoRows(final String name, final int nth, final boolean folderForce) throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final AtomicInteger seen = new AtomicInteger();
        final List<SortedMap<String, byte[]>> images = new ArrayList<>();
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            create(cdb);
            if (folderForce) {
                model.afterMove(moved -> {
                    if (moved.equals(root.resolve("b").resolve(name)) && seen.incrementAndGet() == nth) {
                        model.failFolderForce(folder -> folder.equals(moved.getParent()));
                    }
                });
            } else {
                model.failForce(file -> file.getFileName().toString().startsWith(name)
                        && seen.incrementAndGet() == nth);
            }
            assertThatExceptionOfType(CdbException.class).isThrownBy(() -> cdb.run(EXPIRING));
            assertThat(seen).hasValue(nth);
            // before the close, which writes the definition that stands
            images.add(model.killImage());
            images.add(model.strictImage());
            for (long seed = 1; seed <= 8; seed++) {
                images.add(model.adversarialImage(seed));
            }
            model.afterMove(_ -> {
            });
            model.failForce(_ -> false);
            model.failFolderForce(_ -> false);
        } finally {
            StoreFiles.recorder = null;
        }
        final boolean inDoubt = nth == 2 && folderForce;
        for (int i = 0; i < images.size(); i++) {
            final Path image = dir.resolve("image-" + i);
            DiskModel.write(image, images.get(i));
            try (final Cdb cdb = Cdb.open(image)) {
                final List<Long> values = longs(cdb, "SELECT v FROM b ORDER BY ts");
                if (inDoubt) {
                    assertThat(values).as("image %d", i).isIn(LOGGED, UNEXPIRED);
                } else {
                    assertThat(values).as("image %d", i).isEqualTo(LOGGED);
                }
            }
        }
    }

    /// The same on a table whose `_txn` has partitions and names no definition, as engines from before the log wrote
    /// it.
    @Test
    void aRefusedTtlDeletesNoRowsOfATableFromBeforeTheLog() throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final Path killed = dir.resolve("killed");
        StoreFiles.recorder = model;
        try {
            try (final Cdb cdb = Cdb.open(root)) {
                create(cdb);
            }
            final Path txn = root.resolve("b").resolve(TableFiles.TXN);
            final TableFiles.Txn named = TableFiles.decodeTxn(Files.readString(txn), txn.toString());
            assertThat(named.partitions()).hasSize(4);
            assertThat(StoreFiles.replaceText(txn, TableFiles.encodeTxn(named.number(), named.partitions()))).isNull();
            final AtomicInteger seen = new AtomicInteger();
            try (final Cdb cdb = Cdb.open(root)) {
                model.failForce(file -> file.getFileName().toString().startsWith(TableFiles.TXN)
                        && seen.incrementAndGet() == 2);
                assertThatExceptionOfType(CdbException.class).isThrownBy(() -> cdb.run(EXPIRING));
                DiskModel.write(killed, model.killImage());
                model.failForce(_ -> false);
            }
        } finally {
            StoreFiles.recorder = null;
        }
        try (final Cdb cdb = Cdb.open(killed)) {
            cdb.run("INSERT INTO b (ts, v, u, s) VALUES ('2026-11-04T02:00:00Z', 5, 50, 'a')");
            assertThat(longs(cdb, "SELECT v FROM b ORDER BY ts")).isEqualTo(LOGGED_AND_APPENDED);
            assertThat(longs(cdb, "SELECT v FROM b WHERE s = 'a' ORDER BY ts")).containsExactly(1L, 3L, 5L);
        }
    }

    /// A dictionary whose first sync failed holds bytes no force made durable. The table takes the next statement, and
    /// one that drops or renames the column does not sync that dictionary again: a power cut anywhere in it leaves a
    /// table that opens with its rows.
    @ParameterizedTest
    @ValueSource(strings = {"DROP COLUMN s", "RENAME COLUMN s TO z"})
    void aColumnWhoseDictionaryFailedToSyncCanGo(final String change) throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final int from;
        final int to;
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            create(cdb);
            model.failForce(file -> file.getFileName().toString().endsWith(".sym"));
            assertThatExceptionOfType(CdbException.class).isThrownBy(() -> cdb.run(CHECKPOINT));
            model.failForce(_ -> false);
            from = model.operations();
            cdb.run("ALTER TABLE b " + change);
            to = model.operations();
        } finally {
            StoreFiles.recorder = null;
        }
        for (int k = from; k <= to; k++) {
            for (final boolean strict : new boolean[] {true, false}) {
                final Path image = dir.resolve("image-" + k + '-' + strict);
                DiskModel.write(image, strict ? model.at(k).strictImage() : model.at(k).adversarialImage(k * 31L));
                try (final Cdb cdb = Cdb.open(image)) {
                    assertThat(longs(cdb, "SELECT v FROM b ORDER BY ts")).as("cut at %d, strict %s", k, strict)
                            .isEqualTo(LOGGED);
                }
                delete(image);
            }
        }
    }

    /// An appender's row that brings a column to an empty table is there with it or neither is, wherever the power is
    /// cut. The table has a SYMBOL column, whose dictionary the same row begins.
    @Test
    void aColumnAnAppenderAddsToAnEmptyTableComesWithItsRow() throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final int from;
        final int answered;
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
            from = model.operations();
            try (final CdbAppender appender = cdb.appender()) {
                appender.table("b").symbol("s", "one").longColumn("v", 5L).longColumn("w", 1L)
                        .at(micros("2026-11-05T01:00:00Z"));
                appender.flush();
            }
            answered = model.operations();
        } finally {
            StoreFiles.recorder = null;
        }
        final Set<String> opened = new HashSet<>();
        for (int k = from; k <= answered; k++) {
            for (final boolean strict : new boolean[] {true, false}) {
                final SortedMap<String, byte[]> files = strict ? model.at(k).strictImage()
                        : model.at(k).adversarialImage(k * 31L);
                if (!opened.add((k == answered) + ":" + fingerprint(files))) {
                    continue;
                }
                final Path image = dir.resolve("image-" + k + '-' + strict);
                DiskModel.write(image, files);
                try (final Cdb cdb = Cdb.open(image)) {
                    final List<Long> rows = longs(cdb, "SELECT count() FROM b WHERE s = 'one'");
                    final List<Long> columns = longs(cdb,
                            "SELECT count() FROM table_columns('b') WHERE \"column\" = 'w'");
                    assertThat(rows).as("cut at %d after %s", k, model.describe(k - 1)).isEqualTo(columns);
                    assertThat(k < answered || rows.equals(List.of(1L))).isTrue();
                }
                delete(image);
            }
        }
    }

    /// A cut around the first write to a table with a BOOLEAN that can be NULL, and around the checkpoint after it,
    /// leaves all of the write's rows or none, NULL among them, and the table's format as it was created.
    @Test
    void theFirstNullOfABooleanSurvivesACut() throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        final int from;
        final int answered;
        final int last;
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG, f BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY");
            from = model.operations();
            cdb.run("INSERT INTO b VALUES (1, 1, true), (2, 2, false), (3, 3, NULL)");
            answered = model.operations();
            cdb.run(CHECKPOINT);
            last = model.operations();
        } finally {
            StoreFiles.recorder = null;
        }
        final Set<String> opened = new HashSet<>();
        for (int k = from; k <= last; k++) {
            for (final boolean strict : new boolean[] {true, false}) {
                final SortedMap<String, byte[]> files = strict ? model.at(k).strictImage()
                        : model.at(k).adversarialImage(k * 31L);
                if (!opened.add((k >= answered) + ":" + fingerprint(files))) {
                    continue;
                }
                final Path image = dir.resolve("image-" + k + '-' + strict);
                DiskModel.write(image, files);
                try (final Cdb cdb = Cdb.open(image)) {
                    final List<Long> rows = longs(cdb, "SELECT v FROM b ORDER BY ts");
                    if (k >= answered || !rows.isEmpty()) {
                        assertThat(rows).as("cut at %d after %s", k, model.describe(k - 1)).containsExactly(1L, 2L, 3L);
                        assertThat(longs(cdb, "SELECT v FROM b WHERE f IS NULL")).containsExactly(3L);
                        assertThat(longs(cdb, "SELECT v FROM b WHERE f")).containsExactly(1L);
                    }
                }
                assertThat(Files.readString(image.resolve("b").resolve(TableFiles.META))).startsWith("format=11\n");
                delete(image);
            }
        }
    }

    /// A log whose first record is not whole tells no definition: the table opens as its `_meta` defines it, the record
    /// cut.
    @Test
    void aTornFirstRecordLeavesTheDefinitionAsItIs() throws IOException {
        final Path left = dir.resolve("left");
        final Path table = leaveDefinitionAhead(left);
        final Path log = table.resolve(Wal.FILE);
        final byte[] bytes = Files.readAllBytes(log);
        // a byte of the first record's length, checksum and body: the checksum's own
        bytes[Wal.HEADER + Integer.BYTES] ^= 1;
        Files.write(log, bytes);
        assertThat(Wal.firstColumns(table)).isEqualTo(-1);

        try (final Cdb cdb = Cdb.open(left)) {
            assertThat(longs(cdb, "SELECT w FROM b")).isEmpty();
        }
    }

    private static void create(final Cdb cdb) {
        cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG, u LONG, s SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO b (ts, v, u, s) VALUES ('2026-11-01T01:00:00Z', 1, 10, 'a'), "
                + "('2026-11-02T01:00:00Z', 2, 20, 'b'), ('2026-11-03T01:00:00Z', 3, 30, 'a'), "
                + "('2026-11-04T01:00:00Z', 4, 40, 'b')");
    }

    // how many operations each cut leaves, from the last back to `from`
    private static SortedSet<Integer> cuts(final DiskModel model, final int from) {
        final SortedSet<Integer> cuts = new TreeSet<>();
        for (int k = model.operations(); k >= from; k -= STRIDE) {
            cuts.add(k);
        }
        final int defined = moveTo(model, from, "b/_meta");
        for (int k = defined; k <= moveTo(model, defined, "b/_txn") + 1; k++) {
            cuts.add(k);
        }
        return cuts;
    }

    private static List<Long> longs(final Cdb cdb, final String sql) {
        final CdbResult result = cdb.run(sql);
        final List<Long> values = new ArrayList<>();
        for (int r = 0; r < result.rowCount(); r++) {
            values.add(result.getLong(r, 0));
        }
        return values;
    }

    private static int moveTo(final DiskModel model, final int from, final String file) {
        for (int k = from; k < model.operations(); k++) {
            if (model.describe(k).startsWith("moved ") && model.describe(k).endsWith(" to " + file)) {
                return k;
            }
        }
        throw new AssertionError("no operation moves the file into place [file=" + file + ", from=" + from + ']');
    }

    // what is wrong with the table in the store at image, null when nothing is
    private static String problem(final Path image, final Change change, final boolean answered) {
        try (final Cdb cdb = Cdb.open(image)) {
            final List<Long> values = longs(cdb, "SELECT v FROM b ORDER BY ts");
            final boolean appends = change == Change.ADD_BY_APPENDER;
            final boolean whole = values.equals(appends ? LOGGED_AND_APPENDED : LOGGED);
            if (!whole && (answered || !values.equals(LOGGED))) {
                return "rows " + values;
            }
            final List<Long> named = longs(cdb, "SELECT v FROM b WHERE " + (change == Change.RENAME_SYMBOL
                    && (answered || renamed(cdb)) ? "z" : "s") + " = 'a' ORDER BY ts");
            if (!named.equals(List.of(1L, 3L))) {
                return "symbols of rows " + named;
            }
            if (answered && change != Change.DROP && change != Change.RENAME_SYMBOL) {
                final List<Long> added = longs(cdb, "SELECT count(w) FROM b");
                return added.equals(List.of(appends ? 1L : 0L)) ? null : "added values " + added;
            }
            return null;
        } catch (final CdbException e) {
            return e.getMessage();
        }
    }

    private static boolean renamed(final Cdb cdb) {
        return longs(cdb, "SELECT count() FROM table_columns('b') WHERE \"column\" = 'z'").equals(List.of(1L));
    }

    // writes to left a store whose rows are in the log alone and whose _meta has a column they lack; gives the table's
    // folder
    private Path leaveDefinitionAhead(final Path left) throws IOException {
        final Path root = dir.resolve("store");
        final DiskModel model = new DiskModel(root);
        StoreFiles.recorder = model;
        try (final Cdb cdb = Cdb.open(root)) {
            create(cdb);
            // before the close, which checkpoints
            DiskModel.write(left, model.killImage());
        } finally {
            StoreFiles.recorder = null;
        }
        final Path table = left.resolve("b");
        final Path meta = table.resolve(TableFiles.META);
        Files.writeString(meta, TableFiles.encodeMeta(TableFiles.decodeMeta(Files.readString(meta), meta.toString())
                .withColumn(new ColumnDef("w", CdbType.LONG))));
        return table;
    }

    /// The change of columns a power cut interrupts; all but `ADD_AFTER_CHECKPOINT` make the table's first checkpoint.
    private enum Change {
        ADD, ADD_AFTER_CHECKPOINT, ADD_BY_APPENDER, DROP, RENAME_SYMBOL
    }
}
