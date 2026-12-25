package dev.marregui.cdb.internal.planner;

import java.util.ArrayList;
import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.agg.Aggregates;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.Signatures;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.vector.Field;

/**
 * Where a WHERE's predicate runs. Over a table scan, its bounds on the designated timestamp also bound the scan and,
 * unless one of its AND terms can fail on a row, its comparisons of a column with a constant become the scan's terms.
 * Over a join, each top-level AND term that reads
 * one side's columns only runs on that side, recursively: either side of an inner or cross join, the left side of a
 * left join (a right-side term above a left join also drops the padded rows, below it would not). A term that reads
 * both sides or none stays above the join. A term below the join runs on rows the join drops, and the terms left
 * above it see fewer rows: so nothing moves unless every term is one that cannot fail on a row and reads only the row
 * (no {@code IN} subquery, no {@code rnd_double()}, no text read as a TIMESTAMP). Nor does anything move below a join
 * under which something can fail: a term below hides pairs from the join's condition, and a side a term empties
 * leaves the other side unread, as an inner or cross join with no right row reads no left row. So every join
 * condition, filter, projection and aggregate under the join must be such a term, over scans, and an aggregate with
 * keys, which fails past its group limit, must be one the join reads whatever the other side holds. The join keeps its
 * rows' order: left order, and for one left row right order, so dropping a row before the join drops the same pairs
 * as dropping them after it. Over an ASOF join, which answers one row per left row, the terms that cannot fail and
 * read only the left's columns run on the left, so a time range prunes its scan; the rest stay above.
 */
final class Pushdown {

    private Pushdown() {
    }

    /** {@code child} filtered by {@code predicate}; {@code timestamp} is {@code child}'s designated timestamp or -1. */
    static Plan filter(final Planner planner, final Plan child, final Bound predicate, final int timestamp) {
        if (planner.describing()) {
            return new Plan.Filter(child, predicate);
        }
        return switch (child) {
            case Plan.Scan scan -> scan(planner, scan, predicate, timestamp);
            case Plan.FileScan scan -> fileScan(planner, scan, predicate);
            case Plan.Join join -> join(planner, join, predicate);
            case Plan.JsonEach each -> jsonEach(planner, each, predicate);
            case Plan.AsOfJoin join -> asOfJoin(planner, join, predicate);
            case Plan.Source _, Plan.Filter _, Plan.Project _, Plan.Aggregate _, Plan.SampleBy _, Plan.LatestOn _,
                 Plan.Distinct _, Plan.Sort _, Plan.Limit _, Plan.SetOp _, Plan.Window _, Plan.Explain _,
                 Plan.Change _ -> new Plan.Filter(child, predicate);
        };
    }

    private static Plan scan(final Planner planner, final Plan.Scan scan, final Bound predicate, final int timestamp) {
        final long[] range = {scan.fromColumnUnit(), scan.toColumnUnit()};
        if (timestamp >= 0) {
            Pruning.narrow(range, predicate, timestamp, scan.fields().get(timestamp).type(), planner.nowMicros());
        }
        final List<Field> fields = scan.fields();
        final List<Bound> terms = new ArrayList<>();
        conjuncts(predicate, terms);
        // a scan term drops rows before the filter reads them, so a term that can fail gets none: it sees every row
        // of the range, which the step above narrowed before any term runs, with scan shortcuts on and off alike
        if (!planner.scanShortcuts() || !safe(terms, false)) {
            return new Plan.Filter(new Plan.Scan(scan.table(), scan.columns(), range[0], range[1], scan.terms(),
                    scan.newestFirst(), fields, scan.nanosecondBounds()), predicate);
        }
        final List<Plan.ScanTerm> all = new ArrayList<>(scan.terms());
        all.addAll(ScanTerms.of(predicate, fields, timestamp, planner.nowMicros()));
        final Plan.Scan narrowed = new Plan.Scan(scan.table(), scan.columns(), range[0], range[1], List.copyOf(all),
                scan.newestFirst(), fields, scan.nanosecondBounds());
        // the scan's terms keep exactly the rows the filter would
        return ScanTerms.exact(predicate, fields) ? narrowed : new Plan.Filter(narrowed, predicate);
    }

