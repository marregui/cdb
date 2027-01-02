package dev.marregui.cdb.internal.exec;

import java.util.Arrays;
import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Hashing;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Row-level helpers the row operators share: copies between vectors, the row identity of the set operators (NULL equals
 * NULL, as QuestDB compares rows), the order of a sort key's values and the close of two children.
 */
final class Rows {

    /** A row index's page in a packed list of pages: every page full but the last. */
    static final int PAGE_SHIFT = Integer.numberOfTrailingZeros(Page.CAPACITY);
    /** A row index's row within its page in a packed list of pages. */
    static final int ROW_MASK = Page.CAPACITY - 1;

    private Rows() {
    }

    /** The indexes of the {@code fields} that hold texts, arrays or BINARY values, or of the others, ascending. */
    static int[] columns(final List<Field> fields, final boolean text) {
        final int[] found = new int[fields.size()];
        int count = 0;
        for (int c = 0; c < found.length; c++) {
            final CdbType type = fields.get(c).type();
            if ((type.isText() || type.isVariable()) == text) {
                found[count++] = c;
            }
        }
        return Arrays.copyOf(found, count);
    }

    /** True when a scan reads the type as bytes of any length, of whatever meaning; a SYMBOL is read as its key. */
    static boolean isLongText(final CdbType type) {
        return type.isVariable();
    }

    /** Copies {@code n} values of {@code src} from {@code from} to {@code dst} at {@code to}; same storage. */
    static void copyRange(final Vector src, final int from, final Vector dst, final int to, final int n) {
        dst.copy(src, from, to, n);
    }

    /** True when values of {@code a} and {@code b} are held in the same array kind of a {@link Vector}. */
    static boolean sameStorage(final CdbType a, final CdbType b) {
        return storage(a) == storage(b);
    }

    /** The hash of row {@code row} of {@code page} over every column, consistent with {@link #same}. */
    static long hash(final Page page, final int row) {
        long h = 0L;
        for (final Vector v : page.columns) {
            // doubleToLongBits tells -0.0 from 0.0 and folds every NaN, the one NULL, into one
            h = Hashing.combine(h, v.type == CdbType.DOUBLE
                    ? Hashing.of(Double.doubleToLongBits(v.getDouble(row)))
                    : hash(v, row));
        }
        return h;
    }

    /** The hash of value {@code i} of {@code v}, consistent with {@link #same(Vector, int, Vector, int)}. */
    static long hash(final Vector v, final int i) {
        return switch (v.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> Hashing.of(v.getLong(i));
            case DOUBLE -> {
                final double d = v.getDouble(i);
                // 0.0 and -0.0 are one value; doubleToLongBits folds every NaN into one, and NaN is the one NULL
                yield Hashing.of(d == 0.0 ? 0L : Double.doubleToLongBits(d));
            }
            case BOOLEAN -> Hashing.of(v.getBits(i));
            case SYMBOL, VARCHAR, JSON -> v.isNull(i) ? Hashing.NULL : v.textHash(i);
            case UUID -> Hashing.of(v.uuidHigh(i), v.uuidLow(i));
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("join on", v.type, -1);
        };
    }

    /**
     * True when every column of row {@code ra} of {@code a} equals that of row {@code rb} of {@code b}: the set
     * operators' row identity, which compares a DOUBLE by its bits, as QuestDB's keys and DISTINCT do, so -0.0 is not
     * 0.0, where {@link #same(Vector, int, Vector, int)} is a join key's {@code =}.
     */
    static boolean same(final Page a, final int ra, final Page b, final int rb) {
        final Vector[] ca = a.columns;
        final Vector[] cb = b.columns;
        for (int c = 0; c < ca.length; c++) {
            final boolean same = ca[c].type == CdbType.DOUBLE
                    ? Double.doubleToLongBits(ca[c].getDouble(ra)) == Double.doubleToLongBits(cb[c].getDouble(rb))
                    : same(ca[c], ra, cb[c], rb);
            if (!same) {
                return false;
            }
        }
        return true;
    }

