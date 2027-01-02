package dev.marregui.cdb.internal.planner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.vector.Field;

/**
 * One SELECT, in QuestDB's order: FROM, WHERE (its designated-timestamp bounds also on the scan, its terms that read
 * one side of a join on that side), LATEST ON, then
 * SAMPLE BY or GROUP BY (implicit: the selected expressions that read a column and hold no aggregate) or window calls,
 * HAVING on grouped rows, the projection, DISTINCT, ORDER BY, and LIMIT. ORDER BY takes an output name, a position,
 * or an expression. An unselected expression is projected for the sort, then dropped. By the designated timestamp
 * descending over table rows, equal timestamps come last-written first, as QuestDB's backward scan gives them.
 */
final class SelectPlanner {

    private static final Predicate<Ast.Call> AGGREGATE = c -> c.over() == null
            && (Signatures.isAggregate(c.name()) || c.star());
    private static final Predicate<Ast.Call> WINDOW = c -> c.over() != null;

    private final Planner planner;
    private final Ast.Select select;
    private final Map<String, Planner.Cte> ctes;

    SelectPlanner(final Planner planner, final Ast.Select select, final Map<String, Planner.Cte> ctes) {
        this.planner = planner;
        this.select = select;
        this.ctes = ctes;
    }

    Rel plan() {
        Rel in = select.from() == null
                ? new Rel(new Plan.Source("one_row", List.of(), List.of()), List.of(), -1)
                : planner.from(select.from(), ctes);
        if (select.where() != null) {
            in = where(in);
        }
        if (select.latestOn() != null) {
            in = latestOn(in);
        }
        final List<Item> items = items(in);
        planner.count(items.size() + select.groupBy().size() + select.orderBy().size(), select.pos());
        final List<Ast.Expr> exprs = new ArrayList<>();
        for (final Item i : items) {
            exprs.add(i.expr());
        }
        final Ast.Expr having = select.having();
        if (having != null) {
            exprs.add(having);
        }
        for (final Ast.OrderItem o : select.orderBy()) {
            exprs.add(o.expr());
        }
        final List<Ast.Call> aggregates = calls(exprs, AGGREGATE);
        planner.count(aggregates.size(), select.pos());
        final boolean grouped = select.sampleBy() != null || !select.groupBy().isEmpty() || !aggregates.isEmpty();
        if (having != null && !grouped) {
            throw new CdbException("cannot use HAVING without grouping or an aggregate", having.pos());
        }
        final List<Ast.Call> windows = calls(exprs, WINDOW);
        planner.count(windows.size(), select.pos());
        if (grouped && !windows.isEmpty()) {
            throw new CdbException("cannot mix window functions with aggregates", select.pos());
        }
        final Stage stage;
        if (grouped) {
            stage = aggregate(in, items, aggregates);
        } else if (!windows.isEmpty()) {
            stage = window(in, windows);
        } else {
            stage = new Stage(in, null, List.of());
        }
        return project(in, having == null ? stage : having(stage, having), items);
    }

    /**
     * The predicate as a filter, placed by {@link Pushdown}: on a table scan, its bounds on the designated timestamp
     * also bound the scan, and its comparisons of a column with a constant become the scan's terms; over a join, its
     * terms that read one side only run on that side. Its IN subqueries are planned with it.
     */
    private Rel where(final Rel in) {
        final Bound predicate = NullAsFalse.condition(
                new Binder(in, null, planner, ctes).bindCondition(select.where()));
        if (predicate.type() != CdbType.BOOLEAN) {
            throw new CdbException("cannot filter by non-boolean condition [type=" + predicate.type() + ']',
                    select.pos());
        }
        return in.with(Pushdown.filter(planner, in.plan(), predicate, in.timestamp()));
    }

    private Rel latestOn(final Rel input) {
        final Ast.LatestOn latest = select.latestOn();
        Rel in = input;
        final int ts = latestColumn(in, latest.timestamp());
        if (!in.cols().get(ts).type().isTimestamp()) {
            throw new CdbException("cannot take latest on non-timestamp column [column=" + latest.timestamp() + ']',
                    select.pos());
        }
        final int[] partition = new int[latest.partitionBy().size()];
        for (int i = 0; i < partition.length; i++) {
            partition[i] = latestColumn(in, latest.partitionBy().get(i));
            Binder.refuseArray("partition by", in.cols().get(partition[i]).type(), select.pos());
            in = in.nullAsFalse(partition[i]);
        }
        final Plan newest = ts == in.timestamp() && planner.scanShortcuts() ? newestFirst(in.plan()) : null;
        return in.with(new Plan.LatestOn(newest == null ? in.plan() : newest, ts, partition, newest != null));
    }

