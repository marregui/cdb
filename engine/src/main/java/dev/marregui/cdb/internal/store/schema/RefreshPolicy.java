package dev.marregui.cdb.internal.store.schema;

import java.util.Objects;

/**
 * When a materialised view stores what its inputs' changes touched. {@code micros} is the delay of {@code ON_CLOSE}
 * after the bucket's end, 0 for none, and the interval of {@code EVERY}; 0 for the others.
 * Refuses a negative time, and an interval of 0, which would refresh without a pause.
 */
public record RefreshPolicy(Kind kind, long micros) {

    public enum Kind {
        /** When a read computed it. */
        ON_READ,
        /** Soon after each commit to an input. */
        ON_COMMIT,
        /** Once the bucket it falls in is over, {@code micros} later. */
        ON_CLOSE,
        /** Every {@code micros}. */
        EVERY
    }

    public RefreshPolicy {
        Objects.requireNonNull(kind, "kind");
        if (micros < 0L || kind == Kind.EVERY && micros == 0L) {
            throw new IllegalArgumentException("refuse refresh time [kind=" + kind + ", micros=" + micros + ']');
        }
    }
}
