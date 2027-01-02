package dev.marregui.cdb.internal.exec;

import java.util.List;
import java.util.function.IntFunction;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.agg.Accumulator;
import dev.marregui.cdb.internal.agg.Aggregates;
import dev.marregui.cdb.internal.exec.pool.Job;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.expr.Functions;
import dev.marregui.cdb.internal.expr.VectorFn;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/** Groups by key tuple and the accumulators of each aggregate per group, fed a page at a time. */
final class AggTable {

    // groups merged between two cancel checks, a power of two: on the 800,000-row GROUP BY of ParallelLifecycleTest
    // (macOS, 2026-11-16) a frame's merge took up to 60 ms for its 5,000 groups of four aggregates, 12 us a group; 256
    // groups are then at most 3 ms between checks, all of it in one aggregate
    private static final int MERGE_CHECK_GROUPS = 256;

    // a page whose runs average fewer rows than this goes to the accumulators row by row: a call per accumulator and
    // run would cost more than the per-row loop it replaces (not measured)
    private static final int MIN_MEAN_RUN = 4;

    // a partial up to this size is small, as one of a thousand groups and two aggregates is: the workers may then leave
    // more of them waiting for the merge, 45 and so 6 MiB at most on 12 cores. Set for that bound, not tuned
    private static final long SMALL_PARTIAL_BYTES = 128L << 10;

    // the most frames the groups are shared out in when their results are worked out: several per thread, so a share
    // of large groups does not leave the others waiting; a sizing hint, not measured
    private static final int SETTLE_SHARES = 256;

    private final Accumulator[] accumulators;
    // counts the table among what is read ahead of the query, null when the query holds it
    private final AheadPages ahead;
    // the first argument of each aggregate, null for count()
    private final VectorFn[] args;
    // the group of each row of the page last added, written only when its runs are short
    private final int[] groupOfRow = new int[Page.CAPACITY];
    // what the keys and the accumulators keep, restated after each page and during a merge
    private final QueryMemory.Holding holding = QueryMemory.hold();
    private final AggKeys keys;
    // the group and the first row of each run of the page last added; runStarts ends with the page's size
    private final int[] runGroups = new int[Page.CAPACITY];
    private final int[] runStarts = new int[Page.CAPACITY + 1];
    // what is counted in ahead, and whether it once had no room for more
    private long aheadBytes;
    private boolean refused;

    AggTable(final List<CdbType> keyTypes, final List<Bound.Agg> aggs, final long nowMicros) {
        this(keyTypes, aggs, nowMicros, true, null);
    }

    /** A partial counted in {@code ahead}: once there is no room for it, {@link #isRefused()}, and it is dropped. */
    AggTable(
            final List<CdbType> keyTypes,
            final List<Bound.Agg> aggs,
            final long nowMicros,
            final AheadPages ahead
    ) {
        this(keyTypes, aggs, nowMicros, true, ahead);
    }

    private AggTable(
            final List<CdbType> keyTypes,
            final List<Bound.Agg> aggs,
            final long nowMicros,
            final boolean cacheBuckets,
            final AheadPages ahead
    ) {
        this.ahead = ahead;
        keys = new AggKeys(keyTypes, cacheBuckets);
        accumulators = new Accumulator[aggs.size()];
        args = new VectorFn[aggs.size()];
        for (int a = 0; a < accumulators.length; a++) {
            final Bound.Agg agg = aggs.get(a);
            accumulators[a] = Aggregates.create(agg);
            args[a] = agg.args().isEmpty() ? null : Functions.compile(agg.args().getFirst(), nowMicros);
        }
    }

    /** A table that finds the groups of a LONG or TIMESTAMP key then a SYMBOL key by hash only, without a cache. */
    @TestOnly
    static AggTable hashedOnly(final List<CdbType> keyTypes, final List<Bound.Agg> aggs, final long nowMicros) {
        return new AggTable(keyTypes, aggs, nowMicros, false, null);
    }

