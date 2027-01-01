package dev.marregui.cdb.internal.store;

import java.nio.file.Files;
import java.util.List;
import java.util.function.LongPredicate;

import dev.marregui.cdb.Timestamps;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.partition.PartitionReader;
import dev.marregui.cdb.internal.store.partition.Retention;
import dev.marregui.cdb.internal.store.partition.Version;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;

/**
 * Which committed parts of a partition a commit's rows are written to, and how: the part a row falls in, whether rows
 * go after a part's own, whether they join the part after it, and whether a partition in one part is cut. A commit
 * asks twice: {@link #rewriteBytes} before it writes, to refuse what the disk has no room for, and
 * {@link DefaultWriter} as it writes. The answers can differ where a queued commit changed a partition in between.
 */
final class PartRules {

    /** 0001-01-01: before it, a partition by month or year may start where an earlier release put its start. */
    static final long YEAR_ONE_MICROS = -62_135_596_800_000_000L;

    private final boolean appendInPlace;
    private final TableDef def;
    private final boolean keyed;
    private final LateTail.Limits limits;
    private final TableState state;
    private final int ts;

    PartRules(final Store store, final TableState state, final TableDef def) {
        this.appendInPlace = store.appendInPlace;
        this.def = def;
        this.keyed = !def.dedupKeys().isEmpty();
        this.limits = store.partLimits;
        this.state = state;
        this.ts = def.timestampIndex();
    }

    /**
     * True when rows whose earliest designated timestamp is {@code first} can go after the committed rows of
     * {@code part} unchanged: every column has its files there, with no bytes past their committed ends, and every row
     * comes after the committed ones, or at the same timestamp when no dedup key can make it replace one. Without a
     * designated timestamp rows keep their written order, so they always can. Else the part is written anew.
     */
    boolean appendable(final Version part, final long first) {
        if (!appendInPlace) {
            return false;
        }
        final List<ColumnDef> columns = def.columns();
        for (int c = 0; c < columns.size(); c++) {
            final String name = columns.get(c).name();
            if (!Files.exists(part.dir.resolve(name + ".d"))
                    || columns.get(c).type().isVariable() && !Files.exists(part.dir.resolve(name + ".i"))) {
                return false;
            }
        }
        if (state.torn().contains(part.folder)) {
            return false;
        }
        return ts < 0 || first > part.maxTimestamp() || first == part.maxTimestamp() && !keyed;
    }

    /**
     * Whether {@code part}, all of its partition, is cut into parts to take {@code rows} rows, the earliest at
     * {@code first}: a long one of a time unit is when the rows cannot go after its own.
     */
    boolean cuts(final Version part, final long first, final int rows) {
        return ts >= 0 && def.partitionBy() != PartitionBy.NONE
                && part.rowCount() + rows > limits.pieceRows(part.rowCount()) && !appendable(part, first);
    }

    /**
     * Whether {@code rows} rows, the earliest at {@code first}, that fall in {@code part} go to {@code next}, the part
     * after it: {@code part} takes no more rows, and {@code next} with them is not over {@code pieceRows}. Rows that
     * fill a gap newest first would else be a part of their own per commit.
     */
    boolean joinsNext(final Version part, final Version next, final long first, final long rows,
            final long pieceRows) {
        return first > part.maxTimestamp() && next.rowCount() + rows <= pieceRows && !appendable(part, first);
    }

