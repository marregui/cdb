package dev.marregui.cdb.internal.store.schema;

import java.util.Objects;

/**
 * A table a materialised view reads, and what a change to it touches: a change at input time {@code t} touches the
 * output from {@code floor(t - beforeMicros)} to the end of the bucket of {@code t + afterMicros}. The buckets are
 * {@code bucketCount} of {@code bucketUnit} as in {@code SAMPLE BY}; a {@code bucketCount} of 0 is no bucket, its unit
 * null or empty. Refuses a negative count or reach, but not a bucket without a unit: release 1.16.0 wrote some, and a
 * definition that cannot be read stops the whole store from opening.
 */
public record ViewInput(
        String table,
        ViewMapping mapping,
        long bucketCount,
        String bucketUnit,
        long beforeMicros,
        long afterMicros
) {

    public ViewInput {
        Objects.requireNonNull(mapping, "mapping");
        if (table.isEmpty()) {
            throw new IllegalArgumentException("refuse view input without a table");
        }
        if (bucketCount < 0L) {
            throw new IllegalArgumentException("refuse bucket of a view input [table=" + table + ", count="
                    + bucketCount + ']');
        }
        if (beforeMicros < 0L || afterMicros < 0L) {
            throw new IllegalArgumentException("refuse reach of a view input [table=" + table + ", beforeMicros="
                    + beforeMicros + ", afterMicros=" + afterMicros + ']');
        }
    }
}
