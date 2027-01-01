package dev.marregui.cdb.internal.entry;

import java.nio.file.Path;
import java.util.List;

import dev.marregui.cdb.internal.exec.BackupRunner;
import dev.marregui.cdb.internal.exec.pool.QueryPool;
import dev.marregui.cdb.internal.vector.QueryMemory;

/** What the launcher does to the engine before it opens a store. */
public final class EngineSetup {

    private EngineSetup() {
    }

    /** Sets the bytes the queries of the process may hold together, above 0. */
    public static void queryMemory(final long bytes) {
        QueryMemory.configure(bytes);
    }

    /** Sizes the process's query pool; refused once it runs with another size. */
    public static void queryThreads(final int threads) {
        QueryPool.configure(threads);
    }

    /** See {@link BackupRunner#restore}. */
    public static List<String> restore(final Path backup, final Path root) {
        return BackupRunner.restore(backup, root);
    }
}
