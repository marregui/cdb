package dev.marregui.cdb.internal.catalog;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.Views;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;

/// What the catalog shows of materialised views over a real store: `materialized_views()`,
/// `materialized_view_inputs()`, `materialized_view_stats()`, `tables()` and `SHOW CREATE TABLE`; and the text of the
/// four view statements' plans.
class ViewListingsTest {

    private static final String QUERY = "SELECT ts, s, sum(v) AS total FROM t SAMPLE BY 1m";
    private static final String CREATE = "CREATE MATERIALIZED VIEW w REFRESH EVERY 1d PARTITION BY DAY AS " + QUERY;
    private static final long MINUTE_MICROS = 60_000_000L;

    @TempDir
    private Path root;

    /// A refreshed view is `valid` with nothing dirty and its rows stored; a commit to its input then makes a range
    /// dirty, since a time it names, and the stored rows stay as they were.
    @Test
    void viewsShowStateAndWhatIsDirty() {
        try (final Cdb cdb = Cdb.open(root)) {
            createRefreshed(cdb);
            final CdbResult clean = cdb.run("select * from materialized_views()");
            assertThat(columnNames(clean)).containsExactly("view_name", "query", "refresh", "state", "reason",
                    "inputs", "dirty_ranges", "dirty_since", "last_refresh", "last_refresh_us", "stored_rows");
            assertThat(clean.rowCount()).isEqualTo(1);
            assertThat(clean.getText(0, 0)).isEqualTo("w");
            assertThat(clean.getText(0, 1)).isEqualTo(QUERY);
            assertThat(clean.getText(0, 2)).isEqualTo("REFRESH EVERY 1d");
            assertThat(clean.getText(0, 3)).isEqualTo("valid");
            assertThat(clean.getText(0, 5)).isEqualTo("t");
            assertThat(clean.getLong(0, 6)).isZero();
            assertThat(clean.isNull(0, 7)).isTrue();
            assertThat(clean.isNull(0, 8)).isFalse();
            assertThat(clean.getLong(0, 9)).isGreaterThanOrEqualTo(0L);
            assertThat(clean.getLong(0, 10)).isEqualTo(2L);

            insert(cdb, "2025-11-10T00:05:00.000000Z");
            final CdbResult dirty = cdb.run("select * from materialized_views()");
            assertThat(dirty.getLong(0, 6)).isPositive();
            assertThat(dirty.isNull(0, 7)).isFalse();
            assertThat(dirty.getLong(0, 10)).isEqualTo(2L);
        }
    }

    /// One row per input with its mapping; the view reflects the input's last transaction once refreshed and is behind
    /// it after the next commit.
    @Test
    void inputsShowTheTransactionReflected() {
        try (final Cdb cdb = Cdb.open(root)) {
            createRefreshed(cdb);
            final CdbResult clean = cdb.run("select * from materialized_view_inputs()");
            assertThat(columnNames(clean)).containsExactly("view_name", "table_name", "mapping", "input_txn",
                    "reflected_txn");
            assertThat(clean.rowCount()).isEqualTo(1);
            assertThat(clean.getText(0, 0)).isEqualTo("w");
            assertThat(clean.getText(0, 1)).isEqualTo("t");
            assertThat(clean.getText(0, 2)).isEqualTo("EXACT");
            assertThat(clean.getLong(0, 4)).isEqualTo(clean.getLong(0, 3)).isPositive();

            insert(cdb, "2025-11-10T00:05:00.000000Z");
            final CdbResult dirty = cdb.run("select * from materialized_view_inputs()");
            assertThat(dirty.getLong(0, 3)).isGreaterThan(clean.getLong(0, 3));
            assertThat(dirty.getLong(0, 4)).isLessThan(dirty.getLong(0, 3));
        }
    }

    /// A refresh leaves a sample of what it computed under the view's name.
    @Test
    void statsShowWhatARefreshComputed() {
        try (final Cdb cdb = Cdb.open(root)) {
            createRefreshed(cdb);
            final CdbResult result = cdb.run("select * from materialized_view_stats()");
            assertThat(columnNames(result)).containsExactly("view_name", "minute", "refreshes", "refreshed_buckets",
                    "replaced_rows", "refresh_us", "reads", "read_buckets", "read_rows", "read_us");
            assertThat(result.rowCount()).isPositive();
            assertThat(result.getText(0, 0)).isEqualTo("w");
            assertThat(result.isNull(0, 1)).isFalse();
            for (int column = 2; column < 5; column++) {
                final int summed = column;
                assertThat(IntStream.range(0, result.rowCount()).mapToLong(row -> result.getLong(row, summed)).sum())
                        .as(result.columnName(column)).isPositive();
            }
        }
    }

