package dev.marregui.cdb.internal.planner;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.RefreshPolicy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.store.schema.ViewDef;
import dev.marregui.cdb.internal.store.schema.ViewInput;
import dev.marregui.cdb.internal.store.schema.ViewMapping;
import dev.marregui.cdb.internal.vector.Field;

/**
 * Plans materialised views: their statements, a read of one, and the mapping from a change of an input's rows to the
 * view's rows it can change. A mapping follows the view's time column down the plan to the designated timestamp of
 * each table it reads: what a row of a table can change is then the bucket of its own time, and for the right side of
 * an ASOF join the left rows up to the tolerance after it. A node that breaks that link refuses the view, or makes
 * every change recompute all of it where the statement says {@code FULL REFRESH}.
 */
public final class ViewPlanner {

    private ViewPlanner() {
    }

    /**
     * The read of {@code view}, planned from its stored query text, for a caller that has the view and no statement:
     * a refresh. Refused when the query no longer plans, or no longer gives the view's columns.
     */
    public static Plan.ViewScan scan(
            final TableDef view,
            final Function<String, TableDef> tables,
            final long nowMicros
    ) {
        final Plan query = query(Planner.of(bases(tables), nowMicros, true), view);
        if (query == null) {
            throw new CdbException("cannot refresh a view whose query gives other columns than it stores [view="
                    + view.name() + ']', -1);
        }
        return viewScan(view, query);
    }

    /**
     * The view {@code c} defines: its query planned, its columns and its inputs taken from that plan. Its time column
     * is the query's designated timestamp, else the first timestamp the inputs' changes can be followed to.
     */
    static Plan.CreateView create(
            final Ast.CreateView c,
            final Function<String, TableDef> tables,
            final long nowMicros
    ) {
        final int pos = c.pos();
        final TableDef existing = tables.apply(c.name());
        if (existing != null && (!c.ifNotExists() || existing.view() == null)) {
            throw new CdbException("cannot create existing table [table=" + c.name() + ']', pos);
        }
        final Bases bases = new Bases(c, tables);
        final Planner planner = Planner.of(bases, nowMicros, true);
        final Rel rel = planner.query(c.query(), Map.of());
        final Plan query = planner.shared(rel.plan());
        String never = never(query);
        if (never == null) {
            // the plan that runs has now() folded into its scans' bounds: only the plain one still shows it
            never = never(Planner.of(bases, nowMicros, false).query(c.query(), Map.of()).plan());
        }
        if (never != null) {
            throw refused(c, never);
        }
        final int timestamp = timestamp(rel.timestamp(), query, bases);
        final List<ViewInput> inputs = inputs(c, query, timestamp, bases);
        final List<ColumnDef> columns = new ArrayList<>(query.fields().size());
        for (final Field f : query.fields()) {
            columns.add(new ColumnDef(f.name(), f.type()));
        }
        // a view the older rule would answer otherwise, now or with a column more, says that it follows this one
        final boolean nullBooleans = differsUnderNullAsFalse(c.query(), bases, nowMicros)
                || comparesRows(query) && differsUnderNullAsFalse(c.query(), withNullBoolean(bases), nowMicros);
        final PartitionBy partitionBy = c.partitionBy() == null
                ? bases.apply(inputs.getFirst().table()).partitionBy() : Ddl.partitionBy(c.partitionBy(), pos);
        final TableDef def = new TableDef(c.name(), columns, timestamp, partitionBy, List.of(), 0)
                .withView(new ViewDef(c.queryText(), policy(c.refresh()), inputs, nullBooleans));
        return new Plan.CreateView(def, c.ifNotExists(), query);
    }

    /** {@code DROP MATERIALIZED VIEW}: as for a table, the runner tells an absent view; a table is refused here. */
    static Plan.DropView dropView(final Ast.DropView drop, final Function<String, TableDef> tables) {
        final TableDef def = tables.apply(drop.name());
        if (def != null) {
            requireView(def, drop.pos());
        }
        return new Plan.DropView(def == null ? drop.name() : def.name(), drop.ifExists(), drop.pos());
    }

