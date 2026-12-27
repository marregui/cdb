package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;

/**
 * Runs the independent parts of one commit's writing, each a set of files no other part touches. The store creates no
 * thread for them: a statement gives the commit the pool its query ran on.
 */
@FunctionalInterface
public interface WriteFrames {

    /** Every part on the calling thread, in order. */
    WriteFrames SERIAL = (count, part) -> {
        for (int i = 0; i < count; i++) {
            part.write(i);
        }
    };

    /**
     * Runs {@code part} for {@code 0} to {@code count - 1}, on any threads and in any order, and returns once none
     * runs any more, also when it throws: the caller then deletes what they wrote. When a part failed with an
     * IOException, or the wait for the parts was interrupted, an IOException or an Error is thrown, whatever other
     * parts failed with: the caller takes it for a failed disk operation.
     */
    void run(int count, Part part) throws IOException;

    /** One part of the work. */
    @FunctionalInterface
    interface Part {

        void write(int index) throws IOException;
    }
}