    /** The index of the column {@code name}, which LATEST ON reads from its input as it is: no expression. */
    private int latestColumn(final Rel in, final String name) {
        final int i = in.resolve(List.of(name), select.pos());
        if (i >= in.width()) {
            throw new CdbException("cannot take latest on a column of json_each's COLUMNS; select it in a subquery"
                    + " first [column=" + name + ']', select.pos());
        }
        return i;
    }

    /** HAVING uses the group keys and aggregate columns, before projection binds output names. */
    private static Stage having(final Stage stage, final Ast.Expr expr) {
        final Rel grouped = stage.rel();
        final Binder binder = new Binder(grouped, stage.hook());
        final Bound predicate = NullAsFalse.condition(stage.bound(() -> binder.bindCondition(expr)));
        if (predicate.type() != CdbType.BOOLEAN) {
            throw new CdbException("cannot filter by non-boolean HAVING condition [type=" + predicate.type() + ']',
                    expr.pos());
        }
        final Plan filter = new Plan.Filter(grouped.plan(), predicate);
        return new Stage(grouped.with(filter), stage.hook(), stage.ungrouped());
    }

    /** A scan, or a filter of one, read newest first; null for any other plan. */
    private static Plan newestFirst(final Plan plan) {
        return switch (plan) {
            case Plan.Scan(final String table, final int[] columns, final long from, final long to,
                           final List<Plan.ScanTerm> terms, final boolean _, final List<Field> fields,
                           final boolean nanos, final Plan.TimeRanges spans) ->
                    new Plan.Scan(table, columns, from, to, terms, true, fields, nanos, spans);
            case Plan.Filter(final Plan child, final Bound predicate) -> {
                final Plan scan = child instanceof Plan.Scan ? newestFirst(child) : null;
                yield scan == null ? null : new Plan.Filter(scan, predicate);
            }
            case Plan.Source _, Plan.FileScan _, Plan.Project _, Plan.Aggregate _, Plan.SampleBy _, Plan.LatestOn _,
                 Plan.Distinct _, Plan.Sort _, Plan.Limit _, Plan.SetOp _, Plan.Join _, Plan.AsOfJoin _,
                 Plan.JsonEach _, Plan.Window _, Plan.Shared _, Plan.ViewScan _,
                 Plan.Change _, Plan.Explain _ -> null;
        };
    }

    /** The select list, {@code *} and {@code t.*} expanded to the columns they cover. */
    private List<Item> items(final Rel in) {
        final List<Item> items = new ArrayList<>();
        for (final Ast.SelectItem s : select.items()) {
            if (s.expr() instanceof Ast.Star(final String qualifier, final int pos)) {
                final int before = items.size();
                for (final Rel.Col c : in.starred()) {
                    if (qualifier == null || qualifier.equalsIgnoreCase(c.qualifier())) {
                        final List<String> parts = c.qualifier() == null ? List.of(c.name())
                                : List.of(c.qualifier(), c.name());
                        items.add(new Item(new Ast.Ident(parts, pos), c.name(), false));
                    }
                }
                in.checkStar(qualifier, pos);
                if (items.size() == before) {
                    throw new CdbException("cannot expand * of unknown table [table=" + qualifier + ']', pos);
                }
                continue;
            }
            final boolean aliased = s.alias() != null;
            items.add(new Item(s.expr(), aliased ? s.alias() : Names.of(s.expr()), aliased));
        }
        return items;
    }

