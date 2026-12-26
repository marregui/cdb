package dev.marregui.cdb.internal.json;

import java.util.Arrays;

/**
 * Runs one {@link JsonPredicate} over the elements of arrays: {@link #test} answers {@code json_any} and
 * {@code json_all}, {@link #filter} keeps the matching elements. It holds the element each enclosing lambda is at and
 * the columns of the row, which the caller sets before each array. One per evaluating function, not thread-safe.
 */
public final class JsonEvaluator {

    private static final int FIRST_DEPTH = 4; // sizing hint

    private final JsonValue[] columns;
    private final JsonEquality equality = new JsonEquality();
    private final Json json = new Json();
    private final JsonValue left = new JsonValue();
    private final JsonPredicate predicate;
    private final JsonValue right = new JsonValue();
    private final TextPattern.Work work;
    private byte[][] bytes = new byte[FIRST_DEPTH][];
    private int[] ends = new int[FIRST_DEPTH];
    private byte[] kept = new byte[0];
    private int keptLength;
    private int[] starts = new int[FIRST_DEPTH];

    /**
     * {@code columnCount}: how many columns of the row the lambda reads; {@code check} runs as {@code LIKE}
     * compares characters ({@link TextPattern.Work}) and throws to end the evaluation.
     */
    public JsonEvaluator(final JsonPredicate predicate, final int columnCount, final Runnable check) {
        this.predicate = predicate;
        work = new TextPattern.Work(check);
        columns = new JsonValue[columnCount];
        for (int i = 0; i < columnCount; i++) {
            columns[i] = new JsonValue();
        }
    }

    /** The {@code index}-th column of the row, for the caller to set. */
    public JsonValue column(final int index) {
        return columns[index];
    }

    public Json json() {
        return json;
    }

    /**
     * True when any element, or every one for {@code all}, of the JSON array {@code a[from, to)} matches. Non-arrays
     * and malformed input yield false, for {@code all} too.
     */
    public boolean test(final byte[] a, final int from, final int to, final boolean all) {
        if (!isArray(a, from, to)) {
            return false;
        }
        int p = firstElement(a, from, to);
        while (a[p] != ']') {
            final int end = json.value(a, p, to);
            enter(0, a, p, end);
            if (predicate.matches(this) != all) {
                return !all;
            }
            p = nextElement(a, end, to);
        }
        return all;
    }

    /**
     * Writes the array of the matching elements of {@code a[from, to)}, each as the document spells it, to
     * {@link #kept()}; false for a non-array or malformed input.
     */
    public boolean filter(final byte[] a, final int from, final int to) {
        if (!isArray(a, from, to)) {
            return false;
        }
        // the elements kept and their commas are a part of the input
        if (kept.length < to - from) {
            kept = new byte[to - from];
        }
        kept[0] = '[';
        keptLength = 1;
        int p = firstElement(a, from, to);
        while (a[p] != ']') {
            final int end = json.value(a, p, to);
            enter(0, a, p, end);
            if (predicate.matches(this)) {
                if (keptLength > 1) {
                    kept[keptLength++] = ',';
                }
                System.arraycopy(a, p, kept, keptLength, end - p);
                keptLength += end - p;
            }
            p = nextElement(a, end, to);
        }
        kept[keptLength++] = ']';
        return true;
    }

    /** What {@link #filter} wrote last, in its first {@link #keptLength()} bytes. */
    public byte[] kept() {
        return kept;
    }

    public int keptLength() {
        return keptLength;
    }

    static int nextElement(final byte[] a, final int end, final int to) {
        final int p = Json.whitespace(a, end, to);
        return a[p] == ',' ? Json.whitespace(a, p + 1, to) : p;
    }

    static int firstElement(final byte[] a, final int from, final int to) {
        return Json.whitespace(a, Json.whitespace(a, from, to) + 1, to);
    }

    /** Puts the lambda at {@code depth} on the element {@code a[start, end)}. */
    void enter(final int depth, final byte[] a, final int start, final int end) {
        if (depth == bytes.length) {
            bytes = Arrays.copyOf(bytes, depth * 2);
            starts = Arrays.copyOf(starts, depth * 2);
            ends = Arrays.copyOf(ends, depth * 2);
        }
        bytes[depth] = a;
        starts[depth] = start;
        ends[depth] = end;
    }

    byte[] bytes(final int depth) {
        return bytes[depth];
    }

    int start(final int depth) {
        return starts[depth];
    }

    int end(final int depth) {
        return ends[depth];
    }

    JsonEquality equality() {
        return equality;
    }

    JsonValue left() {
        return left;
    }

    JsonValue right() {
        return right;
    }

    TextPattern.Work work() {
        return work;
    }

    private boolean isArray(final byte[] a, final int from, final int to) {
        final int start = Json.whitespace(a, from, to);
        return start < to && a[start] == '[' && json.invalidAt(a, start, to) == Json.VALID;
    }
}