    /**
     * The position, in {@code partitions} in the order of their starts, of the part of the partition starting at
     * {@code floor} that a row at {@code t} falls in: the last that starts at or before it, else the partition's first;
     * -1 when the partition has no rows.
     */
    static int partAt(final List<Version> partitions, final long floor, final long t) {
        int lo = 0;
        int hi = partitions.size() - 1;
        while (lo <= hi) {
            final int mid = (lo + hi) >>> 1;
            final Version part = partitions.get(mid);
            if (part.lowerBound() < floor || part.lowerBound() == floor && part.minTimestamp() <= t) {
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (hi >= 0 && partitions.get(hi).lowerBound() == floor) {
            return hi;
        }
        return lo < partitions.size() && partitions.get(lo).lowerBound() == floor ? lo : -1;
    }

    /**
     * The most bytes of {@code partitions}, the published ones in the order of their starts, that writing the rows of
     * {@code pending} writes anew beside the versions it replaces: each part that the rows fall in and
     * {@link #appendable} refuses, by the earliest of its rows, as if written whole, and the tail of several parts,
     * whose rows may move. A partition whose start {@code dropped} accepts is not written anew: the rows in its range
     * start a new one.
     */
    long rewriteBytes(final List<Version> partitions, final RowBlock pending, final LongPredicate dropped) {
        if (partitions.isEmpty() || pending.size == 0) {
            return 0L;
        }
        // per committed part, by position, whether a pending row falls in it, and the earliest that does
        final boolean[] hit = new boolean[partitions.size()];
        final long[] earliest = new long[partitions.size()];
        // a row in [from, until) and before its partition's end falls in the part searched last: rows mostly come in
        // order, so most need no search
        final boolean nanos = def.hasNanosecondTimestamp();
        long from = Long.MAX_VALUE;
        long until = Long.MIN_VALUE;
        long endMicros = Long.MIN_VALUE;
        final int count = ts < 0 ? 1 : pending.size;
        for (int r = 0; r < count; r++) {
            final long t = ts < 0 ? Long.MIN_VALUE : pending.getLong(ts, r);
            final long micros = nanos ? Timestamps.microsFloor(t) : t;
            if (t >= from && t < until && micros < endMicros) {
                continue;
            }
            final long floor = ts < 0 ? Long.MIN_VALUE
                    : Retention.floor(def.timestampMicros(t), def.partitionBy());
            final int at = partAt(partitions, floor, t);
            from = t;
            // each row before year 1 of a table with partitions is searched: near the start of the range a partition's
            // start or end wraps
            endMicros = floor == Long.MIN_VALUE || floor >= YEAR_ONE_MICROS && floor <= micros
                    ? Retention.next(floor, def.partitionBy()) : Long.MIN_VALUE;
            until = at >= 0 && at + 1 < partitions.size() && partitions.get(at + 1).lowerBound() == floor
                    ? partitions.get(at + 1).minTimestamp() : Long.MAX_VALUE;
            if (at >= 0 && (!hit[at] || t < earliest[at])) {
                hit[at] = true;
                earliest[at] = t;
            }
        }
        long bytes = 0L;
        for (int i = 0; i < hit.length; i++) {
            if (hit[i] && !dropped.test(partitions.get(i).lowerBound())) {
                bytes += rewriteBytes(partitions, i, earliest[i]);
            }
        }
        return bytes;
    }

    // the bytes a rewrite of part writes for the columns added since part was written, NULL in every row: 8 a row of
    // index for a text column, its width for the others
    private long missingBytes(final Version part) {
        final List<ColumnDef> columns = def.columns();
        long bytes = 0L;
        for (int c = part.fileColumns; c < columns.size(); c++) {
            final int width = TableFiles.width(columns.get(c).type());
            bytes += part.rowCount() * (width < 0 ? Long.BYTES : width);
        }
        return bytes;
    }

    // the most committed bytes written anew for the rows that fall in the part at i, the earliest at first
    private long rewriteBytes(final List<Version> partitions, final int i, final long first) {
        final Version part = partitions.get(i);
        final boolean last = PartitionReader.partsEnd(partitions, i) == i + 1;
        // a partition in several parts has its last written anew once it is long, its rows after the others or not
        final boolean tail = last && i > 0 && partitions.get(i - 1).lowerBound() == part.lowerBound();
        if (!tail && appendable(part, first)) {
            return 0L;
        }
        // rows after a part that takes none are written with the next part of the partition, or alone
        final Version anew = !last && first > part.maxTimestamp() ? partitions.get(i + 1) : part;
        return anew.plainBytes() + missingBytes(anew);
    }
}
