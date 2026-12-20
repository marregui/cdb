package dev.marregui.cdb.exec;

import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.exec.expr.Functions;
import dev.marregui.cdb.exec.expr.Utf8Span;
import dev.marregui.cdb.exec.expr.VectorFn;
import dev.marregui.cdb.json.Json;
import dev.marregui.cdb.json.JsonChildren;
import dev.marregui.cdb.plan.Plan;

/**
 * {@code json_each}: for each input row, one row per child of its JSON value, in document order: the input's columns,
 * then the child's position from 0, its name (NULL in an array) and its value. NULL, a scalar and a text that is not
 * JSON have no child; an outer join keeps their row with the three columns NULL.
 */
final class JsonEachCursor implements Cursor {

    private final VectorFn array;
    private final Cursor child;
    private final JsonChildren children = new JsonChildren();
    private final Plan.JsonEach each;
    private final Json json = new Json();
    private final Utf8Span text = new Utf8Span();
    private final int width;
    private Vector arrays;
    private byte[] bytes;
    private Page in;
    private long pos;
    private int row;
    private boolean walking;

    JsonEachCursor(final Cursor child, final Plan.JsonEach each, final long nowMicros) {
        this.child = child;
        this.each = each;
        array = Functions.compile(each.array(), nowMicros);
        width = child.fields().size();
    }

    @Override
    public List<Field> fields() {
        return each.fields();
    }

    @Override
    public Page next() {
        final Page out = Page.allocate(each.fields());
        // the output row that holds the current input row's columns, -1 before this page has one
        int copied = -1;
        while (out.size < Page.CAPACITY) {
            if (in == null) {
                in = child.next();
                if (in == null) {
                    break;
                }
                arrays = array.eval(in);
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
        return out.size == 0 ? null : out;
    }

    @Override
    public void close() {
        child.close();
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
            // a copy within one vector shares a text's bytes, so a document is copied once per input row and page
            if (copied < 0) {
                out.columns[c].copy(in.columns[c], row, at);
            } else {
                out.columns[c].copy(out.columns[c], copied, at);
            }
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
        value.setText(at, bytes, children.start(), children.end() - children.start());
        return at;
    }
}