    private static Plan fileScan(final Planner planner, final Plan.FileScan scan, final Bound predicate) {
        final List<Field> fields = scan.fields();
        final List<Plan.ScanTerm> all = new ArrayList<>(scan.terms());
        if (scan.timestamp() >= 0) {
            final long[] range = {Long.MIN_VALUE, Long.MAX_VALUE};
            Pruning.narrow(range, predicate, scan.timestamp(), fields.get(scan.timestamp()).type(),
                    planner.nowMicros());
            if (range[0] != Long.MIN_VALUE) {
                all.add(new Plan.ScanTerm(scan.timestamp(), Compare.GE, range[0], Double.NaN, null));
            }
            if (range[1] != Long.MAX_VALUE) {
                all.add(new Plan.ScanTerm(scan.timestamp(), Compare.LT, range[1], Double.NaN, null));
            }
        }
        final List<Bound> terms = new ArrayList<>();
        conjuncts(predicate, terms);
        // as for a table: a term that can fail sees every row the time range keeps
        if (planner.scanShortcuts() && safe(terms, false)) {
            all.addAll(ScanTerms.of(predicate, fields, scan.timestamp(), planner.nowMicros()));
            all.addAll(ScanTerms.textRanges(terms, fields));
        }
        return new Plan.Filter(new Plan.FileScan(scan.function(), scan.files(), scan.timestamp(),
                List.copyOf(all), fields), predicate);
    }

    private static Plan join(final Planner planner, final Plan.Join join, final Bound predicate) {
        final List<Bound> terms = new ArrayList<>();
        conjuncts(predicate, terms);
        // a term or anything under the join that can fail must see exactly the rows it saw: nothing moves below
        if (!safe(terms, true) || !cannotFail(join, true)) {
            return new Plan.Filter(join, predicate);
        }
        final int width = join.left().fields().size();
        final boolean rightToo = !"left".equals(join.kind());
        final List<Bound> left = new ArrayList<>();
        final List<Bound> right = new ArrayList<>();
        final List<Bound> above = new ArrayList<>();
        for (final Bound t : terms) {
            final int[] span = {Integer.MAX_VALUE, -1};
            columns(t, span);
            if (span[1] < 0) {
                above.add(t);
            } else if (span[1] < width) {
                left.add(t);
            } else if (span[0] >= width && rightToo) {
                right.add(shift(t, width));
            } else {
                above.add(t);
            }
        }
        if (left.isEmpty() && right.isEmpty()) {
            return new Plan.Filter(join, predicate);
        }
        final Plan l = left.isEmpty() ? join.left()
                : filter(planner, join.left(), and(left), timestamp(planner, join.left()));
        final Plan r = right.isEmpty() ? join.right()
                : filter(planner, join.right(), and(right), timestamp(planner, join.right()));
        final Plan.Join pushed = new Plan.Join(l, r, join.kind(), join.on(), join.fields());
        return above.isEmpty() ? pushed : new Plan.Filter(pushed, and(above));
    }

    /**
     * Over a {@code json_each}, the terms that cannot fail and read only the input's columns run on the input, so a
     * time range prunes its scan and a dropped row's document is not walked; the rest stay above.
     */
    private static Plan jsonEach(final Planner planner, final Plan.JsonEach each, final Bound predicate) {
        final List<Bound> terms = new ArrayList<>();
        conjuncts(predicate, terms);
        final int width = each.child().fields().size();
        final List<Bound> below = new ArrayList<>();
        final List<Bound> above = new ArrayList<>();
        for (final Bound t : terms) {
            final int[] span = {Integer.MAX_VALUE, -1};
            columns(t, span);
            (span[1] >= 0 && span[1] < width && safe(t, true) ? below : above).add(t);
        }
        if (below.isEmpty()) {
            return new Plan.Filter(each, predicate);
        }
        final Plan child = filter(planner, each.child(), and(below), timestamp(planner, each.child()));
        final Plan pushed = new Plan.JsonEach(child, each.array(), each.outer(), each.fields());
        return above.isEmpty() ? pushed : new Plan.Filter(pushed, and(above));
    }

    /**
     * Over an ASOF join, the terms that cannot fail and read only the left's columns run on the left: the join answers
     * one row per left row, whatever the other left rows are, so the same rows come out, and the right is read only up
     * to the last left row's time. The rest stay above.
     */
    private static Plan asOfJoin(final Planner planner, final Plan.AsOfJoin join, final Bound predicate) {
        final List<Bound> terms = new ArrayList<>();
        conjuncts(predicate, terms);
        final int width = join.left().fields().size();
        final List<Bound> below = new ArrayList<>();
        final List<Bound> above = new ArrayList<>();
        for (final Bound t : terms) {
            final int[] span = {Integer.MAX_VALUE, -1};
            columns(t, span);
            (span[1] >= 0 && span[1] < width && safe(t, true) ? below : above).add(t);
        }
        if (below.isEmpty()) {
            return new Plan.Filter(join, predicate);
        }
        final Plan left = filter(planner, join.left(), and(below), timestamp(planner, join.left()));
        final Plan pushed = new Plan.AsOfJoin(left, join.right(), join.leftTimestamp(), join.rightTimestamp(),
                join.keys(), join.toleranceMicros(), join.fields());
        return above.isEmpty() ? pushed : new Plan.Filter(pushed, and(above));
    }

