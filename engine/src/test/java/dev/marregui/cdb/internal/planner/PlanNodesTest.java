package dev.marregui.cdb.internal.planner;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;

/// What a WHERE over each kind of plan node becomes, and when a query made of each kind runs once for all its uses. The
/// plans are built by hand over one scan of a timestamp, a number and a JSON document.
class PlanNodesTest {

    private static final List<Field> FIELDS = List.of(new Field("ts", CdbType.TIMESTAMP),
            new Field("x", CdbType.DOUBLE), new Field("j", CdbType.JSON));
    private static final Bound TS = new Bound.Column(0, CdbType.TIMESTAMP);
    private static final Bound X = new Bound.Column(1, CdbType.DOUBLE);
    private static final Bound RANDOM = new Bound.Call("rnd_double", List.of(), CdbType.DOUBLE);
    private static final Plan SCAN = new Plan.Scan("t", new int[] {0, 1, 2}, Long.MIN_VALUE, Long.MAX_VALUE,
            List.of(), false, FIELDS);
    private static final Plan SOURCE = new Plan.Source("some", List.of(), FIELDS);
    private static final Plan FILES = new Plan.FileScan("read_parquet", List.of(), 0, List.of(), FIELDS);
    private static final Plan CHANGE = new Plan.Truncate("t");
    private static final Plan EXPLAIN = new Plan.Explain(SCAN, FIELDS);

    /// The bound `ts >= 1000`, which can neither fail nor depend on another row.
    private static final Bound LATE = new Bound.Call(">=",
            List.of(TS, new Bound.Constant(1_000L, CdbType.TIMESTAMP)), CdbType.BOOLEAN);

    private static Planner planner(final boolean scanShortcuts) {
        return Planner.of(_ -> null, 0L, scanShortcuts);
    }

    private static Bound positive(final Bound value) {
        return new Bound.Call(">", List.of(value, new Bound.Constant(0.0, CdbType.DOUBLE)), CdbType.BOOLEAN);
    }

    private static Bound.Agg max(final Bound value) {
        return new Bound.Agg("max", List.of(value), false, CdbType.DOUBLE);
    }

    private static Plan sampled(final Plan child, final Bound key, final Bound value) {
        return new Plan.SampleBy(child, 0, 1, "h", List.of(key), List.of(max(value)), List.of(), FIELDS);
    }

    private static Plan windowed(final Plan child, final Bound value, final Bound key) {
        return new Plan.Window(child, List.of(new Bound.WindowCall("sum", List.of(value), List.of(key), List.of(),
                CdbType.DOUBLE)), FIELDS);
    }

    private static Plan viewOver(final Plan query) {
        return new Plan.ViewScan("v", (Plan.Scan) SCAN, query, 0, List.of());
    }

    /// Each kind of node that has an input and costs more than a scan, over an input it is given; a view and a UNION
    /// ALL cost what they read.
    private static Stream<Function<Plan, Plan>> costly() {
        return Stream.of(
                child -> new Plan.Aggregate(child, List.of(X), List.of(max(X)), FIELDS),
                child -> sampled(child, X, X),
                child -> new Plan.LatestOn(child, 0, new int[] {1}, false),
                Plan.Distinct::new,
                child -> new Plan.Sort(child, List.of(new Plan.SortKey(1, false)), -1),
                child -> new Plan.Limit(child, 0, 3),
                child -> new Plan.SetOp("union", child, SCAN),
                child -> new Plan.SetOp("union", SCAN, child),
                child -> new Plan.Join(child, SCAN, "cross", null, 0, FIELDS),
                child -> new Plan.Join(SCAN, child, "inner", positive(X), -1, FIELDS),
                child -> new Plan.AsOfJoin(child, SCAN, 0, 0, List.of(), -1, FIELDS),
                child -> new Plan.AsOfJoin(SCAN, child, 0, 0, List.of(), -1, FIELDS),
                child -> new Plan.JsonEach(child, X, false, FIELDS),
                child -> windowed(child, X, X),
                child -> viewOver(new Plan.Distinct(child)),
                child -> new Plan.SetOp("union all", new Plan.Distinct(child), SCAN),
                child -> new Plan.SetOp("union all", SCAN, new Plan.Distinct(child)),
                child -> new Plan.Filter(new Plan.Distinct(child), positive(X)),
                child -> new Plan.Project(new Plan.Distinct(child), List.of(X), FIELDS),
                child -> new Plan.Shared("inner", child));
    }

