package dev.marregui.cdb.internal.expr;

import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.TextValues;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * The functions over DOUBLE_ARRAY and LONG_ARRAY values. A NULL array gives NULL. Positions count from 1. Each element
 * goes through the step the scalar function of the same name takes ({@link Arithmetic}, {@link Folds}), so
 * {@code (a + b)[i]} is {@code a[i] + b[i]}, and a NULL element behaves as a NULL value does.
 */
final class ArrayFns {

    private ArrayFns() {
    }

    /** Appends the non-NULL array {@code i} as {@code [1.0,null,2.0]}; {@code json} writes an infinity as null. */
    static void append(final StringBuilder sink, final Vector in, final int i, final boolean json) {
        sink.append('[');
        for (int k = 0, n = in.arrayLength(i); k < n; k++) {
            if (k > 0) {
                sink.append(',');
            }
            if (in.type == CdbType.DOUBLE_ARRAY) {
                final double value = in.arrayDouble(i, k);
                if (json ? Double.isFinite(value) : Folds.isValue(value)) {
                    sink.append(value);
                } else {
                    sink.append("null");
                }
            } else if (Folds.isValue(in.arrayLong(i, k))) {
                sink.append(in.arrayLong(i, k));
            } else {
                sink.append("null");
            }
        }
        sink.append(']');
    }

    /** The average of the elements that are not NULL, NULL when there is none. */
    static VectorFn average(final Bound arg, final long nowMicros) {
        final VectorFn array = Functions.compile(arg, nowMicros);
        final Vector out = Vector.of(CdbType.DOUBLE, Page.CAPACITY);
        return page -> {
            final Vector in = array.eval(page);
            for (int i = 0, rows = page.size; i < rows; i++) {
                double sum = 0;
                long count = 0;
                // a NULL array's length is -1
                for (int k = 0, n = in.arrayLength(i); k < n; k++) {
                    if (hasElement(in, i, k)) {
                        sum += in.type == CdbType.DOUBLE_ARRAY ? in.arrayDouble(i, k) : in.arrayLong(i, k);
                        count++;
                    }
                }
                out.setDouble(i, Folds.average(sum, count));
            }
            return out;
        };
    }

    /** {@code op} of {@link Arithmetic} between two arrays of one length, or between an array and a number. */
    static VectorFn binary(final int op, final List<Bound> args, final CdbType type, final long nowMicros) {
        final CdbType element = Signatures.elementOf(type);
        final boolean leftArray = args.getFirst().type().isArray();
        final boolean rightArray = args.getLast().type().isArray();
        final VectorFn left = Cast.arg(args.getFirst(), leftArray ? type : element, nowMicros);
        final VectorFn right = Cast.arg(args.getLast(), rightArray ? type : element, nowMicros);
        final Vector out = Vector.of(type, Page.CAPACITY);
        return page -> {
            final Vector a = left.eval(page);
            final Vector b = right.eval(page);
            out.clear();
            for (int i = 0, rows = page.size; i < rows; i++) {
                if (leftArray && a.isNull(i) || rightArray && b.isNull(i)) {
                    out.setNull(i);
                    continue;
                }
                final int n = leftArray ? a.arrayLength(i) : b.arrayLength(i);
                if (leftArray && rightArray) {
                    sameLength(n, b.arrayLength(i));
                }
                out.startArray(i);
                if (element == CdbType.DOUBLE) {
                    for (int k = 0; k < n; k++) {
                        out.appendDouble(i, Arithmetic.doubleOp(op, leftArray ? a.arrayDouble(i, k) : a.getDouble(i),
                                rightArray ? b.arrayDouble(i, k) : b.getDouble(i)));
                    }
                } else {
                    for (int k = 0; k < n; k++) {
                        out.appendLong(i, Arithmetic.longOp(op, leftArray ? a.arrayLong(i, k) : a.getLong(i),
                                rightArray ? b.arrayLong(i, k) : b.getLong(i)));
                    }
                }
            }
            return out;
        };
    }

