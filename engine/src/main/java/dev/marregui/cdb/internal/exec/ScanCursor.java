package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The rows of a table scan: the snapshot's rows with a designated timestamp in {@code [fromMicros, toMicros)}, a page
 * at a time, in time order, or in reverse with {@code newestFirst} (the newest partition first, each from its last row
 * to its first): exactly the time-order scan's rows in reverse, rows with equal timestamps included, terms or not.
 * Each partition's rows in range are found by binary search on the timestamp. With terms,
 * each chunk of up to {@link Page#CAPACITY} rows is selected term by term, each term after the first comparing only
 * the rows the earlier ones kept, and only the kept rows are read. A term keeps the rows it holds for and no NULL, and
 * a comparison with a constant is tested nowhere else. What is left of the condition is tested above the
 * scan or, given as a {@link ScanFilter.Selector}, in it after the terms. The
 * terms run in an order the cursor adapts as it goes, the one that keeps the smallest share of the rows first, a term
 * measured on whole chunks once it has run first, and each term that runs after another runs first on a chunk now and
 * then to be measured again; the rows kept are those every term keeps, so the order changes only
 * the cost, never the rows. A {@link RuntimeBound} of the operator above drops more rows, which that operator does not
 * need.
 * A page is filled across partition ends. The rows whose texts it has room for are found from the texts' lengths
 * ({@link PartitionReader#textBytes}) before any is copied.
 * Only the positions {@code reads} marks are read from the store (all when it is null); the others' values in a page
 * are left unset, as nothing above reads them ({@code plan.ColumnUse}).
 * The whole-scan cursor owns the reader and closes it after the last page, or on {@link #close()}; a frame's cursor
 * reads only that frame's rows, in the same order, and leaves the reader to its owner. {@link #borrow} refills one
 * page of the cursor's own instead of allocating one per call.
 * A frame's cursor made for buckets of time reads no timestamp of a page that lies inside a long bucket
 * ({@link FrameSource#openBuckets}), and leaves the sum of a column in place of its values where its reader wants no
 * more ({@link FrameSource#openSums}).
 */
final class ScanCursor implements Cursor {

    /**
     * A scan column index that reads no store column but each row's position, {@link LateReadCursor#position} of its
     * partition in the reader's snapshot and its row there, as a LONG.
     */
    static final int POSITION = -1;

    // chunks between two re-orderings of the terms: an insertion sort of a few terms per 8,192 rows, against 8,192
    // comparisons per term, and the shares, halved at each one, follow a change in the data within a few
    // re-orderings; not tuned
    private static final int REORDER_CHUNKS = 8;
    // chunks between two probes, each running one of the terms that run after another first, in turn: one chunk in
    // 64 in another order, against a term measured again within 64 chunks per term; not tuned
    private static final int PROBE_CHUNKS = 64;
    // a bucket's end is searched for where this many rows take less time than a bucket: the search reads some 18
    // timestamps, each likely out of the processor's cache, against the 8,192 it saves; not tuned
    private static final int BUCKET_ROWS = 8 * Page.CAPACITY;
    // two terms are counted together where each keeps one row in this many or more: a term that keeps fewer leaves the
    // other column nearly unread. On an M2 Max the two ways are level where one term keeps 5 %, and to count took 1.7
    // times as long where it keeps 0.1 %; not tuned between
    private static final int MANY_SHARE = 32;
    // chunks counted together before one is selected term by term again, which tells whether both still keep many: one
    // chunk in 16 the slower way, against at most 15 after one has become rare; not tuned
    private static final int COUNTED_CHUNKS = 15;

    private final List<Field> fields;
    private final int[] columns;
    private final CdbType[] types;
    /** The positions read from the store, ascending. */
    private final int[] live;
    // the store columns of the live VARCHAR and JSON positions: a SYMBOL is read as its key and takes no text bytes
    private final int[] textColumns;
    // the positions read, as a mask for the pages this cursor fills; null for all
    private final boolean[] reads;
    private final List<PartitionReader> partitions;
    private final long[] starts;
    private final long[] ends;
    private final Plan.ScanTerm[] terms;
    // chooses among the rows the terms keep; null for none
    private final ScanFilter.Selector selector;
    // the bounds the operator above puts on the scan's position boundPosition as it runs; null for none
    private final RuntimeBound bound;
    private final int boundPosition;
    private final boolean newestFirst;
    private final boolean ownsReader;
    // whether the rows kept of many chunks are read together: each is likely out of the processor's cache, which
    // fetches several at once when one loop asks for them
    private final boolean gathersChunks;
    // the position of the timestamp whose buckets the reader wants, -1 for none, and one of its values
    private final int bucketPosition;
    private final Vector bucketTime;
    private final long strideMicros;
    // the positions of which a full page of one bucket, or any full page without buckets, needs the sum alone; null for
    // none. One is cleared once a sum is not finite, as where there is one NULL there are often more
    private final boolean[] sums;
    // the two terms, which are counted together while both are seen to keep many rows, when the scan reads no column
    // and has these two alone; else null
    private final PartitionReader.NumberTerm[] counted;
    private final int[] sel;
    // the indexes of terms in the order they run, most selective first
    private final int[] order;
    // per term, the rows offered to it and the rows it kept while it ran after another, halved at each re-ordering so
    // recent chunks weigh most
    private final long[] offered;
    private final long[] keptRows;
    // per term, the same while it ran first, over whole chunks; halved at each re-ordering while it runs first, and at
    // each probe of it while it runs after another
    private final long[] firstOffered;
    private final long[] firstKept;
    // per term, its kept share, scratch of reorder
    private final double[] share;
    // the rows of the chunk sel keeps, for a gather
    private final long[] rows;
    // per range, its partition's index in the reader's snapshot
    private final int[] partitionIndexes;
    private TableReader reader;
    private Page scratch;
    // the page borrow lends, refilled on each call
    private Page lent;
    private int partition;
    private long lo;
    private long hi;
    // the chunk selected last, while rows of it that sel holds are not yet taken: its first row, its count of rows,
    // and the rows in sel not taken, from open, 0 when a new chunk is selected next
    private long chunk;
    private int chunkRows;
    private int open;
    private int left;
    // the chunks selected since the last re-ordering
    private int chunks;
    // the chunks from here on whose two terms are counted together
    private int toCount;
    // the chunks selected since the last probe
    private int sinceProbe;
    // the place in order of the term the next probe runs first, from 1
    private int probe = 1;
    // the rows from lo to bucketEnd are in the bucket of bucketTime; not above lo when that is not known
    private long bucketEnd;
    // false once the frame's buckets are found too short to search for, or to have no end
    private boolean searchesBuckets;

    ScanCursor(final Plan.Scan scan, final TableReader reader) {
        this(scan, reader, null);
    }

    ScanCursor(final Plan.Scan scan, final TableReader reader, final boolean[] reads) {
        this(scan, reader, reads, null, null, true, null, -1, -1, 0L, null);
    }

    /** The rows of {@code frame} alone, in scan order; the cursor does not close {@code reader}. */
    ScanCursor(final Plan.Scan scan, final TableReader reader, final boolean[] reads, final Frames.Frame frame) {
        this(scan, reader, reads, frame, null, null, -1);
    }

    /**
     * The rows of {@code frame} that {@code selector} keeps, null for all, but some that {@code bound}, null for none,
     * rules out by scan position {@code at}.
     */
    ScanCursor(
            final Plan.Scan scan,
            final TableReader reader,
            final boolean[] reads,
            final Frames.Frame frame,
            final ScanFilter.Selector selector,
            final RuntimeBound bound,
            final int at
    ) {
        this(scan, reader, reads, frame, selector, false, bound, at, -1, 0L, null);
    }

    /**
     * The rows of {@code frame}, as {@link FrameSource#openBuckets} gives them for the timestamp at {@code at}, -1 for
     * no buckets, and the columns {@code sums} marks, null for none; for a scan without terms.
     */
    ScanCursor(
            final Plan.Scan scan,
            final TableReader reader,
            final boolean[] reads,
            final Frames.Frame frame,
            final int at,
            final long strideMicros,
            final boolean[] sums
    ) {
        this(scan, reader, reads, frame, null, false, null, -1, at, strideMicros, sums);
    }

    // frame null: every partition's rows in range
    private ScanCursor(
            final Plan.Scan scan,
            final TableReader reader,
            final boolean[] reads,
            final Frames.Frame frame,
            final ScanFilter.Selector selector,
            final boolean ownsReader,
            final RuntimeBound bound,
            final int boundPosition,
            final int bucketPosition,
            final long strideMicros,
            final boolean[] sums
    ) {
        this.sums = sums == null || scan.newestFirst() ? null : sums.clone();
        this.bucketPosition = bucketPosition;
        this.strideMicros = strideMicros;
        this.selector = selector;
        this.bound = bound;
        this.boundPosition = boundPosition;
        this.reader = reader;
        this.ownsReader = ownsReader;
        this.reads = reads == null ? null : reads.clone();
        try {
            fields = scan.fields();
            columns = scan.columns().clone();
            types = new CdbType[columns.length];
            int liveCount = 0;
            for (int i = 0; i < columns.length; i++) {
                types[i] = fields.get(i).type();
                liveCount += reads == null || reads[i] ? 1 : 0;
            }
            live = new int[liveCount];
            for (int i = 0, k = 0; i < columns.length; i++) {
                if (reads == null || reads[i]) {
                    live[k++] = i;
                }
            }
            textColumns = textColumns(columns, types, live);
            bucketTime = bucketPosition < 0 ? null : Vector.of(types[bucketPosition], 1);
            searchesBuckets = bucketPosition >= 0;
            terms = scan.terms().toArray(new Plan.ScanTerm[0]);
            newestFirst = scan.newestFirst();
            final boolean selects = terms.length > 0 || selector != null || bound != null;
            sel = selects ? new int[Page.CAPACITY] : null;
            gathersChunks = selects && selector == null && textColumns.length == 0 && !newestFirst;
            counted = gathersChunks && live.length == 0 && bound == null ? numberTerms(terms, columns, types) : null;
            order = new int[terms.length];
            // equalities first, each group as written: a first guess, as an equality most often keeps fewer rows than
            // a range or an inequality, which the re-orderings correct. Each frame's cursor starts from it, and a
            // frame that starts in an order it then leaves slows a query's first run, before the JIT has compiled
            // the kernels, by more than its chunks in that order cost
            int placed = 0;
            for (int t = 0; t < order.length; t++) {
                if (terms[t].op() == Compare.EQ) {
                    order[placed++] = t;
                }
            }
            for (int t = 0; t < order.length; t++) {
                if (terms[t].op() != Compare.EQ) {
                    order[placed++] = t;
                }
            }
            offered = new long[terms.length];
            keptRows = new long[terms.length];
            firstOffered = new long[terms.length];
            firstKept = new long[terms.length];
            share = new double[terms.length];
            rows = selects ? new long[Page.CAPACITY] : null;
            final List<Frames.Frame> ranges;
            if (frame != null) {
                ranges = frame.fromRow() < frame.toRow() ? List.of(frame) : List.of();
            } else {
                final List<Frames.Frame> all = Frames.ranges(scan, reader);
                ranges = newestFirst ? all.reversed() : all;
            }
            final List<PartitionReader> snapshot = reader.partitions();
            final List<PartitionReader> kept = new ArrayList<>(ranges.size());
            starts = new long[ranges.size()];
            ends = new long[ranges.size()];
            partitionIndexes = new int[ranges.size()];
            for (int i = 0; i < starts.length; i++) {
                final Frames.Frame range = ranges.get(i);
                kept.add(snapshot.get(range.partition()));
                starts[i] = range.fromRow();
                ends[i] = range.toRow();
                partitionIndexes[i] = range.partition();
            }
            partitions = kept;
            enter();
        } catch (final RuntimeException | Error e) {
            Rows.closeAfter(e, this::close);
            throw e;
        }
    }

    @Override
    public List<Field> fields() {
        return fields;
    }

    @Override
    public Page next() {
        return fill(null);
    }

    /** {@link #next}'s rows in the cursor's own page, refilled on each call. */
    @Override
    public Page borrow() {
        if (reader == null) {
            return null;
        }
        lent = Page.relend(lent, fields, reads);
        return fill(lent);
    }

    // the next page's rows into out, empty, or into a new page when out is null
    private Page fill(final Page given) {
        if (reader == null) {
            return null;
        }
        Page out = given;
        while (partition < starts.length) {
            if (lo >= hi) {
                partition++;
                enter();
                continue;
            }
            if (out == null) {
                out = Page.allocate(fields);
            }
            final PartitionReader p = partitions.get(partition);
            if (gathersChunks) {
                gatherChunks(p, out);
                if (out.isFull()) {
                    return out;
                }
                continue;
            }
            final Page dst = out.size == 0 ? out : scratch();
            if (dst != out) {
                dst.clear();
            }
            final int room = Page.CAPACITY - out.size;
            final long textRoom = textColumns.length == 0 ? Page.TEXT_BYTES : out.textRoom();
            final int n;
            try {
                n = sel == null ? readAll(p, room, textRoom, dst) : readSelected(p, room, textRoom, dst);
            } catch (final CdbException e) {
                // the rows before the one the selector fails for come first: the next call fails for it again
                if (e.isOutOfRange() && out.size > 0) {
                    return out;
                }
                throw e;
            }
            if (dst != out) {
                for (final int c : live) {
                    Rows.copyRange(dst.columns[c], 0, out.columns[c], out.size, n);
                }
            }
            if (newestFirst) {
                for (final int c : live) {
                    out.columns[c].reverse(out.size, n);
                }
            }
            out.size += n;
            if (out.isFull()) {
                return out;
            }
        }
        close();
        return out == null || out.size == 0 ? null : out;
    }

    @Override
    public void close() {
        final TableReader r = reader;
        reader = null;
        scratch = null;
        lent = null;
        if (r != null && ownsReader) {
            r.close();
        }
    }

    /** The row bounds of the current partition, when there is one. */
    private void enter() {
        if (partition < starts.length) {
            lo = starts[partition];
            hi = ends[partition];
            // each partition's columns are first met one after the other, so a damaged file is refused as it always was
            toCount = 0;
        }
    }

    private Page scratch() {
        if (scratch == null) {
            scratch = Page.allocateFull(fields, reads);
        }
        return scratch;
    }

    /**
     * Up to {@code room} rows from the end the scan reads from, the last of them the one whose texts use up
     * {@code textRoom}, every one of them, into {@code dst} from 0.
     */
    private int readAll(final PartitionReader p, final int room, final long textRoom, final Page dst) {
        if (searchesBuckets && lo >= bucketEnd) {
            bucketEnd = bucketEnd(p);
        }
        final int most = (int) Math.min(room, hi - lo);
        final int n = fitting(p, newestFirst ? hi - most : lo, most, textRoom);
        final long from = newestFirst ? hi - n : lo;
        read(p, from, n, dst);
        if (newestFirst) {
            hi -= n;
        } else {
            lo += n;
        }
        return n;
    }

    /**
     * The rows of the next chunk that every term may keep, at most {@code room} of them, the last one that whose texts
     * use up {@code textRoom}, into {@code dst} from 0; the rows of the chunk past the last one taken stay selected for
     * the next call, so a chunk is selected once.
     */
    private int readSelected(final PartitionReader p, final int room, final long textRoom, final Page dst) {
        if (left == 0) {
            left = selectChunk(p);
            open = 0;
        }
        final int taken = fittingSelected(p, Math.min(left, room), textRoom);
        final int first = newestFirst ? open + left - taken : open;
        left -= taken;
        if (!newestFirst) {
            open += taken;
        }
        if (left == 0) {
            // the scan is past the chunk only once its last row is taken: fill reads lo and hi to tell the end
            if (newestFirst) {
                hi = chunk;
            } else {
                lo = chunk + chunkRows;
            }
        }
        if (taken == chunkRows) {
            read(p, chunk, taken, dst);
        } else if (taken > 0 && live.length > 0) {
            gather(p, first, taken, dst);
        }
        return taken;
    }

    /**
     * Selects the next chunk; returns how many of its rows are kept. Where the selector fails for a row whose value
     * leaves its range, the chunk is a part that ends before it, or that row alone, for which this fails. Where the
     * terms are {@link #counted}, {@link #sel} may hold nothing of the chunk.
     */
    private int selectChunk(final PartitionReader p) {
        chunkRows = (int) Math.min(Page.CAPACITY, hi - lo);
        if (toCount > 0) {
            toCount--;
            final int kept = p.countBoth(counted[0], counted[1], lo, chunkRows);
            if (kept != PartitionReader.NOT_COUNTED) {
                chunk = lo;
                return kept;
            }
        }
        while (true) {
            chunk = newestFirst ? hi - chunkRows : lo;
            try {
                return select(p, chunk, chunkRows);
            } catch (final CdbException e) {
                if (!e.isOutOfRange() || chunkRows == 1) {
                    throw e;
                }
                chunkRows >>= 1;
            }
        }
    }

    /**
     * The end of the rows from {@link #lo} on that are in one bucket, whose time it leaves in {@link #bucketTime}; 0
     * when the frame's buckets are not searched for.
     */
    private long bucketEnd(final PartitionReader p) {
        final int column = columns[bucketPosition];
        final boolean nanos = types[bucketPosition] == CdbType.TIMESTAMP_NS;
        final long farMicros = micros(p, column, Math.min(lo + BUCKET_ROWS, hi) - 1L, nanos);
        final long tsMicros = micros(p, column, lo, nanos);
        final long startMicros = Math.floorDiv(tsMicros, strideMicros) * strideMicros;
        final long endMicros = startMicros + strideMicros;
        final long endInUnit = nanos ? endMicros * 1_000L : endMicros;
        // a NULL has no bucket, and at either end of the range of a long a bucket's start or end wraps
        final boolean ends = !bucketTime.isNull(0) && startMicros <= tsMicros && endMicros > tsMicros
                && (!nanos || endInUnit / 1_000L == endMicros);
        // the rows are in time order, so a span below 0 is one past the range of a long
        final long spanMicros = farMicros - tsMicros;
        if (!ends || spanMicros < 0L || spanMicros > strideMicros) {
            searchesBuckets = false;
            return 0L;
        }
        return Math.min(hi, p.rowAtOrAfter(column, endInUnit));
    }

    // the time of row, left as it is stored in bucketTime
    private long micros(final PartitionReader p, final int column, final long row, final boolean nanos) {
        p.read(column, row, 1, bucketTime, 0);
        final long tsInUnit = bucketTime.getLong(0);
        return nanos ? Timestamps.microsFloor(tsInUnit) : tsInUnit;
    }

    /** The indexes of the scan's terms in the order the cursor runs them now. */
    @TestOnly
    int[] termOrder() {
        return order.clone();
    }

    /**
     * The offsets from {@code from} that every term keeps, ascending, in {@link #sel}; returns their count. Each term
     * in {@link #order} refines what the earlier ones kept, the first the whole chunk, except on a probe, where the
     * term at {@link #probe} runs first and the others follow in order. As every term runs first on some chunks and
     * after another on the others, the whole-chunk and the refining paths of its kernel both run in any order, so a
     * new order runs code an earlier one has already run. Once no row is left, a VARCHAR or JSON term still checks
     * the chunk's stored text offsets, so a corrupt chunk is refused in any order. The operator's bounds run before
     * every term, so the terms' shares are of the rows the bounds left.
     */
    private int select(final PartitionReader p, final long from, final int n) {
        final int lead = order.length > 1 && ++sinceProbe == PROBE_CHUNKS ? nextProbe() : 0;
        // a count of n offers the whole chunk: the first term writes sel, which holds nothing of this chunk yet
        int count = bound == null ? n : bound.refine(p, columns[boundPosition], from, n, sel);
        if (count < n) {
            // the rows the bounds drop are read by no one else, so a damaged text among them is refused here
            for (final int column : textColumns) {
                p.checkText(column, from, n);
            }
        }
        if (order.length == 0) {
            return choose(p, from, n, PartitionReader.keepAll(sel, n, count));
        }
        boolean many = true;
        for (int k = 0; k < order.length; k++) {
            final int t = order[k == 0 ? lead : k <= lead ? k - 1 : k];
            if (count == 0) {
                final CdbType type = types[terms[t].column()];
                if (Rows.isLongText(type)) {
                    p.checkText(columns[terms[t].column()], from, n);
                }
                continue;
            }
            final int kept = refineTerm(p, terms[t], from, n, count);
            many &= (long) kept * MANY_SHARE >= count;
            if (k == 0) {
                if (lead > 0) {
                    firstOffered[t] >>= 1;
                    firstKept[t] >>= 1;
                }
                firstOffered[t] += count;
                firstKept[t] += kept;
            } else {
                note(t, count, kept);
            }
            count = kept;
        }
        if (order.length > 1 && ++chunks == REORDER_CHUNKS) {
            reorder();
        }
        if (counted != null && many && count > 0) {
            toCount = COUNTED_CHUNKS;
        }
        return choose(p, from, n, count);
    }

    private int choose(final PartitionReader p, final long from, final int n, final int count) {
        if (selector == null || count == 0) {
            return count;
        }
        // the rows the selector drops are read by no one else, so a damaged value among those it is given is refused
        // here
        for (final int c : live) {
            if (types[c].isText() || types[c].isVariable()) {
                p.checkRows(columns[c], from, sel, count);
            }
        }
        return selector.select(p, from, n, sel, count);
    }

    // the place in order of the term this probe runs first; moves the next probe to the place after it
    private int nextProbe() {
        sinceProbe = 0;
        final int place = probe;
        probe = place + 1 == order.length ? 1 : place + 1;
        return place;
    }

    private void note(final int term, final int rowsOffered, final int rowsKept) {
        offered[term] += rowsOffered;
        keptRows[term] += rowsKept;
    }

    /**
     * Sorts {@link #order} by the share of the rows each term keeps, smallest first, ties in their current order; then
     * halves the counts. A term that has run first, in the first place or on a probe, is ranked by the share of whole
     * chunks it kept then, on the same base as the others'; one that never has, by the share it kept of the rows the
     * earlier terms kept, or last if it was offered none since the counts last decayed to zero. Ranked on survivors
     * alone, two terms that rarely keep a row together would each look the more selective behind the other, and swap
     * at every re-ordering.
     */
    private void reorder() {
        chunks = 0;
        final int first = order[0];
        for (int t = 0; t < terms.length; t++) {
            if (firstOffered[t] > 0L) {
                share[t] = (double) firstKept[t] / firstOffered[t];
            } else {
                share[t] = offered[t] == 0L ? 1.0 : (double) keptRows[t] / offered[t];
            }
            offered[t] >>= 1;
            keptRows[t] >>= 1;
        }
        // the first term's whole-chunk counts grow on every chunk, so they decay here; a probed term's at its probe
        firstOffered[first] >>= 1;
        firstKept[first] >>= 1;
        for (int i = 1; i < order.length; i++) {
            final int t = order[i];
            int j = i - 1;
            while (j >= 0 && share[order[j]] > share[t]) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = t;
        }
    }

    // n, the chunk's rows: a text term checks the stored form of all of them, as its select would
    private int refineTerm(
            final PartitionReader p,
            final Plan.ScanTerm term,
            final long from,
            final int n,
            final int count
    ) {
        final int column = columns[term.column()];
        return switch (types[term.column()]) {
            case LONG, TIMESTAMP, TIMESTAMP_NS ->
                    p.refineLong(column, from, n, sel, count, term.op(), term.longValue(), false);
            case DOUBLE -> p.refineDouble(column, from, n, sel, count, term.op(), term.doubleValue(), false);
            case SYMBOL, VARCHAR, JSON -> p.refineText(column, from, n, sel, count, term.op(), term.textValue());
            case UUID -> p.refineUuid(column, from, n, sel, count, term.longValue(), term.lowValue());
            case BOOLEAN -> PartitionReader.keepAll(sel, n, count);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("filter by", types[term.column()], -1);
        };
    }

    // how many of the n rows from from, taken from the end the scan reads from, use up textRoom; n when all leave some
    private int fitting(final PartitionReader p, final long from, final int n, final long textRoom) {
        if (textBytes(p, from, n) < textRoom) {
            return n;
        }
        int low = 1;
        int high = n;
        while (low < high) {
            final int mid = (low + high) >>> 1;
            if (textBytes(p, newestFirst ? from + n - mid : from, mid) < textRoom) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        return high;
    }

    // fitting of the first most of the rows sel holds of the chunk that are not taken
    private int fittingSelected(final PartitionReader p, final int most, final long textRoom) {
        if (most == 0 || textBytes(p, chunk, chunkRows) < textRoom) {
            return most;
        }
        long bytes = 0L;
        int taken = 0;
        while (taken < most && bytes < textRoom) {
            bytes += textBytes(p, chunk + sel[newestFirst ? open + left - 1 - taken : open + taken], 1);
            taken++;
        }
        return taken;
    }

    private long textBytes(final PartitionReader p, final long from, final int n) {
        long bytes = 0L;
        for (final int column : textColumns) {
            bytes += p.textBytes(column, from, n);
        }
        return bytes;
    }

    // terms, when they are two and each compares a number; else null
    private static PartitionReader.NumberTerm[] numberTerms(
            final Plan.ScanTerm[] terms,
            final int[] columns,
            final CdbType[] types
    ) {
        if (terms.length != 2) {
            return null;
        }
        final PartitionReader.NumberTerm[] numbers = new PartitionReader.NumberTerm[2];
        for (int t = 0; t < numbers.length; t++) {
            final Plan.ScanTerm term = terms[t];
            final CdbType type = types[term.column()];
            if (type != CdbType.DOUBLE && type != CdbType.LONG && !type.isTimestamp()) {
                return null;
            }
            final boolean doubles = type == CdbType.DOUBLE;
            numbers[t] = new PartitionReader.NumberTerm(columns[term.column()], doubles, term.op(),
                    doubles ? 0L : term.longValue(), doubles ? term.doubleValue() : 0.0);
        }
        return numbers;
    }

    private static int[] textColumns(final int[] columns, final CdbType[] types, final int[] live) {
        final int[] found = new int[live.length];
        int count = 0;
        for (final int c : live) {
            if (Rows.isLongText(types[c])) {
                found[count++] = columns[c];
            }
        }
        return Arrays.copyOf(found, count);
    }

    private void read(final PartitionReader p, final long from, final int n, final Page dst) {
        final boolean summed = sums != null && n == Page.CAPACITY && (bucketPosition < 0 || from + n <= bucketEnd);
        for (final int c : live) {
            final Vector v = dst.columns[c];
            if (summed && sums[c]) {
                final double sum = p.sum(columns[c], from, n);
                if (Double.isFinite(sum)) {
                    v.setSum(n, sum);
                    continue;
                }
                sums[c] = false;
            }
            if (c == bucketPosition && from + n <= bucketEnd) {
                v.setLong(0, bucketTime.getLong(0));
                v.setLong(n - 1, bucketTime.getLong(0));
            } else if (selector != null && selector.holds(c)) {
                selector.copy(c, 0, n, v);
            } else if (columns[c] == POSITION) {
                for (int i = 0; i < n; i++) {
                    v.setLong(i, LateReadCursor.position(partitionIndexes[partition], from + i));
                }
            } else {
                if (Rows.isLongText(types[c])) {
                    v.makeTextRoom(p.textBytes(columns[c], from, n));
                }
                p.read(columns[c], from, n, v, 0);
            }
        }
    }

    // the rows the terms keep of the partition's next chunks, as many as out has room for, after those it holds
    private void gatherChunks(final PartitionReader p, final Page out) {
        final int room = Page.CAPACITY - out.size;
        int count = 0;
        while (count < room && lo < hi) {
            if (left == 0) {
                try {
                    left = selectChunk(p);
                } catch (final RuntimeException e) {
                    // a damaged value among the rows kept before this chunk is the one to report
                    fetchKept(p, out, count);
                    throw e;
                }
                open = 0;
            }
            final int taken = Math.min(left, room - count);
            final boolean whole = taken == chunkRows && count == 0 && out.size == 0;
            if (whole) {
                read(p, chunk, taken, out);
            } else if (live.length > 0) {
                for (int i = 0; i < taken; i++) {
                    rows[count + i] = chunk + sel[open + i];
                }
            }
            open += taken;
            left -= taken;
            if (left == 0) {
                // the scan is past the chunk only once its last row is taken: fill reads lo and hi to tell the end
                lo = chunk + chunkRows;
            }
            if (whole) {
                out.size = taken;
                return;
            }
            count += taken;
        }
        fetchKept(p, out, count);
        out.size += count;
    }

    // the first count of rows, after those out holds. Where one is damaged, the rows are read again chunk by chunk, so
    // that of several the error names the one a read of each chunk by itself meets first
    private void fetchKept(final PartitionReader p, final Page out, final int count) {
        if (count == 0) {
            return;
        }
        try {
            fetchKept(p, out, 0, count);
        } catch (final RuntimeException e) {
            int from = 0;
            while (from < count) {
                final long chunkOfRow = (rows[from] - starts[partition]) / Page.CAPACITY;
                int to = from + 1;
                while (to < count && (rows[to] - starts[partition]) / Page.CAPACITY == chunkOfRow) {
                    to++;
                }
                fetchKept(p, out, from, to);
                from = to;
            }
            throw e;
        }
    }

    private void fetchKept(final PartitionReader p, final Page out, final int from, final int to) {
        for (final int c : live) {
            final Vector v = out.columns[c];
            if (columns[c] == POSITION) {
                for (int i = from; i < to; i++) {
                    v.setLong(out.size + i, LateReadCursor.position(partitionIndexes[partition], rows[i]));
                }
            } else {
                p.fetch(columns[c], rows, from, to - from, v, out.size + from);
            }
        }
    }

    // the count rows of the chunk that sel holds from first
    private void gather(final PartitionReader p, final int first, final int count, final Page dst) {
        for (int i = 0; i < count; i++) {
            rows[i] = chunk + sel[first + i];
        }
        for (final int c : live) {
            final Vector v = dst.columns[c];
            if (selector != null && selector.holds(c)) {
                selector.copy(c, first, count, v);
            } else if (columns[c] == POSITION) {
                for (int i = 0; i < count; i++) {
                    v.setLong(i, LateReadCursor.position(partitionIndexes[partition], rows[i]));
                }
            } else {
                // the rows' lengths are summed only where they matter: a chunk of short texts is one small array
                if (Rows.isLongText(types[c]) && p.textBytes(columns[c], chunk, chunkRows) >= Page.TEXT_BYTES) {
                    long bytes = 0L;
                    for (int i = 0; i < count; i++) {
                        bytes += p.textBytes(columns[c], rows[i], 1);
                    }
                    v.makeTextRoom(bytes);
                }
                p.fetch(columns[c], rows, 0, count, v, 0);
            }
        }
    }

}
