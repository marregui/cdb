package dev.marregui.cdb.internal.planner;

import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionAction;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;

import static dev.marregui.cdb.internal.planner.ViewPlans.HOURLY;
import static dev.marregui.cdb.internal.planner.ViewPlans.NOW;
import static dev.marregui.cdb.internal.planner.ViewPlans.POS;
import static dev.marregui.cdb.internal.planner.ViewPlans.assertRefusedAtPos;
import static dev.marregui.cdb.internal.planner.ViewPlans.body;
import static dev.marregui.cdb.internal.planner.ViewPlans.create;
import static dev.marregui.cdb.internal.planner.ViewPlans.table;
import static dev.marregui.cdb.internal.planner.ViewPlans.tables;
import static dev.marregui.cdb.internal.planner.ViewPlans.view;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Which queries can be a materialised view and what a change of each input touches, every refusal with its text, and
/// the plans around a view: its four statements, a read of it, and the changes a view takes or refuses. Where a
/// refusal's position is what counts, the statement is a parse tree made here, with a position of its own.
class ViewMappingTest {

    private static final Function<String, TableDef> TABLES = tables(
            table("trades", 0, PartitionBy.DAY),
            table("quotes", 0, PartitionBy.DAY),
            table("plain", -1, PartitionBy.NONE),
            view(HOURLY)
    );

    /// A query over one table maps exactly, to the bucket its time column is floored to, however the bucket is
    /// written and whatever stands above or below it that keeps the time.
    @ParameterizedTest
    @MethodSource("bucketsOfOneTable")
    void oneTableIsExact(final String query, final long count, final String unit) {
        assertThat(inputs(query)).containsExactly(new ViewInput("trades", ViewMapping.EXACT, count, unit, 0, 0));
    }

    private static Stream<Arguments> bucketsOfOneTable() {
        return Stream.of(
                Arguments.of(HOURLY, 1, "h"),
                Arguments.of("SELECT ts, sym, avg(price) AS p FROM trades WHERE qty > 5 SAMPLE BY 15m", 15, "m"),
                Arguments.of("SELECT ts, avg(price) AS p FROM trades SAMPLE BY 1M", 1, "M"),
                Arguments.of("SELECT timestamp_floor('1d', ts) AS day, sym, sum(qty) AS q FROM trades"
                        + " GROUP BY day, sym", 1, "d"),
                Arguments.of("SELECT date_trunc('quarter', ts) AS q, sum(qty) AS s FROM trades GROUP BY q", 3, "M"),
                Arguments.of("SELECT hour, total * 2 AS twice FROM (SELECT timestamp_floor('1h', ts) AS hour,"
                        + " sum(qty) AS total FROM trades GROUP BY hour)", 1, "h"),
                Arguments.of("SELECT timestamp_floor('h', ts) AS hour, qty FROM trades", 1, "h")
        );
    }

    /// Two tables joined on one time bucket map exactly from either side.
    @Test
    void aJoinOnOneBucketIsExactFromBothSides() {
        assertThat(inputs("""
                SELECT t.hour AS hour, t.q AS q, u.p AS p
                FROM (SELECT timestamp_floor('1h', ts) AS hour, sum(qty) AS q FROM trades GROUP BY hour) t
                JOIN (SELECT timestamp_floor('1h', ts) AS hour, avg(price) AS p FROM quotes GROUP BY hour) u
                ON t.hour = u.hour
                """)).containsExactly(
                new ViewInput("trades", ViewMapping.EXACT, 1, "h", 0, 0),
                new ViewInput("quotes", ViewMapping.EXACT, 1, "h", 0, 0));
    }

    /// An ASOF join with a tolerance is bounded: a left row moves its own bucket, a right row those of every left row
    /// up to the tolerance after it.
    @Test
    void anAsOfJoinWithToleranceIsBounded() {
        assertThat(inputs("SELECT timestamp_floor('1m', t.ts) AS minute, avg(q.price) AS p FROM trades t"
                + " ASOF JOIN quotes q ON (sym) TOLERANCE 10s GROUP BY minute")).containsExactly(
                new ViewInput("trades", ViewMapping.BOUNDED, 1, "m", 0, 0),
                new ViewInput("quotes", ViewMapping.BOUNDED, 1, "m", 0, 10_000_000));
    }

