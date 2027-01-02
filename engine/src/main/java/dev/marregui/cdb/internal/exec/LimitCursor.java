package dev.marregui.cdb.internal.exec;

import java.util.ArrayDeque;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;

/**
 * Rows [lo, hi) of the input; negative bounds count from the end, as QuestDB's {@code LIMIT} does: {@code LIMIT n} is
 * {@code (0, n)}, {@code LIMIT -n} is {@code (-n, 0)} (the last n rows; a {@code hi} of 0 after a negative {@code lo}
 * is the end), {@code LIMIT a, b} with {@code a > b} and both bounds non-negative or both negative is {@code (b, a)},
 * {@code LIMIT a, -b} ends b rows before the end, and a negative {@code lo} with a positive {@code hi} is refused.
 * With non-negative bounds the input is pulled only until row {@code hi} and closed as soon as the page holding it is
 * pulled; otherwise it is read to its end. A negative {@code lo} keeps the pages of the last rows it names. A
 * negative {@code hi} after a {@code lo} from the start keeps a page only until that many rows have followed it, so
 * the rows come out while the input is read. With non-negative bounds the rows before one with a value out of its
 * type's range come first, and the error when the next is asked for; bounds from the end ask for every row.
 */
final class LimitCursor implements Cursor {

    private final Cursor child;
    private final RangedInput input;
    private final RowsPacker packer;
    private final boolean fromEnd;
    /** The rows to keep from the end while reading, for a negative {@code lo}; 0 otherwise. */
    private final long tail;
    /** The rows left out at the end, for a negative {@code hi} after a {@code lo} from the start; 0 otherwise. */
    private final long leftOut;
    private final ArrayDeque<Page> held = new ArrayDeque<>();
    // the rows of the pages in held
    private long heldRows;
    // the bytes of the pages in held
    private final QueryMemory.Holding holding = QueryMemory.hold();
    private long lo;
    private long hi;
    private boolean resolved;
    private boolean drained;
    /** The input row index of the first row of the next page to slice. */
    private long base;
    private Page slicing;
    private int sliceFrom;
    private int sliceTo;

    LimitCursor(final Cursor child, final long lo, final long hi) {
        this.child = child;
        input = new RangedInput(child);
        packer = new RowsPacker(child.fields());
        if (lo < 0 && hi > 0) {
            child.close();
            throw new CdbException("cannot LIMIT from a negative to a positive bound [lo=" + lo + ", hi=" + hi + "]",
                    -1);
        }
        long a = lo;
        long b = hi;
        if (a > b && (b >= 0 || a < 0)) {
            a = hi;
            b = lo;
        }
        fromEnd = a < 0 || b < 0;
        tail = a < 0 ? fromTheEnd(a) : 0;
        leftOut = a >= 0 && b < 0 ? fromTheEnd(b) : 0;
        this.lo = a;
        // where the window ends is known at the input's end; a page handed out before it is wholly inside
        this.hi = leftOut > 0 ? Long.MAX_VALUE : b;
        resolved = tail == 0;
    }

    /**
     * LIMIT over {@code source}'s frames: their pages in frame order through an {@link ExchangeCursor}, which runs the
     * frames ahead of the one read on the pool within its bounded window. With non-negative bounds the exchange is
     * closed as soon as the page holding row {@code hi} is pulled, so no later frame is started; bounds from the end
     * read every frame, holding what the serial operator holds. A limit that {@link #stopsWithinAPage} reads its
     * frames in turn. The answer is the serial operator's, the same bits
     * whatever the pool's size. Owns and closes the source.
     */
    static Cursor parallel(final FrameSource source, final long lo, final long hi) {
        return new LimitCursor(stopsWithinAPage(source.segment(), lo, hi)
                ? ExchangeCursor.inTurn(source) : new ExchangeCursor(source), lo, hi);
    }

    /**
     * True when the rows up to {@code hi} of segment {@code plan} are the first of its scan and a page holds them: the
     * workers would each read a whole frame for them.
     */
    static boolean stopsWithinAPage(final Plan plan, final long lo, final long hi) {
        return lo >= 0 && hi >= 0 && Math.max(lo, hi) <= Page.CAPACITY && FrameSource.keepsEveryRow(plan);
    }

    @Override
    public List<Field> fields() {
        return child.fields();
    }

    @Override
    public Page next() {
        if (!resolved) {
            readAll();
        }
        while (true) {
            if (slicing != null) {
                final Page in = slicing;
                if (sliceFrom == 0 && sliceTo == in.size && in.isFull() && packer.isEmpty()) {
                    slicing = null;
                    return in;
                }
                sliceFrom += packer.append(sliceFrom, sliceTo - sliceFrom);
                if (sliceFrom == sliceTo) {
                    slicing = null;
                }
                final Page full = packer.full();
                if (full != null) {
                    return full;
                }
                continue;
            }
            final Page in = source();
            if (in == null) {
                return input.end(packer.flush());
            }
            final long start = base;
            base += in.size;
            if (!fromEnd && base >= hi) {
                // the window ends in this page: close the input now, not at the next call, so its work stops here
                finishInput();
            }
            final long from = Math.max(lo, start);
            final long to = Math.min(hi, base);
            if (from < to) {
                slicing = in;
                sliceFrom = (int) (from - start);
                sliceTo = (int) (to - start);
                if (packer.read(in)) {
                    return packer.full();
                }
            }
        }
    }

    @Override
    public void close() {
        held.clear();
        holding.release();
        slicing = null;
        child.close();
    }

    // the rows a negative bound names; Long.MIN_VALUE, which has no positive, names more than any input has
    private static long fromTheEnd(final long bound) {
        return bound == Long.MIN_VALUE ? Long.MAX_VALUE : -bound;
    }

    /** The next page to slice, or null once no later page can reach the window. */
    private Page source() {
        if (fromEnd) {
            if (leftOut > 0 && !drained) {
                readBehind();
            }
            final Page in = held.poll();
            if (in != null) {
                heldRows -= in.size;
                holding.add(-in.heapBytes());
            }
            return in;
        }
        if (drained || base >= hi) {
            finishInput();
            return null;
        }
        final Page in = input.next();
        if (in == null) {
            finishInput();
        }
        return in;
    }

    /** Reads until {@code leftOut} rows follow the first page held, or to the end, which resolves {@code hi}. */
    private void readBehind() {
        while (held.isEmpty() || heldRows - held.peek().size < leftOut) {
            final Page in = child.next();
            if (in == null) {
                finishInput();
                hi = Math.max(0, base + heldRows - leftOut);
                return;
            }
            if (held.isEmpty() && base + in.size <= lo) {
                base += in.size;
                continue;
            }
            final Page own = in.trimmed();
            holding.add(own.heapBytes());
            held.add(own);
            heldRows += own.size;
        }
    }

    /** Reads the whole input for a negative {@code lo}, then resolves the bounds to absolute rows. */
    private void readAll() {
        long dropped = 0;
        long total = 0;
        Page in;
        while ((in = child.next()) != null) {
            final Page own = in.trimmed();
            holding.add(own.heapBytes());
            held.add(own);
            total += in.size;
            while (!held.isEmpty()) {
                final int first = held.peek().size;
                if (total - dropped - first < tail) {
                    break;
                }
                holding.add(-held.poll().heapBytes());
                dropped += first;
            }
        }
        finishInput();
        lo = Math.max(0, total + lo);
        hi = hi < 0 ? Math.max(0, total + hi) : total;
        base = dropped;
        heldRows = total - dropped;
        resolved = true;
    }

    private void finishInput() {
        if (!drained) {
            drained = true;
            child.close();
        }
    }
}