    /** Sets the first {@code n} values of {@code out} to those of {@code in}, the other array type, by element. */
    static void convert(final Vector in, final Vector out, final int n) {
        for (int i = 0; i < n; i++) {
            if (in.isNull(i)) {
                out.setNull(i);
                continue;
            }
            out.startArray(i);
            for (int k = 0, length = in.arrayLength(i); k < length; k++) {
                if (out.type == CdbType.DOUBLE_ARRAY) {
                    out.appendDouble(i, Cast.longToDouble(in.arrayLong(i, k)));
                } else {
                    out.appendLong(i, Cast.doubleToLong(in.arrayDouble(i, k)));
                }
            }
        }
    }

    /** The number of elements that are not NULL. */
    static VectorFn count(final Bound arg, final long nowMicros) {
        final VectorFn array = Functions.compile(arg, nowMicros);
        final Vector out = Vector.of(CdbType.LONG, Page.CAPACITY);
        return page -> {
            final Vector in = array.eval(page);
            for (int i = 0, rows = page.size; i < rows; i++) {
                if (in.isNull(i)) {
                    out.setNull(i);
                    continue;
                }
                long count = 0;
                for (int k = 0, n = in.arrayLength(i); k < n; k++) {
                    if (hasElement(in, i, k)) {
                        count++;
                    }
                }
                out.setLong(i, count);
            }
            return out;
        };
    }

    /**
     * The sum up to and with each element, a NULL element adding nothing; one of LONGs out of range fails, or comes
     * round when it {@code wraps}.
     */
    static VectorFn cumulativeSum(final Bound arg, final boolean wraps, final long nowMicros) {
        final VectorFn array = Functions.compile(arg, nowMicros);
        final Vector out = Vector.of(arg.type(), Page.CAPACITY);
        return page -> {
            final Vector in = array.eval(page);
            out.clear();
            for (int i = 0, rows = page.size; i < rows; i++) {
                if (in.isNull(i)) {
                    out.setNull(i);
                    continue;
                }
                out.startArray(i);
                final int n = in.arrayLength(i);
                if (in.type == CdbType.DOUBLE_ARRAY) {
                    double sum = 0;
                    for (int k = 0; k < n; k++) {
                        sum = Folds.plus(sum, in.arrayDouble(i, k));
                        out.appendDouble(i, sum);
                    }
                } else {
                    long sum = 0;
                    for (int k = 0; k < n; k++) {
                        sum = plus(sum, in.arrayLong(i, k), wraps);
                        out.appendLong(i, sum);
                    }
                }
            }
            return out;
        };
    }

    /** The number of elements along a dimension; an array has one, so any other than 1 fails. */
    static VectorFn dimensionLength(final List<Bound> args, final long nowMicros) {
        final VectorFn array = Functions.compile(args.getFirst(), nowMicros);
        final VectorFn dimension = Functions.compile(args.getLast(), nowMicros);
        final Vector out = Vector.of(CdbType.LONG, Page.CAPACITY);
        return page -> {
            final Vector in = array.eval(page);
            final Vector dimensions = dimension.eval(page);
            for (int i = 0, rows = page.size; i < rows; i++) {
                if (in.isNull(i) || dimensions.isNull(i)) {
                    out.setNull(i);
                } else if (dimensions.getLong(i) == 1) {
                    out.setLong(i, in.arrayLength(i));
                } else {
                    throw new CdbException("cannot measure a dimension the array does not have [dimension="
                            + dimensions.getLong(i) + ", dimensions=1]", -1);
                }
            }
            return out;
        };
    }

    /**
     * The sum of the products of the elements at one position; a NULL product adds nothing. One of LONGs out of range
     * fails, or comes round when it {@code wraps}.
     */
    static VectorFn dotProduct(
            final List<Bound> args,
            final boolean wraps,
            final CdbType type,
            final long nowMicros
    ) {
        final int times = wraps ? Arithmetic.MUL | Arithmetic.WRAPS : Arithmetic.MUL;
        final CdbType arrays = type == CdbType.DOUBLE ? CdbType.DOUBLE_ARRAY : CdbType.LONG_ARRAY;
        final VectorFn left = Cast.arg(args.getFirst(), arrays, nowMicros);
        final VectorFn right = Cast.arg(args.getLast(), arrays, nowMicros);
        final Vector out = Vector.of(type, Page.CAPACITY);
        return page -> {
            final Vector a = left.eval(page);
            final Vector b = right.eval(page);
            for (int i = 0, rows = page.size; i < rows; i++) {
                if (a.isNull(i) || b.isNull(i)) {
                    out.setNull(i);
                    continue;
                }
                final int n = a.arrayLength(i);
                sameLength(n, b.arrayLength(i));
                if (type == CdbType.DOUBLE) {
                    double sum = 0;
                    for (int k = 0; k < n; k++) {
                        sum = Folds.plus(sum,
                                Arithmetic.doubleOp(Arithmetic.MUL, a.arrayDouble(i, k), b.arrayDouble(i, k)));
                    }
                    out.setDouble(i, sum);
                } else {
                    long sum = 0;
                    int rounds = 0;
                    for (int k = 0; k < n; k++) {
                        final long product = Arithmetic.longOp(times, a.arrayLong(i, k), b.arrayLong(i, k));
                        rounds += rounds(sum, product);
                        sum += Folds.isValue(product) ? product : 0L;
                    }
                    out.setLong(i, wraps ? sum : total(sum, rounds, "dot_product"));
                }
            }
            return out;
        };
    }

