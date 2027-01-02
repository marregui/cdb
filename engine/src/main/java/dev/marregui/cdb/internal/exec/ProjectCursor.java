package dev.marregui.cdb.internal.exec;

import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * One output column per expression, evaluated over each input page. A vector that is one of the input page's own
 * columns (a plain column reference) is handed on uncopied; any other is copied, since a {@link VectorFn} may reuse
 * its vector on the next call. Where a row has a value out of its type's range, the rows before it come first, and the
 * error when the next is asked for.
 */
final class ProjectCursor implements Cursor {

    private final Cursor child;
    private final VectorFn[] exprs;
    private final List<Field> fields;
    // borrow's copy vectors, one per expression, made at its first copy
    private Vector[] copies;
    // the error of the row after the last one handed out; null for none
    private CdbException failure;

    ProjectCursor(final Cursor child, final List<VectorFn> exprs, final List<Field> fields) {
        this.child = child;
        this.exprs = exprs.toArray(new VectorFn[0]);
        this.fields = fields;
    }

    @Override
    public List<Field> fields() {
        return fields;
    }

    @Override
    public Page next() {
        stopAtFailure();
        return project(child.next(), null);
    }

    /** {@link #next}'s page over the child's borrowed one, each copied value in a vector of this cursor's, refilled. */
    @Override
    public Page borrow() {
        stopAtFailure();
        if (copies == null) {
            copies = new Vector[exprs.length];
        }
        return project(child.borrow(), copies);
    }

    // reused null: every copy in a new vector
    private Page project(final Page in, final Vector[] reused) {
        if (in == null) {
            return null;
        }
        try {
            return values(in, reused);
        } catch (final CdbException e) {
            final RangeStop stop = RangeStop.of(e, in, rows -> values(rows, reused));
            failure = stop.failure();
            if (stop.rows() == 0) {
                throw failure;
            }
            return values(stop.before(in), reused);
        }
    }

    private void stopAtFailure() {
        if (failure != null) {
            throw failure;
        }
    }

    private Page values(final Page in, final Vector[] reused) {
        final Vector[] out = new Vector[exprs.length];
        for (int i = 0; i < exprs.length; i++) {
            final Vector v = exprs[i].eval(in);
            if (owned(v, in)) {
                out[i] = v;
            } else {
                final Field field = fields.get(i);
                if (!Rows.sameStorage(v.type, field.type())) {
                    throw new CdbException("cannot project a value of another type [column=" + field.name()
                            + ", type=" + field.type() + ", value=" + v.type + "]", -1);
                }
                final Vector copy = reused == null ? Vector.of(field.type(), Page.CAPACITY) : reused(reused, i);
                Rows.copyRange(v, 0, copy, 0, in.size);
                out[i] = copy;
            }
        }
        return new Page(out, in.size);
    }

    @Override
    public void close() {
        child.close();
    }

    private Vector reused(final Vector[] reused, final int i) {
        reused[i] = Page.relend(reused[i], fields.get(i).type());
        return reused[i];
    }

    private static boolean owned(final Vector v, final Page page) {
        for (final Vector c : page.columns) {
            if (c == v) {
                return true;
            }
        }
        return false;
    }
}