    /**
     * {@code SAMPLE BY} or {@code GROUP BY}: keys, then each distinct aggregate call; above it the select list reads
     * them back by their text.
     */
    private Stage aggregate(final Rel in, final List<Item> items, final List<Ast.Call> calls) {
        final Ast.SampleBy sample = select.sampleBy();
        if (sample != null && in.timestamp() < 0) {
            throw new CdbException("cannot sample without designated timestamp", select.pos());
        }
        final Binder binder = new Binder(in, null);
        final List<Ast.Expr> keyExprs = keyExprs(items, in);
        final List<Bound> keys = new ArrayList<>();
        final List<String> keyTexts = new ArrayList<>();
        final List<Field> fields = new ArrayList<>();
        if (sample != null) {
            final Field timestamp = in.plan().fields().get(in.timestamp());
            if ("n".equals(sample.unit()) && timestamp.type() != CdbType.TIMESTAMP_NS) {
                throw new CdbException("cannot sample by nanoseconds [type=" + timestamp.type() + ']', select.pos());
            }
            fields.add(timestamp);
        }
        for (final Ast.Expr k : keyExprs) {
            final Bound b = binder.bindValue(k);
            if (sample != null && b instanceof Bound.Column(final int index, final CdbType _)
                    && index == in.timestamp()) {
                continue;
            }
            final String text = Names.text(k, true);
            if (keyTexts.contains(text)) {
                continue;
            }
            Binder.refuseArray("group by", b.type(), select.pos());
            keys.add(b);
            keyTexts.add(text);
            fields.add(new Field(Names.text(k, false), b.type()));
        }
        final List<Bound.Agg> aggs = new ArrayList<>();
        final List<String> aggTexts = new ArrayList<>();
        for (final Ast.Call c : calls) {
            final String text = Names.text(c, true);
            if (aggTexts.contains(text)) {
                continue;
            }
            final Bound.Agg agg = agg(binder, c);
            aggs.add(agg);
            aggTexts.add(text);
            fields.add(new Field(Names.text(c, false), agg.type()));
        }
        final Plan plan = sample == null
                ? new Plan.Aggregate(in.plan(), List.copyOf(keys), List.copyOf(aggs), List.copyOf(fields))
                : new Plan.SampleBy(in.plan(), in.timestamp(), sample.count(), sample.unit(), List.copyOf(keys),
                List.copyOf(aggs), List.copyOf(sample.fill()), List.copyOf(fields));
        final int offset = sample == null ? 0 : 1;
        final Rel out = Rel.of(plan, null, sample == null ? -1 : 0);
        final List<CdbException> ungrouped = new ArrayList<>();
        final Function<Ast.Expr, Bound> hook = expr -> {
            final String text = Names.text(expr, true);
            final int k = keyTexts.indexOf(text);
            if (k >= 0) {
                return new Bound.Column(offset + k, keys.get(k).type());
            }
            if (expr instanceof Ast.Call c && AGGREGATE.test(c)) {
                final int a = aggTexts.indexOf(text);
                final Bound value = new Bound.Column(offset + keys.size() + a, aggs.get(a).type());
                // only the one group of a query without keys can have no row: a view takes no FILL
                return sample == null && keys.isEmpty() ? NullAsFalse.column(value) : value;
            }
            // a parameter's type makes no difference to a name, which the branch below finds
            if (!(expr instanceof Ast.Ident) && Parser.PARAMETER_NULL_TYPES.isBound() && !keys.isEmpty()) {
                final String label = Names.text(expr, false);
                for (int i = 0; i < keys.size(); i++) {
                    // Bound equality confirms that a parameter's declared type made no difference to this key.
                    if (fields.get(offset + i).name().equalsIgnoreCase(label)
                            && keys.get(i).equals(binder.bindValue(expr))) {
                        return new Bound.Column(offset + i, keys.get(i).type());
                    }
                }
            }
            if (expr instanceof Ast.Ident(final List<String> parts, final int pos)) {
                final int j = in.find(parts, pos);
                if (sample != null && j == in.timestamp()) {
                    return new Bound.Column(0, fields.getFirst().type());
                }
                final int key = j < 0 ? -1 : keys.indexOf(in.bound(j));
                if (key >= 0) {
                    return new Bound.Column(offset + key, keys.get(key).type());
                }
                // no column has the name: it may be the one a key's expression gives its output, as in ORDER BY
                for (int i = 0; j < 0 && parts.size() == 1 && i < keys.size(); i++) {
                    if (fields.get(offset + i).name().equalsIgnoreCase(parts.getFirst())) {
                        return new Bound.Column(offset + i, keys.get(i).type());
                    }
                }
                // a name that no column has is refused here, as without grouping
                final Bound column = binder.bind(expr);
                // the calls around the column are typed first, so that an unknown function is refused for its name
                ungrouped.add(new CdbException("cannot select column outside GROUP BY [column="
                        + String.join(".", parts) + ']', pos));
                return column;
            }
            return null;
        };
        return new Stage(out, hook, ungrouped);
    }

    /** GROUP BY's items by alias, position or expression; without GROUP BY, the selected column expressions. */
    private List<Ast.Expr> keyExprs(final List<Item> items, final Rel in) {
        final List<Ast.Expr> keys = new ArrayList<>();
        if (select.groupBy().isEmpty()) {
            for (final Item i : items) {
                if (calls(List.of(i.expr()), AGGREGATE).isEmpty() && readsColumn(i.expr(), in)) {
                    keys.add(i.expr());
                }
            }
            return keys;
        }
        for (final Ast.Expr g : select.groupBy()) {
            keys.add(groupItem(g, items));
        }
        return keys;
    }

