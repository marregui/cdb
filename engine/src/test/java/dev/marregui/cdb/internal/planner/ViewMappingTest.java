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
            new TableDef("timed", List.of(
                    new ColumnDef("ts", CdbType.TIMESTAMP),
                    new ColumnDef("at", CdbType.TIMESTAMP),
                    new ColumnDef("n", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0),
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
                Arguments.of("SELECT date_trunc('microsecond', ts) AS t, sum(qty) AS s FROM trades GROUP BY t", 1, "U"),
                Arguments.of("SELECT date_trunc('millisecond', ts) AS t, sum(qty) AS s FROM trades GROUP BY t", 1, "T"),
                Arguments.of("SELECT date_trunc('second', ts) AS t, sum(qty) AS s FROM trades GROUP BY t", 1, "s"),
                Arguments.of("SELECT date_trunc('minute', ts) AS t, sum(qty) AS s FROM trades GROUP BY t", 1, "m"),
                Arguments.of("SELECT date_trunc('hour', ts) AS t, sum(qty) AS s FROM trades GROUP BY t", 1, "h"),
                Arguments.of("SELECT date_trunc('day', ts) AS t, sum(qty) AS s FROM trades GROUP BY t", 1, "d"),
                Arguments.of("SELECT date_trunc('week', ts) AS t, sum(qty) AS s FROM trades GROUP BY t", 1, "w"),
                Arguments.of("SELECT date_trunc('month', ts) AS t, sum(qty) AS s FROM trades GROUP BY t", 1, "M"),
                Arguments.of("SELECT date_trunc('year', ts) AS t, sum(qty) AS s FROM trades GROUP BY t", 1, "y"),
                Arguments.of(HOURLY + " ORDER BY ts DESC", 1, "h"),
                Arguments.of("SELECT hour, q FROM (SELECT timestamp_floor('1h', ts) AS hour, sum(qty) AS q FROM trades"
                        + " GROUP BY hour ORDER BY q)", 1, "h"),
                Arguments.of("SELECT timestamp_floor('1h', ts) AS hour, (SELECT sum(pos) FROM json_each(sym)) AS n"
                        + " FROM trades", 1, "h"),
                Arguments.of("SELECT hour, total * 2 AS twice FROM (SELECT timestamp_floor('1h', ts) AS hour,"
                        + " sum(qty) AS total FROM trades GROUP BY hour)", 1, "h"),
                Arguments.of("SELECT timestamp_floor('h', ts) AS hour, qty FROM trades", 1, "h"),
                Arguments.of("SELECT timestamp_floor('2147483647s', ts) AS t, qty FROM trades", 2_147_483_647, "s"),
                Arguments.of(HOURLY + " FILL(none)", 1, "h"),
                Arguments.of("SELECT timestamp_floor('1h', hour) AS h2, sum(q) AS q FROM (SELECT"
                        + " timestamp_floor('1h', ts) AS hour, sum(qty) AS q FROM trades GROUP BY hour) GROUP BY h2",
                        1, "h")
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

    /// The terms of a join beside the one of the time bucket change nothing, in any order, whichever side the view
    /// takes its time from.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT t.hour AS hour, u.p AS p FROM %1$s t JOIN %2$s u ON u.hour = t.hour",
            "SELECT u.hour AS hour, u.p AS p FROM %1$s t JOIN %2$s u ON t.hour = u.hour",
            "SELECT t.hour AS hour, u.p AS p FROM %1$s t LEFT JOIN %2$s u ON t.q > u.p AND t.hour = u.hour",
            "SELECT t.hour AS hour, u.p AS p FROM %1$s t JOIN %2$s u ON t.q = u.p AND t.hour = u.hour",
            "SELECT t.hour AS hour, u.p AS p FROM %1$s t JOIN %2$s u ON t.hour = t.hour AND t.hour = u.hour",
            "SELECT t.hour AS hour, u.p AS p FROM %1$s t JOIN %2$s u ON true AND t.hour = u.hour"
    })
    void aJoinOnOneBucketAndOtherTermsIsExact(final String query) {
        assertThat(inputs(query.formatted(
                "(SELECT timestamp_floor('1h', ts) AS hour, sum(qty) AS q FROM trades GROUP BY hour)",
                "(SELECT timestamp_floor('1h', ts) AS hour, avg(price) AS p FROM quotes GROUP BY hour)")))
                .containsExactly(new ViewInput("trades", ViewMapping.EXACT, 1, "h", 0, 0),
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

    /// Two tolerances that together pass the end of time reach every later left row, not one before the change.
    @Test
    void tolerancesDoNotPassTheEndOfTime() {
        final String near = "(SELECT q.ts, q.sym, r.price FROM quotes q ASOF JOIN quotes r ON (sym)"
                + " TOLERANCE 5000000000000s)";
        assertThat(inputs("SELECT t.ts, n.price FROM trades t ASOF JOIN " + near + " n ON (sym)"
                + " TOLERANCE 5000000000000s")).last()
                .isEqualTo(new ViewInput("quotes", ViewMapping.BOUNDED, 0, "", 0, Long.MAX_VALUE));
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
                Arguments.of("SELECT DISTINCT ts FROM trades", "SELECT DISTINCT: use GROUP BY with a time bucket"),
                Arguments.of("SELECT ts FROM trades UNION ALL SELECT ts FROM quotes",
                        "UNION ALL: a row can come from either side"),
                Arguments.of("SELECT ts FROM trades EXCEPT SELECT ts FROM quotes",
                        "EXCEPT: a row can come from either side"),
                Arguments.of("SELECT t.ts, e.pos FROM trades t CROSS JOIN json_each(t.sym) e",
                        "json_each: its rows have no time of their own"),
                Arguments.of("SELECT newest, q FROM (SELECT ts, max(ts) AS newest, sum(qty) AS q FROM trades"
                        + " SAMPLE BY 1h)", "SAMPLE BY whose bucket is not the view's time column"),
                Arguments.of("SELECT q.ts AS quoted, t.qty FROM trades t ASOF JOIN quotes q ON (sym) TOLERANCE 1s",
                        "ASOF JOIN whose left timestamp is not the view's time column"),
                Arguments.of("SELECT t.ts, q.price FROM (SELECT timestamp_floor('1h', ts) AS ts, sym FROM trades"
                                + " ORDER BY ts) TIMESTAMP(ts) t ASOF JOIN quotes q ON (sym) TOLERANCE 1s",
                        "ASOF JOIN of time buckets: its sides must be tables"),
                Arguments.of("SELECT t.ts, q.price FROM trades t ASOF JOIN (SELECT timestamp_floor('1h', ts) AS ts,"
                                + " sym, price FROM quotes ORDER BY ts) TIMESTAMP(ts) q ON (sym) TOLERANCE 1s",
                        "ASOF JOIN of time buckets: its sides must be tables"),
                Arguments.of("SELECT t.ts, q.price FROM (SELECT ts, sym FROM trades LIMIT 5) t"
                                + " ASOF JOIN quotes q ON (sym) TOLERANCE 1s",
                        "LIMIT: a change moves which rows it keeps"),
                Arguments.of("SELECT t.ts, q.price FROM trades t ASOF JOIN (SELECT ts, sym, price FROM quotes LIMIT 5)"
                                + " q ON (sym) TOLERANCE 1s",
                        "LIMIT: a change moves which rows it keeps"),
                Arguments.of("SELECT u.hour AS hour, t.q FROM (SELECT timestamp_floor('1h', ts) AS hour,"
                                + " sum(qty) AS q FROM trades GROUP BY hour) t LEFT JOIN (SELECT"
                                + " timestamp_floor('1h', ts) AS hour FROM quotes GROUP BY hour) u ON t.hour = u.hour",
                        "JOIN whose matched time bucket is not the view's time column"),
                Arguments.of("SELECT t.hour AS hour FROM (SELECT timestamp_floor('1h', ts) AS hour FROM trades LIMIT 5)"
                                + " t JOIN (SELECT timestamp_floor('1h', ts) AS hour FROM quotes) u ON t.hour = u.hour",
                        "LIMIT: a change moves which rows it keeps"),
                Arguments.of("SELECT t.hour AS hour FROM (SELECT timestamp_floor('1h', ts) AS hour FROM trades)"
                                + " t JOIN (SELECT timestamp_floor('1h', ts) AS hour FROM quotes LIMIT 5) u"
                                + " ON t.hour = u.hour",
                        "LIMIT: a change moves which rows it keeps"),
                Arguments.of("SELECT t.hour AS hour FROM (SELECT timestamp_floor('1h', ts) AS hour FROM trades)"
                                + " t JOIN (SELECT timestamp_floor('2h', ts) AS hour FROM quotes) u ON t.hour = u.hour",
                        "JOIN whose sides are not matched on the same time bucket"),
                Arguments.of("SELECT t.hour AS hour FROM (SELECT timestamp_floor('1h', ts) AS hour FROM trades)"
                                + " t JOIN (SELECT timestamp_floor('1d', ts) AS hour FROM quotes) u ON t.hour = u.hour",
                        "JOIN whose sides are not matched on the same time bucket"),
                Arguments.of("SELECT t.ts, q.price FROM trades t JOIN quotes q"
                                + " ON timestamp_floor('1h', t.ts) = timestamp_floor('2h', q.ts)",
                        "JOIN whose sides are not matched on the same time bucket"),
                Arguments.of("SELECT t.ts, q.price FROM trades t JOIN quotes q"
                                + " ON timestamp_floor('1h', t.ts) = timestamp_floor('1d', q.ts)",
                        "JOIN whose sides are not matched on the same time bucket"),
                Arguments.of("SELECT t.ts, q.price FROM trades t JOIN quotes q"
                                + " ON dateadd('h', 1, t.ts) = q.ts AND t.ts = dateadd('h', 1, q.ts)",
                        "JOIN whose sides are not matched on the same time bucket"),
                Arguments.of("SELECT timestamp_floor('1h', dateadd('h', 1, ts)) AS hour, qty FROM trades",
                        "a time column computed otherwise than by timestamp_floor or date_trunc"),
                Arguments.of("SELECT timestamp_floor('2147483648s', ts) AS t, qty FROM trades",
                        "a time column computed otherwise than by timestamp_floor or date_trunc"),
                Arguments.of("SELECT coalesce(ts, ts) AS t, qty FROM trades",
                        "a time column computed otherwise than by timestamp_floor or date_trunc"),
                Arguments.of("SELECT other, qty FROM (SELECT at AS other, n AS qty FROM timed)",
                        "a time column that is not the designated timestamp of its table: at"),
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
                        "a time bucket of another time bucket: 1d of 1h"),
                Arguments.of("SELECT timestamp_floor('2h', hour) AS h2, sum(q) AS q FROM (SELECT"
                                + " timestamp_floor('1h', ts) AS hour, sum(qty) AS q FROM trades GROUP BY hour)"
                                + " GROUP BY h2",
                        "a time bucket of another time bucket: 2h of 1h"),
                Arguments.of("SELECT coalesce('2026-01-01'::timestamp, ts) AS t, qty FROM trades",
                        "a time column computed otherwise than by timestamp_floor or date_trunc"),
                Arguments.of("SELECT t.ts FROM trades t JOIN (SELECT '2026-01-01'::timestamp AS at) s"
                        + " ON t.ts = s.at", "a time column computed otherwise than by timestamp_floor or date_trunc"),
                Arguments.of("SELECT t.at AS at, q.price FROM timed t JOIN quotes q ON t.ts = q.ts",
                        "JOIN whose matched time bucket is not the view's time column")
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
                Arguments.of("SELECT ts, row_number() OVER (PARTITION BY rnd_double() ORDER BY ts) AS n FROM trades",
                        "rnd_double(): it answers otherwise each time it runs"),
                Arguments.of("SELECT t.ts FROM trades t JOIN quotes q ON t.price > rnd_double()",
                        "rnd_double(): it answers otherwise each time it runs"),
                Arguments.of("SELECT ts, (SELECT sum(pos) FROM json_each(sym) WHERE now() > ts) AS n FROM trades",
                        "now(): it answers otherwise each time it runs"),
                Arguments.of("SELECT ts, (SELECT sum(hour(now())) FROM json_each(sym)) AS n FROM trades",
                        "now(): it answers otherwise each time it runs"),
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
                        "a WITH query read more than once: h"),
                Arguments.of("SELECT ts, qty FROM read_csv('a.csv')",
                        "table function read_csv: it does not tell when its rows change"),
                Arguments.of("SELECT timestamp_floor('', ts) AS hour, sum(qty) AS q FROM trades GROUP BY hour",
                        "timestamp_floor(): timestamp_floor stride must be positive [unit=]"),
                Arguments.of("SELECT timestamp_floor('99999999999h', ts) AS hour, sum(qty) AS q FROM trades"
                        + " GROUP BY hour",
                        "timestamp_floor(): invalid timestamp_floor unit [unit=99999999999h]"),
                Arguments.of("SELECT timestamp_floor('1xh', ts) AS hour, sum(qty) AS q FROM trades GROUP BY hour",
                        "timestamp_floor(): invalid timestamp_floor unit [unit=1xh]"),
                Arguments.of("SELECT timestamp_floor('12', ts) AS hour, sum(qty) AS q FROM trades GROUP BY hour",
                        "timestamp_floor(): unknown time unit [function=timestamp_floor, unit=2]"),
                Arguments.of("SELECT timestamp_floor(sym, ts) AS hour, sum(qty) AS q FROM trades GROUP BY hour",
                        "timestamp_floor(): argument must be a constant [function=timestamp_floor]"),
                Arguments.of("SELECT date_trunc('decade', ts) AS hour, sum(qty) AS q FROM trades GROUP BY hour",
                        "date_trunc(): unknown date_trunc unit [unit=decade]")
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
        assertRefused(statement("SELECT qty FROM trades", false), "a query that returns no time column");
        assertRefused(statement("SELECT '2026-01-01'::timestamp AS ts", true), "a query that reads no table");
        assertRefused(statement("SELECT 1 AS n", false),
                "table function one_row: it has no designated timestamp");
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

    /// A view's rows come in the order of its own timestamp, oldest first: an ASOF join reads them by it and by no
    /// other time column of the view, and a newest row or order of them is not read backwards.
    @Test
    void aViewIsReadInItsTimeOrder() {
        assertThat(PlanText.of(plan("SELECT * FROM v a ASOF JOIN trades b"))).startsWith("AsOfJoin left ts=$0");
        assertThat(PlanText.of(plan("SELECT * FROM v ORDER BY ts DESC"))).startsWith("Sort [$0 desc]")
                .contains("  ViewScan v ts=$0").doesNotContain("newest first");
        assertThat(PlanText.of(plan("SELECT * FROM v LATEST ON ts PARTITION BY total"))).startsWith("LatestOn ts=$0")
                .contains("  ViewScan v ts=$0").doesNotContain("newest first");
        final TableDef last = new TableDef("v", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("last", CdbType.TIMESTAMP)), 0, PartitionBy.DAY, List.of(), 0)
                .withView(new ViewDef("SELECT ts, max(at) AS last FROM timed SAMPLE BY 1h",
                        new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0),
                        List.of(new ViewInput("timed", ViewMapping.EXACT, 1, "h", 0, 0))));
        assertThatThrownBy(() -> Planner.plan(Parser.parse("SELECT * FROM v TIMESTAMP(last) a ASOF JOIN trades b"),
                name -> "v".equals(name) ? last : TABLES.apply(name), NOW)).isInstanceOf(CdbException.class)
                .hasMessage("ASOF input requires an ascending designated timestamp [side=left]");
    }

    /// A view whose query no longer plans, a column or its table gone or its columns others, answers its stored rows;
    /// a refresh of it says so.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT ts, sum(gone) AS total FROM trades SAMPLE BY 1h",
            "SELECT ts, sum(qty) AS total FROM gone SAMPLE BY 1h",
            "SELECT ts, avg(price) AS total FROM trades SAMPLE BY 1h",
            "SHOW TABLES",
            "SELECT ts, total FROM v"
    })
    void aReadOfABrokenViewIsItsStoredRows(final String query) {
        final TableDef broken = view(query);
        final Function<String, TableDef> tables = name -> "v".equals(name) ? broken : TABLES.apply(name);
        assertThat(PlanText.of(Planner.plan(Parser.parse("SELECT * FROM v"), tables, NOW)))
                .isEqualTo(PlanText.of(Planner.scan(broken)));
        assertThatThrownBy(() -> ViewPlanner.scan(broken, tables, NOW)).isInstanceOf(CdbException.class);
    }

    /// A view made before a BOOLEAN could be NULL plans with the older rule while its query names no such column, with
    /// another input gone or not, and answers its stored rows where the query names the table that is gone or
    /// gives other columns.
    @Test
    void aViewOfTheOlderRuleBesideAMissingTable() {
        final TableDef flags = new TableDef("flags", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("up", CdbType.BOOLEAN)), 0, PartitionBy.DAY, List.of(), 0);
        final String counted = "SELECT ts, count() AS total FROM flags SAMPLE BY 1h";
        assertThat(readOfOlderView(counted, flags)).contains("ViewScan v").contains("Scan flags");
        final String joined = "SELECT f.ts, count() AS total FROM flags f ASOF JOIN gone g SAMPLE BY 1h";
        assertThat(readOfOlderView(joined, flags)).startsWith("Scan v").doesNotContain("flags");
        final String renamed = "SELECT ts, count() AS n FROM flags SAMPLE BY 1h";
        assertThat(readOfOlderView(renamed, flags)).startsWith("Scan v").doesNotContain("flags");
    }

    private static String readOfOlderView(final String query, final TableDef flags) {
        final TableDef older = new TableDef("v", List.of(
                new ColumnDef("ts", CdbType.TIMESTAMP),
                new ColumnDef("total", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0)
                .withView(new ViewDef(query, new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0), List.of(
                        new ViewInput("gone", ViewMapping.EXACT, 1, "h", 0, 0),
                        new ViewInput("flags", ViewMapping.EXACT, 1, "h", 0, 0))));
        final Function<String, TableDef> tables = tables(older, flags);
        return PlanText.of(Planner.plan(Parser.parse("SELECT * FROM v"), tables, NOW));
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
