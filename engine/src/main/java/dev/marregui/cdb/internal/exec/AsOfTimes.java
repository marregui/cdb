package dev.marregui.cdb.internal.exec;

import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Field;

/**
 * How the times of an ASOF join's two sides compare. A time named {@code ...InUnit} is in its own side's column unit:
 * microseconds for a side that scales (or for both when neither is TIMESTAMP_NS), nanoseconds otherwise. Sides are
 * compared here, never directly.
 */
final class AsOfTimes {

    private final boolean nanos;
    private final boolean scaleLeft;
    private final boolean scaleRight;
    private final long toleranceMicros;

    AsOfTimes(final List<Field> left, final List<Field> right, final Plan.AsOfJoin plan) {
        final boolean leftNanos = left.get(plan.leftTimestamp()).type() == CdbType.TIMESTAMP_NS;
        final boolean rightNanos = right.get(plan.rightTimestamp()).type() == CdbType.TIMESTAMP_NS;
        nanos = leftNanos || rightNanos;
        scaleLeft = nanos && !leftNanos;
        scaleRight = nanos && !rightNanos;
        toleranceMicros = plan.toleranceMicros();
    }

    /** True when the right time is later than the left one; neither is NULL. */
    boolean rightAfter(final long rightInUnit, final long leftInUnit) {
        if (scaleLeft) {
            final long rightMicros = Timestamps.microsFloor(rightInUnit);
            return rightMicros > leftInUnit || rightMicros == leftInUnit
                    && Math.floorMod(rightInUnit, Timestamps.NANOS_PER_MICRO) != 0;
        }
        return rightInUnit > (scaleRight ? Timestamps.microsFloor(leftInUnit) : leftInUnit);
    }

    /** True when the join has a tolerance and the right time, not after the left one, is older than it allows. */
    boolean pastTolerance(final long leftInUnit, final long rightInUnit) {
        if (toleranceMicros < 0) {
            return false;
        }
        // Compare the unsigned difference in whole units, then the sub-microsecond remainders on a tie.
        final long nanosPerMicro = Timestamps.NANOS_PER_MICRO;
        if (scaleLeft || scaleRight) {
            final long leftMicros = scaleLeft ? leftInUnit : Timestamps.microsFloor(leftInUnit);
            final long rightMicros = scaleRight ? rightInUnit : Timestamps.microsFloor(rightInUnit);
            final int age = Long.compareUnsigned(leftMicros - rightMicros, toleranceMicros);
            return age > 0 || age == 0 && scaleRight && Math.floorMod(leftInUnit, nanosPerMicro) != 0;
        }
        final long age = leftInUnit - rightInUnit;
        if (!nanos) {
            return age < 0 || age > toleranceMicros;
        }
        return toleranceMicros <= Long.divideUnsigned(-1L, nanosPerMicro)
                && Long.compareUnsigned(age, toleranceMicros * nanosPerMicro) > 0;
    }
}
