package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.LongUnaryOperator;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.ArraySamples;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// `UPDATE`, `DELETE`, `DROP COLUMN` and `RENAME COLUMN` as SQL runs them, on a store in a temporary folder: a day
/// where no row matches keeps its version folder, and a day that changes keeps the files of the columns it does not
/// change, shared with the version before (the same inode), so only the changed columns are written. Each result is
/// compared with a table written directly with the expected values, before and after a reopen.
class ColumnShareTest {

    private static final long DAY1 = micros("2026-11-01T00:00:00Z");
    private static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    private static final long DAY3 = DAY2 + Retention.DAY_MICROS;
    private static final long WAIT_MILLIS = 1_000L;
    private static final long NOW_MICROS = DAY3;

    @TempDir
    private Path root;

    /// An UPDATE of one day writes that day's assigned columns alone: the other days keep their folders, and the
    /// changed day's other columns keep their files. A JSON value is replaced as a VARCHAR is.
    @Test
    void updateWritesTheMatchedDaysAssignedColumnsAlone() throws IOException {
        try (final Store store = Store.open(root)) {
            seed(store, "m");
            final Map<String, Object> before = files("m");
            assertThat(sql(store, "UPDATE m SET l = l * 10, j = '{\"n\": 2}' WHERE ts >= '2026-11-02'"
                    + " AND ts < '2026-11-03'")).isEqualTo(4);
            seed(store, "e", day -> day == DAY2 ? 10L : 1L, "{\"n\": 2}");
            assertSameRows(store, "m", "e");
            final Map<String, Object> after = files("m");
            assertThat(folder(after, "2026-11-01")).isEqualTo(folder(before, "2026-11-01"));
            assertThat(folder(after, "2026-11-03")).isEqualTo(folder(before, "2026-11-03"));
            assertThat(folder(after, "2026-11-02")).isNotEqualTo(folder(before, "2026-11-02"));
            for (final String shared : List.of("k.d", "v.d", "v.i", "ts.d")) {
                assertThat(after.get("2026-11-02/" + shared)).as(shared).isEqualTo(before.get("2026-11-02/" + shared));
            }
            for (final String written : List.of("l.d", "j.d", "j.i")) {
                assertThat(after.get("2026-11-02/" + written)).as(written)
                        .isNotEqualTo(before.get("2026-11-02/" + written));
            }
        }
        try (final Store store = Store.open(root)) {
            assertSameRows(store, "m", "e");
        }
    }

    /// A filter on a value, not on time, still skips the days where no row matches.
    @Test
    void updateByValueKeepsTheDaysWithoutAMatch() throws IOException {
        try (final Store store = Store.open(root)) {
            seed(store, "m");
            final Map<String, Object> before = files("m");
            assertThat(sql(store, "UPDATE m SET v = 'x' WHERE l = 301")).isEqualTo(1);
            final Map<String, Object> after = files("m");
            assertThat(folder(after, "2026-11-01")).isEqualTo(folder(before, "2026-11-01"));
            assertThat(folder(after, "2026-11-02")).isEqualTo(folder(before, "2026-11-02"));
            assertThat(folder(after, "2026-11-03")).isNotEqualTo(folder(before, "2026-11-03"));
            assertThat(after.get("2026-11-03/l.d")).isEqualTo(before.get("2026-11-03/l.d"));
            try (final TableReader r = store.reader("m")) {
                assertThat(rows(r)).filteredOn(row -> row.contains("\"x\"")).hasSize(1)
                        .allMatch(row -> row.contains("|301|"));
            }
        }
    }

    /// A column added after a day was written has no file there; an UPDATE of a later one writes it as NULLs, so the
    /// day's files stay a leading run of the columns, and the rows read back after a reopen.
    @Test
    void updateOfALaterColumnWritesTheMissingOnesBeforeIt() {
        try (final Store store = Store.open(root)) {
            seed(store, "m");
            assertThat(sql(store, "ALTER TABLE m ADD COLUMN a LONG")).isZero();
            assertThat(sql(store, "ALTER TABLE m ADD COLUMN b LONG")).isZero();
            assertThat(sql(store, "UPDATE m SET b = 7 WHERE ts < '2026-11-02'")).isEqualTo(4);
        }
        try (final Store store = Store.open(root); final TableReader r = store.reader("m")) {
            final List<String> rows = rows(r);
            assertThat(rows).hasSize(12);
            assertThat(rows.subList(0, 4)).allMatch(row -> row.endsWith("|null|7"));
            assertThat(rows.subList(4, 12)).allMatch(row -> row.endsWith("|null|null"));
        }
    }