    private static Ast.Expr groupItem(final Ast.Expr g, final List<Item> items) {
        if (g instanceof Ast.Literal(final Long n, final int pos)) {
            if (n < 1 || n > items.size()) {
                throw new CdbException("cannot group by position out of range [position=" + n + ']', pos);
            }
            return items.get((int) (n - 1)).expr();
        }
        if (g instanceof Ast.Literal(final String text, final int pos) && !NullAsFalse.keeps()) {
            throw new CdbException("cannot group by a text constant; name a column, or give its position [text=" + text
                    + ']', pos);
        }
        if (g instanceof Ast.Ident(final List<String> parts, final int _) && parts.size() == 1) {
            for (final Item i : items) {
                if (i.aliased() && i.name().equalsIgnoreCase(parts.getFirst())) {
                    return i.expr();
                }
            }
        }
        return g;
    }

    /** The aggregate calls of {@code expr}, outermost first. */
    static List<Ast.Call> aggregates(final Ast.Expr expr) {
        return calls(List.of(expr), AGGREGATE);
    }

    static boolean isAggregate(final Ast.Call call) {
        return AGGREGATE.test(call);
    }

    /** The aggregate {@code c}, its arguments bound by {@code binder}. */
    static Bound.Agg agg(final Binder binder, final Ast.Call c) {
        if ("count_if".equals(c.name())) {
            return countIf(binder, c);
        }
        final String function = c.distinct() && "count".equals(c.name()) ? "count_distinct" : c.name();
        if (!Signatures.isAggregate(function)) {
            throw new CdbException("cannot call unknown aggregate [function=" + c.name() + ']', c.pos());
        }
        final List<Bound> args = new ArrayList<>(c.args().size());
        final List<CdbType> types = new ArrayList<>(c.args().size());
        if (!c.star()) {
            for (final Ast.Expr a : c.args()) {
                final Bound b = binder.bindValue(a);
                args.add(b);
                types.add(b.type());
            }
        }
        final CdbType type;
        try {
            type = Signatures.returnType(function, types);
        } catch (final CdbException e) {
            throw new CdbException(e.getMessage(), c.pos());
        }
        if ("json_object_agg".equals(function)) {
            // an aggregate reads one value per row: the member, its name and value as one text
            final Bound member = new Bound.Call("json_member", List.copyOf(args), CdbType.VARCHAR);
            return new Bound.Agg(function, List.of(member), c.distinct(), type);
        }
        final boolean distinct = c.distinct() && !"count_distinct".equals(function);
        return new Bound.Agg(function, List.copyOf(args), distinct, type);
    }

    /** Count the non-NULL results of CASE WHEN predicate THEN 1 END with the existing count accumulator. */
    private static Bound.Agg countIf(final Binder binder, final Ast.Call call) {
        if (call.star() || call.distinct() || call.args().size() != 1) {
            throw new CdbException("cannot call count_if without exactly one boolean argument", call.pos());
        }
        final Bound predicate = Binder.typed(binder.bind(call.args().getFirst()), CdbType.BOOLEAN);
        if (predicate.type() != CdbType.BOOLEAN) {
            throw new CdbException("cannot count by non-boolean condition [type=" + predicate.type() + ']', call.pos());
        }
        final Bound one = new Bound.Constant(1L, CdbType.LONG);
        final Bound value = new Bound.Call("case", List.of(predicate, one), CdbType.LONG);
        return new Bound.Agg("count", List.of(value), false, CdbType.LONG);
    }

