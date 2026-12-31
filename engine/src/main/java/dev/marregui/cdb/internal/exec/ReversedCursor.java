package dev.marregui.cdb.internal.exec;

import java.util.ArrayDeque;
import java.util.List;

import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The rows of the input from its last to its first, in full pages. The first call reads the whole input, closes it and
 * holds its pages in the query's memory; each is let go as its rows leave. It serves a limit over a scan that runs
 * newest first, whose rows the caller wants in table order.
 */
final class ReversedCursor implements Cursor {

    private final Cursor child;
    // the input's pages not yet turned, the last one read on top
    private final ArrayDeque<Page> held = new ArrayDeque<>();
    // the bytes of the pages in held
    private final QueryMemory.Holding holding = QueryMemory.hold();
    private final RowsPacker packer;
    private int at;
    private boolean drained;
    // a page of held, its rows turned, of which the packer has those before at
    private Page turned;

    ReversedCursor(final Cursor child) {
        this.child = child;
        packer = new RowsPacker(child.fields());
    }

    @Override
    public void close() {
        drained = true;
        held.clear();
        holding.release();
        turned = null;
        child.close();
    }

    @Override
    public List<Field> fields() {
        return child.fields();
    }

    @Override
    public Page next() {
        if (!drained) {
            readAll();
        }
        while (true) {
            if (turned == null) {
                final Page page = held.poll();
                if (page == null) {
                    return packer.flush();
                }
                // counted before the turn, which may grow the arrays of a column nothing reads
                holding.add(-page.heapBytes());
                reverse(page);
                if (page.isFull() && packer.isEmpty()) {
                    return page;
                }
                turned = page;
                at = 0;
                if (packer.read(page)) {
                    return packer.full();
                }
            }
            at += packer.append(at, turned.size - at);
            if (at == turned.size) {
                turned = null;
            }
            final Page full = packer.full();
            if (full != null) {
                return full;
            }
        }
    }

    /** Turns the rows of {@code page} round in place; a projection may give one vector as several of its columns. */
    private static void reverse(final Page page) {
        final Vector[] columns = page.columns;
        for (int c = 0; c < columns.length; c++) {
            boolean done = false;
            for (int before = 0; before < c && !done; before++) {
                done = columns[before] == columns[c];
            }
            if (!done) {
                columns[c].reverse(0, page.size);
            }
        }
    }

    private void readAll() {
        for (Page in = child.next(); in != null; in = child.next()) {
            final Page own = in.trimmed();
            holding.add(own.heapBytes());
            held.push(own);
        }
        drained = true;
        child.close();
    }
}