    /// A late row cuts a day, and a rename gives the part before the cut a new folder with the same files, in which the
    /// rows after the cut still follow. A row that comes at the end of that part is not written over them: a reader
    /// from before the cut keeps its rows.
    @Test
    void aRowAtTheEndOfACutAndRenamedPartLeavesAHeldReadersRows() {
        try (final Store store = Store.open(root)) {
            store.partLimits = new LateTail.Limits(8, 2);
            store.directRows = 0;
            store.create(new TableDef("m", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                    new ColumnDef("v", CdbType.VARCHAR)), 0, PartitionBy.DAY, List.of(), 0L), false);
            final List<Long> times = new ArrayList<>();
            for (long i = 0L; i < 40L; i++) {
                times.add(DAY1 + 10L * i);
            }
            commitTimes(store, times);
            try (final TableReader held = store.reader("m")) {
                final List<String> before = rows(held);
                commitTimes(store, List.of(DAY1 + 155L));
                assertThat(sql(store, "ALTER TABLE m RENAME COLUMN v TO w")).isZero();
                commitTimes(store, List.of(DAY1 + 152L));
                assertThat(rows(held)).isEqualTo(before);
            }
            times.addAll(List.of(DAY1 + 152L, DAY1 + 155L));
            times.sort(null);
            try (final TableReader r = store.reader("m")) {
                assertThat(rows(r)).containsExactlyElementsOf(times.stream().map(t -> t + "|\"v" + t + '"').toList());
            }
        }
    }

    /// A DELETE of rows of one day rewrites that day alone; the other days keep their folders.
    @Test
    void deleteRewritesTheMatchedDayAlone() throws IOException {
        try (final Store store = Store.open(root)) {
            seed(store, "m");
            final Map<String, Object> before = files("m");
            assertThat(sql(store, "DELETE FROM m WHERE l = 201 OR l = 202")).isEqualTo(2);
            final Map<String, Object> after = files("m");
            assertThat(folder(after, "2026-11-01")).isEqualTo(folder(before, "2026-11-01"));
            assertThat(folder(after, "2026-11-03")).isEqualTo(folder(before, "2026-11-03"));
            try (final TableReader r = store.reader("m")) {
                assertThat(rows(r)).hasSize(10).noneMatch(row -> row.contains("|201|") || row.contains("|202|"));
            }
        }
    }

    /// A condition with a generator, whose value moves on with each row it is evaluated for, sees each row once, in
    /// table order: no partition is probed first, so the result is the one a scan of the whole table gives.
    @Test
    void aConditionWithAGeneratorSeesEachRowOnce() {
        try (final Store store = Store.open(root)) {
            seed(store, "m");
            // the sequence runs DAY1, DAY1 + 1, ... and meets the first day's four rows, then no other
            assertThat(sql(store, "DELETE FROM m WHERE ts = timestamp_sequence('2026-11-01', 1)")).isEqualTo(4);
            try (final TableReader r = store.reader("m")) {
                assertThat(rows(r)).hasSize(8).noneMatch(row -> row.contains("|10"));
            }
        }
    }

    /// A DROP COLUMN and a RENAME COLUMN write no row: every kept file is the file before under its new name. A
    /// renamed SYMBOL column keeps its dictionary, so its values read back and new ones are added after them; a
    /// dropped column added again reads NULL for the old rows.
    @Test
    void dropAndRenameShareEveryKeptFile() throws IOException {
        try (final Store store = Store.open(root)) {
            seed(store, "m");
            final Map<String, Object> before = files("m");
            final List<String> rowsBefore;
            try (final TableReader r = store.reader("m")) {
                rowsBefore = rows(r);
            }
            assertThat(sql(store, "ALTER TABLE m DROP COLUMN v")).isZero();
            assertThat(sql(store, "ALTER TABLE m RENAME COLUMN k TO key")).isZero();
            final Map<String, Object> after = files("m");
            for (final String day : List.of("2026-11-01", "2026-11-02", "2026-11-03")) {
                assertThat(folder(after, day)).isNotEqualTo(folder(before, day));
                assertThat(after.get(day + "/key.d")).isEqualTo(before.get(day + "/k.d"));
                assertThat(after.get(day + "/l.d")).isEqualTo(before.get(day + "/l.d"));
                assertThat(after.get(day + "/j.d")).isEqualTo(before.get(day + "/j.d"));
                assertThat(after).doesNotContainKeys(day + "/v.d", day + "/k.d");
            }
            try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                row(w, "new", 400L, null, DAY3 + 9L);
                row(w, "k1", 401L, null, DAY3 + 10L);
                w.commit();
            }
            assertThat(sql(store, "ALTER TABLE m ADD COLUMN v VARCHAR")).isZero();
            final List<String> expected = new ArrayList<>();
            for (final String row : rowsBefore) {
                // k|l|v|j|ts becomes key|l|j|ts|v: v left out of its place, NULL at the end
                final String[] cells = row.split("\\|", -1);
                expected.add(cells[0] + '|' + cells[1] + '|' + cells[3] + '|' + cells[4] + "|null");
            }
            expected.add("\"new\"|400|null|" + (DAY3 + 9L) + "|null");
            expected.add("\"k1\"|401|null|" + (DAY3 + 10L) + "|null");
            try (final TableReader r = store.reader("m")) {
                assertThat(rows(r)).containsExactlyElementsOf(expected);
            }
        }
        try (final Store store = Store.open(root); final TableReader r = store.reader("m")) {
            assertThat(rows(r)).hasSize(14).anyMatch(row -> row.startsWith("\"k2\"|"))
                    .anyMatch(row -> row.startsWith("\"new\"|400|"));
        }
    }

    /// A reader opened before an UPDATE in place keeps its rows while rows are appended after the day's last one,
    /// into the files its snapshot shares with the new version.
    @Test
    void aHeldReaderKeepsItsRowsAcrossAnUpdateInPlaceAndAnAppend() {
        try (final Store store = Store.open(root)) {
            seed(store, "m");
            try (final TableReader held = store.reader("m")) {
                final List<String> heldRows = rows(held);
                assertThat(sql(store, "UPDATE m SET l = 0 WHERE ts >= '2026-11-03'")).isEqualTo(4);
                try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
                    row(w, "k9", 999L, "late", "{\"n\": 9}", DAY3 + 50L);
                    w.commit();
                }
                assertThat(rows(held)).isEqualTo(heldRows);
                try (final TableReader r = store.reader("m")) {
                    final List<String> rows = rows(r);
                    assertThat(rows).hasSize(13);
                    assertThat(rows.subList(8, 12)).allMatch(row -> row.contains("|0|"));
                    assertThat(rows.getLast()).contains("|999|");
                }
            }
        }
    }

    // four rows a day over three days: k "k<i % 3>", l <day><i>, v "v<l>", j {"n": 1}, checkpointed
    private static void seed(final Store store, final String table) {
        seed(store, table, _ -> 1L, "{\"n\": 1}");
    }

    // the seed of m with l multiplied by factor of its day, and j on DAY2 json
    private static void seed(final Store store, final String table, final LongUnaryOperator factor,
            final String json) {
        store.create(new TableDef(table, List.of(
                new ColumnDef("k", CdbType.SYMBOL),
                new ColumnDef("l", CdbType.LONG),
                new ColumnDef("v", CdbType.VARCHAR),
                new ColumnDef("j", CdbType.JSON),
                new ColumnDef("ts", CdbType.TIMESTAMP)), 4, PartitionBy.DAY, List.of(), 0L), false);
        try (final TableWriter w = store.writer(table, WAIT_MILLIS)) {
            final long[] days = {DAY1, DAY2, DAY3};
            for (int d = 0; d < days.length; d++) {
                for (int i = 0; i < 4; i++) {
                    final long l = (d + 1) * 100L + i;
                    final String j = days[d] == DAY2 ? json : "{\"n\": 1}";
                    row(w, "k" + i % 3, l * factor.applyAsLong(days[d]), "v" + l, j, days[d] + i);
                }
            }
            w.commit();
        }
        // the commits went to the log; the checkpoint writes the version folders the tests look at
        store.checkpoint(table);
    }

    // one commit of a row at each of times
    private static void commitTimes(final Store store, final List<Long> times) {
        try (final TableWriter w = store.writer("m", WAIT_MILLIS)) {
            for (final Long t : times) {
                row(w, t, "v" + t);
            }
            w.commit();
        }
    }

    // runs sql as a client's statement runs; its update count
    private static long sql(final Store store, final String sql) {
        final Plan plan = Planner.plan(Parser.parse(sql), store::def, NOW_MICROS);
        return Executor.execute((Plan.Change) plan, store, NOW_MICROS);
    }

    private static void assertSameRows(final Store store, final String actual, final String expected) {
        try (final TableReader a = store.reader(actual); final TableReader e = store.reader(expected)) {
            assertThat(rows(a)).containsExactlyElementsOf(rows(e));
        }
    }

    // per "<day>/<file>" of table, the file's inode; per "<day>", its folder's name
    private Map<String, Object> files(final String table) throws IOException {
        final Map<String, Object> files = new TreeMap<>();
        try (final Stream<Path> folders = Files.list(root.resolve(table))) {
            for (final Path folder : folders.filter(Files::isDirectory).toList()) {
                final String name = folder.getFileName().toString();
                final String day = name.substring(0, name.indexOf('.'));
                files.put(day, name);
                try (final Stream<Path> entries = Files.list(folder)) {
                    for (final Path file : entries.toList()) {
                        files.put(day + '/' + file.getFileName(), Files.getAttribute(file, "unix:ino"));
                    }
                }
            }
        }
        return files;
    }

    private static Object folder(final Map<String, Object> files, final String day) {
        return files.get(day);
    }

    // a row of w's columns, values in column order, null for NULL, the designated timestamp's a Long
    private static void row(final TableWriter w, final Object... values) {
        final TableDef def = w.def();
        final int ts = def.timestampIndex();
        w.newRow((Long) values[ts]);
        for (int c = 0; c < values.length; c++) {
            if (c == ts || values[c] == null) {
                continue;
            }
            switch (def.columns().get(c).type()) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> w.putLong(c, (Long) values[c]);
                case DOUBLE -> w.putDouble(c, (Double) values[c]);
                case BOOLEAN -> w.putBoolean(c, (Boolean) values[c]);
                case SYMBOL, VARCHAR, JSON -> w.putText(c, (String) values[c]);
                case UUID -> UuidSamples.put(w, c, (UUID) values[c]);
                case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> ArraySamples.put(w, c, values[c]);
            }
        }
        w.endRow();
    }
}
