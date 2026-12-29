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
/// when that change's checkpoint was the table's first and its rows were in the log alone. The class sets
/// [StoreFiles#recorder], a static: cdb's tests run no two classes at once in one JVM, and every test that sets it
/// resets it.
class ColumnAddPowerCutTest {

    private static final String ADD = "ALTER TABLE b ADD COLUMN w LONG";
    // any definition change that is not one of columns: it checkpoints the table
    private static final String CHECKPOINT = "ALTER TABLE b SET TTL 5000 DAYS";
    // the full run opens the image of every operation; the default one, which has to stay under a minute, that of every
    // twelfth and of each from the definition's rename to the transaction's, where a table is in two states
    private static final boolean FULL = Boolean.getBoolean("cdb.powercut.full");
    private static final int STRIDE = FULL ? 1 : 12;
    private static final List<Long> LOGGED = List.of(1L, 2L, 3L, 4L);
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
        assertThat(Wal.firstColumns(table)).isEqualTo(3);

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
        cdb.run("CREATE TABLE b (ts TIMESTAMP, v LONG, u LONG) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO b (ts, v, u) VALUES ('2026-11-01T01:00:00Z', 1, 10), ('2026-11-02T01:00:00Z', 2, 20), "
                + "('2026-11-03T01:00:00Z', 3, 30), ('2026-11-04T01:00:00Z', 4, 40)");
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
            if (answered && change != Change.DROP) {
                final List<Long> added = longs(cdb, "SELECT count(w) FROM b");
                return added.equals(List.of(appends ? 1L : 0L)) ? null : "added values " + added;
            }
            return null;
        } catch (final CdbException e) {
            return e.getMessage();
        }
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
        ADD, ADD_AFTER_CHECKPOINT, ADD_BY_APPENDER, DROP
    }
}