    /// A minute's row counts its refreshes and its reads and sums each apart, the time in microseconds after the sum;
    /// a minute with one side only has 0 for the other.
    @Test
    void statsCountRefreshesAndReads() {
        try (final Store store = Store.open(root)) {
            createStored(store);
            final Views views = store.views();
            views.record("w", new Views.Sample(1L, false, 2L, 20L, 5_000L));
            views.record("w", new Views.Sample(2L, false, 3L, 30L, 6_000L));
            views.record("w", new Views.Sample(3L, false, 4L, 40L, 7_000L));
            views.record("w", new Views.Sample(4L, true, 5L, 50L, 1_500L));
            views.record("w", new Views.Sample(5L, true, 6L, 60L, 1_500L));
            views.record("w", new Views.Sample(MINUTE_MICROS, true, 7L, 70L, 9_000L));

            assertThat(rows(store, "materialized_view_stats")).containsExactly(
                    List.of("w", 0L, 3L, 9L, 90L, 18L, 2L, 11L, 110L, 3L),
                    List.of("w", MINUTE_MICROS, 0L, 0L, 0L, 0L, 1L, 7L, 70L, 9L));
        }
    }

    /// An input none of whose transactions the view's rows reflect shows NULL, and its number once they reflect one.
    @Test
    void anInputNeverReflectedShowsNull() {
        try (final Store store = Store.open(root)) {
            createStored(store);
            assertThat(rows(store, "materialized_view_inputs"))
                    .containsExactly(Arrays.asList("w", "t", "EXACT", 0L, null));

            store.views().begin("w");
            store.views().cleared("w", TimeSpans.ALL, Map.of("t", TimeSpans.ALL), Map.of("t", 4L));

            assertThat(rows(store, "materialized_view_inputs")).containsExactly(List.of("w", "t", "EXACT", 0L, 4L));
        }
    }

    /// The three listings are empty for a store with tables and no view.
    @Test
    void noViewNoRows() {
        try (final Cdb cdb = Cdb.open(root)) {
            createTable(cdb);
            assertThat(cdb.run("select * from materialized_views()").rowCount()).isZero();
            assertThat(cdb.run("select * from materialized_view_inputs()").rowCount()).isZero();
            assertThat(cdb.run("select view_name from materialized_view_stats()").rowCount()).isZero();
        }
    }

    /// `tables()` gives a view the type `M` and `matView`, a table `T`.
    @Test
    void tablesTellsAView() {
        try (final Cdb cdb = Cdb.open(root)) {
            createRefreshed(cdb);
            final CdbResult result = cdb.run("select table_name, matView, table_type from tables()");
            assertThat(result.rowCount()).isEqualTo(2);
            assertThat(result.getText(0, 0)).isEqualTo("t");
            assertThat(result.getBoolean(0, 1)).isFalse();
            assertThat(result.getText(0, 2)).isEqualTo("T");
            assertThat(result.getText(1, 0)).isEqualTo("w");
            assertThat(result.getBoolean(1, 1)).isTrue();
            assertThat(result.getText(1, 2)).isEqualTo("M");
        }
    }

    /// `SHOW CREATE TABLE` of a view gives a statement that creates the same view again once it is dropped.
    @Test
    void showCreateTableGivesTheStatementOfTheView() {
        try (final Cdb cdb = Cdb.open(root)) {
            createRefreshed(cdb);
            final String ddl = cdb.run("SHOW CREATE TABLE w").getText(0, 0);
            assertThat(ddl).isEqualTo("CREATE MATERIALIZED VIEW 'w' REFRESH EVERY 1d PARTITION BY DAY AS\n" + QUERY
                    + ";");
            cdb.run("DROP MATERIALIZED VIEW w");
            cdb.run(ddl);
            assertThat(cdb.run("SHOW CREATE TABLE w").getText(0, 0)).isEqualTo(ddl);
        }
    }

    /// The TTL and the compression of a view follow its statement, each as a statement of its own; run one after the
    /// other they give the same view again.
    @Test
    void showCreateTableGivesWhatAViewKeeps() {
        try (final Cdb cdb = Cdb.open(root)) {
            createTable(cdb);
            cdb.run("CREATE MATERIALIZED VIEW \"my view\" REFRESH ON READ PARTITION BY DAY AS " + QUERY);
            cdb.run("ALTER TABLE \"my view\" SET TTL 9 YEARS");
            cdb.run("ALTER TABLE \"my view\" SET COMPRESSION ON");
            final String ddl = cdb.run("SHOW CREATE TABLE \"my view\"").getText(0, 0);
            assertThat(ddl).endsWith(QUERY + ";\nALTER TABLE \"my view\" SET TTL 9 YEARS;"
                    + "\nALTER TABLE \"my view\" SET COMPRESSION ON;");
            cdb.run("DROP MATERIALIZED VIEW \"my view\"");
            for (final String statement : ddl.split(";\n")) {
                cdb.run(statement);
            }
            assertThat(cdb.run("SHOW CREATE TABLE \"my view\"").getText(0, 0)).isEqualTo(ddl);
        }
    }

