package dev.marregui.cdb.internal.planner;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.IntUnaryOperator;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.vector.Field;

/**
 * Binds {@code (SELECT aggregates FROM json_each(x) … WHERE …)}, a scalar subquery over the JSON of the row around it,
 * into an {@code each_query} call: a constant holding the {@link Bound.EachQuery}, then the values of that row the
 * subquery reads, its captures. A name is first a column of the subquery's own {@code json_each}, then one of the row
 * around it, so a table's column called {@code value} never hides an element's.
 *
 * <p>The number of captures is known only once everything is bound, and they come before the elements' columns in the
 * subquery's rows. Until then capture {@code k} is column {@code -1 - k} and the elements' columns count from 0;
 * {@link #remap} then gives each its place.
 */
final class EachQueryBinder {

    /** The rows' first column: the number in its page of the row around the subquery. */
    private static final Field ROW = new Field("$row", CdbType.LONG);

    private final List<Bound> captures = new ArrayList<>();
    private final Binder outer;
    private final int pos;
    private final List<Step> steps = new ArrayList<>();
    private final List<Rel.Typed> typed = new ArrayList<>();
    private List<Rel.Col> cols = List.of();

    private EachQueryBinder(final Binder outer, final int pos) {
        this.outer = outer;
        this.pos = pos;
    }

    /** {@code query} bound, its names outside its own rows resolved by {@code outer}. */
    static Bound bind(final Ast.ScalarQuery query, final Binder outer) {
        return new EachQueryBinder(outer, query.pos()).bind(query.body());
    }

    private Bound bind(final Ast.QueryBody body) {
        final Ast.Select select = supported(body);
        from(select.from());
        final Bound where = select.where() == null ? null
                : NullAsFalse.condition(inner().bindCondition(select.where()));
        if (where != null && where.type() != CdbType.BOOLEAN) {
            throw new CdbException("cannot filter by non-boolean condition [type=" + where.type() + ']',
                    select.where().pos());
        }
        final Ast.Expr item = select.items().getFirst().expr();
        final List<Ast.Call> calls = SelectPlanner.aggregates(item);
        if (calls.isEmpty()) {
            throw new CdbException("cannot plan a scalar subquery without an aggregate, which gives its one value;"
                    + " first(x) takes the first element's", item.pos());
        }
        final List<Bound.Agg> aggs = new ArrayList<>();
        final List<String> texts = new ArrayList<>();
        for (final Ast.Call call : calls) {
            final String text = Names.text(call, true);
            if (!texts.contains(text)) {
                aggs.add(SelectPlanner.agg(inner(), call));
                texts.add(text);
            }
        }
        final Bound value = new Binder(rel(List.of(), List.of()), aggregated(texts, aggs)).bindValue(item);
        final Plan rows = rows(where);
        final IntUnaryOperator toRows = this::rowColumn;
        final List<Bound.Agg> placed = new ArrayList<>(aggs.size());
        for (final Bound.Agg agg : aggs) {
            placed.add(new Bound.Agg(agg.function(), deterministic(remap(agg.args(), toRows)), agg.distinct(),
                    agg.type()));
        }
        final Bound.EachQuery query = new Bound.EachQuery(rows, List.copyOf(placed),
                deterministic(remap(value, i -> i < 0 ? aggs.size() - 1 - i : i)));
        final List<Bound> args = new ArrayList<>(1 + captures.size());
        args.add(new Bound.Constant(query, value.type()));
        args.addAll(captures);
        return new Bound.Call("each_query", List.copyOf(args), value.type());
    }

    /** The query as the one SELECT of one item this binder takes; an error naming the first clause it does not. */
    private Ast.Select supported(final Ast.QueryBody body) {
        if (!(body instanceof final Ast.Select select)) {
            throw unsupported("WITH or a set operation");
        }
        if (select.from() == null) {
            throw unsupported("no FROM");
        }
        if (select.distinct()) {
            throw unsupported("DISTINCT");
        }
        if (select.latestOn() != null) {
            throw unsupported("LATEST ON");
        }
        if (select.sampleBy() != null) {
            throw unsupported("SAMPLE BY");
        }
        if (!select.groupBy().isEmpty()) {
            throw unsupported("GROUP BY");
        }
        if (select.having() != null) {
            throw unsupported("HAVING");
        }
        if (!select.orderBy().isEmpty()) {
            throw unsupported("ORDER BY");
        }
        if (select.limit() != null) {
            throw unsupported("LIMIT");
        }
        if (select.items().size() != 1 || select.items().getFirst().expr() instanceof Ast.Star) {
            throw new CdbException("cannot plan a scalar subquery of other than one column [items="
                    + select.items().size() + ']', pos);
        }
        return select;
    }

    private CdbException unsupported(final String clause) {
        return new CdbException("cannot plan unsupported scalar subquery; it takes one aggregate expression FROM"
                + " json_each(...) and a WHERE [found=" + clause + ']', pos);
    }

