package dev.marregui.cdb.internal.catalog;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.partition.ExternalParquet;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The terms of a file scan against the smallest and largest value of a column in a part of the file. A comparison with
 * NULL keeps no row, so NULLs never keep a part that its values exclude, and a part of NULLs alone is never read.
 */
record FileTerms(List<Plan.ScanTerm> terms) implements ExternalParquet.GroupFilter {

    @Override
    public boolean bounds(final int column) {
        for (final Plan.ScanTerm t : terms) {
            if (t.column() == column) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean mayMatch(final int column, final Vector range) {
        for (final Plan.ScanTerm t : terms) {
            if (t.column() == column && (range == null || !mayMatch(t, range))) {
                return false;
            }
        }
        return true;
    }

    // the sign of value i of range against the term's constant; text by its UTF-8 bytes, as the range orders it
    private static int compare(final Vector range, final int i, final Plan.ScanTerm term) {
        return switch (range.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> Long.compare(range.getLong(i), term.longValue());
            // SQL finds -0.0 and 0.0 equal, Double.compare does not: adding 0.0 leaves one zero
            case DOUBLE -> Double.compare(range.getDouble(i) + 0.0, term.doubleValue() + 0.0);
            case BOOLEAN -> 0;
            case UUID -> Uuids.compare(range.uuidHigh(i), range.uuidLow(i), term.longValue(), term.lowValue());
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("order by", range.type, -1);
            case SYMBOL, VARCHAR, JSON -> Arrays.compareUnsigned(
                    range.textAt(i).getBytes(StandardCharsets.UTF_8),
                    term.textValue().getBytes(StandardCharsets.UTF_8));
        };
    }

    private static boolean mayMatch(final Plan.ScanTerm term, final Vector range) {
        final int min = compare(range, 0, term);
        final int max = compare(range, 1, term);
        return switch (term.op()) {
            case EQ -> min <= 0 && max >= 0;
            // a range of one value may be that of two texts whose bytes were no UTF-8
            case NE -> true;
            case LT -> min < 0;
            case LE -> min <= 0;
            case GT -> max > 0;
            case GE -> max >= 0;
        };
    }
}