    /** One window per distinct call: the input's columns, then the calls'; the select list reads them back. */
    private static Stage window(final Rel input, final List<Ast.Call> calls) {
        Rel ordered = input;
        for (final Ast.Call c : calls) {
            for (final Ast.OrderItem o : c.over().orderBy()) {
                if (o.expr() instanceof Ast.Ident(final List<String> parts, final int pos)) {
                    ordered = ordered.nullAsFalse(ordered.resolve(parts, pos));
                }
            }
        }
        final Rel in = ordered;
        final Binder binder = new Binder(in, null);
        final List<Bound.WindowCall> bound = new ArrayList<>();
        final List<String> texts = new ArrayList<>();
        final List<Field> fields = new ArrayList<>(in.plan().fields());
        final List<Rel.Col> cols = new ArrayList<>(in.cols());
        for (final Ast.Call c : calls) {
            final String text = windowText(c);
            if (texts.contains(text)) {
                continue;
            }
            if (c.distinct()) {
                throw new CdbException("cannot use DISTINCT in a window function [function=" + c.name() + ']',
                        c.pos());
            }
            final List<Bound> args = new ArrayList<>();
            final List<CdbType> types = new ArrayList<>();
            if (!c.star()) {
                for (final Ast.Expr a : c.args()) {
                    // the third argument is the default of lag and lead: a bare NULL there has the type of the first
                    final Bound b = args.size() == 2
                            ? Binder.arrayText(Binder.typed(binder.bind(a), types.getFirst()), types.getFirst())
                            : binder.bindValue(a);
                    args.add(b);
                    types.add(b.type());
                }
            }
            final List<Bound> partition = new ArrayList<>();
            for (final Ast.Expr p : c.over().partitionBy()) {
                final Bound key = binder.bindValue(p);
                Binder.refuseArray("partition by", key.type(), c.pos());
                partition.add(key);
            }
            final List<Plan.SortKey> order = new ArrayList<>();
            for (final Ast.OrderItem o : c.over().orderBy()) {
                final Bound value = binder.bindValue(o.expr());
                if (!(value instanceof Bound.Column(final int index, final CdbType key))) {
                    throw new CdbException("cannot order window by expression [function=" + c.name() + ']', c.pos());
                }
                Binder.refuseArray("order by", key, c.pos());
                order.add(Planner.sortKey(index, key, value, o));
            }
            final CdbType common;
            try {
                common = Signatures.windowType(c.name(), types);
            } catch (final CdbException e) {
                throw new CdbException(e.getMessage(), c.pos());
            }
            final boolean widened = args.size() == 3 && common != types.getFirst();
            final CdbType type = widened && NullAsFalse.keeps() ? types.getFirst() : common;
            if (widened && type == common) {
                // the value that lag or lead shifts, in the type it has in common with its default
                args.set(0, Binder.cast(args.getFirst(), type, c.pos()));
            } else if (widened) {
                args.set(2, NullAsFalse.whole(args.getLast()));
            }
            bound.add(new Bound.WindowCall(c.name(), List.copyOf(args), List.copyOf(partition), List.copyOf(order),
                    type));
            texts.add(text);
            fields.add(new Field(Names.text(c, false), type));
            cols.add(new Rel.Col(null, Names.text(c, false), type));
        }
        final Rel out = new Rel(new Plan.Window(in.plan(), List.copyOf(bound), List.copyOf(fields)), cols,
                in.timestamp(), in.typed(), in.unreadable());
        final int width = in.width();
        final Function<Ast.Expr, Bound> hook = expr -> {
            if (expr instanceof Ast.Call c && WINDOW.test(c)) {
                final int k = texts.indexOf(windowText(c));
                return NullAsFalse.column(new Bound.Column(width + k, bound.get(k).type()));
            }
            return null;
        };
        return new Stage(out, hook, List.of());
    }

    /** The call's text, by which equal calls are one, with the place of NULLs where an order item chose it. */
    private static String windowText(final Ast.Call c) {
        final StringBuilder text = new StringBuilder(Names.text(c, true));
        for (int i = 0; i < c.over().orderBy().size(); i++) {
            final Ast.OrderItem o = c.over().orderBy().get(i);
            if (o.nullsFirst() != o.descending()) {
                text.append(" nulls moved ").append(i);
            }
        }
        return text.toString();
    }

