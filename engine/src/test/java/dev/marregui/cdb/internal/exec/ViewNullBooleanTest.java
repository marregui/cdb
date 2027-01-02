package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.ParquetPartition;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static org.assertj.core.api.Assertions.assertThat;

/// NULL in a BOOLEAN of a materialised view. A view made before a BOOLEAN could be NULL answers false for it whether a
/// row is stored or computed, so an answer does not change when a refresh runs; a view made since answers NULL in both.
/// The older view takes false for NULL throughout its query, a count or a key of it too: the answers expected of one
/// here are those cdb 1.16.0 gave for the same rows, as its stored rows stay beside the ones computed now.
class ViewNullBooleanTest {

    private static final String ALL_ROWS = "SELECT * FROM mv ORDER BY hour";
    private static final String BY_HOUR = "SELECT ts AS hour, b, count(b) AS n FROM t SAMPLE BY 1h";
    private static final long DAY1 = micros("2026-11-10T00:00:00Z");
    private static final long DAY2 = DAY1 + Retention.DAY_MICROS;
    private static final long HOUR_MICROS = Retention.DAY_MICROS / 24L;
    // the writer runs alone on the test's thread: a wait this long is a leak
    private static final long WAIT_MILLIS = 1_000L;

    @TempDir
    private Path root;