    /** True when value {@code ia} of {@code a} equals value {@code ib} of {@code b}, as {@code =}; NULL equals NULL. */
    static boolean same(final Vector a, final int ia, final Vector b, final int ib) {
        return switch (a.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> a.getLong(ia) == b.getLong(ib);
            case DOUBLE -> {
                final double x = a.getDouble(ia);
                final double y = b.getDouble(ib);
                yield x == y || Double.isNaN(x) && Double.isNaN(y);
            }
            case BOOLEAN -> a.getBits(ia) == b.getBits(ib);
            case SYMBOL, VARCHAR, JSON -> sameText(a, ia, b, ib);
            case UUID -> a.uuidHigh(ia) == b.uuidHigh(ib) && a.uuidLow(ia) == b.uuidLow(ib);
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("join on", a.type, -1);
        };
    }

    /**
     * The ascending order of value {@code ia} of {@code a} and value {@code ib} of {@code b}: text by
     * {@link String#compareTo}, false before true, a UUID by {@link Uuids#compare}, its text's order. A NULL is larger
     * than every value with {@code nullsLargest}, else smaller. Every operator that orders rows uses it, with
     * {@link Plan.SortKey#nullsLargest()}, and reverses it for a descending key.
     */
    static int sortCompare(final Vector a, final int ia, final Vector b, final int ib, final boolean nullsLargest) {
        final int nullRank = nullsLargest ? 1 : -1;
        return switch (a.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                // a NULL is the smallest long, and one less than it is the largest
                final long shift = nullsLargest ? 1L : 0L;
                yield Long.compare(a.getLong(ia) - shift, b.getLong(ib) - shift);
            }
            case DOUBLE -> {
                final double x = a.getDouble(ia);
                final double y = b.getDouble(ib);
                if (Double.isNaN(x)) {
                    yield Double.isNaN(y) ? 0 : nullRank;
                }
                if (Double.isNaN(y)) {
                    yield -nullRank;
                }
                yield x < y ? -1 : x > y ? 1 : 0;
            }
            case BOOLEAN -> {
                // the bits are 0 for false, 1 for true and 3 for NULL, which one more takes around to 0
                final int shift = nullsLargest ? 0 : 1;
                yield Integer.compare(a.getBits(ia) + shift & 3, b.getBits(ib) + shift & 3);
            }
            case SYMBOL, VARCHAR, JSON -> {
                if (a.isNull(ia)) {
                    yield b.isNull(ib) ? 0 : nullRank;
                }
                yield b.isNull(ib) ? -nullRank : a.textCompare(ia, b, ib);
            }
            case UUID -> {
                if (a.isNull(ia)) {
                    yield b.isNull(ib) ? 0 : nullRank;
                }
                yield b.isNull(ib) ? -nullRank
                        : Uuids.compare(a.uuidHigh(ia), a.uuidLow(ia), b.uuidHigh(ib), b.uuidLow(ib));
            }
            case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Vector.arrayRefused("order by", a.type, -1);
        };
    }

    /** Closes both cursors; a failure of the first does not skip the second, and the second's is suppressed into it. */
    static void close(final Cursor first, final Cursor second) {
        RuntimeException failure = null;
        try {
            first.close();
        } catch (final RuntimeException e) {
            failure = e;
        }
        try {
            second.close();
        } catch (final RuntimeException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** Runs {@code close} after {@code failure}, which the caller throws: a failed close is suppressed in it. */
    static void closeAfter(final Throwable failure, final Runnable close) {
        try {
            close.run();
        } catch (final RuntimeException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    /**
     * True when text value {@code ia} of {@code a} equals text value {@code ib} of {@code b}; NULL equals NULL. Two
     * values keyed by the same dictionary compare by key, which is equality of value for keys of one dictionary.
     */
    private static boolean sameText(final Vector a, final int ia, final Vector b, final int ib) {
        final boolean nullA = a.isNull(ia);
        if (nullA || b.isNull(ib)) {
            return nullA && b.isNull(ib);
        }
        final int keyA = a.symbolKey(ia);
        if (keyA != Vector.NO_KEY) {
            final SymbolDictionary dictionary = a.symbolDictionary();
            final int keyB = b.symbolKey(ib);
            if (keyB != Vector.NO_KEY && dictionary != null && dictionary == b.symbolDictionary()) {
                return keyA == keyB;
            }
        }
        return a.textEquals(ia, b, ib);
    }

    private static int storage(final CdbType type) {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> 0;
            case DOUBLE -> 1;
            case BOOLEAN -> 2;
            case SYMBOL, VARCHAR, JSON -> 3;
            case UUID -> 4;
            case DOUBLE_ARRAY -> 5;
            case LONG_ARRAY -> 6;
            case BINARY -> 7;
        };
    }
}
