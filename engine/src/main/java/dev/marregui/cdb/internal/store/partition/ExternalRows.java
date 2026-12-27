package dev.marregui.cdb.internal.store.partition;

import java.io.Closeable;
import java.io.IOException;

import dev.marregui.cdb.internal.vector.Page;

/**
 * The rows of one external file, or of one row group of it, read once from the start and holding what they read from
 * until they are closed. Used by one thread at a time.
 */
public interface ExternalRows extends Closeable {

    /**
     * Adds the next rows to the empty {@code page}, at most until it is full, only the columns the reader was opened
     * for. The page may stay empty before the end. Returns false when it stays empty because the rows have ended.
     */
    boolean read(Page page) throws IOException;
}