    /// The answer is the same with nothing stored, all of it stored and a part of it to compute, after a refresh and
    /// after a restart: b as the view's age tells, and its count, which leaves NULL out but counts false.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aNullIsAnsweredAlikeStoredAndComputed(final boolean old) {
        final List<String> first = old ? List.of("true|1", "false|1", "false|1")
                : List.of("true|1", "null|0", "false|1");
        final List<String> all = old ? List.of("true|1", "false|1", "false|1", "false|1")
                : List.of("true|1", "null|0", "false|1", "null|0");
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, old, BY_HOUR);
            insertFirst(db);
            assertThat(read(db, ALL_ROWS)).isEqualTo(first);
            assertThat(stored(db)).isEmpty();

            db.run("REFRESH MATERIALIZED VIEW mv");
            assertThat(pieces(db)).endsWith("0 computed");
            assertThat(read(db, ALL_ROWS)).isEqualTo(first);
            assertThat(stored(db)).isEqualTo(first);

            insert(db, DAY2 + HOUR_MICROS, null);
            assertThat(pieces(db)).endsWith("1 computed").doesNotContain(" 0 stored");
            assertThat(read(db, ALL_ROWS)).isEqualTo(all);
            assertThat(stored(db)).isEqualTo(first);
        }
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            assertThat(pieces(db)).endsWith("1 computed");
            assertThat(read(db, ALL_ROWS)).isEqualTo(all);
            assertFilters(db, old);

            db.run("REFRESH MATERIALIZED VIEW mv");
            assertThat(pieces(db)).endsWith("0 computed");
            assertThat(read(db, ALL_ROWS)).isEqualTo(all);
            assertThat(stored(db)).isEqualTo(all);
            assertFilters(db, old);
        }
    }

    /// A BOOLEAN used up within the query, in a view without one among its columns or with one: the second hour has no
    /// value of b, and the first has one of two.
    @ParameterizedTest
    @CsvSource({"true, 2|true, 1|true", "false, 1|true, 0|null"})
    void aNullWithinTheQueryFollowsTheViewsAge(final boolean old, final String first, final String second) {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, old, "SELECT ts AS hour, count(b) AS n, CASE WHEN count(b) > 0 THEN true END AS known"
                    + " FROM t SAMPLE BY 1h");
            insert(db, DAY1, true);
            insert(db, DAY1 + 1L, null);
            insert(db, DAY2, null);
            assertThat(read(db, ALL_ROWS)).containsExactly(first, second);

            db.run("REFRESH MATERIALIZED VIEW mv");
            assertThat(read(db, ALL_ROWS)).containsExactly(first, second);
            assertThat(stored(db)).containsExactly(first, second);
        }
    }

    /// The same for each way a query makes a NULL of its own, none of them a column of the view. A cast of the
    /// constant NULL was NULL in cdb 1.16.0 too.
    @ParameterizedTest
    @CsvSource({"true, 3|0|null|3", "false, 1|null|null|0"})
    void aNullTheQueryMakesFollowsTheViewsAge(final boolean old, final String expected) {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, old, "SELECT ts AS hour, count(CASE WHEN b THEN true END) AS n,"
                    + " min((CASE WHEN NOT b THEN true END)::LONG) AS cast_case, min(NULL::BOOLEAN::LONG) AS cast_null,"
                    + " count_if(NOT coalesce(NULL::BOOLEAN, NULL)) AS negated FROM t SAMPLE BY 1h");
            insert(db, DAY1, true);
            insert(db, DAY1 + 1L, null);
            insert(db, DAY1 + 2L, null);
            assertThat(read(db, ALL_ROWS)).containsExactly(expected);

            db.run("REFRESH MATERIALIZED VIEW mv FULL");
            assertThat(stored(db)).containsExactly(expected);
        }
    }

    /// A test of b beside a time range, which the scan takes over: an older view keeps the row without a value.
    @ParameterizedTest
    @CsvSource({"true, 2", "false, 1"})
    void aTestBesideATimeRangeFollowsTheViewsAge(final boolean old, final String expected) {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, old, "SELECT ts AS hour, count() AS n FROM t WHERE ts >= '2026-11-11' AND NOT b SAMPLE BY 1h");
            insert(db, DAY1, false);
            insert(db, DAY2, true);
            insert(db, DAY2 + 1L, null);
            insert(db, DAY2 + 2L, false);
            assertThat(read(db, ALL_ROWS)).containsExactly(expected);

            db.run("REFRESH MATERIALIZED VIEW mv");
            assertThat(stored(db)).containsExactly(expected);
        }
    }

    /// Grouped by b, an older view has one row for false, the rows without a value among them; a new one has both.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aKeyFollowsTheViewsAge(final boolean old) {
        final List<String> expected = old ? List.of("false|2", "true|1") : List.of("false|1", "true|1", "null|1");
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, old, "SELECT date_trunc('hour', ts) AS hour, t.b, count() AS n FROM t"
                    + " GROUP BY date_trunc('hour', ts), b");
            insert(db, DAY1, true);
            insert(db, DAY1 + 1L, null);
            insert(db, DAY1 + 2L, false);
            assertThat(read(db, "SELECT * FROM mv ORDER BY hour, b")).isEqualTo(expected);

            db.run("REFRESH MATERIALIZED VIEW mv FULL");
            assertThat(read(db, "SELECT * FROM mv ORDER BY hour, b")).isEqualTo(expected);
        }
    }

    /// The operators that read a key's column itself take the same rule: LATEST ON has one row for false and for the
    /// rows the outer join left without a value, an ASOF key of such a row meets false, a window orders by it.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "true; SELECT ts, k FROM t LEFT JOIN u ON t.ts = u.at LATEST ON ts PARTITION BY k; true, false",
        "false; SELECT ts, k FROM t LEFT JOIN u ON t.ts = u.at LATEST ON ts PARTITION BY k; true, false, null",
        "true; SELECT t.ts, w.n FROM t LEFT JOIN u ON t.ts = u.at ASOF JOIN w ON (k) TOLERANCE 1d; 7, 8, 8",
        "false; SELECT t.ts, w.n FROM t LEFT JOIN u ON t.ts = u.at ASOF JOIN w ON (k) TOLERANCE 1d; 7, 8, null",
        "true; SELECT ts, row_number() OVER (ORDER BY k, ts) AS n FROM t LEFT JOIN u ON t.ts = u.at; 3, 1, 2",
        "false; SELECT ts, row_number() OVER (ORDER BY k, ts) AS n FROM t LEFT JOIN u ON t.ts = u.at; 2, 1, 3"})
    void aKeyReadAsItIsFollowsTheViewsAge(final boolean old, final String query, final String expected) {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, old, null);
            table(db, old, "u", "at", "k");
            table(db, old, "w", "ts", "k");
            db.run("ALTER TABLE w ADD COLUMN n LONG");
            insert(db, DAY1, true);
            insert(db, DAY1 + 1L, false);
            insert(db, DAY1 + 2L, null);
            db.run("INSERT INTO u VALUES (" + DAY1 + ", true), (" + (DAY1 + 1L) + ", false)");
            db.run("INSERT INTO w VALUES (" + DAY1 + ", true, 7), (" + DAY1 + ", false, 8)");
            view(db, old, query, true);
            final List<String> computed = read(db, "SELECT * FROM mv ORDER BY ts");
            db.run("REFRESH MATERIALIZED VIEW mv FULL");

            assertThat(read(db, "SELECT * FROM mv ORDER BY ts")).isEqualTo(computed);
            assertThat(computed).containsExactly(expected.split(", "));
        }
    }

    /// The query of an older view over the BOOLEAN columns it always had is planned as it was: its time range still
    /// bounds the scan below a subquery of all columns.
    @Test
    void anOlderViewOfOlderColumnsKeepsItsPlan() {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, true, "SELECT date_trunc('hour', ts) AS hour, count() AS n FROM (SELECT * FROM t)"
                    + " WHERE ts >= '2026-11-11' GROUP BY date_trunc('hour', ts)");
            Plan plan = db.scan("mv").query();
            while (!(plan instanceof Plan.Scan)) {
                plan = plan instanceof final Plan.Filter f ? f.child() : ((Plan.Aggregate) plan).child();
            }
            assertThat(((Plan.Scan) plan).fromColumnUnit()).isEqualTo(DAY2);
        }
    }

    /// A BOOLEAN column added to the table of an older view, which its query does not name, changes no answer of it,
    /// though a subquery of all columns reads it.
    @Test
    void anOlderViewKeepsItsRuleWhenItsTableGetsAColumn() {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, true, "SELECT ts AS hour, count(CASE WHEN b THEN true END) AS n FROM (SELECT * FROM t)"
                    + " SAMPLE BY 1h");
            insert(db, DAY1, true);
            insert(db, DAY1 + 1L, null);
            assertThat(read(db, ALL_ROWS)).containsExactly("2");

            db.run("ALTER TABLE t ADD COLUMN c BOOLEAN");
            assertThat(read(db, ALL_ROWS)).containsExactly("2");
            db.run("REFRESH MATERIALIZED VIEW mv FULL");
            assertThat(stored(db)).containsExactly("2");
        }
    }

    /// A new view says that a BOOLEAN of its query can be NULL, also when no column of it is one, and after a change of
    /// its refresh; a view whose query meets none, though it has a BOOLEAN, keeps the format an earlier release opens.
    @Test
    void onlyAViewThatNeedsTheRuleSaysSo() {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, false, "SELECT ts AS hour, count(b) AS n FROM t SAMPLE BY 1h");
            db.run("ALTER MATERIALIZED VIEW mv SET REFRESH ON COMMIT");
            db.run("CREATE MATERIALIZED VIEW plain AS SELECT ts AS hour, count() AS n FROM"
                    + " (SELECT ts, ts > 0 AS late FROM t) WHERE late AND CASE WHEN late THEN true ELSE false END"
                    + " SAMPLE BY 1h");

            assertThat(db.store.def("mv").view().nullBooleans()).isTrue();
            assertThat(TableFiles.format(db.store.def("mv"))).isEqualTo(11);
            assertThat(db.store.def("plain").view().nullBooleans()).isFalse();
            assertThat(TableFiles.format(db.store.def("plain"))).isEqualTo(10);
        }
    }

    /// A new view says so too when its query has an expression that an earlier release would answer otherwise: that
    /// release refuses the table for its format, where it would store rows of its own answers beside these. One
    /// without such an expression stays one it opens: by a comparison of its time or of what has a value always, or by
    /// a condition that drops a row for NULL as it did for false.
    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            SELECT ts AS hour, count() AS n FROM v WHERE x > 1 SAMPLE BY 1h;                        false
            SELECT ts AS hour, count() AS n FROM v WHERE x > 1 AND (y = 2 OR x < 9) SAMPLE BY 1h;   false
            SELECT ts AS hour, count() AS n FROM v WHERE x > 1 AND x IN (2, 3) SAMPLE BY 1h;        false
            SELECT ts AS hour, count() AS n FROM v WHERE x NOT IN (2, 3) SAMPLE BY 1h;              true
            SELECT ts AS hour, count() AS n FROM v WHERE NOT x > 1 SAMPLE BY 1h;                    true
            SELECT ts AS hour, count() AS n FROM v WHERE x != 1 SAMPLE BY 1h;                       true
            SELECT ts AS hour, count(x > 1) AS n FROM v SAMPLE BY 1h;                               true
            SELECT ts AS hour, max(dateadd('d', x, ts)) AS n FROM v SAMPLE BY 1h;                   true
            SELECT ts AS hour, count() AS n FROM v WHERE ts > dateadd('d', -1, '2026-11-01') SAMPLE BY 1h; false
            SELECT ts AS hour, sum(x + 1) AS n FROM v SAMPLE BY 1h;                                 true
            SELECT ts AS hour, count(CASE WHEN x = y THEN 1 END) AS n FROM v SAMPLE BY 1h;          true
            SELECT v.ts AS hour, count() AS n FROM v JOIN t ON v.ts = t.ts AND v.x = 1 SAMPLE BY 1h; false
            SELECT ts AS hour, count() AS n FROM v SAMPLE BY 1h HAVING max(x) > 1;                  false
            SELECT ts AS hour, max(x) AS n FROM v SAMPLE BY 1h ORDER BY n;                          true
            SELECT ts AS hour, count() AS n FROM v WHERE ts > '2026-11-01' SAMPLE BY 1h;            false
            SELECT ts AS hour, sum(x) AS n FROM v WHERE coalesce(x, 0) > 1 SAMPLE BY 1h;            false
            SELECT v.ts AS hour, count() AS n FROM v JOIN t ON v.ts = t.ts SAMPLE BY 1h;            false
            """)
    void onlyAViewThatAnswersOtherwiseSaysSo(final String query, final boolean marked) {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, false, null);
            db.run("CREATE TABLE v (ts TIMESTAMP, x LONG, y LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("CREATE MATERIALIZED VIEW mv AS " + query);

            assertThat(db.store.def("mv").view().nullBooleans()).isEqualTo(marked);
            assertThat(TableFiles.format(db.store.def("mv"))).isEqualTo(marked ? 11 : 10);
        }
    }

    /// A new view without the mark, one of whose columns is replaced by a BOOLEAN that can be NULL, answers as its
    /// query does: no earlier release stored a row of it.
    @Test
    void aBooleanInTheFormerPlaceOfANumberCanBeNull() {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, false, null);
            db.run("ALTER TABLE t ADD COLUMN x LONG");
            db.run("CREATE MATERIALIZED VIEW mv AS SELECT ts AS hour, count(x) AS n FROM t SAMPLE BY 1h");
            assertThat(db.store.def("mv").view().nullBooleans()).isFalse();

            db.run("ALTER TABLE t DROP COLUMN x");
            db.run("ALTER TABLE t ADD COLUMN x BOOLEAN");
            db.run("INSERT INTO t (ts, x) VALUES (" + DAY1 + ", true), (" + (DAY1 + 1L) + ", NULL)");

            assertThat(read(db, ALL_ROWS)).containsExactly("1");
            db.run("REFRESH MATERIALIZED VIEW mv");
            assertThat(stored(db)).containsExactly("1");
        }
    }

    /// A new view that compares whole rows of all columns takes a BOOLEAN added later as its query does, NULL
    /// apart from false; one that only passes them on needs no mark.
    @ParameterizedTest
    @CsvSource({"SELECT DISTINCT * FROM t, true", "SELECT * FROM t UNION SELECT * FROM t, true",
        "'SELECT ts FROM (SELECT DISTINCT * FROM t) UNION ALL"
                + " SELECT ts FROM (SELECT * FROM u UNION ALL SELECT ts, id FROM u)', true",
        "SELECT * FROM t UNION ALL SELECT * FROM t WHERE false, false", "SELECT * FROM t, false"})
    void aBooleanAddedToComparedRowsCanBeNull(final String rows, final boolean marked) {
        final String query = "SELECT date_trunc('day', ts) AS day, count() AS n FROM (" + rows
                + ") GROUP BY date_trunc('day', ts)";
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            db.run("CREATE TABLE t (ts TIMESTAMP, id LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("CREATE TABLE u (ts TIMESTAMP, id LONG) TIMESTAMP(ts) PARTITION BY DAY");
            db.run("CREATE MATERIALIZED VIEW mv FULL REFRESH AS " + query);
            assertThat(db.store.def("mv").view().nullBooleans()).isEqualTo(marked);
            db.run("ALTER TABLE t ADD COLUMN b BOOLEAN");
            db.run("INSERT INTO t VALUES (" + DAY1 + ", 1, NULL), (" + DAY1 + ", 1, false)");

            assertThat(read(db, "SELECT * FROM mv")).containsExactly("2");
            db.run("REFRESH MATERIALIZED VIEW mv FULL");
            assertThat(stored(db)).containsExactly("2").isEqualTo(read(db, query));
        }
    }

    /// An older view with a BOOLEAN of its own keeps false for NULL when the column it reads is replaced by one that
    /// can be NULL, as docs/upgrading.md section 3.2 does it.
    @Test
    void anOlderViewKeepsFalseOverAReplacedColumn() {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, true, BY_HOUR);
            db.run("ALTER TABLE t ADD COLUMN c BOOLEAN");
            db.run("ALTER TABLE t DROP COLUMN b");
            db.run("ALTER TABLE t RENAME COLUMN c TO b");
            insertFirst(db);

            assertThat(read(db, "SELECT ts, b FROM t ORDER BY ts")).containsExactly("true", "null", "false");
            assertThat(read(db, ALL_ROWS)).containsExactly("true|1", "false|1", "false|1");
            db.run("REFRESH MATERIALIZED VIEW mv FULL");
            assertThat(stored(db)).containsExactly("true|1", "false|1", "false|1");
        }
    }

    /// A column added to the input has the view planned again: its columns keep their NULL rule and
    /// the view stays valid. As for any change of an input's columns, all of it is computed again.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aViewPlannedAgainKeepsItsNullRule(final boolean old) {
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root)) {
            create(db, old, BY_HOUR);
            insertFirst(db);
            db.run("REFRESH MATERIALIZED VIEW mv");
            final TableDef before = db.store.def("mv");

            db.run("ALTER TABLE t ADD COLUMN w BOOLEAN");

            assertThat(db.store.def("mv")).isEqualTo(before);
            assertThat(before.columns().get(1).nullAsFalse()).isEqualTo(old);
            assertThat(db.status("mv").reason()).isNull();
            assertThat(pieces(db)).isEqualTo("pieces: 0 stored, 1 computed");
            insert(db, DAY2 + HOUR_MICROS, null);
            final String missing = old ? "false|1" : "null|0";
            assertThat(read(db, ALL_ROWS)).containsExactly("true|1", missing, "false|1", missing);
            db.run("REFRESH MATERIALIZED VIEW mv");
            assertThat(stored(db)).isEqualTo(read(db, ALL_ROWS));
        }
    }

    /// The copy a backup makes answers as the original did, the part it has yet to compute included, and stores the
    /// same rows.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBackupKeepsTheNullRule(final boolean old) {
        final Path folder = root.resolve("backup");
        final List<String> rows;
        final TableDef def;
        try (final ViewRefreshTest.Db db = new ViewRefreshTest.Db(root.resolve("live"))) {
            create(db, old, BY_HOUR);
            insertFirst(db);
            db.run("REFRESH MATERIALIZED VIEW mv");
            insert(db, DAY2 + HOUR_MICROS, null);
            rows = read(db, ALL_ROWS);
            def = db.store.def("mv");
            BackupRunner.run(new Plan.Backup(folder.toString()), db.store, ParquetPartition.Origin.CDB);
        }
        final String missing = old ? "false|1" : "null|0";
        assertThat(rows).containsExactly("true|1", missing, "false|1", missing);
        try (final ViewRefreshTest.Db copy = new ViewRefreshTest.Db(folder)) {
            assertThat(copy.store.def("mv")).isEqualTo(def);
            assertThat(pieces(copy)).endsWith("1 computed");
            assertThat(read(copy, ALL_ROWS)).isEqualTo(rows);
            copy.run("REFRESH MATERIALIZED VIEW mv");
            assertThat(stored(copy)).isEqualTo(rows);
        }
    }

    // a condition on b, and on a time that cuts the pieces, sees what the view answers
    private static void assertFilters(final ViewRefreshTest.Db db, final boolean old) {
        assertThat(read(db, "SELECT hour, b FROM mv WHERE b = false ORDER BY hour")).hasSize(old ? 3 : 1);
        assertThat(read(db, "SELECT hour, b FROM mv WHERE hour > '2026-11-11' ORDER BY hour"))
                .containsExactly(old ? "false" : "null");
    }

    // the table t, and the view mv of it unless query is null; old ones are as an earlier release defined them
    private static void create(final ViewRefreshTest.Db db, final boolean old, final String query) {
        table(db, old, "t", "ts", "b");
        if (query != null) {
            view(db, old, query, false);
        }
    }

    // one row of t, no value of b when bOrNull is null
    private static void insert(final ViewRefreshTest.Db db, final long timestampMicros, final Boolean bOrNull) {
        try (final TableWriter writer = db.store.writer("t", WAIT_MILLIS)) {
            writer.newRow(timestampMicros);
            if (bOrNull != null) {
                writer.putBoolean(1, bOrNull);
            }
            writer.endRow();
            writer.commit();
        }
    }

    private static void insertFirst(final ViewRefreshTest.Db db) {
        insert(db, DAY1, true);
        insert(db, DAY1 + HOUR_MICROS, null);
        insert(db, DAY2, false);
    }

    // the pieces a read of the view would take now, stored and computed
    private static String pieces(final ViewRefreshTest.Db db) {
        return ViewReads.note(db.scan("mv"), db.store);
    }

    private static List<String> read(final ViewRefreshTest.Db db, final String sql) {
        return rows(db, db.plan(sql));
    }

    // the rows of plan in its order, their first column, the time, left out
    private static List<String> rows(final ViewRefreshTest.Db db, final Plan plan) {
        final List<String> rows = new ArrayList<>();
        try (final Cursor cursor = Executor.open(plan, db.store, ViewRefreshTest.Db.NOW_MICROS,
                ViewRefreshTest.Db.context(null))) {
            for (Page page = cursor.next(); page != null; page = cursor.next()) {
                for (int i = 0; i < page.size; i++) {
                    final List<String> cells = new ArrayList<>();
                    for (int c = 1; c < page.columns.length; c++) {
                        final Vector v = page.columns[c];
                        cells.add(v.isNull(i) ? "null" : v.type == CdbType.BOOLEAN ? String.valueOf(v.getBoolean(i))
                                : String.valueOf(v.getLong(i)));
                    }
                    rows.add(String.join("|", cells));
                }
            }
        }
        return rows;
    }

    // the rows the view's table holds
    private static List<String> stored(final ViewRefreshTest.Db db) {
        return rows(db, db.scan("mv").stored());
    }

    // a table by day of a timestamp and a BOOLEAN column, an old one as an earlier release defined it
    private static void table(
            final ViewRefreshTest.Db db,
            final boolean old,
            final String name,
            final String timestamp,
            final String bool
    ) {
        final ColumnDef column = new ColumnDef(bool, CdbType.BOOLEAN);
        final List<ColumnDef> columns = List.of(new ColumnDef(timestamp, CdbType.TIMESTAMP),
                old ? column.asNullAsFalse() : column);
        db.store.create(new TableDef(name, columns, 0, PartitionBy.DAY, List.of(), 0L), false);
    }

    // the view mv of query, an old one as an earlier release defined it
    private static void view(
            final ViewRefreshTest.Db db,
            final boolean old,
            final String query,
            final boolean fullRefresh
    ) {
        final String sql = "CREATE MATERIALIZED VIEW mv" + (fullRefresh ? " FULL REFRESH" : "")
                + " PARTITION BY DAY AS " + query;
        if (!old) {
            db.run(sql);
            return;
        }
        final TableDef def = ((Plan.CreateView) db.plan(sql)).def();
        final List<ColumnDef> columns = def.columns().stream()
                .map(c -> c.type() == CdbType.BOOLEAN ? c.asNullAsFalse() : c).toList();
        db.store.create(new TableDef(def.name(), columns, def.timestampIndex(), def.partitionBy(), def.dedupKeys(), 0L)
                .withView(new ViewDef(def.view().query(), def.view().refresh(), def.view().inputs())), false);
    }
}
