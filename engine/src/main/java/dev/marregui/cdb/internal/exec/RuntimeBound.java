package dev.marregui.cdb.internal.exec;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.Compare;

/**
 * Bounds a running operator puts on one LONG, TIMESTAMP, TIMESTAMP_NS or DOUBLE column of its input: it no longer needs
 * the rows whose value lies outside {@code [low, high]}. {@link FrameSource#bind} hands them to the scans of the
 * operator's frames, which read them once per chunk and leave out what the zone maps and the values rule out.
 *
 * <p>The bounds only ever tighten, from any thread, so a scan that reads an older pair keeps too many rows and never
 * too few. They are a hint: a row outside may still come through, and a row whose value is NULL always does. The two
 * zeros of a DOUBLE count as one value.</p>
 */
final class RuntimeBound {

    /** The operator's input column the bounds are for. */
    final int field;
    private final CdbType type;
    // written under this object's lock by any thread that narrows, read without it by every scan thread; each only
    // ever tightens, so a scan may see any mix of old and new ones
    private volatile long lowLong = Long.MIN_VALUE;
    private volatile long highLong = Long.MAX_VALUE;
    private volatile double lowDouble = Double.NEGATIVE_INFINITY;
    private volatile double highDouble = Double.POSITIVE_INFINITY;

    /** Bounds, open at both ends, of input column {@code field}, whose type {@link #supports} accepts. */
    RuntimeBound(final int field, final CdbType type) {
        if (!supports(type)) {
            throw new IllegalArgumentException("cannot bound a column of this type [type=" + type + ']');
        }
        this.field = field;
        this.type = type;
    }

    /** True for the types a bound can be put on. */
    static boolean supports(final CdbType type) {
        return type == CdbType.DOUBLE || isLong(type);
    }

    /** The type of the bounded column. */
    CdbType type() {
        return type;
    }

    /** Leaves out the values of a LONG or timestamp column, in its unit, below {@code lo} or above {@code hi}. */
    void narrow(final long lo, final long hi) {
        assert isLong(type) : type;
        if (lo > lowLong || hi < highLong) {
            synchronized (this) {
                lowLong = Math.max(lowLong, lo);
                highLong = Math.min(highLong, hi);
            }
        }
    }

    /** Leaves out the values of a DOUBLE column below {@code lo} or above {@code hi}; a NaN bound changes nothing. */
    void narrow(final double lo, final double hi) {
        assert type == CdbType.DOUBLE : type;
        if (lo > lowDouble || hi < highDouble) {
            synchronized (this) {
                if (lo > lowDouble) {
                    // the stores order -0.0 below 0.0, and the operators take them for equal
                    lowDouble = lo == 0.0 ? -0.0 : lo;
                }
                if (hi < highDouble) {
                    highDouble = hi == 0.0 ? 0.0 : hi;
                }
            }
        }
    }

    /** Leaves out every value: the rows whose column is NULL stay, and with a DOUBLE or the largest long no other. */
    void narrowToNulls() {
        if (type == CdbType.DOUBLE) {
            narrow(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY);
        } else {
            narrow(Long.MAX_VALUE, Long.MIN_VALUE);
        }
    }

    /**
     * Refines the {@code count} rows {@code sel} holds of the {@code n} from {@code from}, as
     * {@link PartitionReader#refineLong}: a count of {@code n} offers the whole chunk and {@code sel} is not read.
     * Returns how many it keeps; when that is {@code n}, {@code sel} may not have been written.
     */
    int refine(final PartitionReader p, final int column, final long from, final int n, final int[] sel) {
        int count = n;
        if (type == CdbType.DOUBLE) {
            final double lo = lowDouble;
            final double hi = highDouble;
            if (lo > Double.NEGATIVE_INFINITY) {
                count = p.refineDouble(column, from, n, sel, count, Compare.GE, lo);
            }
            if (hi < Double.POSITIVE_INFINITY && count > 0) {
                count = p.refineDouble(column, from, n, sel, count, Compare.LE, hi);
            }
            return count;
        }
        final long lo = lowLong;
        final long hi = highLong;
        if (lo > Long.MIN_VALUE) {
            count = p.refineLong(column, from, n, sel, count, Compare.GE, lo);
        }
        if (hi < Long.MAX_VALUE && count > 0) {
            count = p.refineLong(column, from, n, sel, count, Compare.LE, hi);
        }
        return count;
    }

    private static boolean isLong(final CdbType type) {
        return type == CdbType.LONG || type == CdbType.TIMESTAMP || type == CdbType.TIMESTAMP_NS;
    }
}