    /// Each kind of node that evaluates an expression for its rows, over the expression it is given.
    private static Stream<Function<Bound, Plan>> computing() {
        return Stream.of(
                b -> new Plan.Distinct(new Plan.Filter(SCAN, positive(b))),
                b -> new Plan.Distinct(new Plan.Project(SCAN, List.of(X, b), FIELDS)),
                b -> new Plan.Aggregate(SCAN, List.of(b), List.of(max(X)), FIELDS),
                b -> new Plan.Aggregate(SCAN, List.of(X), List.of(max(b)), FIELDS),
                b -> sampled(SCAN, b, X),
                b -> sampled(SCAN, X, b),
                b -> new Plan.Join(SCAN, SCAN, "inner", positive(b), -1, FIELDS),
                b -> new Plan.JsonEach(SCAN, b, false, FIELDS),
                b -> windowed(SCAN, b, X),
                b -> windowed(SCAN, X, b));
    }

    /// Nodes that answer something else, or nothing, once a row is dropped below them, and sources of rows that take
    /// no condition.
    private static Stream<Plan> opaque() {
        return Stream.of(SOURCE, sampled(SCAN, X, X), new Plan.LatestOn(SCAN, 0, new int[] {1}, false),
                new Plan.Distinct(SCAN), new Plan.Sort(SCAN, List.of(new Plan.SortKey(0, false)), -1),
                new Plan.Limit(SCAN, 0, 3), new Plan.SetOp("union", SCAN, SCAN), windowed(SCAN, X, X),
                new Plan.Shared("w", SCAN), EXPLAIN, CHANGE);
    }

    private static Plan filtered(final Plan child, final Bound predicate) {
        return Pushdown.filter(planner(true), child, predicate, -1);
    }

    /// The plan of two uses of `query`, a WITH query named `w`, as the planner leaves it.
    private static Plan usedTwice(final Plan query) {
        final Map<Plan, String> names = new IdentityHashMap<>();
        names.put(query, "w");
        return new Sharing(names).of(new Plan.SetOp("union all", query, query));
    }

    private static boolean isShared(final Plan query) {
        final Plan.SetOp uses = (Plan.SetOp) usedTwice(query);
        assertThat(uses.left()).isSameAs(uses.right());
        return uses.left() instanceof Plan.Shared(final String name, final Plan child) && "w".equals(name)
                && child == query;
    }

    /// A WHERE over a node whose answer a dropped row would change stays above it.
    @ParameterizedTest
    @MethodSource("opaque")
    void aConditionStaysAboveANodeThatNeedsEveryRow(final Plan child) {
        assertThat(filtered(child, LATE)).isEqualTo(new Plan.Filter(child, LATE));
    }

    /// No term moves below a join when what is under one of its sides may fail on a row or answer otherwise.
    @ParameterizedTest
    @MethodSource("opaque")
    void nothingMovesBelowAJoinOverANodeThatMayFail(final Plan side) {
        for (final Plan join : List.of(new Plan.Join(side, SCAN, "inner", null, -1, FIELDS),
                new Plan.Join(SCAN, side, "inner", null, -1, FIELDS))) {
            assertThat(filtered(join, LATE)).isEqualTo(new Plan.Filter(join, LATE));
        }
        for (final Plan inner : List.of(viewOver(SCAN), new Plan.JsonEach(SCAN, X, false, FIELDS),
                new Plan.AsOfJoin(SCAN, SCAN, 0, 0, List.of(), -1, FIELDS))) {
            final Plan join = new Plan.Join(inner, side, "inner", null, -1, FIELDS);
            assertThat(filtered(join, LATE)).isEqualTo(new Plan.Filter(join, LATE));
        }
    }

