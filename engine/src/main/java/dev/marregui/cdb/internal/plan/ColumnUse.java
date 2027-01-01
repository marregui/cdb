package dev.marregui.cdb.internal.plan;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.vector.Field;

/**
 * Which columns of each {@link Plan.Scan} a query reads: a pass from the root down, each node asking its child for the
 * columns it passes on that its parent reads, plus the ones its own expressions, keys and orderings read. A column no
 * ancestor reads is not read from the store; its values in the scan's pages are left unset. A join asks each side for
 * the columns of that side its parent or its condition reads. Nodes whose output depends on every input column
 * (DISTINCT, set operations, windows, sources) ask for all of them, and so does the root. The scans of a filter's IN
 * subqueries are in the answer too, read as the subquery's own query reads them.
 */
public final class ColumnUse {

    private final Map<Plan.Scan, boolean[]> scans = new IdentityHashMap<>();
    private final Map<Plan.AsOfJoin, boolean[]> asOfOutputs = new IdentityHashMap<>();
    private final Map<Plan.FileScan, boolean[]> fileScans = new IdentityHashMap<>();

    private ColumnUse() {
    }

    /** Per scan of {@code plan} (by identity), its positions read, {@code true} where a column is read. */
    public static Map<Plan.Scan, boolean[]> of(final Plan plan) {
        return analyse(plan).scans();
    }

    /** The masks for scans and ASOF outputs of one query, by plan identity. */
    public static ColumnUse analyse(final Plan plan) {
        final ColumnUse use = new ColumnUse();
        use.visit(plan, all(plan.fields().size()));
        return use;
    }

    /** Per scan of files (by identity), its columns read, {@code true} where read. */
    public Map<Plan.FileScan, boolean[]> fileScans() {
        return fileScans;
    }

    public Map<Plan.Scan, boolean[]> scans() {
        return scans;
    }

    /**
     * The output positions read above {@code join}, {@code true} where read: the analysis's own array, not a copy; null
     * for a join the analysed plan does not hold.
     */
    public boolean[] asOfOutput(final Plan.AsOfJoin join) {
        return asOfOutputs.get(join);
    }

