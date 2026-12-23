package dev.marregui.cdb.internal.store.files;

import dev.marregui.cdb.CdbException;

/** The length a full array of the store grows to. */
public final class Growth {

    // the largest array every JVM allocates
    private static final int MAX_LENGTH = Integer.MAX_VALUE - 8;

    private Growth() {
    }

    /** {@code length} doubled, as far as an array goes; refused, naming {@code what} it holds, once it is that long. */
    public static int doubled(final int length, final String what) {
        if (length >= MAX_LENGTH) {
            throw new CdbException("refuse " + what + " over the largest array [length=" + length + ']', -1);
        }
        return (int) Math.min(MAX_LENGTH, 2L * length);
    }
}
