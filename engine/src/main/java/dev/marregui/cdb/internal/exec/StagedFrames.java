package dev.marregui.cdb.internal.exec;

import java.util.function.Function;

import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.vector.Cursor;

/**
 * The frames of {@code input}, each through {@code stage}.
 *
 * @param input the frames
 * @param stage what each frame's rows go through, called on several threads at once
 */
record StagedFrames(FrameInput input, Function<Cursor, Cursor> stage) implements FrameInput {

    @Override
    public QueryContext context() {
        return input.context();
    }

    @Override
    public int frames() {
        return input.frames();
    }

    @Override
    public Cursor open(final int frame) {
        return Executor.over(input.open(frame), stage);
    }
}
