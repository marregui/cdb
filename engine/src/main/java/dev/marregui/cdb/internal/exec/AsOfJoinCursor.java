package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Merges ascending timestamp inputs, retaining the last eligible right row per key. Equal timestamps take the last
 * right row in input order. NULL timestamps never match. Output has exactly one row per left row.
 */
final class AsOfJoinCursor implements Cursor {

    private static final int INITIAL_SLOTS = 16;

    private final QueryContext context;
    // The slots once they have grown; the rows they point to are counted by their buffer.
    private final QueryMemory.Holding grownSlots = QueryMemory.hold();
    private final List<Plan.AsOfKey> keys;
    private final Cursor left;
    private final int[] leftColumns;
    private final boolean nanos;
    private final RowsPacker packer;
    private final Plan.AsOfJoin plan;
    private final Cursor right;
    // Positions of packed right columns in the original right input.
    private final int[] rightColumns;
    private final int rightTimestamp;
    // A ...InUnit time is in its own side's column unit: microseconds for a side that scales (or for both when nanos
    // is false), nanoseconds otherwise. Sides are compared through the helpers below, never directly.
    private final boolean scaleLeft;
    private final boolean scaleRight;
    private boolean closed;
    private RowsBuffer latest;
    private Page leftPage;
    private int leftRow;
    private boolean rightEnded;
    private Page rightPage;
    private int rightRow;
    // Row index plus one, with zero denoting an empty slot.
    private int[] slots = new int[INITIAL_SLOTS];

    AsOfJoinCursor(
            final Cursor left,
            final Cursor right,
            final Plan.AsOfJoin plan,
            final boolean[] used,
            final QueryContext context
    ) {
        this.left = left;
        this.right = right;
        this.plan = plan;
        this.context = context;
        packer = new RowsPacker(plan.fields());
        final boolean leftNanos = left.fields().get(plan.leftTimestamp()).type() == CdbType.TIMESTAMP_NS;
        final boolean rightNanos = right.fields().get(plan.rightTimestamp()).type() == CdbType.TIMESTAMP_NS;
        nanos = leftNanos || rightNanos;
        scaleLeft = nanos && !leftNanos;
        scaleRight = nanos && !rightNanos;
        final int leftWidth = left.fields().size();
        leftColumns = selected(used, leftWidth);
        final boolean[] retain = Arrays.copyOfRange(used, leftWidth, used.length);
        retain[plan.rightTimestamp()] = true;
        for (final Plan.AsOfKey key : plan.keys()) {
            retain[key.right()] = true;
        }
        rightColumns = selected(retain, retain.length);
        rightTimestamp = Arrays.binarySearch(rightColumns, plan.rightTimestamp());
        keys = plan.keys().stream().map(key -> new Plan.AsOfKey(key.left(),
                Arrays.binarySearch(rightColumns, key.right()))).toList();
        final List<Field> fields = new ArrayList<>(rightColumns.length);
        for (final int column : rightColumns) {
            fields.add(right.fields().get(column));
        }
        latest = new RowsBuffer(fields);
    }

    @Override
    public List<Field> fields() {
        return plan.fields();
    }