    /**
     * True when no row {@code plan} reads or produces can make it fail where it would not have: a scan, or a filter, a
     * projection, a join or an aggregate whose predicate, expressions, condition, keys and aggregates are
     * {@link #safe(Bound, boolean)}, over such. An aggregate with keys fails past its group limit, so it qualifies only
     * where {@code read}, that is where the plan is read whenever the join above it is: not under the left side of an
     * inner or cross join, which goes unread when its right side has no row. A scan of files counts as a scan of a
     * table: what can fail in it is the file, not a row the predicate decides. Anything else may fail.
     */
    private static boolean cannotFail(final Plan plan, final boolean read) {
        return switch (plan) {
            case Plan.Scan _, Plan.FileScan _ -> true;
            case Plan.Filter(final Plan child, final Bound predicate) ->
                    safe(predicate, false) && cannotFail(child, read);
            case Plan.Project(final Plan child, final List<Bound> exprs, final List<Field> _) ->
                    safe(exprs, false) && cannotFail(child, read);
            case Plan.Join(final Plan left, final Plan right, final String kind, final Bound on, final List<Field> _) ->
                    (on == null || safe(on, false)) && cannotFail(left, read && "left".equals(kind))
                            && cannotFail(right, read);
            case Plan.Aggregate(final Plan child, final List<Bound> keys, final List<Bound.Agg> aggs,
                                final List<Field> _) ->
                    (read || keys.isEmpty()) && safe(keys, false) && aggregates(aggs) && cannotFail(child, read);
            case Plan.Source _, Plan.SampleBy _, Plan.LatestOn _, Plan.Distinct _, Plan.Sort _, Plan.Limit _,
                 Plan.JsonEach _, Plan.SetOp _, Plan.Window _, Plan.Explain _, Plan.AsOfJoin _, Plan.Change _ -> false;
        };
    }

    /** True when each of {@code aggs} is one {@link Aggregates#cannotFail} accepts, over a safe argument. */
    private static boolean aggregates(final List<Bound.Agg> aggs) {
        for (final Bound.Agg agg : aggs) {
            if (!Aggregates.cannotFail(agg) || !safe(agg.args(), false)) {
                return false;
            }
        }
        return true;
    }

    /**
     * The designated timestamp of a join side, as its rows carry it: a scan's table's, a join's or an ASOF join's
     * left's; else -1.
     */
    private static int timestamp(final Planner planner, final Plan side) {
        return switch (side) {
            case Plan.Scan scan -> planner.timestamp(scan);
            case Plan.FileScan scan -> scan.timestamp();
            case Plan.Join(final Plan left, final Plan _, final String _, final Bound _, final List<Field> _) ->
                    timestamp(planner, left);
            case Plan.JsonEach each -> timestamp(planner, each.child());
            case Plan.AsOfJoin join -> timestamp(planner, join.left());
            case Plan.Source _, Plan.Filter _, Plan.Project _, Plan.Aggregate _, Plan.SampleBy _, Plan.LatestOn _,
                 Plan.Distinct _, Plan.Sort _, Plan.Limit _, Plan.SetOp _, Plan.Window _, Plan.Explain _,
                 Plan.Change _ -> -1;
        };
    }

    /** The top-level AND terms of {@code b}, in the order it names them. */
    private static void conjuncts(final Bound b, final List<Bound> out) {
        if (b instanceof Bound.Call(final String function, final List<Bound> args, final CdbType _)
                && "and".equals(function)) {
            for (final Bound a : args) {
                conjuncts(a, out);
            }
            return;
        }
        out.add(b);
    }