    /**
     * The tables {@code query}, the one of {@code c}, reads and how a change of each maps to its output, whose time is
     * column {@code timestamp}, -1 for none. Refuses a query with no such mapping, naming the node, unless the
     * statement says {@code FULL REFRESH}: then a change of any table changes all of the view.
     */
    static List<ViewInput> inputs(
            final Ast.CreateView c,
            final Plan query,
            final int timestamp,
            final Function<String, TableDef> tables
    ) {
        final Reach reach = reach(query, timestamp, tables);
        String refusal = reach.refusal();
        if (refusal == null
                && reach.inputs().stream().allMatch(i -> i.mapping() == ViewMapping.EXACT && i.bucketCount() == 0)) {
            refusal = "a query without a time bucket: it needs SAMPLE BY, or GROUP BY a bucket of the designated"
                    + " timestamp";
        }
        if (refusal == null) {
            return reach.inputs().stream().distinct().toList();
        }
        if (!c.fullRefresh()) {
            throw refused(c, refusal);
        }
        if (timestamp < 0) {
            throw refused(c, "a query that returns no time column");
        }
        final Set<String> read = new LinkedHashSet<>();
        tablesOf(query, read);
        if (read.isEmpty()) {
            throw refused(c, "a query that reads no table");
        }
        return read.stream().map(t -> new ViewInput(t, ViewMapping.FULL, 0, "", 0, 0)).toList();
    }

    /** What a view's name in FROM reads: a {@link Plan.ViewScan}, or its stored rows when its query no longer plans. */
    static Rel read(final Planner planner, final TableDef view) {
        final Rel stored = Rel.of(Planner.scan(view), view.name(), view.timestampIndex());
        if (planner.describing()) {
            return stored;
        }
        final Planner own = Planner.of(bases(planner.tables()), planner.nowMicros(), planner.scanShortcuts());
        final Plan query;
        try {
            query = query(own, view);
        } catch (final CdbException _) {
            // a table or a column the query names is gone: the view answers what it has
            return stored;
        }
        if (query == null) {
            return stored;
        }
        // outside the try: a statement over the limit is refused, not answered from the stored rows
        planner.count(own.columns(), -1);
        return stored.with(viewScan(view, query));
    }

    /** {@code REFRESH MATERIALIZED VIEW}: a range's ends are timestamps known at plan time, both included. */
    static Plan.RefreshView refreshView(
            final Ast.RefreshView refresh,
            final Function<String, TableDef> tables,
            final long nowMicros
    ) {
        final int pos = refresh.pos();
        final TableDef def = view(refresh.name(), tables, pos);
        if (refresh.from() == null) {
            return new Plan.RefreshView(def.name(), null, refresh.full());
        }
        final long fromMicros = micros(refresh.from(), def, nowMicros, pos);
        final long toMicros = micros(refresh.to(), def, nowMicros, pos);
        if (fromMicros > toMicros) {
            throw new CdbException("cannot refresh a range that ends before it starts [view=" + def.name()
                    + ", fromMicros=" + fromMicros + ", toMicros=" + toMicros + ']', pos);
        }
        return new Plan.RefreshView(def.name(), TimeSpans.of(fromMicros, toMicros), refresh.full());
    }

    /** {@code ALTER MATERIALIZED VIEW SET REFRESH}. */
    static Plan.SetRefresh setRefresh(final Ast.AlterView alter, final Function<String, TableDef> tables) {
        return new Plan.SetRefresh(view(alter.name(), tables, alter.pos()).name(), policy(alter.refresh()));
    }