    private void visit(final Plan plan, final boolean[] used) {
        switch (plan) {
            case Plan.Scan s -> merge(scans, s, used);
            case Plan.FileScan s -> merge(fileScans, s, used);
            case Plan.ViewScan v -> {
                visit(v.stored(), used);
                visit(v.query(), all(v.query().fields().size()));
            }
            case Plan.Filter(final Plan child, final Bound predicate) -> {
                final boolean[] need = used.clone();
                mark(predicate, need);
                visit(child, need);
                subqueries(predicate);
            }
            case Plan.Project(final Plan child, final List<Bound> exprs, final List<Field> _) -> {
                // every expression is evaluated, read or not, so every one of them reads its columns
                final boolean[] need = new boolean[child.fields().size()];
                mark(exprs, need);
                visit(child, need);
            }
            case Plan.Aggregate(final Plan child, final List<Bound> keys, final List<Bound.Agg> aggs,
                                final List<Field> _) -> {
                final boolean[] need = new boolean[child.fields().size()];
                mark(keys, need);
                mark(aggs, need);
                visit(child, need);
            }
            case Plan.SampleBy s -> {
                final boolean[] need = new boolean[s.child().fields().size()];
                need[s.timestampColumn()] = true;
                mark(s.keys(), need);
                mark(s.aggs(), need);
                visit(s.child(), need);
            }
            case Plan.LatestOn(final Plan child, final int timestampColumn, final int[] partitionColumns,
                               final boolean _) -> {
                final boolean[] need = used.clone();
                need[timestampColumn] = true;
                for (final int c : partitionColumns) {
                    need[c] = true;
                }
                visit(child, need);
            }
            case Plan.Sort(final Plan child, final List<Plan.SortKey> keys, final long _) -> {
                final boolean[] need = used.clone();
                for (final Plan.SortKey k : keys) {
                    need[k.column()] = true;
                }
                visit(child, need);
            }
            case Plan.Limit(final Plan child, final long _, final long _) -> visit(child, used);
            case Plan.Distinct(final Plan child) -> visit(child, all(child.fields().size()));
            case Plan.SetOp(final String _, final Plan left, final Plan right) -> {
                visit(left, all(left.fields().size()));
                visit(right, all(right.fields().size()));
            }
            case Plan.Join(final Plan left, final Plan right, final String _, final Bound on, final int _,
                           final List<Field> _) -> {
                // each side: the columns of its own the parent reads, and those the condition reads
                final boolean[] need = used.clone();
                if (on != null) {
                    mark(on, need);
                }
                final int width = left.fields().size();
                visit(left, Arrays.copyOfRange(need, 0, width));
                visit(right, Arrays.copyOfRange(need, width, need.length));
            }
            case Plan.AsOfJoin join -> {
                merge(asOfOutputs, join, used);
                final int width = join.left().fields().size();
                final boolean[] left = Arrays.copyOfRange(used, 0, width);
                final boolean[] right = Arrays.copyOfRange(used, width, used.length);
                left[join.leftTimestamp()] = true;
                right[join.rightTimestamp()] = true;
                for (final Plan.AsOfKey key : join.keys()) {
                    left[key.left()] = true;
                    right[key.right()] = true;
                }
                visit(join.left(), left);
                visit(join.right(), right);
            }
            case Plan.JsonEach(final Plan child, final Bound array, final boolean _, final List<Field> _) -> {
                final boolean[] need = Arrays.copyOf(used, child.fields().size());
                mark(array, need);
                visit(child, need);
            }
            // each use visits the child, whose masks then hold what any of them reads
            case Plan.Shared(final String _, final Plan child) -> visit(child, used);
            case Plan.Window(final Plan child, final List<Bound.WindowCall> _, final List<Field> _) ->
                    visit(child, all(child.fields().size()));
            case Plan.Source _, Plan.CreateTable _, Plan.Update _, Plan.Insert _, Plan.AddColumns _,
                 Plan.SetTtl _, Plan.SetCompression _, Plan.SetJsonSchema _, Plan.DropTable _, Plan.Truncate _,
                 Plan.DropPartitions _, Plan.Delete _,
                 Plan.DropColumn _, Plan.RenameColumn _, Plan.Backup _, Plan.CreateView _, Plan.DropView _,
                 Plan.SetRefresh _, Plan.RefreshView _, Plan.Explain _ -> {
                // no scan below, or a change whose runner reads what it needs itself
            }
        }
    }

    /** A node reached twice supplies the columns either parent reads. */
    private static <P extends Plan> void merge(final Map<P, boolean[]> masks, final P plan, final boolean[] used) {
        final boolean[] seen = masks.get(plan);
        if (seen == null) {
            masks.put(plan, used.clone());
        } else {
            for (int i = 0; i < used.length; i++) {
                seen[i] |= used[i];
            }
        }
    }

    /** Visits the plan of each IN subquery {@code b} holds, from its root, which reads its one column. */
    private void subqueries(final Bound b) {
        for (final Bound.Subquery s : Bound.Subquery.of(b)) {
            visit(s.plan(), all(s.plan().fields().size()));
        }
    }

    private static void mark(final List<? extends Bound> exprs, final boolean[] need) {
        for (final Bound b : exprs) {
            mark(b, need);
        }
    }

    /** Sets {@code need} at the index of every column {@code bound} reads. */
    public static void mark(final Bound bound, final boolean[] need) {
        switch (bound) {
            case Bound.Column(final int index, final CdbType _) -> need[index] = true;
            case Bound.Constant _ -> {
            }
            case Bound.Call(final String _, final List<Bound> args, final CdbType _) -> mark(args, need);
            case Bound.Agg(final String _, final List<Bound> args, final boolean _, final CdbType _) ->
                    mark(args, need);
            case Bound.WindowCall w -> {
                mark(w.args(), need);
                mark(w.partitionBy(), need);
                for (final Plan.SortKey k : w.orderBy()) {
                    need[k.column()] = true;
                }
            }
        }
    }

    private static boolean[] all(final int n) {
        final boolean[] used = new boolean[n];
        Arrays.fill(used, true);
        return used;
    }

}