    /// The same join without a bucket is bounded too: the rows it touches need no floor.
    @Test
    void anAsOfJoinNeedsNoBucket() {
        assertThat(inputs("SELECT t.ts, t.qty, q.price FROM trades t ASOF JOIN quotes q ON (sym) TOLERANCE 1s"))
                .containsExactly(
                        new ViewInput("trades", ViewMapping.BOUNDED, 0, "", 0, 0),
                        new ViewInput("quotes", ViewMapping.BOUNDED, 0, "", 0, 1_000_000));
    }

    /// A query whose changes cannot be followed is refused with the node and the reason, at the statement's position;
    /// `FULL REFRESH` takes the same query, every change of its table then changing all of the view.
    @ParameterizedTest
    @MethodSource("unboundedShapes")
    void anUnboundedShapeNeedsFullRefresh(final String query, final String why) {
        assertRefused(statement(query, false), why);
        assertThat(created(statement(query, true)).view().inputs())
                .isNotEmpty().allMatch(i -> i.mapping() == ViewMapping.FULL && i.bucketCount() == 0);
    }

    private static Stream<Arguments> unboundedShapes() {
        return Stream.of(
                Arguments.of("SELECT t.ts, q.price FROM trades t ASOF JOIN quotes q ON (sym)",
                        "ASOF JOIN without TOLERANCE: a row of the right table can change any later left row"),
                Arguments.of("SELECT t.ts, p.price FROM trades t JOIN plain p ON t.sym = p.sym",
                        "JOIN with a table without designated timestamp: plain"),
                Arguments.of("SELECT t.ts, q.price FROM trades t JOIN quotes q ON t.sym = q.sym",
                        "JOIN whose sides are not matched on the same time bucket"),
                Arguments.of("SELECT t.ts, q.price FROM trades t CROSS JOIN quotes q",
                        "CROSS JOIN: a row meets every row of the other side"),
                Arguments.of("SELECT ts, row_number() OVER (PARTITION BY sym ORDER BY ts) AS n FROM trades",
                        "a window function: a change moves the rows of other buckets"),
                Arguments.of("SELECT sym, max(ts) AS latest FROM trades GROUP BY sym",
                        "GROUP BY without a time key: a change moves the whole group"),
                Arguments.of("SELECT dateadd('h', 1, ts) AS t, sum(qty) AS q FROM trades GROUP BY t",
                        "a time column computed otherwise than by timestamp_floor or date_trunc"),
                Arguments.of(HOURLY + " LIMIT 5", "LIMIT: a change moves which rows it keeps"),
                Arguments.of("SELECT * FROM trades LATEST ON ts PARTITION BY sym",
                        "LATEST ON: a change moves which rows it keeps"),
                Arguments.of("SELECT ts, qty FROM trades",
                        "a query without a time bucket: it needs SAMPLE BY, or GROUP BY a bucket of the designated"
                                + " timestamp"),
                Arguments.of("SELECT timestamp_floor('1h', ts) AS hour, sum(qty) AS q FROM plain GROUP BY hour",
                        "a table without designated timestamp: plain"),
                Arguments.of("SELECT timestamp_floor('1d', hour) AS day, sum(q) AS q FROM (SELECT"
                                + " timestamp_floor('1h', ts) AS hour, sum(qty) AS q FROM trades GROUP BY hour)"
                                + " GROUP BY day",
                        "a time bucket of another time bucket: 1d of 1h")
        );
    }

    /// What answers otherwise without a change of a table, or otherwise when only some buckets are computed, is
    /// refused whatever the refresh.
    @ParameterizedTest
    @MethodSource("neverShapes")
    void noRefreshAllowsThese(final String query, final String why) {
        assertRefused(statement(query, false), why);
        assertRefused(statement(query, true), why);
    }