    /// Below a `json_each` and on the left of an ASOF join a term is a WHERE over the input, whatever that is: over a
    /// node that needs every row it stops there.
    @ParameterizedTest
    @MethodSource("opaque")
    void aTermBelowAStepThatKeepsLeftRowsStopsAtItsInput(final Plan input) {
        final Plan each = new Plan.JsonEach(input, X, false, FIELDS);
        final Plan join = new Plan.AsOfJoin(input, SCAN, 0, 0, List.of(), -1, FIELDS);
        if (input.fields().isEmpty()) {
            // the term reads no column of the input, which has none
            assertThat(filtered(each, LATE)).isEqualTo(new Plan.Filter(each, LATE));
            assertThat(filtered(join, LATE)).isEqualTo(new Plan.Filter(join, LATE));
        } else {
            final Plan below = new Plan.Filter(input, LATE);
            assertThat(filtered(each, LATE)).isEqualTo(new Plan.JsonEach(below, X, false, FIELDS));
            assertThat(filtered(join, LATE))
                    .isEqualTo(new Plan.AsOfJoin(below, SCAN, 0, 0, List.of(), -1, FIELDS));
        }
    }

    /// Over an input that takes a WHERE below itself, a `json_each` or an ASOF join's left side is that input with the
    /// term where it belongs there; the input has no timestamp of its own.
    @Test
    void aTermBelowAStepThatKeepsLeftRowsGoesOnDown() {
        for (final Plan input : List.of(new Plan.Filter(SCAN, positive(X)),
                new Plan.Project(SCAN, List.of(TS, X, new Bound.Column(2, CdbType.JSON)), FIELDS),
                new Plan.Aggregate(SCAN, List.of(TS), List.of(max(X), max(X)), FIELDS))) {
            final Plan below = filtered(input, LATE);
            assertThat(below).isNotEqualTo(input);
            assertThat(filtered(new Plan.JsonEach(input, X, false, FIELDS), LATE))
                    .isEqualTo(new Plan.JsonEach(below, X, false, FIELDS));
            assertThat(filtered(new Plan.AsOfJoin(input, SCAN, 0, 0, List.of(), -1, FIELDS), LATE))
                    .isEqualTo(new Plan.AsOfJoin(below, SCAN, 0, 0, List.of(), -1, FIELDS));
        }
    }

    /// A time bound reaches the files and the view that are the left side of every step above them, and gives them
    /// their term or range there.
    @Test
    void aTimeBoundReachesTheLeftmostInput() {
        for (final Plan input : List.of(FILES, new Plan.Join(FILES, SCAN, "inner", null, -1, FIELDS),
                new Plan.JsonEach(FILES, X, false, FIELDS),
                new Plan.AsOfJoin(FILES, SCAN, 0, 0, List.of(), -1, FIELDS))) {
            final Plan planned = filtered(new Plan.JsonEach(input, X, false, FIELDS), LATE);
            assertThat(PlanText.of(planned)).contains("FileScan read_parquet[] terms [$0 >= 1000]");
        }
        final Plan overView = filtered(new Plan.JsonEach(viewOver(SCAN), X, false, FIELDS), LATE);
        assertThat(overView).isInstanceOfSatisfying(Plan.JsonEach.class, each -> assertThat(each.child())
                .isInstanceOfSatisfying(Plan.Filter.class, filter -> assertThat(filter.child())
                        .isInstanceOfSatisfying(Plan.ViewScan.class, view -> assertThat(view.stored()
                                .fromColumnUnit()).isEqualTo(1_000L))));
    }

