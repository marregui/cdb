package dev.marregui.cdb.internal.exec;

import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The input's rows where the predicate is true (NULL drops the row), packed into full pages; the last may be shorter.
 * A full input page whose every row is kept, while no row waits to be packed, passes through uncopied. Where a row of
 * the input, or the predicate over one, has a value out of its type's range, the rows kept before it come first, and
 * the error when the next is asked for.
 */
final class FilterCursor implements Cursor {

    private final Cursor child;
    private final RangedInput input;
    private final VectorFn predicate;
    private final RowsPacker packer;
    private final boolean[] keep = new boolean[Page.CAPACITY];
    private Page page;
    private int kept;
    private int pos;
    // set by each call: borrow borrows the child's pages too, and the packer's page last lent is refilled next call
    private boolean lending;
    private Page lent;
    // the child's page load returned last
    private Page loaded;

    FilterCursor(final Cursor child, final VectorFn predicate) {
        this.child = child;
        input = new RangedInput(child);
        this.predicate = predicate;
        packer = new RowsPacker(child.fields());
    }

    @Override
    public List<Field> fields() {
        return child.fields();
    }

    @Override
    public Page next() {
        // per call: a next after a borrow reads the child with next, so a page passed through is the caller's
        lending = false;
        return pack();
    }

    /** {@link #next}'s rows, the child's pages borrowed and the packer's page refilled on each call. */
    @Override
    public Page borrow() {
        lending = true;
        if (lent != null) {
            packer.giveBack(lent);
            lent = null;
        }
        final Page out = pack();
        if (out != null && out != loaded) {
            // a page of the packer's, not the child's passed through
            lent = out;
        }
        return out;
    }

    private Page pack() {
        while (true) {
            if (page == null) {
                final Page in = load();
                if (in == null) {
                    return input.end(packer.flush());
                }
                if (kept == in.size && in.isFull() && packer.isEmpty()) {
                    return in;
                }
                page = in;
                pos = 0;
                if (packer.read(in)) {
                    return packer.full();
                }
            }
            final Page in = page;
            final int size = in.size;
            while (pos < size) {
                if (!keep[pos]) {
                    pos++;
                    continue;
                }
                int end = pos + 1;
                while (end < size && keep[end]) {
                    end++;
                }
                pos += packer.append(pos, end - pos);
                final Page full = packer.full();
                if (full != null) {
                    if (pos == size) {
                        page = null;
                    }
                    return full;
                }
            }
            page = null;
        }
    }

    @Override
    public void close() {
        child.close();
    }

    /**
     * The next input page that keeps a row, its mask in {@link #keep} and its count in {@link #kept}; null at the
     * input's end.
     */
    private Page load() {
        while (true) {
            Page in = lending ? input.borrow() : input.next();
            if (in != null) {
                in = input.upTo(in, this::mark);
            }
            if (in == null) {
                return null;
            }
            if (kept > 0) {
                loaded = in;
                return in;
            }
        }
    }

    // in, with the predicate's answer for each row and how many it keeps
    private Page mark(final Page in) {
        final Vector mask = predicate.eval(in);
        if (mask.type != CdbType.BOOLEAN) {
            throw new CdbException("cannot filter on a predicate that is not BOOLEAN [type=" + mask.type + "]", -1);
        }
        int count = 0;
        for (int i = 0, n = in.size; i < n; i++) {
            final boolean k = mask.getBoolean(i);
            keep[i] = k;
            if (k) {
                count++;
            }
        }
        kept = count;
        return in;
    }
}