    private static Reach asOfJoin(
            final Plan.AsOfJoin join,
            final int column,
            final Function<String, TableDef> tables
    ) {
        if (join.toleranceMicros() < 0) {
            return Reach.refuse("ASOF JOIN without TOLERANCE: a row of the right table can change any later left row");
        }
        if (column != join.leftTimestamp()) {
            return Reach.refuse("ASOF JOIN whose left timestamp is not the view's time column");
        }
        final Reach left = reach(join.left(), join.leftTimestamp(), tables);
        final Reach right = reach(join.right(), join.rightTimestamp(), tables);
        if (left.refusal() != null || right.refusal() != null) {
            return left.refusal() != null ? left : right;
        }
        if (left.isBucketed() || right.isBucketed()) {
            return Reach.refuse("ASOF JOIN of time buckets: its sides must be tables");
        }
        final List<ViewInput> inputs = new ArrayList<>();
        for (final ViewInput i : left.inputs()) {
            inputs.add(new ViewInput(i.table(), ViewMapping.BOUNDED, 0, "", i.beforeMicros(), i.afterMicros()));
        }
        for (final ViewInput i : right.inputs()) {
            // a right row at t answers left rows from t to t + tolerance; past the end of time there are none
            final long after = i.afterMicros() > Long.MAX_VALUE - join.toleranceMicros() ? Long.MAX_VALUE
                    : i.afterMicros() + join.toleranceMicros();
            inputs.add(new ViewInput(i.table(), ViewMapping.BOUNDED, 0, "", i.beforeMicros(), after));
        }
        return new Reach(inputs, null);
    }

    /** {@code tables} without the views: a view's query reads none, so one that names one no longer plans. */
    private static Function<String, TableDef> bases(final Function<String, TableDef> tables) {
        return name -> {
            final TableDef def = tables.apply(name);
            return def == null || def.view() != null ? null : def;
        };
    }

    /** The expressions {@code plan} itself computes, its children's left out. */
    private static List<Bound> bounds(final Plan plan) {
        return switch (plan) {
            case Plan.Filter f -> List.of(f.predicate());
            case Plan.Project p -> p.exprs();
            case Plan.Aggregate a -> joined(a.keys(), a.aggs());
            case Plan.SampleBy s -> joined(s.keys(), s.aggs());
            case Plan.Join j -> j.on() == null ? List.of() : List.of(j.on());
            case Plan.JsonEach e -> List.of(e.array());
            case Plan.Window w -> List.copyOf(w.calls());
            case Plan.Scan _, Plan.Source _, Plan.FileScan _, Plan.ViewScan _, Plan.LatestOn _, Plan.Distinct _,
                 Plan.Sort _, Plan.Limit _, Plan.SetOp _, Plan.AsOfJoin _, Plan.Shared _, Plan.Explain _,
                 Plan.Change _ -> List.of();
        };
    }