    /// A scan of files gets no term when the shortcuts are off, nor when a term of the WHERE can fail on a row, which
    /// must then see every row.
    @Test
    void filesGetNoTermThatCouldHideAFailure() {
        final Plan files = new Plan.FileScan("read_csv", List.of(), -1, List.of(), FIELDS);
        final Bound one = new Bound.Call("=", List.of(X, new Bound.Constant(1.0, CdbType.DOUBLE)), CdbType.BOOLEAN);
        final Bound fails = Bound.and(List.of(one, new Bound.Call("=", List.of(X, new Bound.Constant("a",
                CdbType.VARCHAR)), CdbType.BOOLEAN)));
        assertThat(filtered(files, one)).isEqualTo(new Plan.Filter(new Plan.FileScan("read_csv", List.of(), -1,
                List.of(new Plan.ScanTerm(1, Compare.EQ, Long.MIN_VALUE, 1.0, null)), FIELDS), one));
        assertThat(Pushdown.filter(planner(false), files, one, -1)).isEqualTo(new Plan.Filter(files, one));
        assertThat(filtered(files, fails)).isEqualTo(new Plan.Filter(files, fails));
    }

    /// A statement that changes the store, and the text of an EXPLAIN, read no scan of their own: what a change reads
    /// its runner plans.
    @Test
    void aStatementReadsNoScanOfItsOwn() {
        for (final Plan plan : List.of(CHANGE, EXPLAIN, SOURCE, new Plan.CreateTable(null, false),
                new Plan.CreateView(null, false, SCAN), new Plan.DropView("v", false, 0),
                new Plan.SetRefresh("v", null), new Plan.RefreshView("v", null, true),
                new Plan.Update("t", new int[] {1}, List.of(X), null),
                new Plan.Insert("t", new int[] {1}, null, List.of(SCAN)), new Plan.AddColumns("t", List.of()),
                new Plan.SetTtl("t", 1), new Plan.SetCompression("t", true),
                new Plan.SetJsonSchema("t", null, null, false), new Plan.DropTable("t", false, 0),
                new Plan.DropPartitions("t", new long[0], new long[0]), new Plan.Delete("t", LATE),
                new Plan.DropColumn("t", "x"), new Plan.RenameColumn("t", "x", "y"), new Plan.Backup("b"))) {
            final ColumnUse use = ColumnUse.analyse(plan);
            assertThat(use.scans()).as("%s", plan).isEmpty();
            assertThat(use.fileScans()).as("%s", plan).isEmpty();
        }
    }

    /// A query that costs more than a scan is shared over a scan, and not over an input that draws random numbers.
    @ParameterizedTest
    @MethodSource("costly")
    void aCostlyQueryIsSharedUnlessItsInputIsRandom(final Function<Plan, Plan> query) {
        assertThat(isShared(query.apply(SCAN))).isTrue();
        assertThat(isShared(query.apply(new Plan.Project(SCAN, List.of(TS, RANDOM, X), FIELDS)))).isFalse();
        assertThat(isShared(query.apply(EXPLAIN))).isFalse();
    }

    /// An expression that draws a random number, in itself or in a subquery it holds, keeps its query from being
    /// shared wherever it stands; a subquery that answers the same each time does not.
    @ParameterizedTest
    @MethodSource("computing")
    void aQueryIsSharedUnlessItsOwnExpressionIsRandom(final Function<Bound, Plan> query) {
        final Plan random = new Plan.Project(SCAN, List.of(RANDOM), List.of(FIELDS.get(1)));
        final List<Bound> fixed = List.of(X, inQuery(SCAN), eachRow(SCAN, X, X));
        final List<Bound> drawing = List.of(RANDOM, inQuery(random), eachRow(random, X, X),
                eachRow(SCAN, RANDOM, X), eachRow(SCAN, X, RANDOM), max(inQuery(random)));
        for (final Bound b : fixed) {
            assertThat(isShared(query.apply(b))).as("%s", b).isTrue();
        }
        for (final Bound b : drawing) {
            assertThat(isShared(query.apply(b))).as("%s", b).isFalse();
        }
    }