    private static Stream<Arguments> neverShapes() {
        return Stream.of(
                Arguments.of(HOURLY + " FILL(prev)",
                        "SAMPLE BY with FILL: a bucket would depend on the ones before it"),
                Arguments.of("SELECT ts, sum(qty) AS q FROM trades WHERE ts > dateadd('d', -1, now()) SAMPLE BY 1h",
                        "now(): it answers otherwise each time it runs"),
                Arguments.of("SELECT ts, sum(rnd_double()) AS r FROM trades SAMPLE BY 1h",
                        "rnd_double(): it answers otherwise each time it runs"),
                Arguments.of("SELECT ts, sum(qty) AS q FROM trades WHERE sym IN (SELECT sym FROM plain) SAMPLE BY 1h",
                        "an IN subquery: a change of its answer can change every row"),
                Arguments.of("SELECT timestamp_floor('1-', ts) AS t, sum(qty) AS q FROM trades GROUP BY t",
                        "timestamp_floor(): unknown time unit [function=timestamp_floor, unit=-]"),
                Arguments.of("SELECT timestamp_floor('1,', ts) AS t, sum(qty) AS q FROM trades GROUP BY t",
                        "timestamp_floor(): unknown time unit [function=timestamp_floor, unit=,]"),
                Arguments.of("SELECT timestamp_floor('1n', ts) AS t, sum(qty) AS q FROM trades GROUP BY t",
                        "timestamp_floor(): unknown time unit [function=timestamp_floor, unit=n]"),
                Arguments.of("SELECT timestamp_floor('0h', ts) AS t, sum(qty) AS q FROM trades GROUP BY t",
                        "timestamp_floor(): timestamp_floor stride must be positive [unit=0h]"),
                Arguments.of("SELECT date_trunc('HOUR', ts) AS t, sum(qty) AS q FROM trades GROUP BY t",
                        "date_trunc(): unknown date_trunc unit [unit=HOUR]"),
                Arguments.of("SELECT ts, max(date_trunc('hours', ts)) AS t FROM trades SAMPLE BY 1h",
                        "date_trunc(): unknown date_trunc unit [unit=hours]"),
                Arguments.of("SELECT x FROM long_sequence(3)",
                        "table function long_sequence: it does not tell when its rows change"),
                Arguments.of("SELECT hour, sum(total) AS s FROM (SELECT ts AS hour, total FROM v) GROUP BY hour",
                        "another materialized view: v"),
                Arguments.of("WITH h AS (SELECT timestamp_floor('1h', ts) AS hour, sum(qty) AS q FROM trades"
                                + " GROUP BY hour) SELECT a.hour, b.q FROM h a JOIN h b ON a.hour = b.hour",
                        "a WITH query read more than once: h")
        );
    }

    /// `FULL REFRESH` of a query whose changes can be followed keeps following them, and one with no time column is
    /// refused: the store needs one to hold the rows by.
    @Test
    void fullRefreshWithAndWithoutATimeColumn() {
        assertThat(created(statement(HOURLY, true)).view().inputs())
                .containsExactly(new ViewInput("trades", ViewMapping.EXACT, 1, "h", 0, 0));
        assertRefused(statement("SELECT sym, sum(qty) AS q FROM trades GROUP BY sym", true),
                "a query that returns no time column");
    }

