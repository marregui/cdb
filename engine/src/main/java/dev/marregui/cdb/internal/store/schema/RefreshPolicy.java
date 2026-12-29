package dev.marregui.cdb.internal.store.schema;

/**
 * When a materialised view stores what its inputs' changes touched. {@code micros} is the delay of {@code ON_CLOSE}
 * after the bucket's end, 0 for none, and the interval of {@code EVERY}; 0 for the others.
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
}