    /** The element at a position; NULL where the array has none. */
    static VectorFn element(final List<Bound> args, final CdbType type, final long nowMicros) {
        final VectorFn array = Functions.compile(args.getFirst(), nowMicros);
        final VectorFn index = Functions.compile(args.getLast(), nowMicros);
        final Vector out = Vector.of(type, Page.CAPACITY);
        return page -> {
            final Vector in = array.eval(page);
            final Vector positions = index.eval(page);
            for (int i = 0, rows = page.size; i < rows; i++) {
                final long position = positions.getLong(i);
                // a NULL array's length is -1 and a NULL position the smallest LONG, so both are out of range
                if (position < 1 || position > in.arrayLength(i)) {
                    out.setNull(i);
                } else if (type == CdbType.DOUBLE) {
                    out.setDouble(i, in.arrayDouble(i, (int) position - 1));
                } else {
                    out.setLong(i, in.arrayLong(i, (int) position - 1));
                }
            }
            return out;
        };
    }

    /** The array of the values of {@code args}, numbers, as elements of {@code type}. */
    static VectorFn literal(final List<Bound> args, final CdbType type, final long nowMicros) {
        final CdbType element = Signatures.elementOf(type);
        final int n = args.size();
        final VectorFn[] fns = new VectorFn[n];
        boolean constant = true;
        for (int k = 0; k < n; k++) {
            if (args.get(k) instanceof Bound.Constant) {
                continue;
            }
            fns[k] = Cast.arg(args.get(k), element, nowMicros);
            constant = false;
        }
        // a constant element is kept once, not as a page of equal values
        final double[] doubles = new double[element == CdbType.DOUBLE ? n : 0];
        final long[] longs = new long[element == CdbType.LONG ? n : 0];
        for (int k = 0; k < n; k++) {
            if (args.get(k) instanceof Bound.Constant(final Object value, final CdbType _)) {
                final Number number = (Number) value;
                if (element == CdbType.LONG) {
                    longs[k] = number == null ? Vector.NULL_LONG : number.longValue();
                } else if (number instanceof final Long whole) {
                    doubles[k] = Cast.longToDouble(whole);
                } else {
                    doubles[k] = number == null ? Double.NaN : number.doubleValue();
                }
            }
        }
        final Vector out = Vector.of(type, Page.CAPACITY);
        if (constant) {
            set(out, 0, doubles, longs);
            // a copy within one vector shares the bytes
            for (int i = 1; i < Page.CAPACITY; i++) {
                out.copy(out, 0, i);
            }
            return _ -> out;
        }
        final Vector[] elements = new Vector[n];
        return page -> {
            for (int k = 0; k < n; k++) {
                elements[k] = fns[k] == null ? null : fns[k].eval(page);
            }
            out.clear();
            for (int i = 0, rows = page.size; i < rows; i++) {
                for (int k = 0; k < n; k++) {
                    if (elements[k] != null && element == CdbType.DOUBLE) {
                        doubles[k] = elements[k].getDouble(i);
                    } else if (elements[k] != null) {
                        longs[k] = elements[k].getLong(i);
                    }
                }
                set(out, i, doubles, longs);
            }
            return out;
        };
    }