    /**
     * True when {@code b} reads only the row and neither its compilation nor any row can make it fail: a column, a
     * constant, or a call over such that {@link Functions#cannotFail} accepts. The operands of a comparison, a
     * {@code between} or an {@code in} must meet without a conversion that can fail: of one type, both texts, both
     * numbers, as a text read as a TIMESTAMP fails when it is none. With {@code fixedOnly}, a {@code dateadd} unit is
     * not years or months.
     */
    private static boolean safe(final Bound b, final boolean fixedOnly) {
        return switch (b) {
            case Bound.Column _ -> true;
            case Bound.Constant(final Object value, final CdbType _) -> !(value instanceof Bound.Subquery);
            case Bound.Call call -> safe(call, fixedOnly);
            case Bound.Agg _, Bound.WindowCall _ -> false;
        };
    }

    private static boolean safe(final Bound.Call call, final boolean fixedOnly) {
        final List<Bound> args = call.args();
        return safe(args, fixedOnly) && switch (call.function()) {
            case "=", "!=", "<", "<=", ">", ">=" -> args.size() == 2 && meet(args.get(0), args.get(1));
            case "between" -> args.size() == 3 && meet(args.get(0), args.get(1)) && meet(args.get(0), args.get(2));
            case "in", "not_in" -> constantList(args);
            case "dateadd" -> Functions.cannotFail(call) && !(fixedOnly && calendarUnit(args.getFirst()));
            default -> Functions.cannotFail(call);
        };
    }

    /**
     * True when {@code unit} is the constant unit of years or months: a term moved below a join meets a scan whose
     * range {@link Pruning} folds it into, and {@link Times#dateadd} refuses an instant out of the calendar's range for
     * those, where the run time wraps.
     */
    private static boolean calendarUnit(final Bound unit) {
        return unit instanceof Bound.Constant(final Object value, final CdbType _)
                && value instanceof final String name && Times.calendarUnit(name);
    }

    private static boolean safe(final List<Bound> args, final boolean fixedOnly) {
        for (final Bound a : args) {
            if (!safe(a, fixedOnly)) {
                return false;
            }
        }
        return true;
    }

    /** True when {@code in}'s values, {@code args} from the second on, are constants that meet its operand. */
    private static boolean constantList(final List<Bound> args) {
        for (int i = 1; i < args.size(); i++) {
            if (!(args.get(i) instanceof Bound.Constant) || !meet(args.getFirst(), args.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** True when {@code a} and {@code b} compare without a conversion that can fail. */
    private static boolean meet(final Bound a, final Bound b) {
        final CdbType x = a.type();
        final CdbType y = b.type();
        return x == y || x.isText() && y.isText() || Signatures.isNumeric(x) && Signatures.isNumeric(y);
    }

    /** The smallest and the largest column index {@code b} reads, into {@code span}; unchanged when it reads none. */
    private static void columns(final Bound b, final int[] span) {
        switch (b) {
            case Bound.Column(final int index, final CdbType _) -> {
                span[0] = Math.min(span[0], index);
                span[1] = Math.max(span[1], index);
            }
            case Bound.Constant _ -> {
            }
            case Bound.Call(final String _, final List<Bound> args, final CdbType _) -> {
                for (final Bound a : args) {
                    columns(a, span);
                }
            }
            case Bound.Agg(final String _, final List<Bound> args, final boolean _, final CdbType _) -> {
                for (final Bound a : args) {
                    columns(a, span);
                }
            }
            case Bound.WindowCall w -> {
                for (final Bound a : w.args()) {
                    columns(a, span);
                }
                for (final Bound a : w.partitionBy()) {
                    columns(a, span);
                }
            }
        }
    }

    /** {@code b} over the right side of a join whose left has {@code width} columns. */
    private static Bound shift(final Bound b, final int width) {
        return switch (b) {
            case Bound.Column(final int index, final CdbType type) -> new Bound.Column(index - width, type);
            case Bound.Constant _ -> b;
            case Bound.Call(final String function, final List<Bound> args, final CdbType type) -> {
                final List<Bound> shifted = new ArrayList<>(args.size());
                for (final Bound a : args) {
                    shifted.add(shift(a, width));
                }
                yield new Bound.Call(function, List.copyOf(shifted), type);
            }
            case Bound.Agg _, Bound.WindowCall _ ->
                    throw new IllegalArgumentException("cannot move an aggregate or a window call below a join");
        };
    }

    /** The terms joined by AND, left to right. */
    private static Bound and(final List<Bound> terms) {
        Bound out = terms.getFirst();
        for (int i = 1; i < terms.size(); i++) {
            out = new Bound.Call("and", List.of(out, terms.get(i)), CdbType.BOOLEAN);
        }
        return out;
    }
}
