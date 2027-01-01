package dev.marregui.cdb.internal.exec;

import java.util.Arrays;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The spans of time the left rows of a join ask of its right side, by key: of spans of one key that meet, one. Not
 * changed once built, so the right's frames are tested on several threads, each with a {@link #test} of its own.
 */
final class KeySpans {

    /**
     * The most heap a left row takes beside its page and its row in {@link KeyedRows}: its span's two ends in the run
     * of its key and among all (32), its key's number and count of spans (8), and its place in the order of the spans
     * and that sort's scratch (8).
     */
    static final long ROW_BYTES = 48L;

    private final KeyedRows left;
    // key g's spans, in time order and apart: counts[g] of them from left.start(g) on
    private final int[] counts;
    private final long[] from;
    private final long[] to;
    // the spans of all keys, no more than a scan takes, in time order and apart
    private final Plan.TimeRanges all;

    /**
     * The spans of {@code left}, whose rows' times are their spans' starts; {@code end} is the column of a left page
     * that holds their ends, each not before its start.
     */
    KeySpans(final KeyedRows left, final int end, final boolean nanos, final QueryContext context) {
        this.left = left;
        final int groups = left.groups();
        final int spans = left.start(groups);
        final int[] groupOf = new int[spans];
        for (int g = 0; g < groups; g++) {
            Arrays.fill(groupOf, left.start(g), left.start(g + 1), g);
        }
        final int[] order = AggSort.sorted(spans, (a, b) -> Long.compare(left.timeInUnit(a), left.timeInUnit(b)),
                context);
        counts = new int[groups];
        from = new long[spans];
        to = new long[spans];
        final long[] allFrom = new long[spans];
        final long[] allTo = new long[spans];
        int apart = 0;
        for (final int at : order) {
            final int row = left.row(at);
            final long low = left.timeInUnit(at);
            final long high = left.pageOf(row).columns[end].getLong(row & Rows.ROW_MASK);
            final int group = groupOf[at];
            counts[group] += add(from, to, left.start(group), counts[group], low, high);
            apart += add(allFrom, allTo, 0, apart, low, high);
        }
        all = ranges(allFrom, allTo, apart, nanos);
    }

    /** True when no left row asks for any time. */
    boolean isEmpty() {
        return from.length == 0;
    }

    /** What a scan reads to meet every span: no more ranges than it takes, those closest to each other made one. */
    Plan.TimeRanges all() {
        return all;
    }

    /** Whether a right row's key has a span that holds its column {@code timestamp}, for one thread. */
    VectorFn test(final int timestamp) {
        final KeyedRows.Lookup keys = left.lookup();
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return page -> {
            final Vector time = page.columns[timestamp];
            for (int r = 0; r < page.size; r++) {
                final int group = keys.groupOf(page, r);
                out.setBoolean(r, group != KeyedRows.NONE && holds(group, time.getLong(r)));
            }
            return out;
        };
    }

    private boolean holds(final int group, final long timeInUnit) {
        final int start = left.start(group);
        final int found = Arrays.binarySearch(from, start, start + counts[group], timeInUnit);
        final int at = found >= 0 ? found : -found - 2;
        return at >= start && timeInUnit <= to[at];
    }

    // adds a span that starts at or after the count ones from start on: 1, or 0 when it meets the last, which grows
    private static int add(
            final long[] from,
            final long[] to,
            final int start,
            final int count,
            final long low,
            final long high
    ) {
        final int last = start + count - 1;
        if (count > 0 && low <= to[last]) {
            to[last] = Math.max(to[last], high);
            return 0;
        }
        from[last + 1] = low;
        to[last + 1] = high;
        return 1;
    }

    // the count ranges as they are, or the most a scan takes: the widest gaps between them stay
    private static Plan.TimeRanges ranges(final long[] from, final long[] to, final int count, final boolean nanos) {
        if (count <= Plan.TimeRanges.MOST) {
            return new Plan.TimeRanges(Arrays.copyOf(from, count), Arrays.copyOf(to, count), nanos);
        }
        final int[] widest = AggSort.sorted(count - 1, (a, b) -> Long.compareUnsigned(from[b + 1] - to[b],
                from[a + 1] - to[a]));
        final int[] cuts = Arrays.copyOf(widest, Plan.TimeRanges.MOST - 1);
        Arrays.sort(cuts);
        final long[] mostFrom = new long[Plan.TimeRanges.MOST];
        final long[] mostTo = new long[Plan.TimeRanges.MOST];
        mostFrom[0] = from[0];
        for (int i = 0; i < cuts.length; i++) {
            mostTo[i] = to[cuts[i]];
            mostFrom[i + 1] = from[cuts[i] + 1];
        }
        mostTo[cuts.length] = to[count - 1];
        return new Plan.TimeRanges(mostFrom, mostTo, nanos);
    }
}
