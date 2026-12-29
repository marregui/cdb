package dev.marregui.cdb.internal.planner;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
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

/// What single calls of [ViewPlanner] make of a parse tree: the time column, the partitioning, the refresh and the
/// inputs of a new view, the tables it may read, and the columns a read of one counts. Which queries map, the text of
/// every refusal, and the plans of the statements on a view and of a read of one are in [ViewMappingTest].
class ViewPlannerTest {

    private static final TableDef MONTHLY_TRADES = table("Trades", 0, PartitionBy.MONTH);
    private static final TableDef QUOTES = table("quotes", 0, PartitionBy.DAY);
    private static final TableDef VIEW = view(HOURLY);
    private static final Function<String, TableDef> TABLES = tables(MONTHLY_TRADES, QUOTES, VIEW);

    /// The tables a new view may read are all but the views; what is not there is left for the planner to tell. A
    /// function whose rows change without a commit is refused where the statement is.
    @Test
    void aNewViewReadsNoOtherView() {
        final ViewPlanner.Bases bases = new ViewPlanner.Bases(create(HOURLY, null, false, null), TABLES);

        assertThat(bases.apply("trades")).isSameAs(MONTHLY_TRADES);
        assertThat(bases.apply("gone")).isNull();
        assertRefusedAtPos(() -> bases.apply("v"));
        assertThat(bases.refusedFunction("random").position()).isEqualTo(POS);
    }

    /// The mapping of a query is by the output column that is its time. With none there is no mapping, not even that of
    /// a view computed whole, as its rows would have no time to be stored by.
    @Test
    void aQueryWithoutATimeHasNoInputs() {
        final Plan query = Planner.plan(Parser.parse(HOURLY), TABLES, NOW);
        final Ast.CreateView exact = create(HOURLY, null, false, null);
        final Ast.CreateView whole = create(HOURLY, null, true, null);

        assertThat(ViewPlanner.inputs(exact, query, 0, TABLES))
                .containsExactly(new ViewInput("Trades", ViewMapping.EXACT, 1L, "h", 0L, 0L));
        assertRefusedAtPos(() -> ViewPlanner.inputs(exact, query, -1, TABLES));
        assertRefusedAtPos(() -> ViewPlanner.inputs(whole, query, -1, TABLES));
    }

    /// A read of a view counts the columns of its query towards the statement's limit, each time it is read.
    @Test
    void aReadCountsTheColumnsOfItsQuery() {
        final Planner query = Planner.of(TABLES, NOW, true);
        query.query(body(HOURLY), Map.of());
        final Planner reader = Planner.of(TABLES, NOW, true);

        ViewPlanner.read(reader, VIEW);

        assertThat(reader.columns()).isEqualTo(query.columns()).isPositive();

        ViewPlanner.read(reader, VIEW);

        assertThat(reader.columns()).isEqualTo(2 * query.columns());
    }

    /// Every unit `date_trunc` takes of a TIMESTAMP is the bucket of that length: a quarter is three months.
    @ParameterizedTest
    @CsvSource({"microsecond, 1, U", "millisecond, 1, T", "second, 1, s", "minute, 1, m",
            "hour, 1, h", "day, 1, d", "week, 1, w", "month, 1, M", "quarter, 3, M", "year, 1, y"})
    void aTruncatedTimeIsABucket(final String part, final long count, final String unit) {
        final String query = "SELECT date_trunc('" + part + "', ts) AS b, sum(qty) AS s FROM trades GROUP BY b";

        assertThat(ViewPlanner.create(create(query, null, false, null), TABLES, NOW).def().view().inputs())
                .containsExactly(new ViewInput("Trades", ViewMapping.EXACT, count, unit, 0L, 0L));
    }

