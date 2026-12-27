package dev.marregui.cdb.internal.exec;

import java.util.List;
import java.util.function.Function;

import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;

/**
 * A filter or a projection over a {@link FramedCursor}: on each frame when the operator above reads frames, else over
 * the child's rows on the calling thread. Owns and closes the child.
 */
final class FrameStageCursor implements FramedCursor {

    private final FramedCursor child;
    // built at once, so an expression that does not compile fails before a row is read
    private final Cursor serial;
    // called once per frame, on several threads: each cursor compiles expressions of its own
    private final Function<Cursor, Cursor> stage;

    FrameStageCursor(final FramedCursor child, final Function<Cursor, Cursor> stage) {
        this.child = child;
        this.stage = stage;
        serial = stage.apply(child);
    }

    @Override
    public List<Field> fields() {
        return serial.fields();
    }

    @Override
    public QueryContext context() {
        return child.context();
    }

    @Override
    public FrameInput frames() {
        final FrameInput input = child.frames();
        return input == null ? null : new StagedFrames(input, stage);
    }

    @Override
    public Page next() {
        return serial.next();
    }

    @Override
    public void close() {
        serial.close();
    }
}
