package dev.marregui.cdb.internal.exec;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.agg.Aggregates;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * SAMPLE BY: the bucket's start, the keys, then the aggregates, in ascending bucket order, the keys of a bucket in
 * first-seen order. With a FILL, every bucket from the first to the last with data holds every key, in first-seen
 * order over the whole input, an empty one filled per aggregate: {@code NULL}, {@code PREV} (the key's last value),
 * {@code LINEAR} (QuestDB's: along the key's neighbours by bucket start time, beyond its first or last along the
 * nearest two; in double, then truncated for a whole-number type) or a number.
 * Rows with a NULL timestamp are dropped. Reads the input on the first {@link #next}, starting with the latest
 * frames when the caller can use only the last few buckets.
 */
final class SampleByCursor implements Cursor {

    // 2^63, the first number past a long
    private static final BigDecimal LONG_RANGE = BigDecimal.TWO.pow(63);
    // a FILL with a stride far finer than the data's span emits one row per bucket and key; this bounds the memory of
    // a mistyped stride, at about 16 bytes of bookkeeping per output row
    private static final long MAX_FILL_ROWS = 10_000_000L;
    // the passes over the latest frames read at most one part in this many of the scan's rows, and of its frames,
    // before the full pass: a limit they do not meet reads at most a quarter more than the full scan. Chosen for that
    // bound, not tuned; timings of met and missed limits on real tables would settle a better share
    private static final int LATEST_SHARE = 4;

    // the partials not merged yet
    private final AheadPages ahead = new AheadPages();
    // the input of the serial operator, null over frames
    private final Cursor child;
    private final long count;
    private final List<Field> fields;
    // the fill per aggregate; null when the query has no FILL (or FILL(NONE))
    private final Fill[] fill;
    private final double[] fillValues;
    // the fill of a LONG or a timestamp, exact where a double is not
    private final long[] fillLongs;
    private final AggKeys keyTable;
    private final boolean nanos;
    private final boolean nanosStride;
    private final long nowMicros;
    // the serial operator's; over frames each frame has its own
    private final Accumulation serial;
    // the input over frames, null for the serial operator
    private final FrameSource source;
    private final Plan.SampleBy spec;
    // the columns of which a bucket wants sums alone; null for none, with keys, or without
    // frames
    private final boolean[] sums;
    // the bucket length of a fixed stride, 0 for a calendar one: in nanoseconds when nanosStride, else microseconds
    private final long strideInUnit;
    // the bucket's start, then the keys
    private final List<CdbType> tableTypes;
    private final int timestampColumn;
    // whether a key or an aggregate reads the timestamp too, whose every value it then needs; true without frames
    private final boolean timestampRead;
    // asked for a cancel while the buckets are sorted
    private final QueryContext ctx;
    private final String unit;
    private final QueryMemory.Holding layout = QueryMemory.hold();
    private long[] bucketStarts;
    private int[] cells;
    private boolean closed;
    // set by a thread that finds no room for a partial, cleared by the consumer once it has made one in its turn, read
    // by every thread before it makes one ahead. It saves work; no result depends on it
    private volatile boolean crowded;
    private int emitted;
    private int keys;
    // per LINEAR aggregate, the one row a neighbour's value is read into; null for any other fill
    private Vector[] linearValue;
    private int[] nextCell;
    private int[] order;
    private int[] prevCell;
    private int rows = -1;
    private AggTable table;

    @TestOnly
    SampleByCursor(final Cursor child, final Plan.SampleBy spec, final long nowMicros) {
        this(child, spec, nowMicros, QueryContext.uncancellable());
    }

    SampleByCursor(final Cursor child, final Plan.SampleBy spec, final long nowMicros, final QueryContext ctx) {
        this(child, null, spec, nowMicros, ctx);
    }

    // exactly one of child and source is not null; a failure closes it
    private SampleByCursor(
            final Cursor child,
            final FrameSource source,
            final Plan.SampleBy spec,
            final long nowMicros,
            final QueryContext ctx
    ) {
        this.child = child;
        this.ctx = ctx;
        this.source = source;
        this.spec = spec;
        this.nowMicros = nowMicros;
        try {
            fields = spec.fields();
            count = spec.count();
            unit = spec.unit();
            timestampColumn = spec.timestampColumn();
            sums = source != null && spec.keys().isEmpty()
                    ? Aggregates.summedOnly(spec.aggs(), source.fields().size()) : null;
            timestampRead = source == null || readsTimestamp(spec, source.fields().size());
            nanos = fields.getFirst().type() == CdbType.TIMESTAMP_NS;
            nanosStride = "n".equals(unit);
            strideInUnit = AggBuckets.fixedStride(count, unit);
            final List<CdbType> keyTypes = new ArrayList<>();
            tableTypes = new ArrayList<>();
            tableTypes.add(CdbType.TIMESTAMP);
            for (final Bound key : spec.keys()) {
                keyTypes.add(key.type());
                tableTypes.add(key.type());
            }
            keyTable = new AggKeys(keyTypes);
            table = new AggTable(tableTypes, spec.aggs(), nowMicros);
            serial = source == null ? new Accumulation(table, false) : null;
            fillValues = new double[spec.aggs().size()];
            fillLongs = new long[spec.aggs().size()];
            fill = parseFill(spec.fill());
        } catch (final RuntimeException | Error e) {
            Rows.closeAfter(e, this::closeInput);
            throw e;
        }
    }

    /**
     * SAMPLE BY over {@code source}'s frames: a partial bucket and key table per frame, merged in frame order, then
     * FILL. The answer is the serial operator's, the same bits whatever the pool's size. Owns and closes the source.
     */
    static Cursor parallel(final FrameSource source, final Plan.SampleBy spec, final long nowMicros) {
        return new SampleByCursor(null, source, spec, nowMicros, source.context());
    }

    @Override
    public List<Field> fields() {
        return fields;
    }

    @Override
    public Page next() {
        if (rows < 0) {
            readInput();
        }
        if (emitted >= rows) {
            return null;
        }
        final Page out = Page.allocate(fields);
        while (emitted < rows && !out.isFull()) {
            if (fill == null) {
                writeGroup(order[emitted], out, out.size);
            } else {
                writeCell(emitted, out, out.size);
            }
            out.size++;
            emitted++;
        }
        return out;
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            table.release();
            layout.release();
            closeInput();
        }
    }

    private Fill[] parseFill(final List<String> written) {
        if (written.isEmpty() || written.size() == 1 && "NONE".equalsIgnoreCase(written.getFirst())) {
            return null;
        }
        if (written.size() != 1 && written.size() != fillValues.length) {
            throw new CdbException("cannot match FILL values to aggregates [fills=" + written.size() + ", aggregates="
                    + fillValues.length + ']', -1);
        }
        final Fill[] parsed = new Fill[fillValues.length];
        for (int a = 0; a < parsed.length; a++) {
            final String text = written.size() == 1 ? written.getFirst() : written.get(a);
            parsed[a] = switch (text.toUpperCase(Locale.ROOT)) {
                case "NULL" -> Fill.NULL;
                case "PREV" -> Fill.PREV;
                case "LINEAR" -> Fill.LINEAR;
                case "NONE" -> throw new CdbException("cannot mix FILL(NONE) with other fills [fill=" + written + ']',
                        -1);
                default -> {
                    try {
                        final CdbType type = fields.get(tableTypes.size() + a).type();
                        if (type.isTimestamp()) {
                            final BigDecimal time = new BigDecimal(text);
                            // truncated toward zero, as the double fill of a TIMESTAMP was; the clamp stops at
                            // Long.MIN_VALUE + 1, Long.MIN_VALUE being NULL
                            final BigDecimal bounded = time.max(BigDecimal.valueOf(Long.MIN_VALUE + 1L))
                                    .min(BigDecimal.valueOf(Long.MAX_VALUE));
                            fillLongs[a] = bounded.longValue();
                        } else if (type == CdbType.LONG) {
                            final BigDecimal number = new BigDecimal(text);
                            if (number.abs().compareTo(LONG_RANGE) >= 0) {
                                throw new CdbException("cannot fill a LONG with a value out of its range [fill=" + text
                                        + ']', -1);
                            }
                            fillLongs[a] = number.longValue();
                        } else {
                            fillValues[a] = Double.parseDouble(text);
                        }
                    } catch (final NumberFormatException e) {
                        throw new CdbException("cannot fill with this value [fill=" + text + ']', e);
                    }
                    yield Fill.VALUE;
                }
            };
        }
        return parsed;
    }

    // whether a key or an aggregate of spec, over rows of `columns` columns, reads the timestamp
    private static boolean readsTimestamp(final Plan.SampleBy spec, final int columns) {
        final boolean[] read = new boolean[columns];
        for (final Bound key : spec.keys()) {
            ColumnUse.mark(key, read);
        }
        for (final Bound agg : spec.aggs()) {
            ColumnUse.mark(agg, read);
        }
        return read[spec.timestampColumn()];
    }

    private void closeInput() {
        if (source != null) {
            source.close();
        } else {
            child.close();
        }
    }

    // the frames from first on into the table. What is made ahead never waits for memory: a partial without room is
    // dropped and made in its turn, when those before it are merged and hold nothing
    private void mergeFrames(final int first) {
        try {
            table.mergeFrames(source, first, frame -> crowded ? null : partial(frame, ahead), this::alone);
        } finally {
            ahead.release();
        }
    }

    // the partial of a frame left to its turn, after which the others try again
    private AggTable alone(final int frame) {
        final AggTable partial = partial(frame, null);
        crowded = false;
        return partial;
    }

    // a frame's partial, on a pool worker or the consuming thread: its accumulation and table are its own. Counted in
    // `counted`, and null when that has no room for it; held by the query when `counted` is null
    private AggTable partial(final int frame, final AheadPages counted) {
        final Accumulation partial = new Accumulation(new AggTable(tableTypes, spec.aggs(), nowMicros, counted),
                source.risesByRow(timestampColumn));
        try (final Cursor rows = partial.rising && !timestampRead
                ? source.openBuckets(frame, timestampColumn, strideInUnit, sums)
                : source.open(frame)) {
            Page page;
            while ((page = rows.borrow()) != null) {
                source.context().check();
                partial.add(page);
                if (partial.table.isRefused()) {
                    crowded = true;
                    partial.table.release();
                    return null;
                }
            }
        } catch (final RuntimeException | Error e) {
            partial.table.release();
            throw e;
        }
        return partial.table;
    }

    private void readInput() {
        final long latest;
        if (source == null) {
            Page page;
            while ((page = child.borrow()) != null) {
                serial.add(page);
            }
            latest = 0;
        } else if (canReadLatest()) {
            latest = readLatest();
        } else {
            mergeFrames(0);
            latest = 0;
        }
        final int groups = table.groups();
        // the bucket of each group, a long, and an int each: with FILL its key, else its place in the order, the
        // sort's scratch copy and the order without the groups of no bucket
        final long groupBytes = (Long.BYTES + (fill == null ? 3L : 1L) * Integer.BYTES) * groups;
        layout.set(groupBytes);
        final long[] groupBucket = new long[groups];
        final Vector one = Vector.of(CdbType.TIMESTAMP, 1);
        int withBucket = 0;
        for (int g = 0; g < groups; g++) {
            table.writeKey(g, 0, one, 0);
            groupBucket[g] = one.getLong(0);
            if (groupBucket[g] != Vector.NULL_LONG) {
                withBucket++;
            }
        }
        if (fill == null) {
            final int[] sorted = AggSort.sorted(groups, (a, b) -> Long.compare(groupBucket[a], groupBucket[b]),
                    ctx);
            // NULL_LONG sorts first: the groups of NULL timestamps lead and are skipped
            final int kept = latest > 0 ? (int) Math.min(latest, withBucket) : withBucket;
            order = Arrays.copyOfRange(sorted, groups - kept, groups);
            rows = order.length;
            layout.set((long) Integer.BYTES * rows);
        } else {
            layOutFill(groups, groupBucket, withBucket);
            layout.add(-groupBytes);
        }
    }

    private boolean canReadLatest() {
        if (spec.latestBuckets() <= 0 || spec.latestBuckets() >= Integer.MAX_VALUE || fill != null
                || !spec.keys().isEmpty() || source.frames() <= 1
                || !source.risesByRow(timestampColumn) || !source.canSkipRows()) {
            return false;
        }
        for (final Bound.Agg agg : spec.aggs()) {
            if (!Aggregates.cannotFail(agg) || !Functions.neverFails(agg.args())) {
                return false;
            }
        }
        if (nanosStride) {
            // floorNanos clamps rather than wrapping at the oldest representable bucket.
            return true;
        }
        final long oldestColumnUnit = Math.max(Vector.NULL_LONG + 1, source.oldestTimestampBound());
        final long oldestMicros = nanos ? Timestamps.microsFloor(oldestColumnUnit) : oldestColumnUnit;
        try {
            // The checked floor rules out the wrapping fixed-stride case and errors in the calendar floor.
            return AggBuckets.floor(oldestMicros, count, unit) != Vector.NULL_LONG;
        } catch (final CdbException _) {
            return false;
        }
    }

    /**
     * Doubles the suffix while its earliest bucket might still be one the caller needs, and reads every frame instead
     * once the next suffix would take the passes past their share of the scan.
     */
    private long readLatest() {
        final int frames = source.frames();
        final long limit = spec.latestBuckets();
        final Vector first = Vector.of(CdbType.TIMESTAMP, 1);
        int framesLeft = frames / LATEST_SHARE;
        long rowsLeft = source.rowsFrom(0) / LATEST_SHARE;
        for (int length = 1;; length *= 2) {
            framesLeft -= length;
            if (framesLeft >= 0) {
                rowsLeft -= source.rowsFrom(frames - length);
            }
            if (framesLeft < 0 || rowsLeft < 0) {
                mergeFrames(0);
                return limit;
            }
            mergeFrames(frames - length);
            final int groups = table.groups();
            if (groups > limit) {
                table.writeKey(0, 0, first, 0);
                final int buckets = first.getLong(0) == Vector.NULL_LONG ? groups - 1 : groups;
                // In time order, only the first non-NULL bucket can have any rows in the unread frames.
                if (buckets > limit) {
                    return limit;
                }
            }
            table.release();
            table = new AggTable(tableTypes, spec.aggs(), nowMicros);
        }
    }

    private void layOutFill(final int groups, final long[] groupBucket, final int withBucket) {
        // the keys numbered in first-seen order over the rows with a bucket: a key's first row opens its first group,
        // so walking the groups in order numbers the keys as the rows would, from the table alone
        final int[] keyOfGroup = new int[groups];
        final Vector[] keyRow = new Vector[tableTypes.size() - 1];
        for (int k = 0; k < keyRow.length; k++) {
            keyRow[k] = Vector.of(tableTypes.get(k + 1), 1);
        }
        final long before = layout.bytes();
        for (int g = 0; g < groups; g++) {
            if ((g & Rows.ROW_MASK) == 0) {
                if (source != null) {
                    source.context().check();
                }
                layout.set(before + keyTable.heapBytes());
            }
            if (groupBucket[g] != Vector.NULL_LONG) {
                for (int k = 0; k < keyRow.length; k++) {
                    table.writeKey(g, k + 1, keyRow[k], 0);
                }
                keyOfGroup[g] = keyTable.groupOf(keyRow, 0);
            }
        }
        keys = keyTable.size();
        layout.set(before + keyTable.heapBytes());
        if (withBucket == 0) {
            rows = 0;
            return;
        }
        long first = Long.MAX_VALUE;
        long last = Long.MIN_VALUE;
        for (int g = 0; g < groups; g++) {
            if (groupBucket[g] != Vector.NULL_LONG) {
                first = Math.min(first, groupBucket[g]);
                last = Math.max(last, groupBucket[g]);
            }
        }
        int bucketCount = 0;
        for (long b = first; b <= last; b = nextBucket(b)) {
            bucketCount++;
            if ((long) bucketCount * keys > MAX_FILL_ROWS) {
                throw new CdbException("cannot fill this many buckets [limit=" + MAX_FILL_ROWS + ", count=" + count
                        + ", unit=" + unit + ']', -1);
            }
            if (b == last) {
                break;
            }
        }
        // a start a bucket; a group, the filled cell before and the one after, an int each, a cell
        layout.add((long) Long.BYTES * bucketCount + 3L * Integer.BYTES * bucketCount * keys);
        bucketStarts = new long[bucketCount];
        long start = first;
        for (int j = 0; j < bucketCount; j++) {
            bucketStarts[j] = start;
            if (j + 1 < bucketCount) {
                start = nextBucket(start);
            }
        }
        rows = bucketStarts.length * keys;
        cells = new int[rows];
        Arrays.fill(cells, -1);
        for (int g = 0; g < groups; g++) {
            if (groupBucket[g] != Vector.NULL_LONG) {
                final int j = Arrays.binarySearch(bucketStarts, groupBucket[g]);
                cells[j * keys + keyOfGroup[g]] = g;
            }
        }
        prevCell = new int[rows];
        nextCell = new int[rows];
        for (int k = 0; k < keys; k++) {
            int prev = -1;
            for (int j = 0; j < bucketStarts.length; j++) {
                final int cell = j * keys + k;
                prevCell[cell] = prev;
                if (cells[cell] >= 0) {
                    prev = cell;
                }
            }
            int next = -1;
            for (int j = bucketStarts.length - 1; j >= 0; j--) {
                final int cell = j * keys + k;
                nextCell[cell] = next;
                if (cells[cell] >= 0) {
                    next = cell;
                }
            }
        }
        linearValue = new Vector[fill.length];
        for (int a = 0; a < fill.length; a++) {
            if (fill[a] == Fill.LINEAR) {
                linearValue[a] = Vector.of(fields.get(tableTypes.size() + a).type(), 1);
            }
        }
    }

    private long nextBucket(final long bucket) {
        if (!nanosStride) {
            return AggBuckets.next(bucket, count, unit);
        }
        return AggBuckets.nextNanos(bucket, strideInUnit, count, unit);
    }

    private long outputTimestamp(final long bucket) {
        return nanos && !nanosStride ? Timestamps.nanosSaturated(bucket) : bucket;
    }

    private void writeCell(final int cell, final Page out, final int row) {
        final int bucket = cell / keys;
        final int key = cell % keys;
        out.columns[0].setLong(row, outputTimestamp(bucketStarts[bucket]));
        final int keyColumns = tableTypes.size() - 1;
        for (int k = 0; k < keyColumns; k++) {
            keyTable.write(key, k, out.columns[k + 1], row);
        }
        final int group = cells[cell];
        final int offset = keyColumns + 1;
        for (int a = 0; a < fill.length; a++) {
            final Vector column = out.columns[offset + a];
            if (group >= 0) {
                table.writeAggregate(group, a, column, row);
                continue;
            }
            switch (fill[a]) {
                case NULL -> column.setNull(row);
                case VALUE -> {
                    if (column.type.isTimestamp() || column.type == CdbType.LONG) {
                        column.setLong(row, fillLongs[a]);
                    } else if (column.type == CdbType.DOUBLE) {
                        column.setDouble(row, fillValues[a]);
                    } else {
                        column.setNull(row);
                    }
                }
                case PREV -> {
                    if (prevCell[cell] < 0) {
                        column.setNull(row);
                    } else {
                        table.writeAggregate(cells[prevCell[cell]], a, column, row);
                    }
                }
                case LINEAR -> writeLinear(cell, a, column, row);
            }
        }
    }

    private void writeGroup(final int group, final Page out, final int row) {
        final int columns = tableTypes.size();
        for (int k = 0; k < columns; k++) {
            table.writeKey(group, k, out.columns[k], row);
        }
        if (nanos && !nanosStride) {
            out.columns[0].setLong(row, outputTimestamp(out.columns[0].getLong(row)));
        }
        final int offset = columns;
        for (int a = 0; a < table.aggregates(); a++) {
            table.writeAggregate(group, a, out.columns[offset + a], row);
        }
    }

    private void writeLinear(final int cell, final int aggregate, final Vector column, final int row) {
        if (column.type.isText() || column.type.isVariable() || column.type == CdbType.BOOLEAN
                || column.type == CdbType.UUID) {
            column.setNull(row);
            return;
        }
        if (column.type.isTimestamp()) {
            column.setLong(row, linearTimestamp(cell, aggregate, linearValue[aggregate]));
            return;
        }
        final double value = linear(cell, aggregate, linearValue[aggregate]);
        if (Double.isNaN(value)) {
            column.setNull(row);
        } else if (column.type == CdbType.DOUBLE) {
            column.setDouble(row, value);
        } else {
            // a line past a long's range stops at its ends; Long.MIN_VALUE is NULL
            column.setLong(row, Math.max((long) value, Long.MIN_VALUE + 1L));
        }
    }

    private long linearTimestamp(final int cell, final int aggregate, final Vector value) {
        final int before = prevCell[cell];
        final int after = nextCell[cell];
        if (after >= 0) {
            final int first = before < 0 ? after : before;
            final int second = before < 0 ? nextCell[after] : after;
            return second < 0 ? Vector.NULL_LONG : timestampLine(cell, first, timestampValue(first, aggregate, value),
                    second, timestampValue(second, aggregate, value));
        }
        if (before < keys) {
            return Vector.NULL_LONG;
        }
        final int earlier = before - keys;
        final long y0 = cells[earlier] >= 0 ? timestampValue(earlier, aggregate, value)
                : prevCell[earlier] < 0 ? Vector.NULL_LONG : linearTimestamp(earlier, aggregate, value);
        return timestampLine(cell, earlier, y0, before, timestampValue(before, aggregate, value));
    }

    private long timestampValue(final int cell, final int aggregate, final Vector value) {
        table.writeAggregate(cells[cell], aggregate, value, 0);
        return value.getLong(0);
    }

    private long timestampLine(final int cell, final int c0, final long y0, final int c1, final long y1) {
        if (y0 == Vector.NULL_LONG || y1 == Vector.NULL_LONG || y0 == y1) {
            return y0 == y1 ? y0 : Vector.NULL_LONG;
        }
        final long x = bucketStarts[cell / keys];
        final long x0 = bucketStarts[c0 / keys];
        final long x1 = bucketStarts[c1 / keys];
        try {
            final long left = Math.multiplyExact(y0, Math.subtractExact(x1, x));
            final long right = Math.multiplyExact(y1, Math.subtractExact(x, x0));
            return Math.addExact(left, right) / Math.subtractExact(x1, x0);
        } catch (final ArithmeticException _) {
            // A weighted product can overflow long even when the interpolated instant fits.
            final BigInteger at = BigInteger.valueOf(x);
            final BigInteger start = BigInteger.valueOf(x0);
            final BigInteger end = BigInteger.valueOf(x1);
            final BigInteger result = BigInteger.valueOf(y0).multiply(end.subtract(at))
                    .add(BigInteger.valueOf(y1).multiply(at.subtract(start))).divide(end.subtract(start));
            // the clamp stops at Long.MIN_VALUE + 1: Long.MIN_VALUE is NULL
            return result.max(BigInteger.valueOf(Long.MIN_VALUE + 1L)).min(BigInteger.valueOf(Long.MAX_VALUE))
                    .longValue();
        }
    }

    /**
     * The value FILL(LINEAR) gives empty cell {@code cell}, NaN for NULL, as QuestDB fills it: between the key's
     * neighbours with data; before its first, along its first two; past its last, along its last and the bucket before
     * that, filled first when empty, so truncated there for a whole-number type, as QuestDB stores it. One cell with
     * data, or a neighbour whose value is NULL, gives NULL.
     */
    private double linear(final int cell, final int aggregate, final Vector y) {
        final int before = prevCell[cell];
        final int after = nextCell[cell];
        if (before >= 0 && after >= 0) {
            return line(cell, before, valueOf(before, aggregate, y), after, valueOf(after, aggregate, y));
        }
        if (after >= 0) {
            final int second = nextCell[after];
            return second < 0
                    ? Double.NaN
                    : line(cell, after, valueOf(after, aggregate, y), second, valueOf(second, aggregate, y));
        }
        if (before < keys) {
            return Double.NaN;
        }
        final int earlier = before - keys;
        double y0;
        if (cells[earlier] >= 0) {
            y0 = valueOf(earlier, aggregate, y);
        } else if (prevCell[earlier] < 0) {
            y0 = Double.NaN;
        } else {
            y0 = linear(earlier, aggregate, y);
            if (y.type != CdbType.DOUBLE && !Double.isNaN(y0)) {
                y0 = Math.max((long) y0, Long.MIN_VALUE + 1L);
            }
        }
        return line(cell, earlier, y0, before, valueOf(before, aggregate, y));
    }

    // QuestDB's interpolation, in double over the buckets' start times: a whole-number gap neither wraps nor rounds
    // toward its first value, and the cast of a value past a long's range saturates
    private double line(final int cell, final int c0, final double y0, final int c1, final double y1) {
        if (Double.isNaN(y0) || Double.isNaN(y1)) {
            return Double.NaN;
        }
        final long x = bucketStarts[cell / keys];
        final long x0 = bucketStarts[c0 / keys];
        final long x1 = bucketStarts[c1 / keys];
        if (nanosStride) {
            // Same-sign differences are exact in long, and opposite signs may span more than Long.MAX_VALUE.
            final double after = distance(x1, x);
            final double before = distance(x, x0);
            return (y0 * after + y1 * before) / distance(x1, x0);
        }
        return (y0 * (x1 - x) + y1 * (x - x0)) / (x1 - x0);
    }

    private static double distance(final long a, final long b) {
        return (a ^ b) >= 0 ? (double) (a - b) : (double) a - b;
    }

    // the aggregate of cell c, which has data, as a double; NaN for NULL
    private double valueOf(final int c, final int aggregate, final Vector y) {
        table.writeAggregate(cells[c], aggregate, y, 0);
        if (y.isNull(0)) {
            return Double.NaN;
        }
        return y.type == CdbType.DOUBLE ? y.getDouble(0) : y.getLong(0);
    }

    /**
     * One input's rows into one table: its own key functions and bucket vector, as a compiled function reuses its
     * output vector, so frames on several threads share nothing but the cursor's final fields.
     */
    private final class Accumulation {

        private final VectorFn[] keyFns;
        // the bucket, then the keys' vectors of the page being added
        private final Vector[] keysWithBucket;
        // whether a page's timestamps never fall, so a bucket's rows are found by its end
        private final boolean rising;
        private final int[] runStarts;
        private final AggTable table;
        // the bucket last computed, [bucketStart, bucketEnd): time-ordered rows reuse it with two comparisons in
        // place of a division per row (the gain not measured)
        private long bucketEnd;
        private long bucketStart;

        Accumulation(final AggTable table, final boolean rising) {
            this.table = table;
            this.rising = rising && strideInUnit > 0 && !nanosStride;
            runStarts = this.rising ? new int[Page.CAPACITY + 1] : null;
            final List<Bound> keys = spec.keys();
            keyFns = new VectorFn[keys.size()];
            for (int k = 0; k < keyFns.length; k++) {
                keyFns[k] = Functions.compile(keys.get(k), nowMicros);
            }
            keysWithBucket = new Vector[keyFns.length + 1];
            keysWithBucket[0] = Vector.of(CdbType.TIMESTAMP, Page.CAPACITY);
        }

        void add(final Page page) {
            final Vector buckets = keysWithBucket[0];
            final Vector timestamps = page.columns[timestampColumn];
            // NULL sorts first, so a page whose first timestamp is one takes the loop that looks at every row
            if (rising && page.size > 0 && timestamps.getLong(0) != Vector.NULL_LONG) {
                addRising(page, timestamps, buckets);
                return;
            }
            if (nanosStride) {
                for (int i = 0; i < page.size; i++) {
                    final long tsNanos = timestamps.getLong(i);
                    buckets.setLong(i, tsNanos == Vector.NULL_LONG
                            ? Vector.NULL_LONG : Timestamps.floorNanos(tsNanos, strideInUnit));
                }
            } else if (strideInUnit > 0) {
                for (int i = 0; i < page.size; i++) {
                    final long tsMicros = nanos ? Timestamps.microsFloor(timestamps.getLong(i)) : timestamps.getLong(i);
                    if (tsMicros == Vector.NULL_LONG) {
                        buckets.setLong(i, Vector.NULL_LONG);
                    } else {
                        if (tsMicros < bucketStart || tsMicros >= bucketEnd) {
                            bucketStart = Math.floorDiv(tsMicros, strideInUnit) * strideInUnit;
                            // Preserve the microsecond endpoint buckets. A wrapped boundary empties the cache range.
                            bucketEnd = bucketStart > tsMicros ? bucketStart : bucketStart + strideInUnit;
                        }
                        buckets.setLong(i, bucketStart);
                    }
                }
            } else {
                for (int i = 0; i < page.size; i++) {
                    final long tsMicros = nanos ? Timestamps.microsFloor(timestamps.getLong(i)) : timestamps.getLong(i);
                    buckets.setLong(i, tsMicros == Vector.NULL_LONG
                            ? Vector.NULL_LONG
                            : AggBuckets.floor(tsMicros, count, unit));
                }
            }
            for (int k = 0; k < keyFns.length; k++) {
                keysWithBucket[k + 1] = keyFns[k].eval(page);
            }
            table.add(page, keysWithBucket);
        }

        // the page's rows bucket by bucket: a bucket's last row is found by binary search, not by a look at every row
        private void addRising(final Page page, final Vector timestamps, final Vector buckets) {
            final int size = page.size;
            int runs = 0;
            int row = 0;
            while (row < size) {
                final long tsMicros = micros(timestamps, row);
                final long startMicros = Math.floorDiv(tsMicros, strideInUnit) * strideInUnit;
                final long endMicros = startMicros + strideInUnit;
                int next = row + 1;
                // at either end of the range of a long the bucket's start or end wraps, and each row is its own run
                if (startMicros <= tsMicros && endMicros > tsMicros) {
                    next = micros(timestamps, size - 1) < endMicros ? size
                            : firstFrom(timestamps, next, size, endMicros);
                }
                buckets.setLong(row, startMicros);
                for (int i = row + 1; i < next && keyFns.length > 0; i++) {
                    buckets.setLong(i, startMicros);
                }
                runStarts[runs++] = row;
                row = next;
            }
            if (keyFns.length == 0) {
                runStarts[runs] = size;
                table.addRuns(page, keysWithBucket, runStarts, runs);
                return;
            }
            for (int k = 0; k < keyFns.length; k++) {
                keysWithBucket[k + 1] = keyFns[k].eval(page);
            }
            table.add(page, keysWithBucket);
        }

        // the first of the rows [from, to) at or past endMicros, to when there is none
        private int firstFrom(final Vector timestamps, final int from, final int to, final long endMicros) {
            int low = from;
            int high = to;
            while (low < high) {
                final int mid = (low + high) >>> 1;
                if (micros(timestamps, mid) < endMicros) {
                    low = mid + 1;
                } else {
                    high = mid;
                }
            }
            return low;
        }

        private long micros(final Vector timestamps, final int row) {
            final long ts = timestamps.getLong(row);
            return nanos ? Timestamps.microsFloor(ts) : ts;
        }
    }

    /** How an empty bucket's aggregate is filled. */
    private enum Fill {
        NULL,
        PREV,
        LINEAR,
        VALUE
    }
}