    /// `EXPLAIN` of a `CREATE MATERIALIZED VIEW` has a line for the input and creates nothing.
    @Test
    void explainShowsTheMappingOfEachInput() {
        try (final Cdb cdb = Cdb.open(root)) {
            createTable(cdb);
            final CdbResult plan = cdb.run("EXPLAIN " + CREATE);
            assertThat(plan.getText(0, 0)).startsWith("CreateView w (");
            assertThat(plan.getText(1, 0)).startsWith("  Input t EXACT bucket=1m before=0us after=0us");
            assertThat(cdb.run("select * from materialized_views()").rowCount()).isZero();
        }
    }

    /// The text of a `CreateView`: the definition and the refresh, a line per input, then the query.
    @Test
    void createViewPlanText() {
        final ViewDef view = new ViewDef("SELECT 1", new RefreshPolicy(RefreshPolicy.Kind.ON_CLOSE, 5_000_000L),
                List.of(new ViewInput("t", ViewMapping.BOUNDED, 1L, "m", 0L, 10_000_000L),
                        new ViewInput("u", ViewMapping.FULL, 0L, null, 0L, 0L)));
        final TableDef def = new TableDef("w", List.of(new ColumnDef("ts", CdbType.TIMESTAMP)), 0, PartitionBy.DAY,
                List.of(), 0L, false, view);
        final Plan query = new Plan.FileScan("read_parquet", List.of(), -1, List.of(),
                List.of(new Field("ts", CdbType.TIMESTAMP)));
        assertThat(PlanText.of(new Plan.CreateView(def, true, query))).isEqualTo("CreateView w if not exists"
                + " (ts:TIMESTAMP) timestamp=0 partition=DAY dedup=[] ttlMicros=0 REFRESH ON CLOSE DELAY 5s\n"
                + "  Input t BOUNDED bucket=1m before=0us after=10000000us\n"
                + "  Input u FULL bucket=none before=0us after=0us\n"
                + PlanText.of(query).indent(2));
    }

    /// The texts of the other three changes; a range prints half-open, as a scan's does.
    @Test
    void otherChangesPlanText() {
        assertThat(PlanText.of(new Plan.DropView("w", true, 0))).isEqualTo("DropView w ifExists\n");
        assertThat(PlanText.of(new Plan.SetRefresh("w", new RefreshPolicy(RefreshPolicy.Kind.EVERY, 90_000_000L))))
                .isEqualTo("SetRefresh w REFRESH EVERY 90s\n");
        assertThat(PlanText.of(new Plan.RefreshView("w", null, false))).isEqualTo("RefreshView w changed\n");
        assertThat(PlanText.of(new Plan.RefreshView("w", null, true))).isEqualTo("RefreshView w full\n");
        assertThat(PlanText.of(new Plan.RefreshView("w", TimeSpans.of(0L, 999_999L), false)))
                .isEqualTo("RefreshView w [1970-01-01T00:00:00Z, 1970-01-01T00:00:01Z)\n");
    }

    private static List<String> columnNames(final CdbResult result) {
        return IntStream.range(0, result.columnCount()).mapToObj(result::columnName).toList();
    }

    private static void createRefreshed(final Cdb cdb) {
        createTable(cdb);
        cdb.run(CREATE);
        cdb.run("REFRESH MATERIALIZED VIEW w");
    }

    // a table and a view over it, of which nothing was ever stored
    private static void createStored(final Store store) {
        final List<ColumnDef> columns = List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("v", CdbType.LONG));
        store.create(new TableDef("t", columns, 0, PartitionBy.DAY, List.of(), 0L), false);
        store.create(new TableDef("w", columns, 0, PartitionBy.DAY, List.of(), 0L).withView(new ViewDef(
                "SELECT ts, sum(v) AS v FROM t SAMPLE BY 1d", new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0L),
                List.of(new ViewInput("t", ViewMapping.EXACT, 1L, "d", 0L, 0L)))), false);
    }

    private static List<List<Object>> rows(final Store store, final String function) {
        return Rows.drain(Catalog.open(
                new Plan.Source(function, List.of(), Catalog.fields(function, List.of())), store));
    }

    // three rows of one symbol in two minutes long past
    private static void createTable(final Cdb cdb) {
        cdb.run("CREATE TABLE t (ts TIMESTAMP, s SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        insert(cdb, "2025-11-10T00:00:01.000000Z");
        insert(cdb, "2025-11-10T00:00:02.000000Z");
        insert(cdb, "2025-11-10T00:01:01.000000Z");
    }

    private static void insert(final Cdb cdb, final String ts) {
        cdb.run("INSERT INTO t VALUES ('" + ts + "', 'a', 1)");
    }
}
