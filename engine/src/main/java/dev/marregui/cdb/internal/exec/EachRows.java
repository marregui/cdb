package dev.marregui.cdb.internal.exec;

import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.agg.Accumulator;
import dev.marregui.cdb.internal.agg.Aggregates;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.RowQuery;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * A {@link Bound.EachQuery} in the query that runs it, whose cancel it checks: a scalar subquery over the JSON of the
 * row around it. It takes a whole page of those rows at once, walks their elements in one pass and aggregates them by
 * row number, so a page costs one set of accumulators rather than one per row.
 */
final class EachRows implements RowQuery {

    private final QueryContext ctx;
    private final Bound.EachQuery query;

    EachRows(final Bound.EachQuery query, final QueryContext ctx) {
        this.query = query;
        this.ctx = ctx;
    }

    @Override
    public VectorFn compile(final List<Bound> captures, final CdbType type, final long nowMicros) {
        assert query.value().type() == type : "the subquery's value has another type than its call";
        return new Values(query, captures, nowMicros, ctx);
    }

    private static final class Values implements VectorFn {

        private final List<Bound.Agg> aggs;
        // the first argument of each aggregate, null for count()
        private final VectorFn[] args;
        private final VectorFn[] captures;
        private final int[] groups = new int[Page.CAPACITY];
        // the aggregates' results, then the captures
        private final Vector[] results;
        private final Cursor rows;
        private final RowSource source;
        private final VectorFn value;

        private Values(
                final Bound.EachQuery query,
                final List<Bound> captured,
                final long nowMicros,
                final QueryContext ctx
        ) {
            aggs = query.aggs();
            captures = new VectorFn[captured.size()];
            for (int k = 0; k < captures.length; k++) {
                captures[k] = Functions.compile(captured.get(k), nowMicros);
            }
            args = new VectorFn[aggs.size()];
            results = new Vector[args.length + captures.length];
            final boolean[] used = new boolean[query.rows().fields().size()];
            used[0] = true;
            for (int a = 0; a < args.length; a++) {
                final Bound.Agg agg = aggs.get(a);
                results[a] = Vector.of(agg.type(), Page.CAPACITY);
                if (!agg.args().isEmpty()) {
                    args[a] = Functions.compile(agg.args().getFirst(), nowMicros);
                    ColumnUse.mark(agg.args().getFirst(), used);
                }
            }
            source = new RowSource(captures.length);
            rows = open(query.rows(), used, nowMicros, ctx);
            value = Functions.compile(query.value(), nowMicros);
        }

        @Override
        public Vector eval(final Page page) {
            for (int k = 0; k < captures.length; k++) {
                final Vector capture = captures[k].eval(page);
                source.columns[1 + k] = capture;
                results[args.length + k] = capture;
            }
            source.lend(page.size);
            // an accumulator cannot be emptied: each page has its own
            final Accumulator[] accumulators = new Accumulator[args.length];
            for (int a = 0; a < accumulators.length; a++) {
                accumulators[a] = Aggregates.create(aggs.get(a));
                accumulators[a].ensure(page.size);
            }
            Page in;
            while ((in = rows.borrow()) != null) {
                final Vector numbers = in.columns[0];
                for (int i = 0; i < in.size; i++) {
                    groups[i] = (int) numbers.getLong(i);
                }
                for (int a = 0; a < accumulators.length; a++) {
                    accumulators[a].addAll(groups, args[a] == null ? null : args[a].eval(in), in.size);
                }
            }
            for (int a = 0; a < accumulators.length; a++) {
                results[a].clear();
                for (int i = 0; i < page.size; i++) {
                    accumulators[a].write(i, results[a], i);
                }
            }
            return value.eval(new Page(results, page.size));
        }

        // used: the output columns the operators above plan read; the others are left unset, so that a document is not
        // copied for each of its elements
        private Cursor open(final Plan plan, final boolean[] used, final long nowMicros, final QueryContext ctx) {
            return switch (plan) {
                case Plan.Filter(final Plan child, final Bound predicate) -> {
                    final boolean[] need = used.clone();
                    ColumnUse.mark(predicate, need);
                    yield new FilterCursor(open(child, need, nowMicros, ctx),
                            Functions.compile(predicate, nowMicros));
                }
                case Plan.JsonEach each -> {
                    final boolean[] need = Arrays.copyOf(used, each.child().fields().size());
                    ColumnUse.mark(each.array(), need);
                    yield new JsonEachCursor(open(each.child(), need, nowMicros, ctx), each, used, nowMicros, ctx);
                }
                case Plan.Source(final String _, final List<String> _, final List<Field> fields) -> {
                    source.fields = fields;
                    yield source;
                }
                default -> throw new CdbException("cannot run this node in a scalar subquery", -1);
            };
        }
    }

    /** The page of rows the subquery is evaluated for, once per {@link #lend}: their numbers, then the captures. */
    private static final class RowSource implements Cursor {

        private final Vector[] columns;
        private List<Field> fields;
        private Page next;

        private RowSource(final int captures) {
            columns = new Vector[1 + captures];
            columns[0] = Vector.of(CdbType.LONG, Page.CAPACITY);
            for (int i = 0; i < Page.CAPACITY; i++) {
                columns[0].setLong(i, i);
            }
        }

        @Override
        public List<Field> fields() {
            return fields;
        }

        @Override
        public Page next() {
            final Page page = next;
            next = null;
            return page;
        }

        @Override
        public void close() {
            // holds only the vectors of the operator around it
        }

        private void lend(final int size) {
            next = size == 0 ? null : new Page(columns, size);
        }
    }
}
