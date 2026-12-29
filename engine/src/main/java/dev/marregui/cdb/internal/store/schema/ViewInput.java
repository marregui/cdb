package dev.marregui.cdb.internal.store.schema;

/**
 * A table a materialised view reads, and what a change to it touches: a change at input time {@code t} touches the
 * output from {@code floor(t - beforeMicros)} to the end of the bucket of {@code t + afterMicros}. The buckets are
 * {@code bucketCount} of {@code bucketUnit} as in {@code SAMPLE BY}; a {@code bucketCount} of 0 is no bucket.
 */
public record ViewInput(
        String table,
        ViewMapping mapping,
        long bucketCount,
        String bucketUnit,
        long beforeMicros,
        long afterMicros
) {
}
