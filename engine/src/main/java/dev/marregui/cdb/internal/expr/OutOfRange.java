package dev.marregui.cdb.internal.expr;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;

/** The error of a row whose arithmetic left the range of its type. */
final class OutOfRange {

    private OutOfRange() {
    }

    /** The error of {@code left operation right}, whose value no {@code type} holds. */
    static CdbException of(final CdbType type, final String operation, final long left, final long right) {
        return of(type, "operation=" + operation + ", left=" + left + ", right=" + right);
    }

    /** The error of a total that no LONG holds. */
    static CdbException ofTotal(final String function) {
        return of(CdbType.LONG, "function=" + function);
    }

    private static CdbException of(final CdbType type, final String values) {
        final String message = "value out of range for " + type + " [" + values + ']';
        return type.isTimestamp() ? CdbException.timeOutOfRange(message, -1)
                : CdbException.numberOutOfRange(message, -1);
    }
}