    /** The largest element, the smallest without {@code max}; NULL elements are skipped, and no other gives NULL. */
    static VectorFn minMax(final Bound arg, final boolean max, final CdbType type, final long nowMicros) {
        final VectorFn array = Functions.compile(arg, nowMicros);
        final Vector out = Vector.of(type, Page.CAPACITY);
        return page -> {
            final Vector in = array.eval(page);
            for (int i = 0, rows = page.size; i < rows; i++) {
                // a NULL array's length is -1
                final int n = in.arrayLength(i);
                if (type == CdbType.DOUBLE) {
                    double best = Double.NaN;
                    for (int k = 0; k < n; k++) {
                        best = Folds.best(best, in.arrayDouble(i, k), max);
                    }
                    out.setDouble(i, best);
                } else {
                    long best = Vector.NULL_LONG;
                    for (int k = 0; k < n; k++) {
                        best = Folds.best(best, in.arrayLong(i, k), max);
                    }
                    out.setLong(i, best);
                }
            }
            return out;
        };
    }

    /** The first position whose element equals the second argument, a NULL one equal to NULL; NULL when none does. */
    static VectorFn position(final List<Bound> args, final long nowMicros) {
        final boolean doubles = args.getFirst().type() == CdbType.DOUBLE_ARRAY
                || args.getLast().type() == CdbType.DOUBLE;
        final VectorFn array = Cast.arg(args.getFirst(), doubles ? CdbType.DOUBLE_ARRAY : CdbType.LONG_ARRAY,
                nowMicros);
        final VectorFn wanted = Cast.arg(args.getLast(), doubles ? CdbType.DOUBLE : CdbType.LONG, nowMicros);
        final Vector out = Vector.of(CdbType.LONG, Page.CAPACITY);
        return page -> {
            final Vector in = array.eval(page);
            final Vector values = wanted.eval(page);
            for (int i = 0, rows = page.size; i < rows; i++) {
                // a NULL array's length is -1
                final int n = in.arrayLength(i);
                int k = 0;
                if (doubles) {
                    final double value = values.getDouble(i);
                    while (k < n && in.arrayDouble(i, k) != value
                            && (Folds.isValue(value) || hasElement(in, i, k))) {
                        k++;
                    }
                } else {
                    final long value = values.getLong(i);
                    while (k < n && in.arrayLong(i, k) != value) {
                        k++;
                    }
                }
                out.setLong(i, k < n ? k + 1 : Vector.NULL_LONG);
            }
            return out;
        };
    }

    /**
     * Sets value {@code i} of {@code out} to the array {@code text} writes, {@code [1.0, null, 2.0]}, and to NULL, with
     * the answer false, where it writes none. A number an element cannot hold makes the text unreadable, except that
     * in {@code json}, a valid JSON text, it is a NULL element, as the scalar cast of a JSON number gives.
     */
    static boolean read(final String text, final Vector out, final int i, final boolean json) {
        int at = 0;
        int end = text.length();
        while (at < end && text.charAt(at) <= ' ') {
            at++;
        }
        while (end > at && text.charAt(end - 1) <= ' ') {
            end--;
        }
        if (end - at < 2 || text.charAt(at) != '[' || text.charAt(end - 1) != ']') {
            out.setNull(i);
            return false;
        }
        out.startArray(i);
        end--;
        at++;
        if (text.substring(at, end).isBlank()) {
            return true;
        }
        while (at <= end) {
            int comma = text.indexOf(',', at);
            if (comma < 0) {
                comma = end;
            }
            if (!readElement(text.substring(at, comma).strip(), out, i, json)) {
                out.setNull(i);
                return false;
            }
            at = comma + 1;
        }
        return true;
    }

    /** The elements from the first bound up to the second, which is left out; without a second, to the end. */
    static VectorFn slice(final List<Bound> args, final CdbType type, final long nowMicros) {
        final VectorFn array = Functions.compile(args.getFirst(), nowMicros);
        final VectorFn low = Functions.compile(args.get(1), nowMicros);
        final VectorFn high = args.size() == 2 ? null : Functions.compile(args.get(2), nowMicros);
        final Vector out = Vector.of(type, Page.CAPACITY);
        return page -> {
            final Vector in = array.eval(page);
            final Vector lows = low.eval(page);
            final Vector highs = high == null ? null : high.eval(page);
            out.clear();
            for (int i = 0, rows = page.size; i < rows; i++) {
                if (in.isNull(i) || lows.isNull(i) || highs != null && highs.isNull(i)) {
                    out.setNull(i);
                    continue;
                }
                final int length = in.arrayLength(i);
                final int from = (int) Math.clamp(lows.getLong(i), 1L, length + 1L);
                final int to = highs == null ? length + 1 : (int) Math.clamp(highs.getLong(i), 1L, length + 1L);
                out.startArray(i);
                for (int k = from - 1; k < to - 1; k++) {
                    if (type == CdbType.DOUBLE_ARRAY) {
                        out.appendDouble(i, in.arrayDouble(i, k));
                    } else {
                        out.appendLong(i, in.arrayLong(i, k));
                    }
                }
            }
            return out;
        };
    }

