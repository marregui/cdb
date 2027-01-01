package dev.marregui.cdb.internal.exec;

import java.util.ArrayList;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.store.TableWriter;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;
import dev.marregui.cdb.internal.vector.QueryMemory;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * What {@code REPLACE WHERE} adds to an INSERT: the rows of the ranges leave with the commit that writes the new ones.
 * A partition whose rows all lie in the ranges is dropped, one that holds others too is written again with those, and
 * one without a row in the ranges keeps its files. A table without partitions is written again whole.
 */
final class ReplaceRunner {

    private ReplaceRunner() {
    }

    /** Refuses a page with a designated timestamp, its column {@code timestamp}, that is NULL or in no range. */
    static void check(final Plan.TimeRanges ranges, final TableDef def, final Page page, final int timestamp) {
        final Vector values = page.columns[timestamp];
        for (int r = 0; r < page.size; r++) {
            final long value = values.getLong(r);
            if (value == Vector.NULL_LONG) {
                throw new CdbException("cannot replace rows by a row with a NULL timestamp [table=" + def.name()
                        + ", column=" + def.columns().get(def.timestampIndex()).name() + ']', -1);
            }
            if (!ranges.holds(value)) {
                throw new CdbException("cannot replace rows by a row outside the range [table=" + def.name()
                        + ", column=" + def.columns().get(def.timestampIndex()).name() + ", timestamp="
                        + PlanText.instant(value, ranges.nanos()) + ']', -1);
            }
        }
    }

    /**
     * Takes the rows of {@code ranges} out of the table at {@code writer}'s next commit, and appends again the rows
     * their partitions keep; false, with the writer as it was, when the table holds no row in them. Refuses ranges
     * that touch a detached partition. The writer is held, so the snapshot read here holds every answered commit.
     */
    static boolean remove(
            final Plan.TimeRanges ranges,
            final Store store,
            final TableWriter writer,
            final QueryMemory.Holding pending,
            final QueryContext ctx
    ) {
        final String table = writer.def().name();
        final long[] from = ranges.from();
        final long[] to = ranges.to();
        for (int k = 0; k < from.length; k++) {
            writer.refuseDetached(
                    ranges.nanos() && from[k] != Long.MIN_VALUE ? Timestamps.microsFloor(from[k]) : from[k],
                    to[k] == Long.MAX_VALUE ? to[k] : (ranges.nanos() ? Timestamps.microsFloor(to[k]) : to[k]) + 1);
        }
        try (final TableReader reader = store.freshReader(table)) {
            final TableDef def = reader.def();
            final boolean partitioned = UpdateRunner.isPartitioned(def);
            final List<PartitionReader> partitions = reader.partitions();
            final List<Frames.Frame> kept = new ArrayList<>();
            boolean found = false;
            int end;
            for (int i = 0; i < partitions.size(); i = end) {
                // a drop takes every part of the partition, those without a row in the ranges too
                end = PartitionReader.partsEnd(partitions, i);
                final List<Frames.Frame> rest = new ArrayList<>();
                boolean cut = false;
                for (int part = i; part < end; part++) {
                    cut |= keep(partitions.get(part), part, def.timestampIndex(), from, to, rest);
                }
                if (cut && partitioned) {
                    writer.dropPartition(partitions.get(i).lowerBound());
                }
                if (cut || !partitioned) {
                    kept.addAll(rest);
                }
                found |= cut;
            }
            if (!found) {
                return false;
            }
            if (!partitioned) {
                writer.truncate();
            }
            final Plan.Scan all = UpdateRunner.scanOf(table, def);
            for (final Frames.Frame frame : kept) {
                try (final Cursor scan = new ScanCursor(all, reader, null, frame)) {
                    Page page;
                    while ((page = scan.next()) != null) {
                        ctx.check();
                        pending.add(page.usedBytes());
                        for (int r = 0; r < page.size; r++) {
                            UpdateRunner.append(writer, all.fields(), def.timestampIndex(), page, r, null, 0);
                        }
                    }
                }
            }
            return true;
        }
    }

    /**
     * Adds to {@code kept} the rows of partition {@code p}, the reader's {@code index}, that lie in none of the ranges;
     * true when one lies in them.
     */
    private static boolean keep(
            final PartitionReader p,
            final int index,
            final int timestamp,
            final long[] from,
            final long[] to,
            final List<Frames.Frame> kept
    ) {
        long next = 0;
        boolean found = false;
        for (int k = 0; k < from.length && p.rowCount() > 0; k++) {
            if (p.maxTimestamp() < from[k] || p.minTimestamp() > to[k]) {
                continue;
            }
            final long first = p.rowAtOrAfter(timestamp, from[k]);
            final long end = to[k] == Long.MAX_VALUE ? p.rowCount() : p.rowAtOrAfter(timestamp, to[k] + 1);
            if (first < end) {
                if (next < first) {
                    kept.add(new Frames.Frame(index, next, first));
                }
                next = end;
                found = true;
            }
        }
        if (next < p.rowCount()) {
            kept.add(new Frames.Frame(index, next, p.rowCount()));
        }
        return found;
    }
}
