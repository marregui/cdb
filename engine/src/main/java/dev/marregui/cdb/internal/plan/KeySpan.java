package dev.marregui.cdb.internal.plan;

import java.util.ArrayList;
import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * What the condition of a join asks of a right row before anything else: that its keys equal the left row's, and that
 * its designated timestamp lies between ends computed from the left row. The condition holds for the pairs that meet
 * both and its other terms, and for no other.
 *
 * @param leftKeys       the left's key columns
 * @param rightKeys      the right's, each the equal of the left one at its place, counted from the right's first column
 * @param nullMatches    for each key, whether NULL matches NULL; else a NULL matches nothing
 * @param rightTimestamp the right's designated timestamp, counted from the right's first column
 * @param ends           what bounds the timestamp, one for each term that does, at least one: all of them hold
 * @param equality       the term of the first key
 * @param unpaired       the terms but that one, joined by AND
 * @param rest           the terms that are neither a key nor an end, joined by AND; null when there are none
 */
public record KeySpan(int[] leftKeys, int[] rightKeys, boolean[] nullMatches, int rightTimestamp, List<Ends> ends,
        Bound equality, Bound unpaired, Bound rest) {

    /**
     * The smaller and the larger end of a span over the left's columns, null for an open end, both in it unless
     * {@code strict}. Of two ends the larger may come first when they are {@code symmetric}; else such ends leave
     * nothing, as a NULL end does.
     */
    public record Ends(Bound first, Bound second, boolean strict, boolean symmetric) {
    }

    /** What {@code join} asks so; null unless it has a key and an end and its right rises by its timestamp. */
    public static KeySpan of(final Plan.Join join) {
        return join.on() == null || join.rightTimestamp() < 0 ? null
                : of(join.on(), join.left().fields().size(), join.rightTimestamp());
    }

    /**
     * What {@code on}, over a left side of {@code leftWidth} columns and then the right's, asks so of a right side
     * whose designated timestamp is its column {@code rightTimestamp}; null unless it has a key and an end.
     */
    public static KeySpan of(final Bound on, final int leftWidth, final int rightTimestamp) {
        final List<Bound> terms = new ArrayList<>();
        Bound.conjuncts(on, terms);
        final List<Bound.Call> keys = new ArrayList<>();
        final List<Ends> ends = new ArrayList<>();
        final List<Bound> rest = new ArrayList<>();
        for (final Bound term : terms) {
            if (!(term instanceof final Bound.Call call)) {
                rest.add(term);
                continue;
            }
            final Ends bounding = ends(call, leftWidth, leftWidth + rightTimestamp);
            if (bounding != null) {
                ends.add(bounding);
            } else if (isKey(call, leftWidth)) {
                keys.add(call);
            } else {
                rest.add(call);
            }
        }
        if (keys.isEmpty() || ends.isEmpty()) {
            return null;
        }
        final int[] leftKeys = new int[keys.size()];
        final int[] rightKeys = new int[keys.size()];
        final boolean[] nullMatches = new boolean[keys.size()];
        for (int k = 0; k < leftKeys.length; k++) {
            final int a = ((Bound.Column) keys.get(k).args().getFirst()).index();
            final int b = ((Bound.Column) keys.get(k).args().getLast()).index();
            leftKeys[k] = Math.min(a, b);
            rightKeys[k] = Math.max(a, b) - leftWidth;
            nullMatches[k] = "not_distinct_from".equals(keys.get(k).function());
        }
        final Bound equality = keys.getFirst();
        terms.removeIf(term -> term == equality);
        return new KeySpan(leftKeys, rightKeys, nullMatches, rightTimestamp, List.copyOf(ends), equality,
                Bound.and(terms), rest.isEmpty() ? null : Bound.and(rest));
    }

    // the ends call puts on column timestamp by values of its type that read only the left, null when it puts none
    private static Ends ends(final Bound.Call call, final int leftWidth, final int timestamp) {
        final List<Bound> args = call.args();
        final boolean symmetric = "between_symmetric".equals(call.function());
        if (symmetric || "between".equals(call.function())) {
            return isColumn(args.getFirst(), timestamp) && isEnd(args.get(1), args.getFirst().type(), leftWidth)
                    && isEnd(args.get(2), args.getFirst().type(), leftWidth)
                            ? new Ends(args.get(1), args.get(2), false, symmetric) : null;
        }
        if (args.size() != 2) {
            return null;
        }
        final boolean onLeft = isColumn(args.getFirst(), timestamp);
        if (!onLeft && !isColumn(args.getLast(), timestamp)) {
            return null;
        }
        final Bound end = onLeft ? args.getLast() : args.getFirst();
        if (!isEnd(end, onLeft ? args.getFirst().type() : args.getLast().type(), leftWidth)) {
            return null;
        }
        return switch (call.function()) {
            case "=" -> new Ends(end, end, false, false);
            case ">", ">=" -> new Ends(onLeft ? end : null, onLeft ? null : end, ">".equals(call.function()), false);
            case "<", "<=" -> new Ends(onLeft ? null : end, onLeft ? end : null, "<".equals(call.function()), false);
            default -> null;
        };
    }

    // a value of another type meets the timestamp in a conversion, which the span would have to repeat
    private static boolean isEnd(final Bound value, final CdbType type, final int leftWidth) {
        final int[] span = {Integer.MAX_VALUE, -1};
        Bound.columns(value, span);
        return value.type() == type && span[1] < leftWidth;
    }

    private static boolean isColumn(final Bound value, final int column) {
        return value instanceof Bound.Column(final int index, final CdbType _) && index == column;
    }

    // an equality of a left and a right column that are hashed alike, whatever it answers for NULL
    private static boolean isKey(final Bound.Call call, final int leftWidth) {
        return ("=".equals(call.function()) || "not_distinct_from".equals(call.function()))
                && call.args().getFirst() instanceof Bound.Column(final int a, final CdbType x)
                && call.args().getLast() instanceof Bound.Column(final int b, final CdbType y)
                && a < leftWidth != b < leftWidth
                && (x == y || x.isText() && y.isText())
                && x != CdbType.JSON && y != CdbType.JSON && Vector.isKeyType(x);
    }
}