    /**
     * The sum of the elements, a NULL one adding nothing, so that an array of none gives 0; one of LONGs out of range
     * fails, or comes round when it {@code wraps}.
     */
    static VectorFn sum(final Bound arg, final boolean wraps, final CdbType type, final long nowMicros) {
        final VectorFn array = Functions.compile(arg, nowMicros);
        final Vector out = Vector.of(type, Page.CAPACITY);
        return page -> {
            final Vector in = array.eval(page);
            for (int i = 0, rows = page.size; i < rows; i++) {
                if (in.isNull(i)) {
                    out.setNull(i);
                    continue;
                }
                final int n = in.arrayLength(i);
                if (type == CdbType.DOUBLE) {
                    double sum = 0;
                    for (int k = 0; k < n; k++) {
                        sum = Folds.plus(sum, in.arrayDouble(i, k));
                    }
                    out.setDouble(i, sum);
                } else {
                    long sum = 0;
                    int rounds = 0;
                    for (int k = 0; k < n; k++) {
                        final long value = in.arrayLong(i, k);
                        rounds += rounds(sum, value);
                        sum += Folds.isValue(value) ? value : 0L;
                    }
                    out.setLong(i, wraps ? sum : total(sum, rounds, "array_sum"));
                }
            }
            return out;
        };
    }

    private static long plus(final long sum, final long value, final boolean wraps) {
        return wraps && Folds.isValue(value) ? sum + value : Folds.plus(sum, value);
    }

    // 1 when sum + value comes round past the largest LONG, -1 past the smallest, else 0; a NULL value adds nothing
    private static int rounds(final long sum, final long value) {
        final long next = sum + value;
        return Folds.isValue(value) && ((sum ^ next) & (value ^ next)) < 0L ? value < 0L ? -1 : 1 : 0;
    }

    // the sum of values that came round as often one way as the other is right, unless it is the NULL
    private static long total(final long sum, final int rounds, final String function) {
        if (rounds != 0 || sum == Vector.NULL_LONG) {
            throw OutOfRange.ofTotal(function);
        }
        return sum;
    }

    private static boolean hasElement(final Vector in, final int i, final int k) {
        return in.type == CdbType.DOUBLE_ARRAY ? Folds.isValue(in.arrayDouble(i, k))
                : Folds.isValue(in.arrayLong(i, k));
    }

    private static boolean readElement(final String text, final Vector out, final int i, final boolean json) {
        final boolean isNull = "null".equalsIgnoreCase(text);
        // a constant is read before it is known to be JSON, so an element can be empty
        if (!isNull && json && (text.isEmpty() || text.charAt(0) != '-' && !Character.isDigit(text.charAt(0)))) {
            return false;
        }
        if (out.type == CdbType.DOUBLE_ARRAY) {
            final double value = isNull ? Double.NaN : TextValues.toDouble(text);
            out.appendDouble(i, value);
            return isNull || json || Folds.isValue(value) || "NaN".equals(text);
        }
        final long value = isNull ? Vector.NULL_LONG : TextValues.toLong(text, CdbType.LONG);
        out.appendLong(i, value);
        return isNull || json || Folds.isValue(value);
    }

    private static void sameLength(final int left, final int right) {
        if (left != right) {
            throw new CdbException("cannot combine arrays of different lengths [left=" + left + ", right=" + right
                    + ']', -1);
        }
    }

    // of the two arrays of elements, the one of the vector's type holds the value
    private static void set(final Vector out, final int i, final double[] doubles, final long[] longs) {
        if (out.type == CdbType.DOUBLE_ARRAY) {
            out.setDoubleArray(i, doubles);
        } else {
            out.setLongArray(i, longs);
        }
    }
}