    private static Bound inQuery(final Plan rows) {
        return new Bound.Call("in_query", List.of(X,
                new Bound.Constant(new Bound.Subquery(rows, 0), CdbType.DOUBLE)), CdbType.BOOLEAN);
    }

    private static Bound eachRow(final Plan rows, final Bound aggregated, final Bound value) {
        return new Bound.Constant(new Bound.EachQuery(rows, List.of(max(aggregated)), value), CdbType.DOUBLE);
    }

    /// Reading a table, a file's or a source's rows again costs no more than keeping them, except a file's.
    @Test
    void aQueryThatOnlyReadsIsNotShared() {
        for (final Plan query : List.of(SCAN, SOURCE, EXPLAIN, CHANGE, new Plan.Filter(SCAN, positive(X)),
                viewOver(SCAN), new Plan.SetOp("union all", SCAN, SOURCE))) {
            assertThat(isShared(query)).as("%s", query).isFalse();
        }
        assertThat(isShared(new Plan.Distinct(CHANGE))).isFalse();
        assertThat(isShared(FILES)).isTrue();
        assertThat(isShared(new Plan.Distinct(SOURCE))).isTrue();
    }

    /// A query used twice is shared wherever the uses stand: under each kind of node, the query of a view among them.
    @ParameterizedTest
    @MethodSource("costly")
    void usesUnderEveryKindOfNodeAreShared(final Function<Plan, Plan> above) {
        final Plan query = new Plan.Distinct(SCAN);
        final Map<Plan, String> names = new IdentityHashMap<>();
        names.put(query, "w");
        final Plan root = above.apply(new Plan.SetOp("union", query, query));
        final List<Plan> shared = new ArrayList<>();
        collect(new Sharing(names).of(root), shared);
        assertThat(shared).hasSize(2).allMatch(s -> s == shared.getFirst());
        assertThat(((Plan.Shared) shared.getFirst()).child()).isSameAs(query);
    }

    /// Adds each use of the query named `w` in `plan` to `out`.
    private static void collect(final Plan plan, final List<Plan> out) {
        switch (plan) {
            case Plan.Shared(final String name, final Plan child) -> {
                if ("w".equals(name)) {
                    out.add(plan);
                } else {
                    collect(child, out);
                }
            }
            case Plan.ViewScan(final String _, final Plan.Scan _, final Plan query, final int _, final List<?> _) ->
                    collect(query, out);
            case Plan.Filter(final Plan child, final Bound _) -> collect(child, out);
            case Plan.Project(final Plan child, final List<Bound> _, final List<Field> _) -> collect(child, out);
            case final Plan.Aggregate aggregate -> collect(aggregate.child(), out);
            case final Plan.SampleBy sample -> collect(sample.child(), out);
            case final Plan.LatestOn latest -> collect(latest.child(), out);
            case Plan.Distinct(final Plan child) -> collect(child, out);
            case final Plan.Sort sort -> collect(sort.child(), out);
            case final Plan.Limit limit -> collect(limit.child(), out);
            case final Plan.JsonEach each -> collect(each.child(), out);
            case final Plan.Window window -> collect(window.child(), out);
            case Plan.SetOp(final String _, final Plan left, final Plan right) -> {
                collect(left, out);
                collect(right, out);
            }
            case final Plan.Join join -> {
                collect(join.left(), out);
                collect(join.right(), out);
            }
            case final Plan.AsOfJoin join -> {
                collect(join.left(), out);
                collect(join.right(), out);
            }
            case Plan.Scan _, Plan.Source _, Plan.FileScan _, Plan.Explain _, Plan.Change _ -> {
                // no query below
            }
        }
    }
}