    private void from(final Ast.From from) {
        switch (from) {
            case Ast.TableFunction each when Planner.JSON_EACH.equals(each.name()) ->
                    step(each, "cross", null, each.pos());
            case Ast.Join(final Ast.From left, final Ast.TableFunction each, final String kind, final Ast.Expr on,
                          final int at) when Planner.JSON_EACH.equals(each.name()) -> {
                from(left);
                step(each, kind, on, at);
            }
            case Ast.TableName _, Ast.TableFunction _, Ast.Subquery _, Ast.Join _, Ast.AsOfJoin _ ->
                    throw unsupported("a source other than json_each");
        }
    }

    private void step(final Ast.TableFunction each, final String kind, final Ast.Expr on, final int at) {
        final Bound array = Planner.eachArray(inner(), each);
        final boolean keepsEmpty = Planner.eachKeepsEmpty(kind, on, at);
        typed.addAll(Planner.eachTyped(cols.size(), each));
        cols = Planner.eachColumns(cols, each);
        steps.add(new Step(array, keepsEmpty,
                on == null || keepsEmpty ? null : Planner.eachCondition(inner(), kind, on, at)));
    }

    /** A binder of the subquery's rows as they are so far, a name they lack captured from the row around them. */
    private Binder inner() {
        final Rel rel = rel(cols, typed);
        return new Binder(rel, expr -> expr instanceof Ast.Ident(final List<String> parts, final int at)
                && rel.find(parts, at) < 0 ? capture(expr) : null);
    }

    /** Above the aggregates: each aggregate's result by its text, and the row around the subquery. */
    private Function<Ast.Expr, Bound> aggregated(final List<String> texts, final List<Bound.Agg> aggs) {
        final Rel rel = rel(cols, typed);
        return expr -> {
            if (expr instanceof final Ast.Call call && SelectPlanner.isAggregate(call)) {
                final int a = texts.indexOf(Names.text(call, true));
                return NullAsFalse.column(new Bound.Column(a, aggs.get(a).type()));
            }
            if (expr instanceof Ast.Ident(final List<String> parts, final int at)) {
                if (rel.find(parts, at) >= 0) {
                    throw new CdbException("cannot select column outside an aggregate in a scalar subquery [column="
                            + String.join(".", parts) + ']', at);
                }
                return capture(expr);
            }
            return null;
        };
    }

    private Bound capture(final Ast.Expr name) {
        final Bound bound = outer.bind(name);
        int k = captures.indexOf(bound);
        if (k < 0) {
            k = captures.size();
            captures.add(bound);
        }
        return new Bound.Column(-1 - k, bound.type());
    }

    /** The subquery's rows: the row's number, the captures, then the columns of each {@code json_each}. */
    private Plan rows(final Bound where) {
        final List<Field> fields = new ArrayList<>();
        fields.add(ROW);
        for (final Bound capture : captures) {
            fields.add(new Field("$" + fields.size(), capture.type()));
        }
        Plan plan = new Plan.Source("each_rows", List.of(), List.copyOf(fields));
        int at = 0;
        for (final Step step : steps) {
            for (final Rel.Col col : cols.subList(at, at + Planner.EACH_COLUMNS)) {
                fields.add(new Field(col.name(), col.type()));
            }
            at += Planner.EACH_COLUMNS;
            plan = new Plan.JsonEach(plan, deterministic(remap(step.array(), this::rowColumn)), step.keepsEmpty(),
                    List.copyOf(fields));
            if (step.on() != null) {
                plan = new Plan.Filter(plan, deterministic(remap(step.on(), this::rowColumn)));
            }
        }
        return where == null ? plan : new Plan.Filter(plan, deterministic(remap(where, this::rowColumn)));
    }

    private int rowColumn(final int provisional) {
        return provisional < 0 ? -provisional : 1 + captures.size() + provisional;
    }

    private List<Bound> deterministic(final List<Bound> bounds) {
        for (final Bound b : bounds) {
            deterministic(b);
        }
        return bounds;
    }

    /** {@code b}, refused when it generates values: the subquery is computed per page, on any thread. */
    private Bound deterministic(final Bound b) {
        if (!Functions.rowLocal(b)) {
            throw new CdbException("cannot generate values in a scalar subquery", pos);
        }
        return b;
    }

    private static Rel rel(final List<Rel.Col> cols, final List<Rel.Typed> typed) {
        return new Rel(new Plan.Source("one_row", List.of(), List.of()), cols, -1, typed);
    }

    private static List<Bound> remap(final List<Bound> bounds, final IntUnaryOperator place) {
        final List<Bound> out = new ArrayList<>(bounds.size());
        for (final Bound b : bounds) {
            out.add(remap(b, place));
        }
        return List.copyOf(out);
    }

    private static Bound remap(final Bound b, final IntUnaryOperator place) {
        return switch (b) {
            case Bound.Column(final int index, final CdbType type) ->
                    new Bound.Column(place.applyAsInt(index), type);
            case Bound.Constant _ -> b;
            case Bound.Call(final String function, final List<Bound> args, final CdbType type) ->
                    new Bound.Call(function, remap(args, place), type);
            case Bound.Agg _, Bound.WindowCall _ ->
                    throw new IllegalArgumentException("cannot place an aggregate or a window call in an expression");
        };
    }

    /** One {@code json_each}: its argument, whether a row without elements stays, its condition or null. */
    private record Step(Bound array, boolean keepsEmpty, Bound on) {
    }
}