    /// Nanoseconds are a bucket of a TIMESTAMP_NS, by either function.
    @ParameterizedTest
    @CsvSource({"'date_trunc(''nanosecond'', ts)', 1", "'timestamp_floor(''250n'', ts)', 250"})
    void nanosecondsAreABucketOfNanosecondTimes(final String bucket, final long count) {
        final TableDef nanos = new TableDef("Nanos", List.of(new ColumnDef("ts", CdbType.TIMESTAMP_NS),
                new ColumnDef("qty", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0);
        final String query = "SELECT " + bucket + " AS b, sum(qty) AS s FROM nanos GROUP BY b";

        assertThat(ViewPlanner.create(create(query, null, false, null), tables(nanos), NOW).def().view()
                .inputs()).containsExactly(new ViewInput("Nanos", ViewMapping.EXACT, count, "n", 0L, 0L));
    }

    /// A view computed whole reads each table once, however often its query does.
    @Test
    void aViewComputedWholeReadsEachTableOnce() {
        final String query = "SELECT * FROM trades UNION ALL SELECT * FROM quotes UNION ALL SELECT * FROM trades"
                + " ORDER BY qty LIMIT 5";
        final Ast.CreateView whole = create(query, null, true, null);

        assertThat(ViewPlanner.inputs(whole, Planner.plan(Parser.parse(query), TABLES, NOW), 0, TABLES))
                .containsExactlyInAnyOrder(
                        new ViewInput("Trades", ViewMapping.FULL, 0L, "", 0L, 0L),
                        new ViewInput("quotes", ViewMapping.FULL, 0L, "", 0L, 0L));
    }

    /// A new view's time is the query's designated timestamp, wherever it stands; without one, the first timestamp
    /// whose changes can be followed; and for `FULL REFRESH` with none of those, the first there is.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "SELECT sum(qty) AS total, ts FROM trades SAMPLE BY 1h | false",
            "SELECT max(ts) AS latest, date_trunc('hour', ts) AS hour FROM trades GROUP BY hour | false",
            "SELECT sym, max(ts) AS latest, min(ts) AS oldest FROM trades GROUP BY sym | true"
    })
    void itsTimeIsTheQuerysOrTheFirstThatCanBeFollowed(final String query, final boolean fullRefresh) {
        assertThat(ViewPlanner.create(create(query, null, fullRefresh, null), TABLES, NOW).def().timestampIndex())
                .isEqualTo(1);
    }

    /// Without a `PARTITION BY` a view takes that of the first table it reads; one that is given wins, in any case, and
    /// a unit there is not is refused.
    @Test
    void partitionsAsItsFirstTableUnlessTold() {
        final String joined = "SELECT t.ts, t.qty, q.price FROM %s t ASOF JOIN %s q ON (sym) TOLERANCE 1s";

        assertThat(partitionBy(joined.formatted("trades", "quotes"), null)).isEqualTo(PartitionBy.MONTH);
        assertThat(partitionBy(joined.formatted("quotes", "trades"), null)).isEqualTo(PartitionBy.DAY);
        assertThat(partitionBy(HOURLY, "YEAR")).isEqualTo(PartitionBy.YEAR);
        assertThat(partitionBy(HOURLY, "year")).isEqualTo(PartitionBy.YEAR);
        assertThatThrownBy(() -> partitionBy(HOURLY, "CENTURY")).isInstanceOf(CdbException.class);
    }

    /// Each kind of refresh a statement names is the policy of a new view and of one that is altered, its time kept.
    @ParameterizedTest
    @CsvSource({"on read, ON_READ, 0", "on commit, ON_COMMIT, 0", "on close, ON_CLOSE, 0", "on close, ON_CLOSE, 5",
            "every, EVERY, 9223372036854775807"})
    void theRefreshOfAStatementIsThePolicy(final String written, final RefreshPolicy.Kind kind, final long micros) {
        final Ast.Refresh refresh = new Ast.Refresh(written, micros, POS);
        final RefreshPolicy policy = new RefreshPolicy(kind, micros);

        assertThat(ViewPlanner.create(create(HOURLY, refresh, false, null), TABLES, NOW).def().view().refresh())
                .isEqualTo(policy);
        assertThat(ViewPlanner.setRefresh(new Ast.AlterView("V", refresh, POS), TABLES))
                .isEqualTo(new Plan.SetRefresh("v", policy));
    }

    /// A row joined through two tolerances is reached by a change as far back as both together, and by no further than
    /// the longest time there is.
    @ParameterizedTest
    @CsvSource({"2s, 3s, 3000000, 5000000", "100000000d, 100000000d, 8640000000000000000, 9223372036854775807"})
    void tolerancesAddUp(final String inner, final String outer, final long quotesMicros, final long tradesMicros) {
        final String query = "SELECT t.ts, t.qty, x.price FROM trades t ASOF JOIN (SELECT q.ts, q.sym, u.price FROM"
                + " quotes q ASOF JOIN trades u ON (sym) TOLERANCE " + inner + ") x ON (sym) TOLERANCE " + outer;

        assertThat(ViewPlanner.create(create(query, null, false, null), TABLES, NOW).def().view().inputs())
                .containsExactly(
                        new ViewInput("Trades", ViewMapping.BOUNDED, 0L, "", 0L, 0L),
                        new ViewInput("quotes", ViewMapping.BOUNDED, 0L, "", 0L, quotesMicros),
                        new ViewInput("Trades", ViewMapping.BOUNDED, 0L, "", 0L, tradesMicros));
    }

    private static PartitionBy partitionBy(final String query, final String written) {
        return ViewPlanner.create(create(query, null, false, written), TABLES, NOW).def().partitionBy();
    }
}
