package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.store.files.Growth;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;

/**
 * Writes a partition's new version folder: its committed rows, when it has a version, merged with a commit's new rows
 * in designated-timestamp order. The order is planned first as runs of committed and of new rows, found by a search
 * of the committed timestamps: a new row goes after every committed row of its timestamp, and with dedup keys
 * replaces the committed row of its timestamp and keys, as a stable merge (the committed row first on a tie)
 * followed by {@link Dedup}'s drop would order them. A commit's rows are deduplicated among themselves first, and the
 * committed rows never repeat their keys. Without a designated timestamp the new rows follow the committed ones. Each
 * column is then streamed run by run from the committed version's mapped files and the new rows' block into the new
 * files, through one buffer per file being written that goes to the file each time it fills, so a rewrite holds a
 * bounded number of bytes whatever the partition's size: the plan grows with the new rows only. Files are written
 * unforced, as the commit's other files are.
 * <p>
 * A partition can be of several parts, each a version folder ({@link #of}): the plan of a part and its new rows is then
 * written in slices, each as a folder of its own ({@link #writeSlice}) or after the rows of the part before it
 * ({@link #appendSlice}).
 */
public final class PartitionRewrite {

    // the most bytes gathered for one file before they are written to it: a sizing hint; a multiple of 8, so an index
    // entry never straddles two writes
    private static final int BUFFER_BYTES = 1 << 20;
    // committed rows read at a time: of one timestamp, their keys, to find those the new rows replace; of a SYMBOL
    // column whose dictionary is no longer the table's, their values, interned again: a sizing hint
    private static final int CHUNK_ROWS = 1024;
    // rows that lie one after another in the block from which one bulk copy is made of them: a sizing hint
    private static final int BULK_ROWS = 8;
    private static final VarHandle LONGS = MethodHandles.byteArrayViewVarHandle(long[].class,
            ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INTS = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

    private final List<SymbolTable> symbols;
    // the partition's committed version; null for a new partition
    private final Version old;
    private final long oldRows;
    private final RowBlock rows;
    private final int[] order;
    private final int[] keys;
    // the dictionary key of each row of rows, for the one SYMBOL column written; null to intern the values
    private final int[] symbolKeys;
    private final int ts;
    private final long[] one = new long[1];
    private final String[] texts = new String[CHUNK_ROWS];
    private final Sink data = new Sink();
    private final Sink index = new Sink();
    // the plan, or the slice of it being written, as pairs: a >= 0 the committed rows [a, b), a < 0 the new rows
    // order[~a, b); runs[0, runCount)
    private long[] runs = new long[16];
    private int runCount;
    private long mergedRows;
    // the whole plan and its rows, kept while slices of it are written
    private long[] planRuns;
    private int planRunCount;
    private long planRows;
    // per run of the plan, its rows and those of the runs before it
    private long[] planEnds;
    // the first committed row of the plan: those before it stay where they are
    private final long oldFrom;
    // the part a slice is appended to; null when it is written as new files
    private Version target;
    // per dedup key, the committed rows' values of one chunk, of the array its type reads into
    private long[][] keyLongs;
    private double[][] keyDoubles;
    private byte[][] keyBooleans;
    private String[][] keyTexts;

    private PartitionRewrite(final TableDef def, final List<SymbolTable> symbols, final Version old,
            final long oldFrom, final RowBlock rows, final int[] order, final int[] keys, final int[] symbolKeys) {
        this.symbols = symbols;
        this.old = old;
        this.oldRows = old == null ? 0L : old.rowCount();
        this.oldFrom = oldFrom;
        this.rows = rows;
        this.order = order;
        this.keys = keys;
        this.symbolKeys = symbolKeys;
        this.ts = def.timestampIndex();
    }

    /**
     * Writes the version folder {@code dir} of the committed rows of {@code old} (null for a new partition) and the
     * rows {@code order} of {@code rows}, ordered by {@link Dedup#order} on the dedup key columns {@code keys};
     * returns its row count. A folder of that name is deleted first. On a throw the folder is left as far as it got:
     * the caller deletes it.
     */
    public static int write(final Path dir, final TableDef def, final List<SymbolTable> symbols, final Version old,
            final RowBlock rows, final int[] order, final int[] keys) throws IOException {
        final long oldRows = old == null ? 0L : old.rowCount();
        if (oldRows > Integer.MAX_VALUE - order.length) {
            throw new CdbException("refuse partition over capacity [table=" + def.name() + ", rows="
                    + (oldRows + order.length) + ']', -1);
        }
        final PartitionRewrite rewrite = new PartitionRewrite(def, symbols, old, 0L, rows, order, keys, null);
        rewrite.plan();
        createFolder(dir);
        rewrite.columns(dir, def);
        return (int) rewrite.mergedRows;
    }

    /**
     * The plan of the committed rows of {@code old} from row {@code from} and the rows {@code order} of {@code rows},
     * as {@link #write} merges them, to be written in slices. No committed row before {@code from} has the timestamp of
     * a new row. The table has a designated timestamp.
     */
    public static PartitionRewrite of(final TableDef def, final List<SymbolTable> symbols, final Version old,
            final long from, final RowBlock rows, final int[] order, final int[] keys) {
        final PartitionRewrite rewrite = new PartitionRewrite(def, symbols, old, from, rows, order, keys, null);
        rewrite.plan();
        rewrite.planRuns = rewrite.runs;
        rewrite.planRunCount = rewrite.runCount;
        rewrite.planRows = rewrite.mergedRows;
        rewrite.planEnds = new long[rewrite.runCount / 2];
        long end = 0L;
        for (int s = 0; s < rewrite.runCount; s += 2) {
            final long a = rewrite.runs[s];
            end += rewrite.runs[s + 1] - (a < 0L ? ~a : a);
            rewrite.planEnds[s / 2] = end;
        }
        rewrite.runs = new long[16];
        return rewrite;
    }

    /** The rows of the whole plan. */
    public long rowCount() {
        return planRows;
    }

    /**
     * The first row of the plan, from {@code row} on, whose timestamp is not that of the row before it, or the row
     * count when there is none: where a slice can end, as the rows of one timestamp stay in one part.
     */
    public long boundary(final long row) {
        if (row <= 0L || row >= planRows) {
            return Math.clamp(row, 0L, planRows);
        }
        final long before = timestamp(row - 1L);
        if (timestamp(row) != before) {
            return row;
        }
        // one timestamp can have most of the rows
        long lo = row + 1L;
        long hi = planRows;
        while (lo < hi) {
            final long mid = (lo + hi) >>> 1;
            if (timestamp(mid) == before) {
                lo = mid + 1L;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** The timestamp of the plan's row {@code row}. */
    public long timestamp(final long row) {
        if (row < 0L || row >= planRows) {
            throw new IllegalArgumentException("refuse row outside the plan [row=" + row + ", rows=" + planRows + ']');
        }
        // the first run that ends after row
        final int found = Arrays.binarySearch(planEnds, row);
        final int run = found < 0 ? ~found : found + 1;
        final long a = planRuns[2 * run];
        final long fromEnd = planEnds[run] - row;
        if (a < 0L) {
            return rows.getLong(ts, order[(int) (planRuns[2 * run + 1] - fromEnd)]);
        }
        old.longs(ts, planRuns[2 * run + 1] - fromEnd, 1, one);
        return one[0];
    }

    /** Writes the plan's rows {@code [from, to)} as the version folder {@code dir}; on a throw as {@link #write}. */
    public void writeSlice(final Path dir, final TableDef def, final long from, final long to) throws IOException {
        slice(from, to);
        createFolder(dir);
        columns(dir, def);
    }

    /**
     * Writes the plan's rows {@code [from, to)} after the committed rows of {@code part}, which has files for every
     * column and no byte past them, and whose rows all come before these. On a throw bytes may lie past its rows.
     */
    public void appendSlice(final Version part, final TableDef def, final long from, final long to)
            throws IOException {
        slice(from, to);
        target = part;
        try {
            columns(part.dir, def);
        } finally {
            target = null;
        }
    }

    private void columns(final Path dir, final TableDef def) throws IOException {
        for (int c = 0; c < def.columns().size(); c++) {
            column(c, dir, def.columns().get(c).name());
        }
    }

    // makes runs the rows [from, to) of the plan
    private void slice(final long from, final long to) {
        runCount = 0;
        mergedRows = 0L;
        long at = 0L;
        for (int s = 0; s < planRunCount && at < to; s += 2) {
            final long a = planRuns[s];
            final long first = a < 0L ? ~a : a;
            final long length = planRuns[s + 1] - first;
            final long skip = Math.max(0L, from - at);
            final long end = Math.min(length, to - at);
            if (skip < end) {
                if (a < 0L) {
                    addNew((int) (first + skip), (int) (first + end));
                } else {
                    addOld(first + skip, first + end);
                }
            }
            at += length;
        }
    }

    /** Makes {@code dir} an empty folder: one of this name is an orphan of a commit that crashed before naming it. */
    public static void createFolder(final Path dir) throws IOException {
        StoreFiles.deleteFolder(dir);
        StoreFiles.createFolder(dir);
    }

    /**
     * Writes the files of column {@code c} of a new partition into its folder {@code dir}, which exists, from the rows
     * {@code order} of {@code rows}: with every column written once, the folder {@link #write} gives. A SYMBOL column
     * is written by {@code symbolKeys}, its dictionary key per row of {@code rows}. Reads the block only, so the
     * columns of a commit are written on several threads at once. On a throw the files are left as far as they got.
     */
    public static void writeColumn(final Path dir, final TableDef def, final RowBlock rows, final int[] order,
            final int c, final int[] symbolKeys) throws IOException {
        final PartitionRewrite rewrite =
                new PartitionRewrite(def, List.of(), null, 0L, rows, order, new int[0], symbolKeys);
        rewrite.plan();
        rewrite.column(c, dir, def.columns().get(c).name());
    }

    /**
     * Writes into the existing folder {@code dir} the files of the columns {@code columns} alone, each holding the
     * values of {@code rows} in their order, SYMBOL values interned in the table's dictionaries: a partition whose
     * other columns keep the files they had.
     */
    public static void writeColumns(final Path dir, final TableDef def, final List<SymbolTable> symbols,
            final RowBlock rows,
            final int[] columns) throws IOException {
        final int[] order = new int[rows.size];
        for (int r = 0; r < order.length; r++) {
            order[r] = r;
        }
        final PartitionRewrite rewrite = new PartitionRewrite(def, symbols, null, 0L, rows, order, new int[0],
                null);
        rewrite.plan();
        for (final int c : columns) {
            rewrite.column(c, dir, def.columns().get(c).name());
        }
    }

    private void column(final int c, final Path dir, final String name) throws IOException {
        if (rows.types[c].isVariable()) {
            variable(c, dir.resolve(name + ".d"), dir.resolve(name + ".i"));
        } else {
            fixed(c, dir.resolve(name + ".d"));
        }
    }

    private void plan() {
        final int k = order.length;
        if (ts < 0 || oldRows == 0L) {
            addOld(oldFrom, oldRows);
            addNew(0, k);
            return;
        }
        long i = oldFrom;
        int j = 0;
        while (j < k) {
            final long t = rows.getLong(ts, order[j]);
            int to = j + 1;
            while (to < k && rows.getLong(ts, order[to]) == t) {
                to++;
            }
            if (keys.length == 0) {
                final long after = seek(i, t, false);
                addOld(i, after);
                i = after;
            } else {
                final long tied = seek(i, t, true);
                addOld(i, tied);
                final long after = seek(tied, t, false);
                keepUnreplaced(tied, after, j, to);
                i = after;
            }
            addNew(j, to);
            j = to;
        }
        addOld(i, oldRows);
    }

    /**
     * The first committed row from {@code from} whose timestamp is above {@code t}, or at it when {@code atOrAbove};
     * the row count when none is. A gallop from {@code from}, then a binary search: the new rows come in timestamp
     * order, so each search starts where the last ended.
     */
    private long seek(final long from, final long t, final boolean atOrAbove) {
        long lo = from;
        long hi = from;
        long step = 1L;
        while (hi < oldRows && below(hi, t, atOrAbove)) {
            lo = hi + 1L;
            hi += step;
            step <<= 1;
        }
        hi = Math.min(hi, oldRows);
        while (lo < hi) {
            final long mid = (lo + hi) >>> 1;
            if (below(mid, t, atOrAbove)) {
                lo = mid + 1L;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private boolean below(final long row, final long t, final boolean atOrAbove) {
        old.longs(ts, row, 1, one);
        return atOrAbove ? one[0] < t : one[0] <= t;
    }

    /**
     * Plans the committed rows {@code [from, to)}, all of the timestamp of the new rows {@code order[j, jTo)}, less
     * those whose keys one of the new rows has: the committed rows' keys are read a chunk at a time and looked up among
     * the new rows' by hash.
     */
    private void keepUnreplaced(final long from, final long to, final int j, final int jTo) {
        if (from == to) {
            return;
        }
        final int g = jTo - j;
        final long[] hashes = new long[g];
        for (int x = 0; x < g; x++) {
            hashes[x] = newHash(order[j + x]);
        }
        final int[] byHash = Dedup.stableOrder(hashes, g);
        final long[] sorted = new long[g];
        for (int x = 0; x < g; x++) {
            sorted[x] = hashes[byHash[x]];
        }
        long kept = from;
        for (long at = from; at < to; at += CHUNK_ROWS) {
            final int n = (int) Math.min(CHUNK_ROWS, to - at);
            readKeys(at, n);
            for (int x = 0; x < n; x++) {
                if (replaced(x, sorted, byHash, j)) {
                    addOld(kept, at + x);
                    kept = at + x + 1L;
                }
            }
        }
        addOld(kept, to);
    }

    // true when committed row x of the chunk read has the keys of one of the new rows order[j + byHash[...]]
    private boolean replaced(final int x, final long[] sorted, final int[] byHash, final int j) {
        final long h = oldHash(x);
        int at = Arrays.binarySearch(sorted, h);
        if (at < 0) {
            return false;
        }
        while (at > 0 && sorted[at - 1] == h) {
            at--;
        }
        for (; at < sorted.length && sorted[at] == h; at++) {
            if (sameKeys(x, order[j + byHash[at]])) {
                return true;
            }
        }
        return false;
    }

    // the keys of the committed rows [at, at + n) into the chunk arrays, made on the first read
    private void readKeys(final long at, final int n) {
        if (keyLongs == null) {
            keyLongs = new long[keys.length][];
            keyDoubles = new double[keys.length][];
            keyBooleans = new byte[keys.length][];
            keyTexts = new String[keys.length][];
            for (int kk = 0; kk < keys.length; kk++) {
                switch (rows.types[keys[kk]]) {
                    case LONG, TIMESTAMP, TIMESTAMP_NS -> keyLongs[kk] = new long[CHUNK_ROWS];
                    case UUID -> keyLongs[kk] = new long[2 * CHUNK_ROWS];
                    case DOUBLE -> keyDoubles[kk] = new double[CHUNK_ROWS];
                    case BOOLEAN -> keyBooleans[kk] = new byte[CHUNK_ROWS];
                    case SYMBOL, VARCHAR, JSON -> keyTexts[kk] = new String[CHUNK_ROWS];
                    case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Dedup.arrayKey(keys[kk]);
                }
            }
        }
        for (int kk = 0; kk < keys.length; kk++) {
            final int c = keys[kk];
            switch (rows.types[c]) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> old.longs(c, at, n, keyLongs[kk]);
                case UUID -> old.uuids(c, at, n, keyLongs[kk]);
                case DOUBLE -> old.doubles(c, at, n, keyDoubles[kk]);
                case BOOLEAN -> old.booleans(c, at, n, keyBooleans[kk]);
                case SYMBOL, VARCHAR, JSON -> old.texts(c, at, n, keyTexts[kk]);
                case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Dedup.arrayKey(c);
            }
        }
    }

    private long newHash(final int r) {
        long h = 1L;
        for (final int c : keys) {
            final long v = switch (rows.types[c]) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> rows.getLong(c, r);
                case UUID -> Uuids.hash(rows.uuidHigh(c, r), rows.uuidLow(c, r));
                case DOUBLE -> Double.doubleToLongBits(rows.getDouble(c, r));
                case BOOLEAN -> rows.getBits(c, r);
                case SYMBOL, VARCHAR, JSON -> Objects.hashCode(rows.textAt(c, r));
                case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Dedup.arrayKey(c);
            };
            h = h * 0x9E3779B97F4A7C15L + v;
        }
        return h ^ (h >>> 31);
    }

    private long oldHash(final int x) {
        long h = 1L;
        for (int kk = 0; kk < keys.length; kk++) {
            final long v = switch (rows.types[keys[kk]]) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> keyLongs[kk][x];
                case UUID -> Uuids.hash(keyLongs[kk][2 * x], keyLongs[kk][2 * x + 1]);
                case DOUBLE -> Double.doubleToLongBits(keyDoubles[kk][x]);
                case BOOLEAN -> keyBooleans[kk][x];
                case SYMBOL, VARCHAR, JSON -> Objects.hashCode(keyTexts[kk][x]);
                case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Dedup.arrayKey(keys[kk]);
            };
            h = h * 0x9E3779B97F4A7C15L + v;
        }
        return h ^ (h >>> 31);
    }

    private boolean sameKeys(final int x, final int r) {
        for (int kk = 0; kk < keys.length; kk++) {
            final int c = keys[kk];
            final boolean same = switch (rows.types[c]) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> keyLongs[kk][x] == rows.getLong(c, r);
                case UUID -> keyLongs[kk][2 * x] == rows.uuidHigh(c, r)
                        && keyLongs[kk][2 * x + 1] == rows.uuidLow(c, r);
                case DOUBLE -> Double.doubleToLongBits(keyDoubles[kk][x])
                        == Double.doubleToLongBits(rows.getDouble(c, r));
                case BOOLEAN -> keyBooleans[kk][x] == rows.getBits(c, r);
                case SYMBOL, VARCHAR, JSON -> Objects.equals(keyTexts[kk][x], rows.textAt(c, r));
                case DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw Dedup.arrayKey(c);
            };
            if (!same) {
                return false;
            }
        }
        return true;
    }

    private void addOld(final long from, final long to) {
        if (from == to) {
            return;
        }
        mergedRows += to - from;
        if (runCount > 0 && runs[runCount - 2] >= 0L && runs[runCount - 1] == from) {
            runs[runCount - 1] = to;
        } else {
            addRun(from, to);
        }
    }

    private void addNew(final int from, final int to) {
        if (from == to) {
            return;
        }
        mergedRows += to - from;
        if (runCount > 0 && runs[runCount - 2] < 0L && runs[runCount - 1] == from) {
            runs[runCount - 1] = to;
        } else {
            addRun(~(long) from, to);
        }
    }

    private void addRun(final long a, final long b) {
        if (runCount == runs.length) {
            runs = Arrays.copyOf(runs, Growth.doubled(runs.length, "row runs"));
        }
        runs[runCount++] = a;
        runs[runCount++] = b;
    }

    // whether the committed version has files of column c; a column added after it was written reads NULL there
    private boolean filed(final int c) {
        return old != null && c < old.fileColumns;
    }

    /** Writes fixed-width column {@code c} as {@code file}, run by run. */
    private void fixed(final int c, final Path file) throws IOException {
        final CdbType type = rows.types[c];
        final int width = TableFiles.width(type);
        final SymbolKeys interned = type == CdbType.SYMBOL && symbolKeys == null
                ? new SymbolKeys(symbols.get(c), rows, c) : null;
        data.open(file, mergedRows * width, target == null ? -1L : target.rowCount() * width);
        for (int s = 0; s < runCount; s += 2) {
            final long a = runs[s];
            final long b = runs[s + 1];
            if (a < 0L) {
                newFixed(c, type, (int) ~a, (int) b, interned);
            } else if (!filed(c)) {
                nullFixed(c, type, b - a);
            } else if (type == CdbType.SYMBOL) {
                oldSymbols(c, a, b);
            } else {
                oldBytes(c, type, a * width, b * width);
            }
        }
        data.finish();
    }

    private void newFixed(
            final int c,
            final CdbType type,
            final int from,
            final int to,
            final SymbolKeys interned
    ) throws IOException {
        if (type == CdbType.SYMBOL) {
            for (int pos = from; pos < to; pos++) {
                data.putInt(interned == null ? symbolKeys[order[pos]] : interned.key(order[pos]));
            }
            return;
        }
        int pos = from;
        while (pos < to) {
            int end = pos + 1;
            while (end < to && order[end] == order[end - 1] + 1) {
                end++;
            }
            if (end - pos < BULK_ROWS) {
                scattered(c, type, pos, end);
            } else {
                consecutive(c, TableFiles.width(type), order[pos], end - pos);
            }
            pos = end;
        }
    }

    // rows [row, row + n) of the block, of a column whose values take width bytes
    private void consecutive(final int c, final int width, final int row, final int n) throws IOException {
        int done = 0;
        while (done < n) {
            final int count = Math.min(n - done, data.room(width) / width);
            rows.copyFixed(c, row + done, count, data.bytes(), data.at());
            data.advance(count * width);
            done += count;
        }
    }

    private void scattered(final int c, final CdbType type, final int from, final int to) throws IOException {
        for (int pos = from; pos < to; pos++) {
            final int r = order[pos];
            switch (type) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> data.putLong(rows.getLong(c, r));
                case UUID -> {
                    data.putLong(rows.uuidHigh(c, r));
                    data.putLong(rows.uuidLow(c, r));
                }
                case DOUBLE -> data.putLong(Double.doubleToRawLongBits(rows.getDouble(c, r)));
                case BOOLEAN -> data.putByte(rows.getBits(c, r));
                case SYMBOL, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw new IllegalArgumentException(
                        "refuse variable-length value as fixed width [column=" + c + ']');
            }
        }
    }

    // count NULLs of a column the committed version has no file of, as a commit's block holds them
    private void nullFixed(final int c, final CdbType type, final long count) throws IOException {
        for (long i = 0L; i < count; i++) {
            switch (type) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> data.putLong(Long.MIN_VALUE);
                case UUID -> {
                    data.putLong(Uuids.NULL_HALF);
                    data.putLong(Uuids.NULL_HALF);
                }
                case DOUBLE -> data.putLong(Double.doubleToRawLongBits(Double.NaN));
                case BOOLEAN -> data.putByte(rows.nullBits(c));
                case SYMBOL -> data.putInt(-1);
                case VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw new IllegalArgumentException(
                        "refuse variable-length value as fixed width [type=" + type + ']');
            }
        }
    }

    // the committed SYMBOL rows [from, to) of column c: their keys as they lie when they are of the table's dictionary,
    // else each value interned again in it: a column change opens every version again with the table's dictionaries, so
    // the second is for a version no change has reached
    private void oldSymbols(final int c, final long from, final long to) throws IOException {
        final SymbolTable table = symbols.get(c);
        if (old.hasKeysOf(c, table)) {
            long at = from;
            while (at < to) {
                final int n = (int) Math.min(to - at, data.room(Integer.BYTES) / Integer.BYTES);
                old.copyKeys(c, at, n, data.bytes(), data.at());
                data.advance(n * Integer.BYTES);
                at += n;
            }
            return;
        }
        for (long at = from; at < to; at += CHUNK_ROWS) {
            final int n = (int) Math.min(CHUNK_ROWS, to - at);
            old.texts(c, at, n, texts);
            for (int x = 0; x < n; x++) {
                data.putInt(table.intern(texts[x]));
            }
        }
        Arrays.fill(texts, null);
    }

    // the committed bytes [from, to) of column c's data file, as they lie there
    private void oldBytes(final int c, final CdbType type, final long from, final long to) throws IOException {
        long at = from;
        while (at < to) {
            final int n = (int) Math.min(to - at, data.room());
            old.copyData(c, type, at, data.bytes(), data.at(), n);
            data.advance(n);
            at += n;
        }
    }

    /**
     * Writes variable-length column {@code c} as {@code dataFile} and {@code indexFile}, run by run; refused before a
     * byte is written when its values pass 2 GB, the most an offset of its readers can reach.
     */
    private void variable(final int c, final Path dataFile, final Path indexFile) throws IOException {
        final long total = valueBytes(c);
        final long base = target == null ? 0L : target.dataBytes(c);
        if (base + total > Integer.MAX_VALUE) {
            throw new CdbException("refuse " + TableFiles.valueName(rows.types[c])
                    + " column over 2 GB in one partition [file=" + dataFile + ", bytes=" + (base + total) + ']', -1);
        }
        index.open(indexFile, mergedRows * Long.BYTES, target == null ? -1L : target.rowCount() * Long.BYTES);
        data.open(dataFile, total, target == null ? -1L : base);
        long out = base;
        for (int s = 0; s < runCount; s += 2) {
            final long a = runs[s];
            final long b = runs[s + 1];
            if (a < 0L) {
                out = newValues(c, (int) ~a, (int) b, out);
            } else if (!filed(c)) {
                for (long i = a; i < b; i++) {
                    index.putLong(~out);
                }
            } else {
                out = oldValues(c, a, b, out);
            }
        }
        index.finish();
        data.finish();
    }

    // the bytes of the values of variable-length column c in the rows of runs
    private long valueBytes(final int c) {
        long total = 0L;
        for (int s = 0; s < runCount; s += 2) {
            final long a = runs[s];
            final long b = runs[s + 1];
            if (a < 0L) {
                for (int pos = (int) ~a; pos < b; pos++) {
                    total += Math.max(0, rows.valueLength(c, order[pos]));
                }
            } else if (filed(c)) {
                total += old.valueEnd(c, b - 1L) - old.valueEnd(c, a - 1L);
            }
        }
        return total;
    }

    // the new rows order[from, to) of variable-length column c, the first starting at out; returns where the next
    // starts. Values that lie one after another in the block are copied at once
    private long newValues(final int c, final int from, final int to, final long out) throws IOException {
        long end = out;
        long runFrom = 0L;
        long runTo = 0L;
        for (int pos = from; pos < to; pos++) {
            final int r = order[pos];
            final int length = rows.valueLength(c, r);
            if (length < 0) {
                index.putLong(~end);
                continue;
            }
            end += length;
            index.putLong(end);
            final long start = rows.valueStart(c, r);
            if (start != runTo) {
                blockBytes(c, runFrom, runTo);
                runFrom = start;
            }
            runTo = start + length;
        }
        blockBytes(c, runFrom, runTo);
        return end;
    }

    // the bytes [from, to) of variable-length column c of the block
    private void blockBytes(final int c, final long from, final long to) throws IOException {
        long at = from;
        while (at < to) {
            final int n = (int) Math.min(to - at, data.room());
            rows.copyBytes(c, at, data.bytes(), data.at(), n);
            data.advance(n);
            at += n;
        }
    }

    // the committed rows [from, to) of variable-length column c, the first starting at out; returns where the next
    // starts
    private long oldValues(final int c, final long from, final long to, final long out) throws IOException {
        final long start = old.valueEnd(c, from - 1L);
        long end = start;
        long base = out;
        long at = from;
        while (at < to) {
            final int n = (int) Math.min(to - at, index.room() / Long.BYTES);
            final long pieceEnd = old.copyEnds(c, at, n, index.bytes(), index.at(), base);
            index.advance(n * Long.BYTES);
            base += pieceEnd - end;
            end = pieceEnd;
            at += n;
        }
        final CdbType type = rows.types[c];
        long done = start;
        while (done < end) {
            final int n = (int) Math.min(end - done, data.room());
            old.copyData(c, type, done, data.bytes(), data.at(), n);
            data.advance(n);
            done += n;
        }
        return out + (end - start);
    }

    /**
     * One file being written: bytes gather in a buffer that is written to the file, unforced, each time it fills,
     * the first time as a new file, or each time at its place in a file that exists. The buffer is kept for the next
     * file, grown to what a file needs up to {@link #BUFFER_BYTES}; its length stays a multiple of 8.
     * {@link ParquetInflate} writes through one per file too.
     */
    static final class Sink {

        private byte[] buffer = new byte[0];
        private int used;
        private Path file;
        private boolean created;
        // where the next bytes go in a file that exists; -1 for a new file
        private long position;

        // starts the file, of about bytes bytes
        void open(final Path file, final long bytes) {
            open(file, bytes, -1L);
        }

        // as open, the bytes written from position on in a file that exists; -1 for a new file
        void open(final Path file, final long bytes, final long position) {
            this.position = position;
            final int want = (int) Math.min(BUFFER_BYTES, Math.max(Long.BYTES, (bytes + 7L) & ~7L));
            if (buffer.length < want) {
                buffer = new byte[want];
            }
            this.file = file;
            this.used = 0;
            this.created = false;
        }

        // the room left in the buffer, written to the file first when it is full: never 0
        int room() throws IOException {
            return room(1);
        }

        // the room left, at least least bytes, no more than the file is long
        int room(final int least) throws IOException {
            if (buffer.length - used < least) {
                flush();
            }
            return buffer.length - used;
        }

        byte[] bytes() {
            return buffer;
        }

        int at() {
            return used;
        }

        // n bytes were copied into the buffer at at()
        void advance(final int n) {
            used += n;
        }

        void putLong(final long value) throws IOException {
            if (buffer.length - used < Long.BYTES) {
                flush();
            }
            LONGS.set(buffer, used, value);
            used += Long.BYTES;
        }

        void putInt(final int value) throws IOException {
            if (buffer.length - used < Integer.BYTES) {
                flush();
            }
            INTS.set(buffer, used, value);
            used += Integer.BYTES;
        }

        void putByte(final byte value) throws IOException {
            if (used == buffer.length) {
                flush();
            }
            buffer[used++] = value;
        }

        void putBytes(final byte[] bytes) throws IOException {
            int done = 0;
            while (done < bytes.length) {
                final int n = Math.min(room(), bytes.length - done);
                System.arraycopy(bytes, done, buffer, used, n);
                used += n;
                done += n;
            }
        }

        // writes what the buffer holds; the file is created even when it holds nothing
        void finish() throws IOException {
            flush();
            file = null;
        }

        private void flush() throws IOException {
            final ByteBuffer pending = ByteBuffer.wrap(buffer, 0, used);
            if (position >= 0L) {
                StoreFiles.writeAt(file, position, pending, false);
                position += used;
            } else if (created) {
                StoreFiles.append(file, pending, false);
            } else {
                StoreFiles.writeNew(file, pending, false);
                created = true;
            }
            used = 0;
        }
    }
}
