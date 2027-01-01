package dev.marregui.cdb.internal.exec;

import java.util.List;

import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The right rows of an ASOF join by key: each key's rows are one run of {@link KeyedRows}, in input order and so in
 * time order. Not changed once built, so the frames of the left side search it on several threads, each with a
 * {@link Finder} of its own.
 */
final class AsOfTable {

    /** What {@link Finder#find} answers for a left row without a match. */
    static final int NONE = KeyedRows.NONE;

    private final int leftTimestamp;
    private final KeyedRows rows;
    private final AsOfTimes times;

    private AsOfTable(final KeyedRows rows, final int leftTimestamp, final AsOfTimes times) {
        this.rows = rows;
        this.leftTimestamp = leftTimestamp;
        this.times = times;
    }

    /**
     * The table of the {@code rows} rows of {@code pages}, at most {@link KeyedRows#MAX_PAGES}, whose caller counted
     * {@link KeyedRows#ROW_BYTES} for each; null when they have more than {@link AggKeys#MAX_GROUPS} keys.
     */
    static AsOfTable of(
            final List<Page> pages,
            final int rows,
            final Plan.AsOfJoin plan,
            final AsOfTimes times,
            final QueryContext context
    ) {
        final KeyedRows keyed = KeyedRows.of(pages, rows, plan.keys().stream().mapToInt(Plan.AsOfKey::right).toArray(),
                plan.keys().stream().mapToInt(Plan.AsOfKey::left).toArray(), plan.rightTimestamp(), context);
        return keyed == null ? null : new AsOfTable(keyed, plan.leftTimestamp(), times);
    }

    /** A finder for left rows that ascend by time, for one thread. */
    Finder finder() {
        return new Finder();
    }

    Page pageOf(final int row) {
        return rows.pageOf(row);
    }

    int pageIndex(final int row) {
        return row >>> Rows.PAGE_SHIFT;
    }

    int pageCount() {
        return rows.pageCount();
    }

    /** Finds the right row in force at each of the left rows it is given, which ascend by time. */
    final class Finder {

        private final KeyedRows.Lookup keys = rows.lookup();
        // by key number: the first row of its run after the last left row of the key, plus one, 0 for none yet; null
        // when the table has too many keys
        private final int[] nextOf = rows.groups() <= KeyedRows.REMEMBERED ? new int[rows.groups()] : null;

        /** The right row in force at row {@code row} of {@code page}, or {@link #NONE}. */
        int find(final Page page, final int row) {
            final long leftInUnit = page.columns[leftTimestamp].getLong(row);
            if (leftInUnit == Vector.NULL_LONG) {
                return NONE;
            }
            final int group = keys.groupOf(page, row);
            if (group == NONE) {
                return NONE;
            }
            final int next = next(group, leftInUnit);
            return next == rows.start(group) || times.pastTolerance(leftInUnit, rows.timeInUnit(next - 1))
                    ? NONE
                    : rows.row(next - 1);
        }

        // the first row of the key's run after the time
        private int next(final int group, final long leftInUnit) {
            final int end = rows.start(group + 1);
            int next;
            if (nextOf != null && nextOf[group] != 0) {
                next = nextOf[group] - 1;
                while (next < end && !times.rightAfter(rows.timeInUnit(next), leftInUnit)) {
                    next++;
                }
            } else {
                next = rows.start(group);
                int high = end;
                while (next < high) {
                    final int middle = (next + high) >>> 1;
                    if (times.rightAfter(rows.timeInUnit(middle), leftInUnit)) {
                        high = middle;
                    } else {
                        next = middle + 1;
                    }
                }
            }
            if (nextOf != null) {
                nextOf[group] = next + 1;
            }
            return next;
        }
    }
}
