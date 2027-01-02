package dev.marregui.cdb.internal.expr;

import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The operands of a {@code case}, a {@code coalesce}, an {@code and} or an {@code or}, which need not all be computed
 * for a row. A page is computed whole, every operand at every row, as long as none fails. When one does, as for a value
 * out of its type's range, the page is computed again one row at a time, each operand only where the answer depends on
 * it, so the error is raised for a row that asks for the value and for no other.
 *
 * <p>An operand that gives a new value each time ({@link Functions#rowLocal} false) is computed once for the page in
 * either way, and an error inside it is raised whatever the row asks for.
 */
final class LazyRows implements VectorFn {

    private final VectorFn[] operands;
    private final Pick pick;
    private final CdbType type;
    private final boolean[] rowLocal;
    private final int[] used;
    private final Whole whole;
    // what the operands that are not row-local gave for the page; null for one not computed yet
    private final Vector[] computed;
    private Page asked;
    private int index;
    private Vector out;
    private Page row;

    /** {@code operands} are {@code args} compiled; {@code whole} computes a page from all of their vectors. */
    LazyRows(
            final List<Bound> args,
            final VectorFn[] operands,
            final CdbType type,
            final Whole whole,
            final Pick pick
    ) {
        this.operands = operands;
        this.type = type;
        this.whole = whole;
        this.pick = pick;
        rowLocal = new boolean[operands.length];
        computed = new Vector[operands.length];
        int[] columns = new int[0];
        for (int j = 0; j < operands.length; j++) {
            rowLocal[j] = Functions.rowLocal(args.get(j));
            columns = withColumns(columns, args.get(j));
        }
        used = columns;
    }

    @Override
    public Vector eval(final Page page) {
        Arrays.fill(computed, null);
        // a page of one row asks for what its row needs at once, so that one of these inside another is not computed
        // twice at each level
        if (page.size == 1) {
            return rows(page);
        }
        try {
            for (int j = 0; j < operands.length; j++) {
                computed[j] = operands[j].eval(page);
            }
        } catch (final CdbException _) {
            return rows(page);
        }
        return whole.eval(computed, page.size);
    }

    /** Where the row being computed stands in {@link #operand}'s vector of operand {@code j}. */
    int at(final int j) {
        return computed[j] == null ? 0 : index;
    }

    /** Operand {@code j} computed for the row; its value is at {@link #at}. */
    Vector operand(final int j) {
        final Vector value = computed[j];
        return value == null ? operands[j].eval(asked) : value;
    }

    /** Row {@code i} of {@code page} as a page of its own, with the columns the operands read. */
    private Page rowOf(final Page page, final int i) {
        if (row == null || row.columns.length != page.columns.length) {
            row = new Page(new Vector[page.columns.length], 1);
        }
        for (final int c : used) {
            final Vector from = page.columns[c];
            if (row.columns[c] == null || row.columns[c].type != from.type) {
                row.columns[c] = Vector.of(from.type, 1);
            }
            row.columns[c].clear();
            row.columns[c].copy(from, i, 0);
        }
        return row;
    }

    private Vector rows(final Page page) {
        for (int j = 0; j < operands.length; j++) {
            if (rowLocal[j]) {
                computed[j] = null;
            } else if (computed[j] == null) {
                computed[j] = operands[j].eval(page);
            }
        }
        if (out == null) {
            out = Vector.of(type, Page.CAPACITY);
        }
        out.clear();
        for (int i = 0; i < page.size; i++) {
            index = i;
            asked = page.size == 1 ? page : rowOf(page, i);
            pick.pick(this, out, i);
        }
        return out;
    }

    private static int[] withColumns(final int[] columns, final Bound expr) {
        return switch (expr) {
            case Bound.Column c -> {
                final int[] more = Arrays.copyOf(columns, columns.length + 1);
                more[columns.length] = c.index();
                yield more;
            }
            case Bound.Call call -> {
                int[] all = columns;
                for (final Bound arg : call.args()) {
                    all = withColumns(all, arg);
                }
                yield all;
            }
            case Bound.Constant _, Bound.Agg _, Bound.WindowCall _ -> columns;
        };
    }

    /** Computes one row, asking only for the operands its value depends on. */
    interface Pick {
        void pick(LazyRows row, Vector out, int i);
    }

    /** Computes a page of {@code n} rows from the vectors of all the operands. */
    interface Whole {
        Vector eval(Vector[] operands, int n);
    }
}
