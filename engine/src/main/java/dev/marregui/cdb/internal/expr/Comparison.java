package dev.marregui.cdb.internal.expr;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonValue;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * Comparisons, {@code in}, {@code not_in} and {@code between}, with QuestDB's NULL rules: two NULLs compare equal, so
 * {@code =}, {@code <=} and {@code >=} are true and the others false; one NULL makes only {@code !=} true. The operands
 * meet in {@link Cast#common}, a text meeting a TIMESTAMP or a UUID is read as one and fails when it is none; doubles
 * compare by value, so -0.0 equals 0.0; UUIDs order as their texts do. {@code between} is false when any operand
 * is NULL and swaps reversed bounds. A text constant meeting a text column is matched against each row's value in
 * place, without decoding the row; for {@code =}, {@code !=} and {@code in}, a SYMBOL row that carries a dictionary
 * key is matched by that key against the constant's key in the same dictionary, resolved once per dictionary. Two
 * JSON operands meet by value in {@code =}, {@code !=} and {@code in} ({@link JsonKeys}); ordering compares two
 * numbers or two strings, and is false for any other pair.
 */
final class Comparison {

    static final int EQ = 0;
    static final int NE = 1;
    static final int LT = 2;
    static final int LE = 3;
    static final int GT = 4;
    static final int GE = 5;

    /**
     * The constants of an {@code in} over texts or doubles from which a set is probed instead of each constant
     * compared: the shortest list timed for which the set took at most half the time of the comparisons, over
     * VARCHAR, SYMBOL and DOUBLE columns alike. Rows that all equal the first constants are answered a little sooner by
     * the comparisons, so a short list keeps them.
     */
    private static final int SET_CONSTANTS = 8;
    private static final int BOTH_NULL = 2;
    private static final int ONE_NULL = 3;
    private static final int NO_ORDER = 4; // two JSON values that are neither two numbers nor two strings
    // per operator: the outcome when the left side is less, equal, greater
    private static final boolean[][] TRUTH = {
            {false, true, false},
            {true, false, true},
            {true, false, false},
            {true, true, false},
            {false, false, true},
            {false, true, true},
    };

    private Comparison() {
    }

    static VectorFn compare(final int op, final List<Bound> args, final CdbType type, final long nowMicros) {
        final CdbType domain = Cast.common(args);
        final VectorFn a = Cast.operand(args.get(0), domain, nowMicros);
        final VectorFn b = Cast.operand(args.get(1), domain, nowMicros);
        if (domain == CdbType.JSON) {
            return op == EQ || op == NE ? jsonEquality(op, args, a, b, type) : jsonOrdering(op, a, b, type);
        }
        final String right = textConstant(args.get(1), domain);
        final String left = right == null ? textConstant(args.get(0), domain) : null;
        final boolean equality = op == EQ || op == NE;
        final KeyedConstant keyed = equality ? new KeyedConstant(right != null ? right : left) : null;
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return Cast.exact(page -> {
            final int n = page.size;
            if (right != null) {
                final Vector x = a.eval(page);
                if (equality) {
                    final int key = keyed.key(x);
                    for (int i = 0; i < n; i++) {
                        out.setBoolean(i, outcome(op, equalityOrder(x, i, key, right)));
                    }
                } else {
                    for (int i = 0; i < n; i++) {
                        out.setBoolean(i, outcome(op, order(x, i, right)));
                    }
                }
            } else if (left != null) {
                final Vector y = b.eval(page);
                if (equality) {
                    final int key = keyed.key(y);
                    for (int i = 0; i < n; i++) {
                        out.setBoolean(i, outcome(op, equalityOrder(y, i, key, left)));
                    }
                } else {
                    for (int i = 0; i < n; i++) {
                        out.setBoolean(i, outcome(op, reversed(order(y, i, left))));
                    }
                }
            } else {
                final Vector x = a.eval(page);
                final Vector y = b.eval(page);
                if (Cast.isLongs(domain)) {
                    longs(op, x, y, n, out);
                } else if (domain == CdbType.DOUBLE) {
                    doubles(op, x, y, n, out);
                } else {
                    for (int i = 0; i < n; i++) {
                        out.setBoolean(i, outcome(op, order(x, y, i)));
                    }
                }
            }
            return out;
        }, CdbType.BOOLEAN, type);
    }

    /** {@code args[0] in (args[1], ...)} by the equality of {@link #compare}; {@code negated} for {@code not_in}. */
    static VectorFn in(final List<Bound> args, final boolean negated, final CdbType type, final long nowMicros) {
        final CdbType domain = Cast.common(args);
        final VectorFn operand = Cast.operand(args.get(0), domain, nowMicros);
        final VectorFn[] values = Cast.operands(args, 1, domain, nowMicros);
        if (domain == CdbType.JSON) {
            return jsonIn(args, operand, values, negated, type);
        }
        if (Cast.isLongs(domain) && allConstant(args)) {
            return Cast.exact(new LongSet(operand, values, negated), CdbType.BOOLEAN, type);
        }
        if (domain == CdbType.UUID && allConstant(args)) {
            return uuidIn(args, operand, negated, type);
        }
        if (values.length >= SET_CONSTANTS && allConstant(args)) {
            if (domain.isText()) {
                return Cast.exact(new TextSet(operand, values, negated), CdbType.BOOLEAN, type);
            }
            if (domain == CdbType.DOUBLE) {
                return Cast.exact(new DoubleSet(operand, values, negated), CdbType.BOOLEAN, type);
            }
        }
        final String[] constants = new String[values.length];
        for (int j = 0; j < constants.length; j++) {
            constants[j] = textConstant(args.get(1 + j), domain);
        }
        final KeyedConstant[] keyed = new KeyedConstant[values.length];
        for (int j = 0; j < keyed.length; j++) {
            keyed[j] = constants[j] == null ? null : new KeyedConstant(constants[j]);
        }
        final Vector[] evaluated = new Vector[values.length];
        final int[] keys = new int[values.length];
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector x = operand.eval(page);
            for (int j = 0; j < values.length; j++) {
                evaluated[j] = constants[j] == null ? values[j].eval(page) : null;
                keys[j] = constants[j] == null ? Vector.NO_KEY : keyed[j].key(x);
            }
            for (int i = 0, n = page.size; i < n; i++) {
                boolean found = false;
                for (int j = 0; j < evaluated.length && !found; j++) {
                    found = constants[j] == null
                            ? outcome(EQ, order(x, evaluated[j], i))
                            : equalityOrder(x, i, keys[j], constants[j]) == 0;
                }
                out.setBoolean(i, found != negated);
            }
            return out;
        }, CdbType.BOOLEAN, type);
    }

    static VectorFn between(final List<Bound> args, final CdbType type, final long nowMicros) {
        final CdbType domain = Cast.common(args);
        final VectorFn operand = Cast.operand(args.get(0), domain, nowMicros);
        final VectorFn low = Cast.operand(args.get(1), domain, nowMicros);
        final VectorFn high = Cast.operand(args.get(2), domain, nowMicros);
        final JsonOrder json = domain == CdbType.JSON ? new JsonOrder() : null;
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector x = operand.eval(page);
            final Vector lo = low.eval(page);
            final Vector hi = high.eval(page);
            if (Cast.isLongs(domain)) {
                longsBetween(x, lo, hi, page.size, out);
                return out;
            }
            if (domain == CdbType.DOUBLE) {
                doublesBetween(x, lo, hi, page.size, out);
                return out;
            }
            for (int i = 0, n = page.size; i < n; i++) {
                final int toLow = json == null ? order(x, lo, i) : json.of(x, lo, i);
                final int toHigh = json == null ? order(x, hi, i) : json.of(x, hi, i);
                final int bounds = json == null ? order(lo, hi, i) : json.of(lo, hi, i);
                if (toLow > 1 || toHigh > 1 || bounds > 1) {
                    out.setBoolean(i, false);
                } else if (bounds > 0) {
                    out.setBoolean(i, toHigh >= 0 && toLow <= 0);
                } else {
                    out.setBoolean(i, toLow >= 0 && toHigh <= 0);
                }
            }
            return out;
        }, CdbType.BOOLEAN, type);
    }

    // compare of two columns of longs: NULL is the smallest one, so of two unlike values it can only be the smaller,
    // and the tests beside the orderings drop the row that holds for that reason alone
    private static void longs(final int op, final Vector x, final Vector y, final int n, final Vector out) {
        final long none = Vector.NULL_LONG;
        switch (op) {
            case EQ -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, x.getLong(i) == y.getLong(i));
                }
            }
            case NE -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, x.getLong(i) != y.getLong(i));
                }
            }
            case LT -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, x.getLong(i) < y.getLong(i) & x.getLong(i) != none);
                }
            }
            case LE -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, x.getLong(i) == y.getLong(i)
                            | x.getLong(i) < y.getLong(i) & x.getLong(i) != none);
                }
            }
            case GT -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, x.getLong(i) > y.getLong(i) & y.getLong(i) != none);
                }
            }
            default -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, x.getLong(i) == y.getLong(i)
                            | x.getLong(i) > y.getLong(i) & y.getLong(i) != none);
                }
            }
        }
    }

    // compare of two columns of doubles: a NaN, the NULL, holds in no comparison but !=, so only two of them are tested
    private static void doubles(final int op, final Vector x, final Vector y, final int n, final Vector out) {
        switch (op) {
            case EQ -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, x.getDouble(i) == y.getDouble(i) | bothNaN(x, y, i));
                }
            }
            case NE -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, !(x.getDouble(i) == y.getDouble(i) | bothNaN(x, y, i)));
                }
            }
            case LT -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, x.getDouble(i) < y.getDouble(i));
                }
            }
            case LE -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, x.getDouble(i) <= y.getDouble(i) | bothNaN(x, y, i));
                }
            }
            case GT -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, x.getDouble(i) > y.getDouble(i));
                }
            }
            default -> {
                for (int i = 0; i < n; i++) {
                    out.setBoolean(i, x.getDouble(i) >= y.getDouble(i) | bothNaN(x, y, i));
                }
            }
        }
    }

    private static boolean bothNaN(final Vector x, final Vector y, final int i) {
        return Double.isNaN(x.getDouble(i)) & Double.isNaN(y.getDouble(i));
    }

    private static void longsBetween(final Vector x, final Vector lo, final Vector hi, final int n, final Vector out) {
        for (int i = 0; i < n; i++) {
            final long v = x.getLong(i);
            final long low = Math.min(lo.getLong(i), hi.getLong(i));
            // a NULL bound is the smallest long, so it is the low one
            out.setBoolean(i, low != Vector.NULL_LONG & v >= low & v <= Math.max(lo.getLong(i), hi.getLong(i)));
        }
    }

    private static void doublesBetween(final Vector x, final Vector lo, final Vector hi, final int n,
            final Vector out) {
        for (int i = 0; i < n; i++) {
            final double v = x.getDouble(i);
            // a NaN, the NULL, makes both of these NaN and every comparison false
            out.setBoolean(i, v >= Math.min(lo.getDouble(i), hi.getDouble(i))
                    & v <= Math.max(lo.getDouble(i), hi.getDouble(i)));
        }
    }

    private static VectorFn jsonOrdering(final int op, final VectorFn a, final VectorFn b, final CdbType type) {
        final JsonOrder order = new JsonOrder();
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector x = a.eval(page);
            final Vector y = b.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                out.setBoolean(i, outcome(op, order.of(x, y, i)));
            }
            return out;
        }, CdbType.BOOLEAN, type);
    }

    private static VectorFn jsonEquality(
            final int op,
            final List<Bound> args,
            final VectorFn a,
            final VectorFn b,
            final CdbType type
    ) {
        final JsonKeys keys = new JsonKeys();
        // a constant side is keyed once, not per row
        final String right = jsonConstant(args.get(1), keys);
        final String left = right == null ? jsonConstant(args.get(0), keys) : null;
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector x = right != null ? a.eval(page) : left != null ? b.eval(page) : a.eval(page);
            final Vector y = right == null && left == null ? b.eval(page) : null;
            final String constant = right != null ? right : left;
            for (int i = 0, n = page.size; i < n; i++) {
                final String key = keys.of(x, i);
                final String other = y == null ? constant : keys.of(y, i);
                out.setBoolean(i, outcome(op, jsonOrder(key, other)));
            }
            return out;
        }, CdbType.BOOLEAN, type);
    }

    private static VectorFn jsonIn(
            final List<Bound> args,
            final VectorFn operand,
            final VectorFn[] values,
            final boolean negated,
            final CdbType type
    ) {
        final JsonKeys keys = new JsonKeys();
        final Set<String> constants = new HashSet<>();
        boolean nullListed = false;
        final List<VectorFn> rowValues = new ArrayList<>();
        for (int j = 0; j < values.length; j++) {
            if (args.get(1 + j) instanceof Bound.Constant(final Object value, final CdbType _)) {
                if (value == null) {
                    nullListed = true;
                } else {
                    constants.add(keys.of(value.toString()));
                }
            } else {
                rowValues.add(values[j]);
            }
        }
        final boolean listsNull = nullListed;
        final Vector[] evaluated = new Vector[rowValues.size()];
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector x = operand.eval(page);
            for (int j = 0; j < evaluated.length; j++) {
                evaluated[j] = rowValues.get(j).eval(page);
            }
            for (int i = 0, n = page.size; i < n; i++) {
                final String key = keys.of(x, i);
                boolean found = key == null ? listsNull : constants.contains(key);
                for (int j = 0; j < evaluated.length && !found; j++) {
                    found = outcome(EQ, jsonOrder(key, keys.of(evaluated[j], i)));
                }
                out.setBoolean(i, found != negated);
            }
            return out;
        }, CdbType.BOOLEAN, type);
    }

    /** The key of {@code arg} when it is a non-NULL constant, else null. */
    private static String jsonConstant(final Bound arg, final JsonKeys keys) {
        return arg instanceof Bound.Constant(final Object value, final CdbType _) && value != null
                ? keys.of(value.toString()) : null;
    }

    /** {@link #order} of two JSON keys, null for NULL, as far as equality goes: 0, 1 or a NULL code. */
    private static int jsonOrder(final String x, final String y) {
        if (x == null || y == null) {
            return x == null && y == null ? BOTH_NULL : ONE_NULL;
        }
        return x.equals(y) ? 0 : 1;
    }

    private static boolean outcome(final int op, final int order) {
        return switch (order) {
            case BOTH_NULL -> TRUTH[op][1];
            case ONE_NULL, NO_ORDER -> op == NE;
            default -> TRUTH[op][order + 1];
        };
    }

    /**
     * -1, 0 or 1 for value {@code i} of {@code a} against that of {@code b}, of one storage; else a NULL code. Arrays
     * and BINARY values have no order: 1 stands for unequal.
     */
    private static int order(final Vector a, final Vector b, final int i) {
        final boolean aNull = a.isNull(i);
        final boolean bNull = b.isNull(i);
        if (aNull || bNull) {
            return aNull && bNull ? BOTH_NULL : ONE_NULL;
        }
        return switch (a.type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> Long.compare(a.getLong(i), b.getLong(i));
            case DOUBLE -> a.getDouble(i) < b.getDouble(i) ? -1 : a.getDouble(i) == b.getDouble(i) ? 0 : 1;
            case BOOLEAN -> Boolean.compare(a.getBoolean(i), b.getBoolean(i));
            case SYMBOL, VARCHAR, JSON -> Integer.signum(a.textCompare(i, b, i));
            case UUID -> Uuids.compare(a.uuidHigh(i), a.uuidLow(i), b.uuidHigh(i), b.uuidLow(i));
            case DOUBLE_ARRAY, LONG_ARRAY -> a.arrayEquals(i, b, i) ? 0 : 1;
            case BINARY -> a.binaryEquals(i, b, i) ? 0 : 1;
        };
    }

    /** {@link #order} of text value {@code i} of {@code a} against the non-null {@code value}. */
    private static int order(final Vector a, final int i, final String value) {
        return a.isNull(i) ? ONE_NULL : Integer.signum(a.textCompare(i, value));
    }

    /**
     * {@link #order} of text value {@code i} of {@code a} against the non-null {@code value} as far as equality goes:
     * 0 when equal, 1 when not, a NULL code; a row carrying a dictionary key is compared by it with {@code key}, the
     * value's key in that dictionary or -1.
     */
    private static int equalityOrder(final Vector a, final int i, final int key, final String value) {
        if (a.isNull(i)) {
            return ONE_NULL;
        }
        final int rowKey = a.symbolKey(i);
        if (rowKey != Vector.NO_KEY) {
            return rowKey == key ? 0 : 1;
        }
        return a.textEquals(i, value) ? 0 : 1;
    }

    /** {@link #order} of two JSON values: two numbers or two strings, else {@link #NO_ORDER}. */
    private static final class JsonOrder {

        private final Json json = new Json();
        private final JsonValue left = new JsonValue();
        private final JsonValue right = new JsonValue();
        private final Utf8Span span = new Utf8Span();

        private int of(final Vector a, final Vector b, final int i) {
            JsonFns.load(left, a, i, span, json);
            JsonFns.load(right, b, i, span, json);
            if (left.isAbsent() || right.isAbsent()) {
                return left.isAbsent() && right.isAbsent() ? BOTH_NULL : ONE_NULL;
            }
            final int order = left.order(right);
            return order == JsonValue.DIFFERENT ? NO_ORDER : order;
        }
    }

    /** {@code in} over a list of constants the binder read as UUIDs: one probe per row, not one per value. */
    private static VectorFn uuidIn(
            final List<Bound> args,
            final VectorFn operand,
            final boolean negated,
            final CdbType type
    ) {
        final UuidSet set = new UuidSet();
        boolean nullListed = false;
        for (final Bound arg : args.subList(1, args.size())) {
            if (arg instanceof Bound.Constant(final Object value, final CdbType _)) {
                if (value == null) {
                    nullListed = true;
                } else {
                    final UUID uuid = (UUID) value;
                    set.add(uuid.getMostSignificantBits(), uuid.getLeastSignificantBits());
                }
            }
        }
        final boolean listsNull = nullListed;
        final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        return Cast.exact(page -> {
            final Vector x = operand.eval(page);
            for (int i = 0, n = page.size; i < n; i++) {
                final boolean found = x.isNull(i) ? listsNull : set.contains(x.uuidHigh(i), x.uuidLow(i));
                out.setBoolean(i, found != negated);
            }
            return out;
        }, CdbType.BOOLEAN, type);
    }

    /** Whether every value of {@code in}'s list, {@code args} from the second on, is a constant. */
    private static boolean allConstant(final List<Bound> args) {
        for (int j = 1; j < args.size(); j++) {
            if (!(args.get(j) instanceof Bound.Constant)) {
                return false;
            }
        }
        return true;
    }

    /** {@code order} with its two sides swapped; a NULL code is symmetric. */
    private static int reversed(final int order) {
        return order > 1 ? order : -order;
    }

    /** The text of {@code arg} when it is a non-NULL text constant read in the text {@code domain}, else null. */
    private static String textConstant(final Bound arg, final CdbType domain) {
        return domain.isText() && arg instanceof Bound.Constant(Object value, CdbType _) && value instanceof String s
                ? s
                : null;
    }

    /**
     * {@code in} over a list of DOUBLE constants, as {@link LongSet} over LONG ones: -0.0 is read as 0.0 on both sides,
     * and NaN is NULL.
     */
    private static final class DoubleSet implements VectorFn {
        private final boolean negated;
        private final VectorFn operand;
        private final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        private final VectorFn[] values;
        private boolean nullListed;
        private double[] sorted;

        DoubleSet(final VectorFn operand, final VectorFn[] values, final boolean negated) {
            this.operand = operand;
            this.values = values;
            this.negated = negated;
        }

        @Override
        public Vector eval(final Page page) {
            final int n = page.size;
            if (n == 0) {
                return out;
            }
            if (sorted == null) {
                read(page);
            }
            final Vector x = operand.eval(page);
            for (int i = 0; i < n; i++) {
                final boolean found = x.isNull(i)
                        ? nullListed
                        : Arrays.binarySearch(sorted, InSet.byValue(x.getDouble(i))) >= 0;
                out.setBoolean(i, found != negated);
            }
            return out;
        }

        private void read(final Page page) {
            final double[] read = new double[values.length];
            int count = 0;
            for (final VectorFn value : values) {
                final Vector v = value.eval(page);
                if (v.isNull(0)) {
                    nullListed = true;
                } else {
                    read[count++] = InSet.byValue(v.getDouble(0));
                }
            }
            final double[] kept = Arrays.copyOf(read, count);
            Arrays.sort(kept);
            sorted = kept;
        }
    }

    /**
     * A text constant's key in the dictionary of the vectors it meets, resolved again only for another dictionary, or
     * when it was absent and the dictionary has grown since: a key a page carries is below the size read after it.
     * Used by one thread at a time, as the function that holds it.
     */
    private static final class KeyedConstant {
        private final String value;
        private SymbolDictionary dictionary;
        private int key = -1;
        private int size = -1;

        KeyedConstant(final String value) {
            this.value = value;
        }

        /** The value's key in {@code v}'s dictionary, -1 when it holds none or {@code v} carries none. */
        int key(final Vector v) {
            final SymbolDictionary carried = v.symbolDictionary();
            if (carried == null) {
                return -1;
            }
            if (carried != dictionary || key < 0 && carried.size() != size) {
                dictionary = carried;
                size = carried.size();
                key = carried.keyOf(value);
            }
            return key;
        }
    }

    /**
     * {@code in} over a list of LONG or TIMESTAMP constants: one binary search per row in the sorted non-NULL values,
     * instead of one comparison per value. The values are read once, from the first page with a row, as a constant
     * reads the same on every row; a NULL row is in the list only when the list holds a NULL, as two NULLs compare
     * equal. Used by one thread at a time, as the function that holds it.
     */
    private static final class LongSet implements VectorFn {
        private final boolean negated;
        private final VectorFn operand;
        private final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        private final VectorFn[] values;
        private boolean nullListed;
        private long[] sorted;

        LongSet(final VectorFn operand, final VectorFn[] values, final boolean negated) {
            this.operand = operand;
            this.values = values;
            this.negated = negated;
        }

        @Override
        public Vector eval(final Page page) {
            final int n = page.size;
            if (n == 0) {
                return out;
            }
            if (sorted == null) {
                read(page);
            }
            final Vector x = operand.eval(page);
            for (int i = 0; i < n; i++) {
                final boolean found = x.isNull(i) ? nullListed : Arrays.binarySearch(sorted, x.getLong(i)) >= 0;
                out.setBoolean(i, found != negated);
            }
            return out;
        }

        private void read(final Page page) {
            final long[] read = new long[values.length];
            int count = 0;
            for (final VectorFn value : values) {
                final Vector v = value.eval(page);
                if (v.isNull(0)) {
                    nullListed = true;
                } else {
                    read[count++] = v.getLong(0);
                }
            }
            final long[] kept = Arrays.copyOf(read, count);
            Arrays.sort(kept);
            sorted = kept;
        }
    }

    /**
     * {@code in} over a list of text constants, read once as {@link LongSet} reads its own: a row that carries a
     * dictionary key is searched among the keys the constants have in that dictionary, any other is looked up by its
     * bytes. The keys are resolved as {@link KeyedConstant} resolves one. Used by one thread at a time, as the function
     * that holds it.
     */
    private static final class TextSet implements VectorFn {
        private final boolean negated;
        private final VectorFn operand;
        private final Vector out = Vector.of(CdbType.BOOLEAN, Page.CAPACITY);
        private final VectorFn[] values;
        private SymbolDictionary dictionary;
        private int dictionarySize;
        // the keys in dictionary of the constants it holds, sorted
        private int[] keys;
        // the distinct non-NULL constants, null until read
        private String[] listed;
        private boolean nullListed;
        private InSet.Texts texts;

        TextSet(final VectorFn operand, final VectorFn[] values, final boolean negated) {
            this.operand = operand;
            this.values = values;
            this.negated = negated;
        }

        @Override
        public Vector eval(final Page page) {
            final int n = page.size;
            if (n == 0) {
                return out;
            }
            if (listed == null) {
                read(page);
            }
            final Vector x = operand.eval(page);
            resolve(x.symbolDictionary());
            for (int i = 0; i < n; i++) {
                out.setBoolean(i, contains(x, i) != negated);
            }
            return out;
        }

        private boolean contains(final Vector x, final int i) {
            if (x.isNull(i)) {
                return nullListed;
            }
            final int key = x.symbolKey(i);
            return key == Vector.NO_KEY ? texts.contains(x, i, x.textHash(i)) : Arrays.binarySearch(keys, key) >= 0;
        }

        private void read(final Page page) {
            final InSet.Texts set = new InSet.Texts();
            final String[] read = new String[values.length];
            int count = 0;
            for (final VectorFn value : values) {
                final Vector v = value.eval(page);
                if (v.isNull(0)) {
                    nullListed = true;
                } else {
                    final String text = v.textAt(0);
                    if (set.add(text)) {
                        read[count++] = text;
                    }
                }
            }
            texts = set;
            listed = Arrays.copyOf(read, count);
        }

        private void resolve(final SymbolDictionary carried) {
            if (carried == null || carried == dictionary
                    && (keys.length == listed.length || carried.size() == dictionarySize)) {
                return;
            }
            dictionary = carried;
            dictionarySize = carried.size();
            final int[] found = new int[listed.length];
            int count = 0;
            for (final String text : listed) {
                final int key = carried.keyOf(text);
                if (key >= 0) {
                    found[count++] = key;
                }
            }
            keys = Arrays.copyOf(found, count);
            Arrays.sort(keys);
        }
    }
}
