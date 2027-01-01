package dev.marregui.cdb.internal.store.files;

import java.io.IOException;

/**
 * What a file moved into its place came to. Both cases mean that every reader sees the new file; a move that did not
 * happen is an exception instead.
 */
public sealed interface Published {

    Published DURABLE = new Durable();

    /** Throws the failed force of a move that may not survive a power cut, for a caller that cannot go on with it. */
    default void orThrow() throws IOException {
        if (this instanceof NotForced(final IOException cause)) {
            throw cause;
        }
    }

    /** The move survives a power cut. */
    record Durable() implements Published {
    }

    /** The folder's force failed with {@code cause}: after a power cut the old file may be back. */
    record NotForced(IOException cause) implements Published {
    }
}
