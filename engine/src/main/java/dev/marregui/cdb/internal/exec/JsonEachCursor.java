package dev.marregui.cdb.internal.exec;

import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.Utf8Span;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonChildren;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * {@code json_each}: for each input row, one row per child of its JSON value, in document order: the input's columns,
 * then the child's position from 0, its name (NULL in an array) and its value. NULL, a scalar and a text that is not
 * JSON have no child; an outer join keeps their row with the three columns NULL. A page holds the input's columns once
 * per input row, shared by its rows; the first input row's do not count to the page's text bound, so a document longer
 * than the bound is copied once a page, not once a row. Each page checks the query's cancel, as a chain of these
 * multiplies the rows of one input page. Where an input row has a value out of its type's range, the rows before it
 * come first, and the error when the next is asked for.
 */
final class JsonEachCursor implements Cursor {

    private final VectorFn array;
    private final Cursor child;
    private final JsonChildren children = new JsonChildren();
    private final QueryContext ctx;
    private final Plan.JsonEach each;
    private final RangedInput input;
    private final Json json = new Json();
    private final Utf8Span text = new Utf8Span();
    // per output column, whether an operator above reads it; one that none reads is left unset
    private final boolean[] used;
    private final int width;
    private Vector arrays;
    private byte[] bytes;
    // the child's page, lent until its last row is walked
    private Page in;
    // the page borrow lent last, refilled on its next call
    private Page lent;
    private long pos;
    private int row;
    private boolean walking;

    JsonEachCursor(
            final Cursor child,
            final Plan.JsonEach each,
            final long nowMicros,
            final QueryContext ctx
    ) {
        this(child, each, allUsed(each), nowMicros, ctx);
    }

    JsonEachCursor(
            final Cursor child,
            final Plan.JsonEach each,
            final boolean[] used,
            final long nowMicros,
            final QueryContext ctx
    ) {
        this.child = child;
        input = new RangedInput(child);
        this.each = each;
        this.used = used;
        this.ctx = ctx;
        array = Functions.compile(each.array(), nowMicros);
        width = child.fields().size();
    }

    @Override
    public List<Field> fields() {
        return each.fields();
    }

    @Override
    public Page next() {
        return fill(Page.allocate(each.fields()));
    }

    @Override
    public Page borrow() {
        lent = Page.relend(lent, each.fields(), used);
        return fill(lent);
    }

    private Page fill(final Page out) {
        ctx.check();
        // the output row that holds the current input row's columns, -1 before this page has one
        int copied = -1;
        while (!out.isFull()) {
            if (in == null) {
                in = input.borrow();
                if (in != null) {
                    in = input.upTo(in, this::read);
                }
                if (in == null) {
                    break;
                }
                row = 0;
            }
            if (row == in.size) {
                in = null;
                continue;
            }
            if (!walking) {
                walking = open();
                pos = 0;
                copied = -1;
                if (!walking) {
                    if (each.outer()) {
                        copied = emit(out, copied, false);
                    }
                    row++;
                    continue;
                }
            }
            if (children.next()) {
                copied = emit(out, copied, true);
                pos++;
            } else {
                if (pos == 0 && each.outer()) {
                    emit(out, copied, false);
                }
                walking = false;
                row++;
            }
        }
        return input.end(out.size == 0 ? null : out);
    }

    @Override
    public void close() {
        child.close();
    }

    private static boolean[] allUsed(final Plan.JsonEach each) {
        final boolean[] all = new boolean[each.fields().size()];
        Arrays.fill(all, true);
        return all;
    }

    // rows, with their values to walk
    private Page read(final Page rows) {
        arrays = array.eval(rows);
        return rows;
    }

    /** Opens the value of the current row; false when it has no child to walk. */
    private boolean open() {
        if (!text.of(arrays, row)) {
            return false;
        }
        bytes = text.bytes();
        return (arrays.type == CdbType.JSON || json.invalidAt(bytes, text.from(), text.to()) == Json.VALID)
                && children.open(bytes, text.from(), text.to());
    }

    /** Appends one row; returns the output row to copy the input's columns from next. */
    private int emit(final Page out, final int copied, final boolean found) {
        final int at = out.size++;
        for (int c = 0; c < width; c++) {
            if (!used[c]) {
                continue;
            }
            // a copy within one vector shares a text's bytes, so a document is copied once per input row and page
            if (copied < 0) {
                out.columns[c].copy(in.columns[c], row, at);
            } else {
                out.columns[c].copy(out.columns[c], copied, at);
            }
        }
        if (at == 0) {
            out.leaveOutTexts();
        }
        final Vector position = out.columns[width];
        final Vector key = out.columns[width + 1];
        final Vector value = out.columns[width + 2];
        if (!found) {
            position.setNull(at);
            key.setNull(at);
            value.setNull(at);
            return at;
        }
        position.setLong(at, pos);
        if (used[width + 1]) {
            setKey(key, at);
        }
        if (used[width + 2]) {
            value.setText(at, bytes, children.start(), children.end() - children.start());
        }
        return at;
    }

    private void setKey(final Vector key, final int at) {
        if (children.isObject()) {
            final int length = json.unescape(bytes, children.keyStart(), children.keyEnd());
            if (length == Json.RAW) {
                key.setText(at, bytes, children.keyStart(), children.keyEnd() - children.keyStart());
            } else {
                key.setText(at, json.buffer(), 0, length);
            }
        } else {
            key.setNull(at);
        }
    }
}