    @Override
    public Page next() {
        if (closed) {
            return null;
        }
        context.check();
        while (!packer.isFull()) {
            if (leftPage == null || leftRow == leftPage.size) {
                leftPage = left.next();
                leftRow = 0;
                if (leftPage == null) {
                    close();
                    return packer.flush();
                }
                context.check();
            }
            final long leftInUnit = leftPage.columns[plan.leftTimestamp()].getLong(leftRow);
            int match = -1;
            if (leftInUnit != Vector.NULL_LONG) {
                advanceRight(leftInUnit);
                match = candidate(leftInUnit);
            }
            packer.appendJoined(leftPage, leftRow++, match < 0 ? null : latest.pageOf(match), match & Rows.ROW_MASK,
                    leftColumns, rightColumns);
        }
        return packer.full();
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            leftPage = null;
            rightPage = null;
            latest.release();
            latest = null;
            slots = null;
            grownSlots.release();
            Rows.close(left, right);
        }
    }

    private static int[] selected(final boolean[] mask, final int width) {
        final int[] columns = new int[width];
        int size = 0;
        for (int i = 0; i < width; i++) {
            if (mask[i]) {
                columns[size++] = i;
            }
        }
        return Arrays.copyOf(columns, size);
    }

    private void advanceRight(final long leftInUnit) {
        while (!rightEnded) {
            if (rightPage == null || rightRow == rightPage.size) {
                context.check();
                final Page next = right.next();
                rightRow = 0;
                if (next == null) {
                    rightPage = null;
                    rightEnded = true;
                    return;
                }
                if (rightPage == null) {
                    rightPage = new Page(new Vector[rightColumns.length], 0);
                }
                for (int c = 0; c < rightColumns.length; c++) {
                    rightPage.columns[c] = next.columns[rightColumns[c]];
                }
                rightPage.size = next.size;
            }
            final long rightInUnit = rightPage.columns[rightTimestamp].getLong(rightRow);
            if (rightInUnit != Vector.NULL_LONG) {
                if (rightAfter(rightInUnit, leftInUnit)) {
                    return;
                }
                remember();
            }
            rightRow++;
        }
    }

    private int candidate(final long leftInUnit) {
        if (latest.rowCount() == 0) {
            return -1;
        }
        final int index = keys.isEmpty() ? 0 : slots[slot(leftPage, leftRow, true)] - 1;
        if (index >= 0 && plan.toleranceMicros() >= 0) {
            final long rightInUnit = latest.pageOf(index).columns[rightTimestamp].getLong(index & Rows.ROW_MASK);
            if (pastTolerance(leftInUnit, rightInUnit, plan.toleranceMicros())) {
                return -1;
            }
        }
        return index;
    }

    private boolean rightAfter(final long rightInUnit, final long leftInUnit) {
        if (scaleLeft) {
            final long rightMicros = Timestamps.microsFloor(rightInUnit);
            return rightMicros > leftInUnit || rightMicros == leftInUnit
                    && Math.floorMod(rightInUnit, Timestamps.NANOS_PER_MICRO) != 0;
        }
        return rightInUnit > (scaleRight ? Timestamps.microsFloor(leftInUnit) : leftInUnit);
    }

    // Compare the unsigned difference in whole units, then the sub-microsecond remainders on a tie.
    private boolean pastTolerance(final long leftInUnit, final long rightInUnit, final long toleranceMicros) {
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

    private void remember() {
        final boolean keyed = !keys.isEmpty();
        final int slot = keyed ? slot(rightPage, rightRow, false) : 0;
        final int index = slots[slot] - 1;
        if (index >= 0) {
            latest.set(index, rightPage, rightRow);
            return;
        }
        // The same distinct-key limit as an in-memory GROUP BY.
        if (latest.rowCount() == AggKeys.MAX_GROUPS) {
            throw new CdbException("ASOF join key limit reached [limit=" + AggKeys.MAX_GROUPS + ']', -1);
        }
        slots[slot] = latest.add(rightPage, rightRow) + 1;
        if (latest.rowCount() == slots.length / 2) {
            grow();
        }
    }

    private int slot(final Page page, final int row, final boolean fromLeft) {
        final int mask = slots.length - 1;
        int slot = hash(page, row, fromLeft) & mask;
        while (slots[slot] != 0 && !same(page, row, slots[slot] - 1, fromLeft)) {
            slot = (slot + 1) & mask;
        }
        return slot;
    }

    private int hash(final Page page, final int row, final boolean fromLeft) {
        int hash = 1;
        for (int k = 0; k < keys.size(); k++) {
            final Plan.AsOfKey key = keys.get(k);
            hash = 31 * hash + Rows.hash(page.columns[fromLeft ? key.left() : key.right()], row);
        }
        return Rows.mix(hash);
    }

    private boolean same(final Page page, final int row, final int index, final boolean fromLeft) {
        final Page stored = latest.pageOf(index);
        final int storedRow = index & Rows.ROW_MASK;
        for (int k = 0; k < keys.size(); k++) {
            final Plan.AsOfKey key = keys.get(k);
            if (!Rows.same(page.columns[fromLeft ? key.left() : key.right()], row,
                    stored.columns[key.right()], storedRow)) {
                return false;
            }
        }
        return true;
    }

    private void grow() {
        // The distinct-key limit stops doubling long before this; the guard keeps the next length an int.
        if (slots.length > Integer.MAX_VALUE / 4) {
            throw new CdbException("cannot grow the ASOF join key table [slots=" + slots.length + ']', -1);
        }
        grownSlots.set(2L * Integer.BYTES * slots.length);
        slots = new int[slots.length * 2];
        for (int i = 0; i < latest.rowCount(); i++) {
            if ((i & Rows.ROW_MASK) == 0) {
                context.check();
            }
            slots[slot(latest.pageOf(i), i & Rows.ROW_MASK, false)] = i + 1;
        }
    }
}