    /**
     * Adds the rows of {@code page}, whose key columns are {@code keyVectors}. Consecutive rows of one key tuple form a
     * run whose group is looked up once; when the runs are long enough each goes to an accumulator as one range. A
     * single LONG or TIMESTAMP key (the bucket of a SAMPLE BY without keys) finds its runs on its values, one
     * comparison per row; a single SYMBOL key whose keys have groups, or a LONG or TIMESTAMP key then a SYMBOL key
     * (the bucket of a SAMPLE BY and its one SYMBOL key) whose pair has a group in the current bucket, finds each
     * row's group by its dictionary key, one array read per row ({@link AggKeys#groupsOf}). Either way every group
     * receives its rows in input order, so the results do not depend on the runs.
     */
    void add(final Page page, final Vector[] keyVectors) {
        final int rows = page.size;
        final boolean longKey = keyVectors.length == 1
                && (keyVectors[0].type == CdbType.LONG || keyVectors[0].type.isTimestamp());
        final Vector single = longKey ? keyVectors[0] : null;
        final boolean perRow = keys.groupsOf(keyVectors, rows, groupOfRow);
        int runs = 0;
        int start = 0;
        while (perRow && start < rows) {
            final int group = groupOfRow[start];
            int end = start + 1;
            while (end < rows && groupOfRow[end] == group) {
                end++;
            }
            runStarts[runs] = start;
            runGroups[runs] = group;
            runs++;
            start = end;
        }
        while (start < rows) {
            final int group = keys.groupOf(keyVectors, start);
            int end = start + 1;
            if (single != null) {
                final long key = single.getLong(start);
                while (end < rows && single.getLong(end) == key) {
                    end++;
                }
            } else {
                while (end < rows && keys.sameRows(keyVectors, start, end)) {
                    end++;
                }
            }
            runStarts[runs] = start;
            runGroups[runs] = group;
            runs++;
            start = end;
        }
        runStarts[runs] = rows;
        accumulate(page, runs, perRow);
    }

    /**
     * {@link #add} of a page whose runs the caller knows: run {@code r}, of one key tuple, is the rows
     * {@code [starts[r], starts[r + 1])}, and {@code keyVectors} need hold only the keys of each run's first row.
     */
    void addRuns(final Page page, final Vector[] keyVectors, final int[] starts, final int runs) {
        for (int r = 0; r < runs; r++) {
            runStarts[r] = starts[r];
            runGroups[r] = keys.groupOf(keyVectors, starts[r]);
        }
        runStarts[runs] = page.size;
        accumulate(page, runs, false);
    }

    // the page's rows to the accumulators, by its runs or row by row; perRow: groupOfRow is already written
    private void accumulate(final Page page, final int runs, final boolean perRow) {
        final int rows = page.size;
        final int groups = keys.size();
        final boolean ranges = (long) runs * MIN_MEAN_RUN <= rows;
        if (!ranges && !perRow) {
            // short runs: each row's group, written in one loop rather than a fill per run of a row or two
            for (int r = 0, row = 0; r < runs; r++) {
                final int group = runGroups[r];
                for (final int end = runStarts[r + 1]; row < end; row++) {
                    groupOfRow[row] = group;
                }
            }
        }
        for (int a = 0; a < accumulators.length; a++) {
            final Accumulator accumulator = accumulators[a];
            final Vector value = args[a] == null ? null : args[a].eval(page);
            accumulator.ensure(groups);
            if (ranges) {
                for (int r = 0; r < runs; r++) {
                    accumulator.addRange(runGroups[r], value, runStarts[r], runStarts[r + 1]);
                }
            } else {
                accumulator.addAll(groupOfRow, value, rows);
            }
        }
        count(heapBytes());
    }

    /** Makes sure group 0 exists, so a table without keys answers one row for no input. */
    void addEmptyGroup() {
        keys.groupOf(new Vector[0], 0);
        for (final Accumulator accumulator : accumulators) {
            accumulator.ensure(keys.size());
        }
    }

    int aggregates() {
        return accumulators.length;
    }

    int groups() {
        return keys.size();
    }

    void writeAggregate(final int group, final int aggregate, final Vector out, final int row) {
        accumulators[aggregate].write(group, out, row);
    }

    void writeKey(final int group, final int key, final Vector out, final int row) {
        keys.write(group, key, out, row);
    }

    /**
     * Adds {@code partial}, a table of the same keys and aggregates over a later frame's rows: each of its groups is
     * merged into the group of the same keys, a group new here appended in {@code partial}'s first-seen order, so the
     * groups and their order are the serial table's. The empty group of a table without keys merges as any group.
     * {@code partial} keeps its results and must not be this table. {@code ctx}'s cancel is checked every
     * {@value #MERGE_CHECK_GROUPS} groups, of the keys and of each aggregate, so a cancel during a long merge is
     * answered within it; a merge that throws leaves this table part merged, for the failed query to drop.
     */
    void merge(final AggTable partial, final QueryContext ctx) {
        assert partial != this && partial.accumulators.length == accumulators.length
                : "cannot merge a table of other aggregates";
        final int count = partial.keys.size();
        // the group here of each of the partial's, found or added in the partial's first-seen order
        final long intoBytes = (long) Integer.BYTES * count;
        holding.set(heapBytes() + intoBytes);
        final int[] into = new int[count];
        for (int g = 0; g < count; g++) {
            if ((g & (MERGE_CHECK_GROUPS - 1)) == 0) {
                ctx.check();
                holding.set(heapBytes() + intoBytes);
            }
            into[g] = keys.groupOf(partial.keys, g);
        }
        final int groups = keys.size();
        for (int a = 0; a < accumulators.length; a++) {
            final Accumulator accumulator = accumulators[a];
            final Accumulator from = partial.accumulators[a];
            accumulator.ensure(groups);
            for (int g = 0; g < count; g++) {
                if ((g & (MERGE_CHECK_GROUPS - 1)) == 0) {
                    ctx.check();
                    holding.set(heapBytes() + intoBytes);
                }
                accumulator.merge(into[g], from, g);
            }
            // being merged from may have made it larger
            partial.count(partial.heapBytes());
        }
        holding.set(heapBytes());
    }