    /// `REFRESH` left out is `ON READ`, and an input is `FULL` only where the statement says `FULL REFRESH`: a refresh
    /// clause that is written does not make it so.
    @Test
    void whatTheClausesLeftOutMean() {
        final String latest = " AS SELECT sym, max(ts) AS latest FROM trades GROUP BY sym";
        final ViewDef none = created("CREATE MATERIALIZED VIEW w AS " + HOURLY);
        assertThat(none.refresh()).isEqualTo(new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0));
        assertThat(none.inputs()).extracting(ViewInput::mapping).containsExactly(ViewMapping.EXACT);
        assertThat(created("CREATE MATERIALIZED VIEW w REFRESH EVERY 5s AS " + HOURLY).inputs())
                .isEqualTo(none.inputs());
        assertThatThrownBy(() -> plan("CREATE MATERIALIZED VIEW w REFRESH EVERY 5s" + latest))
                .isInstanceOf(CdbException.class).hasMessageContaining("GROUP BY without a time key");
        final ViewDef full = created("CREATE MATERIALIZED VIEW w FULL REFRESH" + latest);
        assertThat(full.refresh()).isEqualTo(none.refresh());
        assertThat(full.inputs()).extracting(ViewInput::mapping).containsExactly(ViewMapping.FULL);
    }

    /// A refusal's position counts from the start of the statement as sent, not of the view's query: at a word of the
    /// query for what is wrong there, at `CREATE` for a query that cannot be a view.
    @Test
    void aRefusalsPositionIsInTheWholeStatement() {
        final String before = "/* hourly */ EXPLAIN ";
        final String unknown = before + "CREATE MATERIALIZED VIEW w REFRESH ON COMMIT AS SELECT ts, sum(gone) AS total"
                + " FROM trades SAMPLE BY 1h";
        assertThatThrownBy(() -> plan(unknown)).isInstanceOfSatisfying(CdbException.class,
                e -> assertThat(e.position()).isEqualTo(unknown.indexOf("gone")));
        assertThatThrownBy(() -> plan(before + "CREATE MATERIALIZED VIEW w AS " + HOURLY + " LIMIT 5"))
                .isInstanceOfSatisfying(CdbException.class,
                        e -> assertThat(e.position()).isEqualTo(before.length()));
    }

    /// The view's table has the query's columns, the bucket as its designated timestamp, the base's partitions unless
    /// the statement names others, and the refresh and text of the statement.
    @Test
    void theStoredTable() {
        final Plan.CreateView plan = (Plan.CreateView) plan(statement(HOURLY, false));
        assertThat(plan.ifNotExists()).isFalse();
        assertThat(plan.query().fields()).hasSize(2);
        assertThat(plan.def()).isEqualTo(new TableDef("w", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP), new ColumnDef("total", CdbType.LONG)), 0, PartitionBy.DAY,
                List.of(), 0).withView(new ViewDef(HOURLY, new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0),
                List.of(new ViewInput("trades", ViewMapping.EXACT, 1, "h", 0, 0)))));
        final TableDef monthly = created(create(HOURLY, new Ast.Refresh("every", 5_000_000, 0), false, "MONTH"));
        assertThat(monthly.partitionBy()).isEqualTo(PartitionBy.MONTH);
        assertThat(monthly.view().refresh()).isEqualTo(new RefreshPolicy(RefreshPolicy.Kind.EVERY, 5_000_000));
    }

    /// A name in use is refused; `IF NOT EXISTS` lets an existing view pass to the runner, never an existing table.
    @Test
    void aNameInUse() {
        final Ast.QueryBody body = body(HOURLY);
        assertThatThrownBy(() -> plan(new Ast.CreateView("v", false, null, false, null, body, HOURLY, POS)))
                .isInstanceOf(CdbException.class).hasMessage("cannot create existing table [table=v]");
        assertThatThrownBy(() -> plan(new Ast.CreateView("trades", true, null, false, null, body, HOURLY, POS)))
                .isInstanceOf(CdbException.class).hasMessage("cannot create existing table [table=trades]");
        assertThat(plan(new Ast.CreateView("v", true, null, false, null, body, HOURLY, POS)))
                .isInstanceOfSatisfying(Plan.CreateView.class, c -> assertThat(c.ifNotExists()).isTrue());
    }

    /// The other three statements name a view by its catalog spelling, and one that is not there, to drop, as it was
    /// written. A range's ends are times in microseconds, both in it, so one instant is a range.
    @Test
    void dropAlterAndRefresh() {
        assertThat(plan(new Ast.DropView("V", true, POS))).isEqualTo(new Plan.DropView("v", true, POS));
        assertThat(plan(new Ast.DropView("Nope", false, POS))).isEqualTo(new Plan.DropView("Nope", false, POS));
        assertThat(plan(new Ast.DropView("Nope", true, POS))).isEqualTo(new Plan.DropView("Nope", true, POS));
        assertThat(plan(new Ast.AlterView("V", new Ast.Refresh("on commit", 0, POS), POS)))
                .isEqualTo(new Plan.SetRefresh("v", new RefreshPolicy(RefreshPolicy.Kind.ON_COMMIT, 0)));
        assertThat(plan(new Ast.RefreshView("v", null, null, true, POS)))
                .isEqualTo(new Plan.RefreshView("v", null, true));
        assertThat(plan(new Ast.RefreshView("V", null, null, false, POS)))
                .isEqualTo(new Plan.RefreshView("v", null, false));
        final Ast.Expr second = expr("'1970-01-01T00:00:01'");
        assertThat(plan(new Ast.RefreshView("v", second, second, false, POS)))
                .isEqualTo(new Plan.RefreshView("v", TimeSpans.of(1_000_000L, 1_000_000L), false));
        assertThat(plan(new Ast.RefreshView("v", second, expr("'1970-01-01T00:00:01.000001'"), false, POS)))
                .isEqualTo(new Plan.RefreshView("v", TimeSpans.of(1_000_000L, 1_000_001L), false));
        assertThat(plan(new Ast.RefreshView("v", expr("'2026-11-01'"), expr("now()"), false, POS)))
                .isInstanceOfSatisfying(Plan.RefreshView.class, r -> {
                    final TimeSpans range = r.range();
                    assertThat(range.fromMicros()).containsExactly(Times.parse("2026-11-01", 0));
                    assertThat(range.toMicros()).containsExactly(NOW);
                });
    }

    /// The other three statements refuse a plain table, an absent view, a refresh of no kind there is and a range
    /// that is none.
    @Test
    void dropAlterAndRefreshRefusals() {
        final String table = "cannot use a table as a materialized view [table=trades]";
        final Ast.Refresh onRead = new Ast.Refresh("on read", 0, POS);
        assertFails(new Ast.DropView("trades", true, POS), table);
        assertFails(new Ast.AlterView("trades", onRead, POS), table);
        assertFails(new Ast.RefreshView("trades", null, null, false, POS), table);
        assertFails(new Ast.AlterView("nope", onRead, POS), "cannot find materialized view [view=nope]");
        assertFails(new Ast.RefreshView("nope", null, null, false, POS), "cannot find materialized view [view=nope]");
        assertFails(new Ast.AlterView("v", new Ast.Refresh("at noon", 0, POS), 0),
                "cannot refresh a view this way [refresh=at noon]");
        assertFails(new Ast.RefreshView("v", expr("'1970-01-01T00:00:01.000001'"), expr("'1970-01-01T00:00:01'"),
                false, POS),
                "cannot refresh a range that ends before it starts [view=v, fromMicros=1000001, toMicros=1000000]");
        assertFails(new Ast.RefreshView("v", expr("rnd_double()::timestamp"), expr("now()"), false, POS),
                "cannot refresh a range whose end is not a constant timestamp [view=v]");
    }

    /// A view's name in FROM reads its stored rows and its query's plan, under the view's columns and time. A
    /// refresh, which has no statement, gets the same.
    @Test
    void aReadIsAViewScan() {
        assertThat(plan("SELECT * FROM v")).isInstanceOfSatisfying(Plan.ViewScan.class, s -> {
            assertThat(s.view()).isEqualTo("v");
            assertThat(PlanText.of(s.stored())).isEqualTo(PlanText.of(Planner.scan(TABLES.apply("v"))));
            assertThat(PlanText.of(s.query())).isEqualTo(PlanText.of(plan(HOURLY)));
            assertThat(s.timestamp()).isZero();
            assertThat(s.query().fields()).isEqualTo(s.stored().fields());
            assertThat(s.inputs()).isEqualTo(TABLES.apply("v").view().inputs());
            assertThat(PlanText.of(ViewPlanner.scan(TABLES.apply("v"), TABLES, NOW))).isEqualTo(PlanText.of(s));
        });
        assertThat(PlanText.of(plan("SELECT x.ts, sum(x.total) AS s FROM v x SAMPLE BY 1d"))).contains("ViewScan v");
    }

    /// A view whose query no longer plans, a column or its table gone or its columns others, answers its stored rows;
    /// a refresh of it says so.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT ts, sum(gone) AS total FROM trades SAMPLE BY 1h",
            "SELECT ts, sum(qty) AS total FROM gone SAMPLE BY 1h",
            "SELECT ts, avg(price) AS total FROM trades SAMPLE BY 1h"
    })
    void aReadOfABrokenViewIsItsStoredRows(final String query) {
        final TableDef broken = view(query);
        final Function<String, TableDef> tables = name -> "v".equals(name) ? broken : TABLES.apply(name);
        assertThat(PlanText.of(Planner.plan(Parser.parse("SELECT * FROM v"), tables, NOW)))
                .isEqualTo(PlanText.of(Planner.scan(broken)));
        assertThatThrownBy(() -> ViewPlanner.scan(broken, tables, NOW)).isInstanceOf(CdbException.class);
    }

    /// A time range over a view narrows the scan of its stored rows and stays as a filter, which the rows its query
    /// computes need; a condition on another column narrows nothing.
    @Test
    void aFilterNarrowsTheStoredRowsAndStays() {
        final long from = Times.parse("2026-11-10", 0);
        assertThat(plan("SELECT * FROM v WHERE ts >= '2026-11-10' AND total > 3"))
                .isInstanceOfSatisfying(Plan.Filter.class, f -> assertThat(f.child())
                        .isInstanceOfSatisfying(Plan.ViewScan.class, s -> {
                            assertThat(s.stored().fromColumnUnit()).isEqualTo(from);
                            assertThat(s.stored().toColumnUnit()).isEqualTo(Long.MAX_VALUE);
                            assertThat(s.stored().terms()).isEmpty();
                            assertThat(PlanText.of(s.query())).isEqualTo(PlanText.of(plan(HOURLY)));
                        }));
        assertThat(plan("SELECT * FROM v WHERE total > 3"))
                .isInstanceOfSatisfying(Plan.Filter.class, f -> assertThat(PlanText.of(f.child()))
                        .isEqualTo(PlanText.of(plan("SELECT * FROM v"))));
    }

    /// Rows and columns of a view come from its query alone: every statement that writes either is refused.
    @ParameterizedTest
    @MethodSource("changesOfAView")
    void aViewRefusesWritesAndColumnChanges(final String sql, final String operation) {
        assertThatThrownBy(() -> plan(sql)).isInstanceOfSatisfying(CdbException.class,
                        e -> assertThat(e.position()).isNotNegative())
                .hasMessage("cannot " + operation + " a materialized view [view=v]");
    }

    private static Stream<Arguments> changesOfAView() {
        return Stream.of(
                Arguments.of("INSERT INTO v VALUES ('2026-11-10', 1)", "insert into"),
                Arguments.of("UPDATE v SET total = 1", "update"),
                Arguments.of("DELETE FROM v", "delete from"),
                Arguments.of("TRUNCATE TABLE v", "truncate"),
                Arguments.of("DROP TABLE v", "drop as a table"),
                Arguments.of("ALTER TABLE v ADD COLUMN c LONG", "alter the columns of"),
                Arguments.of("ALTER TABLE v DROP COLUMN total", "alter the columns of"),
                Arguments.of("ALTER TABLE v RENAME COLUMN total TO t", "alter the columns of")
        );
    }

    /// Disk space is the user's to manage: a view's partitions are dropped, detached, attached again and compressed,
    /// and age out, as a table's.
    @Test
    void aViewTakesPartitionChanges() {
        assertThat(plan("ALTER TABLE v DROP PARTITION LIST '2026-11-10'")).isInstanceOfSatisfying(
                Plan.DropPartitions.class, d -> assertThat(d.action()).isEqualTo(PartitionAction.DROP));
        assertThat(plan("ALTER TABLE v DETACH PARTITION LIST '2026-11-10'")).isInstanceOfSatisfying(
                Plan.DropPartitions.class, d -> assertThat(d.action()).isEqualTo(PartitionAction.DETACH));
        assertThat(plan("ALTER TABLE v ATTACH PARTITION LIST '2026-11-10'")).isInstanceOfSatisfying(
                Plan.DropPartitions.class, d -> assertThat(d.action()).isEqualTo(PartitionAction.ATTACH));
        assertThat(plan("ALTER TABLE v SET TTL 30 DAYS")).isInstanceOf(Plan.SetTtl.class);
        assertThat(plan(new Ast.SetCompression("v", true, POS))).isInstanceOf(Plan.SetCompression.class);
    }

    private static void assertRefused(final Ast.CreateView statement, final String why) {
        assertFails(statement, "cannot create a materialized view over " + why + " [view=w]");
    }

    private static void assertFails(final Ast.Statement statement, final String message) {
        assertRefusedAtPos(() -> plan(statement)).hasMessage(message);
    }

    private static List<ViewInput> inputs(final String query) {
        return created(statement(query, false)).view().inputs();
    }

    private static TableDef created(final Ast.CreateView statement) {
        return ((Plan.CreateView) plan(statement)).def();
    }

    private static ViewDef created(final String sql) {
        return created((Ast.CreateView) Parser.parse(sql)).view();
    }

    private static Ast.CreateView statement(final String query, final boolean fullRefresh) {
        return create(query, null, fullRefresh, null);
    }

    private static Ast.Expr expr(final String text) {
        return ((Ast.Select) body("SELECT " + text)).items().getFirst().expr();
    }

    private static Plan plan(final String sql) {
        return plan(Parser.parse(sql));
    }

    private static Plan plan(final Ast.Statement statement) {
        return Planner.plan(statement, TABLES, NOW);
    }
}
