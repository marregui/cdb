package dev.marregui.cdb.internal.exec;

import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The right side of an ASOF join over a segment, read only as far back as a left row can reach once the join has said
 * where its left starts ({@link #startAt}). With a tolerance that is the tolerance before the start. Without one, and
 * with no key or one SYMBOL, it is the last row of each key up to the start, when the newest frames before it hold them
 * all; then come the later rows. Any other right is read from its first row: a look further back could cost more than
 * that. The rows ascend by time as the segment's do. Owns and closes the source.
 */
final class AsOfRight implements Cursor {

    /**
     * The rows up to the start that are read as they are: one frame. The last row of each key loses its SYMBOLs'
     * numbers as it is found, and a GROUP BY over the join counts on them: with the 48 rows of the wind farm's firmware
     * on the right, 6.2 M rows on the left took 52 ms in place of 33.
     */
    private static final int FEW_ROWS = Frames.FRAME_ROWS;

    private final boolean leftNanos;
    private final Plan.AsOfJoin plan;
    private final boolean rightNanos;
    private final FrameSource source;
    private boolean closed;
    // the rows being read, null for none
    private Cursor current;
    // the first rows, already read
    private Page found;
    // the rows after current's, null for none
    private FrameSource later;
    private boolean opened;
    // the newest right time at or before every left row's, in the right's unit; NULL when the join has not said
    private long startInUnit = Vector.NULL_LONG;

    /** The rows of {@code source}, the right of {@code plan}, for which {@link #applies} holds. */
    AsOfRight(final FrameSource source, final Plan.AsOfJoin plan) {
        this.source = source;
        this.plan = plan;
        leftNanos = plan.left().fields().get(plan.leftTimestamp()).type() == CdbType.TIMESTAMP_NS;
        rightNanos = plan.right().fields().get(plan.rightTimestamp()).type() == CdbType.TIMESTAMP_NS;
    }

    /** True when the right of {@code plan} is a segment whose rows can be left unread, as none can fail. */
    static boolean applies(final Plan.AsOfJoin plan) {
        return FrameSource.isSegment(plan.right()) && FrameSource.canSkipRows(plan.right());
    }

    /** True when the last rows of {@code plan}'s keys before the start are looked for from there back. */
    static boolean looksBack(final Plan.AsOfJoin plan) {
        return plan.toleranceMicros() < 0 && (plan.keys().isEmpty() || plan.keys().size() == 1
                && plan.right().fields().get(plan.keys().getFirst().right()).type() == CdbType.SYMBOL);
    }

    /**
     * Tells that no left row has a time before {@code leftInUnit}, in the left's unit and not NULL; does nothing once
     * the first row was read.
     */
    void startAt(final long leftInUnit) {
        if (opened || !source.risesByRow(plan.rightTimestamp())) {
            return;
        }
        if (leftNanos == rightNanos) {
            startInUnit = leftInUnit;
        } else if (leftNanos) {
            startInUnit = Timestamps.microsFloor(leftInUnit);
        } else if (Math.abs(leftInUnit) < Long.MAX_VALUE / Timestamps.NANOS_PER_MICRO) {
            startInUnit = leftInUnit * Timestamps.NANOS_PER_MICRO;
        }
    }

    @Override
    public List<Field> fields() {
        return source.fields();
    }

    @Override
    public Page next() {
        if (closed) {
            return null;
        }
        if (!opened) {
            opened = true;
            open();
        }
        if (found != null) {
            final Page page = found;
            found = null;
            return page;
        }
        final Page page = current == null ? null : current.next();
        if (page != null || later == null) {
            return page;
        }
        final Cursor finished = current;
        current = new ExchangeCursor(later);
        later = null;
        if (finished != null) {
            finished.close();
        }
        return current.next();
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            try (source; final Cursor _ = current) {
                later = null;
            }
        }
    }

    private void open() {
        if (startInUnit == Vector.NULL_LONG || startInUnit >= Long.MAX_VALUE - 1) {
            // no scan ends before the last instant, as its end there is open
            current = new ExchangeCursor(source);
            return;
        }
        final long start = startInUnit;
        if (plan.toleranceMicros() >= 0) {
            final long oldest = oldest(start);
            current = new ExchangeCursor(source.rescanned(scan -> between(scan, oldest, Long.MAX_VALUE, false)));
            return;
        }
        if (looksBack(plan)) {
            final FrameSource older = source.rescanned(scan -> between(scan, Long.MIN_VALUE, start + 1, true));
            if (older.rowsFrom(0) <= FEW_ROWS) {
                older.close();
            } else if (plan.keys().isEmpty() ? findLast(older) : findLasts(older)) {
                later = source.rescanned(scan -> between(scan, start + 1, Long.MAX_VALUE, false));
                return;
            }
        }
        current = new ExchangeCursor(source);
    }

    // finds the last row of older, in its newest frames; false when they have none
    private boolean findLast(final FrameSource older) {
        try (older) {
            for (int f = 0; f < Math.min(older.frames(), LatestOnCursor.SERIAL_FRAMES); f++) {
                source.context().check();
                try (final Cursor frame = older.open(f)) {
                    final Page page = frame.next();
                    if (page != null) {
                        found = new Page(page.columns, 1);
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // finds the last row of each key of older, in its newest frames; false when a key may lie further back
    private boolean findLasts(final FrameSource older) {
        final LatestOnCursor lasts = LatestOnCursor.newestFrames(older, new Plan.LatestOn(older.segment(),
                plan.rightTimestamp(), new int[] {plan.keys().getFirst().right()}, true));
        current = lasts;
        found = lasts.next();
        if (lasts.isComplete()) {
            return true;
        }
        found = null;
        current = null;
        lasts.close();
        return false;
    }

    // the tolerance before start and a microsecond more, as the join decides the edge; the open start when that is
    // before every time
    private long oldest(final long start) {
        final long unitsPerMicro = rightNanos ? Timestamps.NANOS_PER_MICRO : 1L;
        if (plan.toleranceMicros() >= Long.MAX_VALUE / unitsPerMicro) {
            return Long.MIN_VALUE;
        }
        final long reach = (plan.toleranceMicros() + 1) * unitsPerMicro;
        return start < Long.MIN_VALUE + reach ? Long.MIN_VALUE : start - reach;
    }

    private static Plan.Scan between(
            final Plan.Scan scan,
            final long fromInUnit,
            final long toInUnit,
            final boolean newestFirst
    ) {
        return new Plan.Scan(scan.table(), scan.columns(), Math.max(scan.fromColumnUnit(), fromInUnit),
                Math.min(scan.toColumnUnit(), toInUnit), scan.terms(), newestFirst, scan.fields(),
                scan.nanosecondBounds(), scan.spans());
    }
}