    /** Merges partials in frame order so group order and floating-point rounding do not depend on worker timing. */
    @TestOnly
    void mergeFrames(final FrameInput source, final IntFunction<AggTable> work) {
        mergeFrames(source, work, work);
    }

    /**
     * {@link #mergeFrames(FrameInput, IntFunction, IntFunction)} of the frames from {@code firstFrame} on, with the
     * same frame boundaries and merge order as a full scan.
     */
    void mergeFrames(
            final FrameInput source,
            final int firstFrame,
            final IntFunction<AggTable> work,
            final IntFunction<AggTable> again
    ) {
        mergeFrames(source.context(), source.frames() - firstFrame, frame -> work.apply(firstFrame + frame),
                frame -> again.apply(firstFrame + frame));
    }

    /**
     * {@link #mergeFrames(FrameInput, IntFunction)} where {@code work} may give null for a frame it had no room for:
     * {@code again} then makes the partial on the calling thread, and it is merged in its turn, to the same bits.
     */
    void mergeFrames(
            final FrameInput source,
            final IntFunction<AggTable> work,
            final IntFunction<AggTable> again
    ) {
        mergeFrames(source.context(), source.frames(), work, again);
    }

    private void mergeFrames(
            final QueryContext ctx,
            final int frames,
            final IntFunction<AggTable> work,
            final IntFunction<AggTable> again
    ) {
        try (final Job<AggTable> job = ctx.pool().submit(frames, work, ctx,
                made -> made != null && made.heapBytes() <= SMALL_PARTIAL_BYTES)) {
            for (int frame = 0; frame < job.frames(); frame++) {
                final AggTable made = job.await(frame);
                final AggTable partial = made == null ? again.apply(frame) : made;
                try {
                    if (partial.groups() > 0) {
                        merge(partial, ctx);
                    }
                } finally {
                    partial.release();
                }
            }
        }
        settle(ctx);
    }

    /**
     * Works out the results that take a pass over their group's values, the percentiles', on the pool's threads, a
     * share of the groups a job's frame; the others are worked out as they are written.
     */
    private void settle(final QueryContext ctx) {
        final int groups = keys.size();
        // a single group too: the array its values are joined in is counted here
        if (groups == 0) {
            return;
        }
        for (final Accumulator accumulator : accumulators) {
            // the pool's threads, and this one, which runs a share the pool has not started
            final long settleBytes = accumulator.openSettle(groups, ctx.pool().threads() + 1);
            if (settleBytes == Accumulator.NOT_SETTLED) {
                continue;
            }
            holding.set(heapBytes() + settleBytes);
            final int shares = Math.min(groups, SETTLE_SHARES);
            try (final Job<Boolean> job = ctx.pool().submit(shares, share -> {
                for (int g = share; g < groups; g += shares) {
                    ctx.check();
                    accumulator.settle(g);
                }
                return true;
            }, ctx)) {
                for (int share = 0; share < shares; share++) {
                    job.await(share);
                }
            }
            accumulator.closeSettle();
        }
        holding.set(heapBytes());
    }

    /** Stops counting the table: it is let go. */
    void release() {
        holding.release();
        if (ahead != null) {
            ahead.removePartial(aheadBytes);
            aheadBytes = 0L;
        }
    }

    /** True once {@code ahead} had no room for the table. */
    boolean isRefused() {
        return refused;
    }

    private void count(final long bytes) {
        if (ahead == null) {
            holding.set(bytes);
        } else if (bytes <= aheadBytes || ahead.addPartial(bytes - aheadBytes)) {
            if (bytes < aheadBytes) {
                ahead.removePartial(aheadBytes - bytes);
            }
            aheadBytes = bytes;
        } else {
            refused = true;
        }
    }

    private long heapBytes() {
        long bytes = keys.heapBytes();
        for (final Accumulator accumulator : accumulators) {
            bytes += accumulator.heapBytes();
        }
        return bytes;
    }
}