    /** The select list over the stage, then DISTINCT, ORDER BY and LIMIT, hidden sort columns dropped last. */
    private Rel project(final Rel in, final Stage stage, final List<Item> items) {
        final Binder binder = new Binder(stage.rel(), stage.hook());
        final List<String> raw = new ArrayList<>(items.size());
        final boolean[] aliased = new boolean[items.size()];
        final List<Bound> exprs = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            raw.add(items.get(i).name());
            aliased[i] = items.get(i).aliased();
            final Ast.Expr item = items.get(i).expr();
            exprs.add(stage.bound(() -> binder.bindValue(item)));
        }
        final List<String> names = Names.unique(raw, aliased, select.pos());
        final List<Plan.SortKey> sort = new ArrayList<>();
        final List<String> hidden = new ArrayList<>();
        final List<String> texts = new ArrayList<>(items.size());
        for (final Ast.OrderItem o : select.orderBy()) {
            int at = orderIndex(o.expr(), items, names, texts);
            if (at < 0) {
                at = derivedIndex(o.expr(), items, in);
            }
            if (at < 0) {
                final Bound order = stage.bound(() -> binder.bindValue(o.expr()));
                if (select.distinct() && Parser.PARAMETER_NULL_TYPES.isBound()) {
                    at = exprs.subList(0, items.size()).indexOf(order);
                }
                if (at < 0) {
                    at = exprs.size();
                    exprs.add(order);
                    hidden.add("$order" + hidden.size());
                }
            }
            Binder.refuseArray("order by", exprs.get(at).type(), select.pos());
            sort.add(Planner.sortKey(at, exprs.get(at).type(), exprs.get(at), o));
        }
        if (select.distinct() && !hidden.isEmpty()) {
            throw new CdbException("cannot order DISTINCT rows by unselected expression", select.pos());
        }
        final List<Field> fields = new ArrayList<>(exprs.size());
        for (int i = 0; i < exprs.size(); i++) {
            fields.add(new Field(i < names.size() ? names.get(i) : hidden.get(i - names.size()), exprs.get(i).type()));
        }
        final boolean backward = scansBackward(stage.rel(), exprs, sort);
        // the table read newest first gives the order the sort and the position below give, with no row held
        final Plan newest = backward && planner.scanShortcuts() ? backward(stage.rel().plan()) : null;
        Plan plan = newest != null
                ? projection(newest, exprs.subList(0, names.size()), fields.subList(0, names.size()))
                : projection(stage.rel().plan(), exprs, fields);
        if (select.distinct()) {
            for (final Bound expr : exprs) {
                Binder.refuseArray("take distinct rows of", expr.type(), select.pos());
            }
            plan = new Plan.Distinct(plan);
        }
        if (backward && newest == null) {
            final List<Field> numbered = new ArrayList<>(fields);
            numbered.add(new Field("$position", CdbType.LONG));
            plan = new Plan.Window(plan, List.of(new Bound.WindowCall("row_number", List.of(), List.of(), List.of(),
                    CdbType.LONG)), List.copyOf(numbered));
            sort.add(new Plan.SortKey(fields.size(), true));
        }
        if (newest == null && !sort.isEmpty()) {
            plan = new Plan.Sort(plan, List.copyOf(sort), -1);
        }
        plan = planner.limit(plan, select.limit());
        plan = latestSample(plan, stage.rel().plan(), exprs);
        if (plan.fields().size() > names.size()) {
            final List<Bound> keep = new ArrayList<>(names.size());
            for (int i = 0; i < names.size(); i++) {
                keep.add(new Bound.Column(i, fields.get(i).type()));
            }
            plan = new Plan.Project(plan, List.copyOf(keep), List.copyOf(fields.subList(0, names.size())));
        }
        int timestamp = -1;
        for (int i = 0; i < names.size() && stage.rel().timestamp() >= 0; i++) {
            if (exprs.get(i) instanceof Bound.Column(final int index, final CdbType _)
                    && index == stage.rel().timestamp() && timestamp < 0) {
                timestamp = i;
            }
        }
        if (!select.orderBy().isEmpty()) {
            timestamp = Planner.orderedTimestamp(timestamp, sort.getFirst().column(), fields, names.size());
        }
        final List<Rel.Col> cols = new ArrayList<>(names.size());
        for (int i = 0; i < names.size(); i++) {
            cols.add(new Rel.Col(null, names.get(i), fields.get(i).type(), false, NullAsFalse.isPresent(exprs.get(i))));
        }
        return new Rel(plan, cols, timestamp);
    }

    /**
     * The newest whole buckets suffice for one descending bucket sort under a positive LIMIT. Keep the sort and
     * limit even when marked: they also serve the full scan when the input cannot be shortened.
     */
    private Plan latestSample(final Plan plan, final Plan stage, final List<Bound> exprs) {
        if (!planner.scanShortcuts() || select.distinct() || select.limit() == null || select.limit().hi() != null
                || !(stage instanceof final Plan.SampleBy s) || !s.keys().isEmpty() || !s.fill().isEmpty()
                || !(plan instanceof Plan.Limit(final Plan.Sort order, final long skipped, final long limit))
                || order.limit() <= 0 || order.keys().size() != 1 || !order.keys().getFirst().descending()
                || !(exprs.get(order.keys().getFirst().column()) instanceof Bound.Column(final int index,
                        final CdbType _)) || index != 0
                || !Functions.rowLocal(exprs) || !Functions.neverFails(exprs)) {
            return plan;
        }
        final Plan sample = new Plan.SampleBy(s.child(), s.timestampColumn(), s.count(), s.unit(), s.keys(),
                s.aggs(), s.fill(), s.fields(), limit);
        final Plan projected = projection(sample, exprs, order.child().fields());
        return new Plan.Limit(new Plan.Sort(projected, order.keys(), order.limit()), skipped, limit);
    }

    /**
     * True when QuestDB answers this ORDER BY with a backward scan of the table: its one key is the designated
     * timestamp, descending, over rows still in table order. Rows with equal timestamps then come last-written first,
     * where a stable sort keeps them first-written first: the caller reads the table newest first, or, with scan
     * shortcuts off, breaks those ties by table position, descending.
     */
    private boolean scansBackward(final Rel in, final List<Bound> exprs, final List<Plan.SortKey> sort) {
        return !select.distinct() && sort.size() == 1 && sort.getFirst().descending() && in.timestamp() >= 0
                && exprs.get(sort.getFirst().column()) instanceof Bound.Column(final int index, final CdbType _)
                && index == in.timestamp() && backward(in.plan()) != null;
    }

    /**
     * {@code plan} reading its table newest first, the exact reverse of table order, when its rows come in table
     * order: a scan, filtered or projected; null for any other plan.
     */
    private static Plan backward(final Plan plan) {
        return switch (plan) {
            case Plan.Scan(final String table, final int[] columns, final long from, final long to,
                           final List<Plan.ScanTerm> terms, final boolean newestFirst, final List<Field> fields,
                           final boolean nanos, final Plan.TimeRanges spans) ->
                    newestFirst ? null : new Plan.Scan(table, columns, from, to, terms, true, fields, nanos, spans);
            case Plan.Filter(final Plan child, final Bound predicate) -> {
                final Plan reversed = backward(child);
                yield reversed == null ? null : new Plan.Filter(reversed, predicate);
            }
            case Plan.Project(final Plan child, final List<Bound> exprs, final List<Field> fields) -> {
                final Plan reversed = backward(child);
                yield reversed == null ? null : new Plan.Project(reversed, exprs, fields);
            }
            case Plan.Source _, Plan.FileScan _, Plan.Aggregate _, Plan.SampleBy _, Plan.LatestOn _,
                 Plan.Distinct _, Plan.Sort _,
                 Plan.Limit _, Plan.SetOp _, Plan.Join _, Plan.AsOfJoin _, Plan.JsonEach _, Plan.Window _,
                 Plan.Shared _, Plan.ViewScan _, Plan.Change _, Plan.Explain _ -> null;
        };
    }

    /**
     * The projection, or none when it would pass its input through unchanged; over an aggregate that only needs its
     * output renamed, the aggregate renamed.
     */
    private static Plan projection(final Plan input, final List<Bound> exprs, final List<Field> fields) {
        boolean identity = exprs.size() == input.fields().size();
        for (int i = 0; i < exprs.size() && identity; i++) {
            identity = exprs.get(i) instanceof Bound.Column(final int index, final CdbType _) && index == i;
        }
        if (identity) {
            if (input.fields().equals(fields)) {
                return input;
            }
            if (input instanceof Plan.Aggregate(final Plan child, final List<Bound> keys, final List<Bound.Agg> aggs,
                                                final List<Field> _)) {
                return new Plan.Aggregate(child, keys, aggs, List.copyOf(fields));
            }
            if (input instanceof Plan.SampleBy(final Plan child, final int ts, final long count, final String unit,
                                               final List<Bound> keys, final List<Bound.Agg> aggs,
                                               final List<String> fill, final List<Field> _, final long latest)) {
                return new Plan.SampleBy(child, ts, count, unit, keys, aggs, fill, List.copyOf(fields), latest);
            }
        }
        return new Plan.Project(input, List.copyOf(exprs), List.copyOf(fields));
    }

    /**
     * The output an ORDER BY item names: a 1-based position, an output name, or a selected expression; else -1.
     * {@code texts} are the canonical texts of the first items, which this adds to as far as it looks.
     */
    private static int orderIndex(
            final Ast.Expr expr,
            final List<Item> items,
            final List<String> names,
            final List<String> texts
    ) {
        if (expr instanceof Ast.Literal(final Long n, final int pos)) {
            if (n < 1 || n > items.size()) {
                throw new CdbException("cannot order by position out of range [position=" + n + ']', pos);
            }
            return (int) (n - 1);
        }
        if (expr instanceof Ast.Ident(final List<String> parts, final int _) && parts.size() == 1) {
            for (int i = 0; i < names.size(); i++) {
                if (names.get(i).equalsIgnoreCase(parts.getFirst())) {
                    return i;
                }
            }
        }
        final String text = Names.text(expr, true);
        for (int i = 0; i < items.size(); i++) {
            if (i == texts.size()) {
                texts.add(Names.text(items.get(i).expr(), true));
            }
            if (texts.get(i).equals(text)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The selected expression whose derived name {@code expr} is, though the item has an alias or its output a shorter
     * name; -1 when a column of {@code in} has that name, as the name is then the column's, or when no item does.
     */
    private static int derivedIndex(final Ast.Expr expr, final List<Item> items, final Rel in) {
        if (expr instanceof Ast.Ident(final List<String> parts, final int pos) && parts.size() == 1
                && in.find(parts, pos) < 0) {
            for (int i = 0; i < items.size(); i++) {
                if (Names.text(items.get(i).expr(), false).equalsIgnoreCase(parts.getFirst())) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** The calls in {@code exprs} that {@code match}, outermost first, not looking inside a matched call. */
    private static List<Ast.Call> calls(final List<Ast.Expr> exprs, final Predicate<Ast.Call> match) {
        final List<Ast.Call> out = new ArrayList<>();
        for (final Ast.Expr e : exprs) {
            collect(e, match, out);
        }
        return out;
    }

    private static void collect(final Ast.Expr expr, final Predicate<Ast.Call> match, final List<Ast.Call> out) {
        if (expr instanceof Ast.Call c && match.test(c)) {
            out.add(c);
            return;
        }
        for (final Ast.Expr child : children(expr)) {
            collect(child, match, out);
        }
    }

    private static boolean readsColumn(final Ast.Expr expr, final Rel in) {
        if (expr instanceof Ast.Ident) {
            return true;
        }
        if (expr instanceof final Ast.ScalarQuery query) {
            // the call's arguments after the subquery are the values of this row it reads
            return EachQueryBinder.bind(query, new Binder(in, null))
                    instanceof Bound.Call(final String _, final List<Bound> args, final CdbType _) && args.size() > 1;
        }
        for (final Ast.Expr child : children(expr)) {
            if (readsColumn(child, in)) {
                return true;
            }
        }
        return false;
    }

    private static List<Ast.Expr> children(final Ast.Expr expr) {
        return switch (expr) {
            case Ast.Literal _, Ast.Ident _, Ast.Star _, Ast.ScalarQuery _ -> List.of();
            case Ast.Unary(final String _, final Ast.Expr operand, final int _) -> List.of(operand);
            case Ast.Binary(final String _, final Ast.Expr left, final Ast.Expr right, final int _) ->
                    List.of(left, right);
            case Ast.Call c -> c.args();
            case Ast.Cast(final Ast.Expr operand, final String _, final int _) -> List.of(operand);
            case Ast.Case(final Ast.Expr operand, final List<Ast.When> whens, final Ast.Expr otherwise,
                          final int _) -> {
                final List<Ast.Expr> out = new ArrayList<>();
                if (operand != null) {
                    out.add(operand);
                }
                for (final Ast.When w : whens) {
                    out.add(w.condition());
                    out.add(w.value());
                }
                if (otherwise != null) {
                    out.add(otherwise);
                }
                yield out;
            }
            case Ast.In(final Ast.Expr operand, final List<Ast.Expr> values, final Ast.QueryBody _,
                        final String _, final boolean _, final int _) -> {
                final List<Ast.Expr> out = new ArrayList<>(values);
                out.add(operand);
                yield out;
            }
            case Ast.Between(final Ast.Expr operand, final Ast.Expr low, final Ast.Expr high, final boolean _,
                             final int _) -> List.of(operand, low, high);
            case Ast.IsNull(final Ast.Expr operand, final boolean _, final int _) -> List.of(operand);
            case Ast.Like(final Ast.Expr operand, final Ast.Expr pattern, final boolean _, final boolean _,
                          final int _) -> List.of(operand, pattern);
        };
    }

    /** One select item: its expression, its output name, and whether that name is an alias. */
    private record Item(Ast.Expr expr, String name, boolean aliased) {
    }

    /**
     * What the select list is bound over: the rows, the hook that reads computed aggregates or windows, and the
     * refusals of the columns that hook found outside the group keys.
     */
    private record Stage(Rel rel, Function<Ast.Expr, Bound> hook, List<CdbException> ungrouped) {

        /**
         * What {@code binding} gives of one expression. A column outside the group keys is the reason it is refused
         * for, whatever else is wrong with what follows it, but for a function there is none of.
         */
        private Bound bound(final Supplier<Bound> binding) {
            final Bound bound;
            try {
                bound = binding.get();
            } catch (final CdbException e) {
                throw ungrouped.isEmpty() || e.getCause() instanceof Signatures.UnknownFunction ? e
                        : ungrouped.getFirst();
            }
            if (!ungrouped.isEmpty()) {
                throw ungrouped.getFirst();
            }
            return bound;
        }
    }
}
