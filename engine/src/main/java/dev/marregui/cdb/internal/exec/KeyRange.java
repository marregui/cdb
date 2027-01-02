package dev.marregui.cdb.internal.exec;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The lowest and the highest key of the right side of an inner join, NULL keys aside: no left row with a key outside
 * them has a pair, so the left's scans may leave it out. For one thread.
 */
final class KeyRange {

    private long high = Long.MIN_VALUE;
    private long low = Long.MAX_VALUE;

    /**
     * The range of output column {@code field} of {@code source}, of a type {@link #supports} accepts, from a read of
     * its own on the pool that takes that column and what the filters need. The source stays its caller's.
     */
    static KeyRange of(final FrameSource source, final int field) {
        final KeyRange range = new KeyRange();
        try (final FrameSource keys = source.only(field);
                final Job<KeyRange> job = keys.submit(f -> ofFrame(keys, f))) {
            for (int f = 0; f < keys.frames(); f++) {
                final KeyRange frame = job.await(f);
                range.low = Math.min(range.low, frame.low);
                range.high = Math.max(range.high, frame.high);
            }
        }
        return range;
    }

    /** True for the key types a range bounds; DOUBLE keys are not bounded. */
    static boolean supports(final CdbType type) {
        return type != CdbType.DOUBLE && RuntimeBound.supports(type);
    }

    /** Takes in the {@code size} keys of {@code keys}. */
    void add(final Vector keys, final int size) {
        for (int r = 0; r < size; r++) {
            final long value = keys.getLong(r);
            if (value != Vector.NULL_LONG) {
                low = Math.min(low, value);
                high = Math.max(high, value);
            }
        }
    }

    /**
     * Narrows {@code bound}, on the left's key, to the range. A NULL key still comes through, as some joins match it;
     * from an empty range no other key does.
     */
    void narrow(final RuntimeBound bound) {
        bound.narrow(low, high);
    }

    private static KeyRange ofFrame(final FrameSource keys, final int frame) {
        final KeyRange range = new KeyRange();
        try (final Cursor rows = keys.open(frame)) {
            Page page;
            while ((page = rows.next()) != null) {
                keys.context().check();
                range.add(page.columns[0], page.size);
            }
        }
        return range;
    }
}