    /** What {@code b} reads of the time column it is made of: the column or a bucket of it; null for anything else. */
    private static Bucket bucket(final Bound b) {
        if (b instanceof Bound.Column(final int index, final CdbType _)) {
            return new Bucket(index, 0, "");
        }
        if (!(b instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _))
                || args.size() != 2
                || !(args.getFirst() instanceof Bound.Constant(final String spec, final CdbType _))
                || !(args.getLast() instanceof Bound.Column(final int index, final CdbType type))
                || !type.isTimestamp()) {
            return null;
        }
        return switch (function) {
            case "timestamp_floor" -> floorBucket(index, spec);
            case "date_trunc" -> truncBucket(index, spec);
            default -> null;
        };
    }

    private static List<Plan> children(final Plan plan) {
        return switch (plan) {
            case Plan.Scan _, Plan.Source _, Plan.FileScan _, Plan.Explain _, Plan.Change _ -> List.of();
            case Plan.ViewScan v -> List.of(v.query());
            case Plan.Filter f -> List.of(f.child());
            case Plan.Project p -> List.of(p.child());
            case Plan.Aggregate a -> List.of(a.child());
            case Plan.SampleBy s -> List.of(s.child());
            case Plan.LatestOn l -> List.of(l.child());
            case Plan.Distinct d -> List.of(d.child());
            case Plan.Sort s -> List.of(s.child());
            case Plan.Limit l -> List.of(l.child());
            case Plan.SetOp s -> List.of(s.left(), s.right());
            case Plan.Join j -> List.of(j.left(), j.right());
            case Plan.AsOfJoin j -> List.of(j.left(), j.right());
            case Plan.JsonEach e -> List.of(e.child());
            case Plan.Shared s -> List.of(s.child());
            case Plan.Window w -> List.of(w.child());
        };
    }

    /**
     * True when {@code plan} compares whole rows, by DISTINCT or a set operation: over a {@code *} a column added to
     * the table later is then a part of what is compared.
     */
    private static boolean comparesRows(final Plan plan) {
        return plan instanceof Plan.Distinct || plan instanceof final Plan.SetOp s && !"union all".equals(s.op())
                || children(plan).stream().anyMatch(ViewPlanner::comparesRows);
    }

    /** True when {@link NullAsFalse} changes an expression of {@code body}, or {@code body} does not plan. */
    private static boolean differsUnderNullAsFalse(
            final Ast.QueryBody body,
            final Function<String, TableDef> tables,
            final long nowMicros
    ) {
        final NullAsFalse rule = new NullAsFalse();
        try {
            ScopedValue.where(NullAsFalse.RULE, rule)
                    .run(() -> Planner.of(tables, nowMicros, false).query(body, Map.of()));
        } catch (final CdbException _) {
            // with a column more in every table two sides of a set operation can differ in width, which says nothing of
            // a column more in one of them: the mark is the safe answer
            return true;
        }
        return rule.applied();
    }

    /**
     * The bucket of a {@code timestamp_floor} of {@code spec}, a unit after an optional count; null for none. The
     * function takes the unit: {@link #never(List)} has refused any other.
     */
    private static Bucket floorBucket(final int column, final String spec) {
        if (spec.isEmpty()) {
            return null;
        }
        final int digits = spec.length() - 1;
        long count = 0;
        for (int i = 0; i < digits; i++) {
            final int digit = spec.charAt(i) - '0';
            if (digit < 0 || digit > 9 || count > (Integer.MAX_VALUE - digit) / 10) {
                return null;
            }
            count = count * 10 + digit;
        }
        return new Bucket(column, digits == 0 ? 1 : count, spec.substring(digits));
    }

    /**
     * A join of two sides on the same time bucket: an equality between the time of the left and that of the right, as
     * both sides give it or through the same bucket function. A row of either side then meets only rows of its bucket.
     */
    private static Reach join(final Plan.Join join, final int column, final Function<String, TableDef> tables) {
        if (join.on() == null) {
            return Reach.refuse("CROSS JOIN: a row meets every row of the other side");
        }
        for (final Plan side : List.of(join.left(), join.right())) {
            final String timeless = timeless(side, tables);
            if (timeless != null) {
                return Reach.refuse("JOIN with a table without designated timestamp: " + timeless);
            }
        }
        final int width = join.left().fields().size();
        final List<Bound> terms = new ArrayList<>();
        Pushdown.conjuncts(join.on(), terms);
        Reach refused = Reach.refuse("JOIN whose sides are not matched on the same time bucket");
        for (final Bound term : terms) {
            if (!(term instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _))
                    || !"=".equals(function) || !args.getFirst().type().isTimestamp()) {
                continue;
            }
            final Bucket a = bucket(args.getFirst());
            final Bucket b = bucket(args.getLast());
            if (a == null || b == null || a.count() != b.count() || !a.unit().equals(b.unit())
                    || a.column() < width == b.column() < width) {
                continue;
            }
            final Bucket l = a.column() < width ? a : b;
            final Bucket r = a.column() < width ? b : a;
            if (column != l.column() && (column != r.column() || !"inner".equals(join.kind()))) {
                refused = Reach.refuse("JOIN whose matched time bucket is not the view's time column");
                continue;
            }
            final Reach left = reach(join.left(), l.column(), tables).bucketed(l);
            final Reach right = reach(join.right(), r.column() - width, tables).bucketed(r);
            if (left.refusal() != null || right.refusal() != null) {
                refused = left.refusal() != null ? left : right;
            } else if (left.sameBucket(right)) {
                final List<ViewInput> inputs = new ArrayList<>(left.inputs());
                inputs.addAll(right.inputs());
                return new Reach(inputs, null);
            }
        }
        return refused;
    }

    /**
     * True when {@code body}, the query of {@code view}, names a BOOLEAN of a table that can be NULL. The view was made
     * without one, so a column of that name was replaced since, and that change marked every stored row to be computed
     * again: no row of the older rule has to be matched. A view with a BOOLEAN of its own that stores false for NULL
     * keeps the rule all the same, as it could not store the new answer. The query names such a column when it does not
     * plan, or gives other columns, over tables without them; a {@code *} in a subquery names none.
     */
    private static boolean leavesNullAsFalse(final Planner own, final TableDef view, final Ast.QueryBody body) {
        if (view.columns().stream().anyMatch(ColumnDef::nullAsFalse) || view.view().inputs().stream()
                .map(i -> own.tables().apply(i.table())).allMatch(t -> t == null || withoutNullBooleans(t) == t)) {
            return false;
        }
        final Function<String, TableDef> older = name -> {
            final TableDef def = own.tables().apply(name);
            return def == null ? null : withoutNullBooleans(def);
        };
        try {
            return !Planner.of(older, own.nowMicros(), false).query(body, Map.of()).plan().fields()
                    .equals(Planner.scan(view).fields());
        } catch (final CdbException _) {
            return true;
        }
    }

    private static List<Bound> joined(final List<? extends Bound> first, final List<? extends Bound> second) {
        final List<Bound> all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    }

    /** The end of a range as written, a timestamp or a text of one, in microseconds. */
    private static long micros(final Ast.Expr expr, final TableDef def, final long nowMicros, final int pos) {
        final Rel one = new Rel(new Plan.Source("one_row", List.of(), List.of()), List.of(), -1);
        final Bound value = Binder.cast(new Binder(one, null).bindValue(expr), CdbType.TIMESTAMP, pos);
        final Long micros = Pruning.longValue(CdbType.TIMESTAMP, value, nowMicros);
        if (micros == null) {
            throw new CdbException("cannot refresh a range whose end is not a constant timestamp [view=" + def.name()
                    + ']', pos);
        }
        return micros;
    }

    /**
     * Why no view may hold {@code plan}, {@code FULL REFRESH} or not: its answer can change without a change of a
     * table, or a restricted run of it would answer otherwise than the whole; null when it may.
     */
    private static String never(final Plan plan) {
        final String own = switch (plan) {
            case Plan.Shared s -> "a WITH query read more than once: " + s.name();
            case Plan.SampleBy s when s.fill().stream().anyMatch(f -> !"none".equals(f)) ->
                    "SAMPLE BY with FILL: a bucket would depend on the ones before it";
            // the sources of a SELECT without FROM and of a subquery over the row's own JSON read nothing else
            case Plan.Source s when !"one_row".equals(s.function()) && !"each_rows".equals(s.function()) ->
                    undated(s.function());
            case Plan.FileScan f -> undated(f.function());
            case Plan.ViewScan v -> "another materialized view: " + v.view();
            case Plan.Scan _, Plan.Source _, Plan.Filter _, Plan.Project _, Plan.Aggregate _, Plan.SampleBy _,
                 Plan.LatestOn _, Plan.Distinct _, Plan.Sort _, Plan.Limit _, Plan.SetOp _, Plan.Join _,
                 Plan.AsOfJoin _, Plan.JsonEach _, Plan.Window _, Plan.Explain _, Plan.Change _ ->
                    never(bounds(plan));
        };
        if (own != null) {
            return own;
        }
        for (final Plan child : children(plan)) {
            final String below = never(child);
            if (below != null) {
                return below;
            }
        }
        return null;
    }

    private static String never(final List<? extends Bound> bounds) {
        for (final Bound b : bounds) {
            final String why = switch (b) {
                case Bound.Column _ -> null;
                case Bound.Constant(final Bound.Subquery _, final CdbType _) ->
                        "an IN subquery: a change of its answer can change every row";
                case Bound.Constant(final Bound.EachQuery q, final CdbType _) -> {
                    final String rows = never(q.rows());
                    yield rows != null ? rows : never(joined(q.aggs(), List.of(q.value())));
                }
                case Bound.Constant _ -> null;
                case Bound.Call(final String function, final List<Bound> args, final CdbType type) -> {
                    // the call without its arguments: only the function itself is asked about
                    final boolean repeats = !"now".equals(function)
                            && Functions.splittable(new Bound.Call(function, List.of(), type));
                    final String unit = unknownUnit(function, args, type);
                    yield !repeats ? function + "(): it answers otherwise each time it runs"
                            : unit != null ? unit : never(args);
                }
                case Bound.Agg a -> never(a.args());
                case Bound.WindowCall w -> never(joined(w.args(), w.partitionBy()));
            };
            if (why != null) {
                return why;
            }
        }
        return null;
    }

    private static RefreshPolicy policy(final Ast.Refresh refresh) {
        if (refresh == null) {
            return new RefreshPolicy(RefreshPolicy.Kind.ON_READ, 0);
        }
        final RefreshPolicy.Kind kind = switch (refresh.kind()) {
            case "on read" -> RefreshPolicy.Kind.ON_READ;
            case "on commit" -> RefreshPolicy.Kind.ON_COMMIT;
            case "on close" -> RefreshPolicy.Kind.ON_CLOSE;
            case "every" -> RefreshPolicy.Kind.EVERY;
            default -> throw new CdbException("cannot refresh a view this way [refresh=" + refresh.kind() + ']',
                    refresh.pos());
        };
        return new RefreshPolicy(kind, refresh.micros());
    }

    /**
     * The query of {@code view} planned by {@code own}, a planner of its own; null when its columns are no longer the
     * ones the view stores, as after a column of a {@code SELECT *} table was added or changed its type. In a view
     * without {@link ViewDef#nullBooleans} a BOOLEAN is false for NULL throughout the query: a row computed now is
     * then the one an earlier release stored. {@link #leavesNullAsFalse} tells the views for which that no longer
     * holds.
     */
    private static Plan query(final Planner own, final TableDef view) {
        // what a wire knows of its parameters is by position in the statement it runs, which is not this text
        return ScopedValue.where(Parser.WIRE_TEXTS, (_, _) -> null).where(Parser.DESCRIBE_PARAMETER_END, _ -> -1)
                .call(() -> {
                    if (!(Parser.parse(view.view().query()) instanceof Ast.Query(final Ast.QueryBody body))) {
                        return null;
                    }
                    final Plan plan = view.view().nullBooleans() || leavesNullAsFalse(own, view, body)
                            ? own.shared(own.query(body, Map.of()).plan())
                            : ScopedValue.where(NullAsFalse.RULE, new NullAsFalse())
                                    .call(() -> own.shared(own.query(body, Map.of()).plan()));
                    return plan.fields().equals(Planner.scan(view).fields()) ? plan : null;
                });
    }

    /** The tables whose change can move output column {@code column} of {@code plan}, -1 for no column, and how. */
    private static Reach reach(final Plan plan, final int column, final Function<String, TableDef> tables) {
        return switch (plan) {
            case Plan.Scan s -> scan(s, column, tables);
            case Plan.Filter f -> reach(f.child(), column, tables);
            case Plan.Project p -> column < 0 ? reach(p.child(), -1, tables)
                    : through(p.exprs().get(column), p.child(), tables);
            case Plan.Aggregate a -> column < 0 || column >= a.keys().size()
                    ? Reach.refuse("GROUP BY without a time key: a change moves the whole group")
                    : through(a.keys().get(column), a.child(), tables);
            case Plan.SampleBy s -> column != 0
                    ? Reach.refuse("SAMPLE BY whose bucket is not the view's time column")
                    : reach(s.child(), s.timestampColumn(), tables)
                            .bucketed(new Bucket(s.timestampColumn(), s.count(), s.unit()));
            case Plan.Sort s when s.limit() < 0 -> reach(s.child(), column, tables);
            case Plan.Join j -> join(j, column, tables);
            case Plan.AsOfJoin j -> asOfJoin(j, column, tables);
            case Plan.Sort _, Plan.Limit _ -> Reach.refuse("LIMIT: a change moves which rows it keeps");
            case Plan.LatestOn _ -> Reach.refuse("LATEST ON: a change moves which rows it keeps");
            case Plan.Distinct _ -> Reach.refuse("SELECT DISTINCT: use GROUP BY with a time bucket");
            case Plan.SetOp s -> Reach.refuse(s.op().toUpperCase(Locale.ROOT)
                    + ": a row can come from either side");
            case Plan.Window _ -> Reach.refuse("a window function: a change moves the rows of other buckets");
            case Plan.JsonEach _ -> Reach.refuse("json_each: its rows have no time of their own");
            case Plan.Source s -> Reach.refuse("table function " + s.function() + ": it has no designated timestamp");
            case Plan.FileScan f -> Reach.refuse("table function " + f.function()
                    + ": it has no designated timestamp");
            case Plan.Shared s -> Reach.refuse("a WITH query read more than once: " + s.name());
            case Plan.ViewScan v -> Reach.refuse("another materialized view: " + v.view());
            case Plan.Explain _, Plan.Change _ -> Reach.refuse("a statement that is not a query");
        };
    }

    private static String undated(final String function) {
        return "table function " + function + ": it does not tell when its rows change";
    }

    private static CdbException refused(final Ast.CreateView c, final String why) {
        return new CdbException("cannot create a materialized view over " + why + " [view=" + c.name() + ']', c.pos());
    }

    private static void requireView(final TableDef def, final int pos) {
        if (def.view() == null) {
            throw new CdbException("cannot use a table as a materialized view [table=" + def.name() + ']', pos);
        }
    }

    private static Reach scan(final Plan.Scan scan, final int column, final Function<String, TableDef> tables) {
        final TableDef def = tables.apply(scan.table());
        if (def.timestampIndex() < 0) {
            return Reach.refuse("a table without designated timestamp: " + def.name());
        }
        if (column < 0) {
            return Reach.refuse("a query that returns no time column");
        }
        if (scan.columns()[column] != def.timestampIndex()) {
            return Reach.refuse("a time column that is not the designated timestamp of its table: "
                    + scan.fields().get(column).name());
        }
        return new Reach(List.of(new ViewInput(def.name(), ViewMapping.EXACT, 0, "", 0, 0)), null);
    }

    private static void tablesOf(final Plan plan, final Set<String> out) {
        if (plan instanceof final Plan.Scan s) {
            out.add(s.table());
        }
        for (final Plan child : children(plan)) {
            tablesOf(child, out);
        }
    }

    /** What moves {@code expr}, computed over {@code child}'s rows as the time of a node's output. */
    private static Reach through(final Bound expr, final Plan child, final Function<String, TableDef> tables) {
        final Bucket bucket = bucket(expr);
        return bucket == null
                ? Reach.refuse("a time column computed otherwise than by timestamp_floor or date_trunc")
                : reach(child, bucket.column(), tables).bucketed(bucket);
    }

    /** The table without designated timestamp that is all {@code plan} reads; null when there is none. */
    private static String timeless(final Plan plan, final Function<String, TableDef> tables) {
        if (plan instanceof final Plan.Scan s) {
            return tables.apply(s.table()).timestampIndex() < 0 ? s.table() : null;
        }
        final List<Plan> children = children(plan);
        return children.size() == 1 ? timeless(children.getFirst(), tables) : null;
    }

    /**
     * Why {@code function} takes no such unit as its first argument, in its own words; null when it does or takes
     * none. A plan holds the unit unread, so a view of such a query would be made and never answer.
     */
    private static String unknownUnit(final String function, final List<Bound> args, final CdbType type) {
        if (!"timestamp_floor".equals(function) && !"date_trunc".equals(function)) {
            return null;
        }
        try {
            Functions.compile(new Bound.Call(function,
                    List.of(args.getFirst(), new Bound.Column(0, args.getLast().type())), type), 0L);
            return null;
        } catch (final CdbException e) {
            return function + "(): " + e.getMessage();
        }
    }

    /**
     * The view's time column: {@code designated}, the query's own, unless -1; else the first timestamp column whose
     * inputs can be followed, else the first of any, whose refusal then says why; -1 when the query returns none.
     */
    private static int timestamp(final int designated, final Plan query, final Function<String, TableDef> tables) {
        if (designated >= 0) {
            return designated;
        }
        final List<Field> fields = query.fields();
        int first = -1;
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).type().isTimestamp()) {
                if (reach(query, i, tables).refusal() == null) {
                    return i;
                }
                first = first < 0 ? i : first;
            }
        }
        return first;
    }

    private static Bucket truncBucket(final int column, final String unit) {
        return switch (unit) {
            case "nanosecond" -> new Bucket(column, 1, "n");
            case "microsecond" -> new Bucket(column, 1, "U");
            case "millisecond" -> new Bucket(column, 1, "T");
            case "second" -> new Bucket(column, 1, "s");
            case "minute" -> new Bucket(column, 1, "m");
            case "hour" -> new Bucket(column, 1, "h");
            case "day" -> new Bucket(column, 1, "d");
            case "week" -> new Bucket(column, 1, "w");
            case "month" -> new Bucket(column, 1, "M");
            case "quarter" -> new Bucket(column, 3, "M");
            case "year" -> new Bucket(column, 1, "y");
            default -> null;
        };
    }

    private static TableDef view(final String name, final Function<String, TableDef> tables, final int pos) {
        final TableDef def = tables.apply(name);
        if (def == null) {
            throw new CdbException("cannot find materialized view [view=" + name + ']', pos);
        }
        requireView(def, pos);
        return def;
    }

    private static Plan.ViewScan viewScan(final TableDef view, final Plan query) {
        return new Plan.ViewScan(view.name(), Planner.scan(view), query, view.timestampIndex(), view.view().inputs());
    }

    /** {@code tables}, each with a BOOLEAN column more that can be NULL, of a name no table has. */
    private static Function<String, TableDef> withNullBoolean(final Function<String, TableDef> tables) {
        return name -> {
            final TableDef def = tables.apply(name);
            return def == null ? null : def.withColumn(new ColumnDef(" ", CdbType.BOOLEAN));
        };
    }

    /** {@code def} without its BOOLEAN columns that can be NULL; {@code def} itself when it has none. */
    private static TableDef withoutNullBooleans(final TableDef def) {
        TableDef fewer = def;
        for (int c = def.columns().size() - 1; c >= 0; c--) {
            if (def.columns().get(c).type() == CdbType.BOOLEAN && !def.columns().get(c).nullAsFalse()) {
                fewer = fewer.withoutColumn(c);
            }
        }
        return fewer;
    }

    /** The tables a view being created reads, by name: {@code tables} but for the views among them, refused. */
    record Bases(Ast.CreateView view, Function<String, TableDef> tables) implements Function<String, TableDef> {

        @Override
        public TableDef apply(final String name) {
            final TableDef def = tables.apply(name);
            if (def != null && def.view() != null) {
                throw refused(view, "another materialized view: " + def.name());
            }
            return def;
        }

        /** The refusal of a table function that says nothing of when its rows change. */
        CdbException refusedFunction(final String function) {
            return refused(view, undated(function));
        }
    }

    /** Column {@code column} of a node's input, floored to {@code count} of {@code unit}; as it is when 0. */
    private record Bucket(int column, long count, String unit) {
    }

    /** The inputs a time column was followed to, all in one bucket, or why it could not be. */
    private record Reach(List<ViewInput> inputs, String refusal) {

        static Reach refuse(final String why) {
            return new Reach(List.of(), why);
        }

        /** These inputs with their time floored to {@code bucket}, which a time already floored must be in. */
        Reach bucketed(final Bucket bucket) {
            if (refusal != null || bucket.count() == 0) {
                return this;
            }
            final List<ViewInput> floored = new ArrayList<>(inputs.size());
            for (final ViewInput i : inputs) {
                if (i.bucketCount() != 0
                        && (i.bucketCount() != bucket.count() || !i.bucketUnit().equals(bucket.unit()))) {
                    return refuse("a time bucket of another time bucket: " + bucket.count() + bucket.unit() + " of "
                            + i.bucketCount() + i.bucketUnit());
                }
                floored.add(new ViewInput(i.table(), i.mapping(), bucket.count(), bucket.unit(), i.beforeMicros(),
                        i.afterMicros()));
            }
            return new Reach(floored, null);
        }

        boolean isBucketed() {
            return inputs.stream().anyMatch(i -> i.bucketCount() != 0);
        }

        boolean sameBucket(final Reach other) {
            final ViewInput mine = inputs.getFirst();
            final ViewInput theirs = other.inputs.getFirst();
            return mine.bucketCount() == theirs.bucketCount() && mine.bucketUnit().equals(theirs.bucketUnit());
        }
    }
}
