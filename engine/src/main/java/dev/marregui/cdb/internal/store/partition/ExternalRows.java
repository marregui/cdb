package dev.marregui.cdb.internal.store.partition;

import java.io.Closeable;
import java.io.IOException;

import dev.marregui.cdb.internal.vector.Vector;

/** The rows of one external file, read once from its start, holding the file open until it is closed. */
public interface ExternalRows extends Closeable {

    /**
     * Writes the next rows, at most {@code max}, into {@code columns} from row 0, only the columns the reader was
     * opened for. Returns how many rows it wrote, which may be 0 before the end, or -1 at the end of the file.
     */
    int read(Vector[] columns, int max) throws IOException;
}
