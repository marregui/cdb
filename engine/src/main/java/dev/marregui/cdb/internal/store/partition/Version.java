package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.jetbrains.annotations.TestOnly;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.Uuids;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.Compare;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.vector.SymbolDictionary;
import dev.marregui.cdb.internal.vector.Vector;

/**
 * One version folder of a partition: its column files are mapped on a column's first read, into one shared arena, and
 * stay mapped until the version is dropped or {@link #releaseIfIdle} finds it idle; the next read maps again. The
 * table's state counts the holders ({@link #refs}, guarded by the state's lock) and frees the version when the last
 * lets go: the arena is closed and the folder deleted. Reads are stateless, so one version serves every reader thread
 * at once. Column files: {@code <col>.d} fixed width (8 bytes LONG, TIMESTAMP, DOUBLE; 16 bytes UUID; 1 byte BOOLEAN; a
 * 4-byte key SYMBOL), VARCHAR {@code <col>.i} (8-byte end offsets, a NULL as the end's complement) and {@code <col>.d}
 * (UTF-8), little-endian; an array column the same two files, its {@code <col>.d} the elements, 8 bytes each. In a
 * compressed partition ({@link #packed}) a fixed-width column can have the one file {@code <col>.z} instead
 * ({@link PackedColumn}), which its reads decode. A file
 * may run past what the committed rows need (an append in place that failed leaves bytes after the committed end): the
 * version reads by its row count, never by a file's size.
 * <p>
 * Each read pins the version for its length ({@link Pins}), so a release closes the arena only while no read is in
 * flight, and a read that meets a release waits for it on the version's lock.
 * <p>
 * Each version keeps, per column, what its reads derive once: a {@link ZoneMap} of an 8-byte column, a
 * {@link TextCache} of a VARCHAR column, the last constant a filter compared a text column with, whether a SYMBOL
 * column holds a NULL. Each is built on first use by whichever reader thread needs it and published through an
 * atomic array; two threads that race build equal ones, and one wins. They live on the heap and survive a release. A
 * version that appends in place to another, its rows below the other's row count the other's bytes, starts from the
 * other's zone maps and NULL answers for those rows, so a scan reads again only the rows the other did not cover.
 */
public final class Version implements PartitionReader {

    static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    static final ValueLayout.OfDouble DOUBLE_LE = ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final int TEXT_UNIT = TableFiles.unit(CdbType.VARCHAR);
    private static final VarHandle BYTES_AS_LONGS = MethodHandles.byteArrayViewVarHandle(long[].class,
            ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle BYTES_AS_INTS = MethodHandles.byteArrayViewVarHandle(int[].class,
            ByteOrder.LITTLE_ENDIAN);
    // keys summed in one loop: with 64 on an M2 Max 0.23 ns a key against 0.58 a row, for a key one row in 1,000 holds.
    // With 128 a query of one such key took 9 to 12 % less on four x86 machines, with 256 the same as with 128. Among
    // 100 keys or fewer, where most groups hold the key, the loop alone took up to 10 % more than with 64 (2027-01-02)
    private static final int KEY_GROUP = 128;
    private static final int NULL_UNKNOWN = 0;
    private static final int NULL_NONE = 1;
    private static final int NULL_SOME = 2;

    public final Path dir;
    public final String folder;
    /** The leading columns of the definition that have files in this version; the rest were added later. */
    public final int fileColumns;
    // the snapshots holding this version; guarded by the owning TableState's lock
    private int refs;
    /**
     * True for a version written as a compressed partition: the table's transaction file says so, and only then can a
     * column's file be a packed one.
     */
    public final boolean packed;
    /** The file of a detached partition kept as Parquet, which this version never maps; null for column files. */
    public final Path parquetFile;

    private final CdbType[] types;
    // per column, whether it is a BOOLEAN one that reads false where it has no file; longer than types once
    // addNullAsFalse ran; the table's writer replaces the array there, whole, and reader threads read it
    private volatile boolean[] nullAsFalse;
    private final Path[] dataFiles;
    private final Path[] indexFiles;
    private final long[] dataLength;
    // per column, whether its data file is a PackedColumn
    private final boolean[] packedFiles;
    private final SymbolTable[] symbols;
    // per SYMBOL column, the keys its dictionary had given when this version was opened, its rows' keys all among them
    private final int[] keySizes;
    private final Mappings mappings;
    private final long rowCount;
    private final long lowerBound;
    private final long minTimestamp;
    private final long maxTimestamp;
    private final long mappedBytes;
    private final long plainBytes;
    private final AtomicReferenceArray<Mapped> columns;
    private final AtomicReferenceArray<ZoneMap> zones;
    private final AtomicReferenceArray<TextCache> textCaches;
    private final AtomicReferenceArray<Probe> probes;
    // per column, NULL_UNKNOWN until mayHoldNull first reads it, then NULL_NONE or NULL_SOME; the rows never change
    private final AtomicIntegerArray nulls;
    // per column, the rows below which a SYMBOL column is known to hold no NULL, from the version appended to
    private final long[] nullFreeRows;
    // per SYMBOL column, the rows from the first whose keys are known to be sound; reader threads write and read it
    private final AtomicLongArray soundKeyRows;
    private final Object lock = new Object();
    // null until the first read, which makes it under the lock; reader threads and releases read it. Kept from then on
    private volatile Pins pins;
    // guarded by lock
    private Arena arena;
    // guarded by lock: the mappings the arena holds
    private int mappedSegments;
    // guarded by lock: set by unmap, after which no read maps again
    private boolean dropped;

    private Version(
            final Path dir,
            final CdbType[] types,
            final boolean[] nullAsFalse,
            final Path[] dataFiles,
            final Path[] indexFiles,
            final long[] dataLength,
            final boolean[] packedFiles,
            final SymbolTable[] symbols,
            final Mappings mappings,
            final long rowCount,
            final long lowerBound,
            final long minTimestamp,
            final long maxTimestamp,
            final long mappedBytes,
            final long plainBytes,
            final int fileColumns,
            final boolean packed,
            final Version appendedTo,
            final Path parquetFile
    ) {
        this.dir = dir;
        this.folder = dir.getFileName().toString();
        this.fileColumns = fileColumns;
        this.packed = packed;
        this.parquetFile = parquetFile;
        this.types = types;
        this.nullAsFalse = nullAsFalse;
        this.dataFiles = dataFiles;
        this.indexFiles = indexFiles;
        this.dataLength = dataLength;
        this.packedFiles = packedFiles;
        this.symbols = symbols;
        this.keySizes = new int[symbols.length];
        for (int c = 0; c < symbols.length; c++) {
            keySizes[c] = symbols[c] == null ? 0 : symbols[c].size();
        }
        this.mappings = mappings;
        this.rowCount = rowCount;
        this.lowerBound = lowerBound;
        this.minTimestamp = minTimestamp;
        this.maxTimestamp = maxTimestamp;
        this.mappedBytes = mappedBytes;
        this.plainBytes = plainBytes;
        this.columns = new AtomicReferenceArray<>(types.length);
        this.zones = new AtomicReferenceArray<>(types.length);
        this.textCaches = new AtomicReferenceArray<>(types.length);
        this.probes = new AtomicReferenceArray<>(types.length);
        this.nulls = new AtomicIntegerArray(types.length);
        this.nullFreeRows = new long[types.length];
        this.soundKeyRows = new AtomicLongArray(types.length);
        if (appendedTo != null) {
            carry(appendedTo);
        }
    }

    /** {@link #open(Path, TableDef, long, List, Mappings)} counting its mappings in a count of its own. */
    @TestOnly
    static Version open(final Path dir, final TableDef def, final long rowCount,
            final List<SymbolTable> symbolsByColumn) {
        return open(dir, def, rowCount, symbolsByColumn, -1, new Mappings());
    }

    /**
     * Opens the version in {@code dir} of {@code rowCount} rows, mapping nothing: each column maps on its first read,
     * every mapping counted in {@code mappings}. A column of {@code def} with no file there (added later) reads NULL,
     * false when it is {@link ColumnDef#nullAsFalse}.
     * Columns are only added last, so the columns without a file must be a tail of {@code def}'s, and a partition
     * holding rows has the files of its first column and of its designated timestamp: a folder or a file missing
     * otherwise is refused, not read as NULL. Every file is checked to hold what the row count needs before a byte of
     * it is read, and is read through a slice of that length.
     */
    public static Version open(final Path dir, final TableDef def, final long rowCount,
            final List<SymbolTable> symbolsByColumn, final Mappings mappings) {
        return open(dir, def, rowCount, symbolsByColumn, -1, mappings);
    }

    /**
     * {@link #open(Path, TableDef, long, List, Mappings)} of a version known to have the files of its first
     * {@code fileColumns} columns, as {@code _txn} records them (-1 when unknown): one of those missing is refused,
     * the file of a last column included, which the tail rule alone would read as a column added later.
     */
    public static Version open(final Path dir, final TableDef def, final long rowCount,
            final List<SymbolTable> symbolsByColumn, final int fileColumns, final Mappings mappings) {
        return open(dir, def, rowCount, symbolsByColumn, fileColumns, mappings, false, null);
    }

    /**
     * {@link #open(Path, TableDef, long, List, int, Mappings)} of a compressed partition: a column that has no
     * {@code .d} file there can have a packed one.
     */
    public static Version openPacked(final Path dir, final TableDef def, final long rowCount,
            final List<SymbolTable> symbolsByColumn, final int fileColumns, final Mappings mappings) {
        return open(dir, def, rowCount, symbolsByColumn, fileColumns, mappings, true, null);
    }

    /**
     * {@link #open(Path, TableDef, long, List, int, Mappings)} of {@code appendedTo}'s folder after rows were appended
     * to it in place, its first {@code appendedTo.rowCount()} rows unchanged: the new version takes over what
     * {@code appendedTo} derived from them, for each column whose file and type it shares.
     */
    public static Version appended(final Version appendedTo, final TableDef def, final long rowCount,
            final List<SymbolTable> symbolsByColumn, final Mappings mappings) {
        return open(appendedTo.dir, def, rowCount, symbolsByColumn, appendedTo.fileColumns, mappings, false,
                appendedTo);
    }

    private static Version open(final Path dir, final TableDef def, final long rowCount,
            final List<SymbolTable> symbolsByColumn, final int fileColumns, final Mappings mappings,
            final boolean packed, final Version appendedTo) {
        final List<ColumnDef> columnDefs = def.columns();
        final int n = columnDefs.size();
        final CdbType[] types = new CdbType[n];
        final boolean[] nullAsFalse = new boolean[n];
        final Path[] dataFiles = new Path[n];
        final Path[] indexFiles = new Path[n];
        final long[] dataLength = new long[n];
        final boolean[] packedFiles = new boolean[n];
        final SymbolTable[] symbols = new SymbolTable[n];
        try {
            if (!Files.isDirectory(dir)) {
                throw new CdbException("refuse missing partition folder [table=" + def.name() + ", partition="
                        + dir.getFileName() + ']', -1);
            }
            // the first and last timestamp of a packed column, its header read below
            long[] packedEnds = null;
            long mapped = 0L;
            long plain = 0L;
            int firstAbsent = -1;
            for (int c = 0; c < n; c++) {
                final ColumnDef column = columnDefs.get(c);
                types[c] = column.type();
                nullAsFalse[c] = column.nullAsFalse();
                symbols[c] = symbolsByColumn.get(c);
                final Path d = dir.resolve(column.name() + ".d");
                if (!Files.exists(d)) {
                    final Path z = dir.resolve(column.name() + TableFiles.PACKED_SUFFIX);
                    if (packed && firstAbsent < 0 && PackedColumn.packs(column.type()) && Files.exists(z)) {
                        dataFiles[c] = z;
                        packedFiles[c] = true;
                        dataLength[c] = Files.size(z);
                        final long[] ends = PackedColumn.ends(z, column.type(), rowCount, dataLength[c]);
                        packedEnds = c == def.timestampIndex() ? ends : packedEnds;
                        mapped += dataLength[c];
                        plain += TableFiles.fixedBytes(column.type(), rowCount);
                        continue;
                    }
                    if (firstAbsent < 0) {
                        firstAbsent = c;
                    }
                    if (column.type().isVariable() && Files.exists(dir.resolve(column.name() + ".i"))) {
                        throw missing(def, dir, d.getFileName().toString());
                    }
                    continue;
                }
                if (firstAbsent >= 0) {
                    throw missing(def, dir, columnDefs.get(firstAbsent).name() + ".d");
                }
                dataFiles[c] = d;
                final long dataSize = Files.size(d);
                mapped += dataSize;
                plain += dataSize;
                if (column.type().isVariable()) {
                    final Path i = dir.resolve(column.name() + ".i");
                    final long indexSize = Files.size(i);
                    mapped += indexSize;
                    plain += indexSize;
                    final long committedBytes = TableFiles.fixedBytes(column.type(), rowCount);
                    checkCommitted(i, indexSize, committedBytes);
                    indexFiles[c] = i;
                    dataLength[c] = rowCount == 0L
                            ? 0L
                            : decodeEnd(StoreFiles.readLong(i, committedBytes - Long.BYTES));
                } else {
                    dataLength[c] = TableFiles.fixedBytes(column.type(), rowCount);
                }
                checkCommitted(d, dataSize, dataLength[c]);
            }
            final int present = firstAbsent < 0 ? n : firstAbsent;
            if (present < Math.min(fileColumns, n)) {
                throw missing(def, dir, columnDefs.get(present).name() + ".d");
            }
            final int ts = def.timestampIndex();
            if (rowCount > 0L) {
                if (dataFiles[0] == null) {
                    throw missing(def, dir, columnDefs.get(0).name() + ".d");
                }
                if (ts >= 0 && dataFiles[ts] == null) {
                    throw missing(def, dir, columnDefs.get(ts).name() + ".d");
                }
            }
            final long min;
            final long max;
            if (packedEnds != null && rowCount > 0L) {
                min = packedEnds[0];
                max = packedEnds[1];
            } else if (ts >= 0 && dataFiles[ts] != null && rowCount > 0L) {
                min = StoreFiles.readLong(dataFiles[ts], 0L);
                max = StoreFiles.readLong(dataFiles[ts], dataLength[ts] - Long.BYTES);
            } else {
                min = Long.MIN_VALUE;
                max = Long.MIN_VALUE;
            }
            final long lower = ts >= 0 ? Retention.floor(def.timestampMicros(min), def.partitionBy()) : Long.MIN_VALUE;
            return new Version(dir, types, nullAsFalse, dataFiles, indexFiles, dataLength, packedFiles, symbols,
                    mappings, rowCount, lower, min, max, mapped, plain, present, packed, appendedTo, null);
        } catch (final IOException e) {
            throw new CdbException("cannot map partition [dir=" + dir + ']', e);
        }
    }

    /**
     * The detached partition kept as Parquet in {@code dir}, of {@code rowCount} rows over the designated timestamps
     * {@code [minTimestamp, maxTimestamp]}, written under a definition of {@code fileColumns} columns. Its rows are
     * read only through {@link ParquetFormat}, to attach or back it up: a read through this version is refused,
     * so it never answers NULL for rows it holds. The file must exist.
     */
    public static Version parquet(final Path dir, final TableDef def, final long rowCount, final long minTimestamp,
            final long maxTimestamp, final int fileColumns, final Mappings mappings) {
        final Path file = dir.resolve(TableFiles.PARQUET_FILE);
        final long bytes;
        try {
            bytes = Files.size(file);
        } catch (final IOException e) {
            throw new CdbException("cannot open Parquet partition [table=" + def.name() + ", file=" + file + ']', e);
        }
        final List<ColumnDef> columnDefs = def.columns();
        final int n = columnDefs.size();
        final CdbType[] types = new CdbType[n];
        final boolean[] nullAsFalse = new boolean[n];
        for (int c = 0; c < n; c++) {
            types[c] = columnDefs.get(c).type();
            nullAsFalse[c] = columnDefs.get(c).nullAsFalse();
        }
        return new Version(dir, types, nullAsFalse, new Path[n], new Path[n], new long[n], new boolean[n],
                new SymbolTable[n], mappings, rowCount,
                Retention.floor(def.timestampMicros(minTimestamp), def.partitionBy()), minTimestamp, maxTimestamp,
                bytes, bytes, fileColumns, false, null, file);
    }

    /**
     * One more snapshot holds this version; true for the first. Called with the owning {@code TableState}'s lock held.
     */
    public boolean addHolder() {
        return refs++ == 0;
    }

    /**
     * One snapshot fewer holds this version; true for the last. Called with the owning {@code TableState}'s lock held.
     */
    public boolean dropHolder() {
        return --refs <= 0;
    }

    /** True for a detached partition kept as Parquet. */
    public boolean isParquet() {
        return parquetFile != null;
    }

    /** The bytes this version maps once every column is read, the size of its files. */
    public long mappedBytes() {
        return mappedBytes;
    }

    /** The bytes of this version's files with no column packed: what writing its rows anew takes. */
    public long plainBytes() {
        return plainBytes;
    }

    /** Whether the file of {@code column} is a {@link PackedColumn}. */
    public boolean isPacked(final int column) {
        return column < packedFiles.length && packedFiles[column];
    }

    /** Shares the files of {@code column}, which has files here, with the folder {@code target}, named {@code name}. */
    public void linkColumn(final int column, final Path target, final String name) throws IOException {
        StoreFiles.link(dataFiles[column],
                target.resolve(name + (packedFiles[column] ? TableFiles.PACKED_SUFFIX : ".d")));
        if (indexFiles[column] != null) {
            StoreFiles.link(indexFiles[column], target.resolve(name + ".i"));
        }
    }

    /**
     * Unmaps the files for good; the caller deletes the folder after. Called once, when {@link #refs} reaches 0, so
     * no read is in flight; a read after it is refused.
     */
    public void unmap() {
        synchronized (lock) {
            dropped = true;
            closeArena();
        }
    }

    /**
     * Unmaps every mapped column when no read used the version for {@code idleNanos} up to {@code nowNanos} (both
     * {@link System#nanoTime()}) and none is in flight; the next read maps again. True when it unmapped. Safe beside
     * reads on any thread: a read that starts during the release waits for it.
     */
    public boolean releaseIfIdle(final long nowNanos, final long idleNanos) {
        final Pins held = pins;
        if (held == null || !held.idle(nowNanos, idleNanos)) {
            return false;
        }
        synchronized (lock) {
            if (arena == null) {
                return false;
            }
            try {
                if (!held.shut(nowNanos, idleNanos)) {
                    return false;
                }
                closeArena();
                return true;
            } finally {
                held.reopen();
            }
        }
    }

    @Override
    public long lowerBound() {
        return lowerBound;
    }

    @Override
    public long minTimestamp() {
        return minTimestamp;
    }

    @Override
    public long maxTimestamp() {
        return maxTimestamp;
    }

    @Override
    public long rowCount() {
        return rowCount;
    }

    /**
     * The committed bytes of column {@code column}'s data file: for a variable-length column, its rows' values; 0 for a
     * column added after this version was written.
     */
    public long dataBytes(final int column) {
        return column < dataFiles.length && dataFiles[column] != null ? dataLength[column] : 0L;
    }

    /**
     * Copies the committed bytes {@code [from, from + n)} of {@code column}'s data file, read as {@code type}, into
     * {@code dst} at {@code at}, as they lie there, or would if the column were not packed: whole values then. The
     * column has its files in this version (below {@link #fileColumns}).
     */
    void copyData(final int column, final CdbType type, final long from, final byte[] dst, final int at,
            final int n) {
        final Mapped m = acquire(column, type);
        try {
            if (filed(m, column).packed() != null) {
                unpack(m.packed(), type, from, dst, at, n);
                return;
            }
            MemorySegment.copy(m.data(), ValueLayout.JAVA_BYTE, from, dst, at, n);
        } finally {
            release();
        }
    }

    // copyData of an 8-byte column that is packed
    private static void unpack(final PackedColumn column, final CdbType type, final long from, final byte[] dst,
            final int at, final int n) {
        if ((from | n) % Long.BYTES != 0L) {
            throw new IllegalStateException("refuse copy of part of a packed value [from=" + from + ", bytes=" + n
                    + ']');
        }
        final int rows = n / Long.BYTES;
        final int chunk = Math.min(rows, ZoneMap.BLOCK_ROWS);
        final boolean doubles = type == CdbType.DOUBLE;
        final long[] longs = doubles ? null : new long[chunk];
        final double[] values = doubles ? new double[chunk] : null;
        for (int done = 0; done < rows; done += chunk) {
            final int count = Math.min(chunk, rows - done);
            if (doubles) {
                column.doubles(from / Long.BYTES + done, count, values, 0);
            } else {
                column.longs(from / Long.BYTES + done, count, longs, 0);
            }
            for (int i = 0; i < count; i++) {
                BYTES_AS_LONGS.set(dst, at + (done + i) * Long.BYTES,
                        doubles ? Double.doubleToRawLongBits(values[i]) : longs[i]);
            }
        }
    }

    /**
     * Writes the keys of rows {@code [from, from + n)} of SYMBOL column {@code column}, -1 for NULL, to {@code dst}
     * from index 0, each checked as {@link #read} checks it. The column has its files in this version.
     */
    void keys(final int column, final long from, final int n, final int[] dst) {
        final Mapped m = acquire(column, CdbType.SYMBOL);
        try {
            if (filed(m, column).packed() != null) {
                m.packed().keys(from, n, dst, 0);
            } else {
                MemorySegment.copy(m.data(), INT_LE, from * Integer.BYTES, dst, 0, n);
            }
            checkKeys(column, dst, from, n);
        } finally {
            release();
        }
    }

    /** Whether the keys of SYMBOL column {@code column} are those of {@code dictionary}, so that they can be copied. */
    boolean hasKeysOf(final int column, final SymbolTable dictionary) {
        return symbols[column] == dictionary;
    }

    /**
     * Copies the keys of rows {@code [from, from + n)} of SYMBOL column {@code column} into {@code dst} at {@code at},
     * as they lie in the file, each checked as {@link #read} checks it. The column has its files in this version.
     */
    void copyKeys(final int column, final long from, final int n, final byte[] dst, final int at) {
        final Mapped m = acquire(column, CdbType.SYMBOL);
        try {
            if (filed(m, column).packed() != null) {
                final int[] keys = new int[n];
                m.packed().keys(from, n, keys, 0);
                checkKeys(column, keys, from, n);
                for (int i = 0; i < n; i++) {
                    BYTES_AS_INTS.set(dst, at + i * Integer.BYTES, keys[i]);
                }
                return;
            }
            final MemorySegment keys = m.data();
            checkKeys(column, keys, from, n);
            MemorySegment.copy(keys, ValueLayout.JAVA_BYTE, from * Integer.BYTES, dst, at, n * Integer.BYTES);
        } finally {
            release();
        }
    }

    /**
     * The end, in variable-length column {@code column}'s data file, of row {@code row}'s value, where the next row's
     * starts: 0 for row -1. The column has its files in this version.
     */
    long valueEnd(final int column, final long row) {
        if (row < 0L) {
            return 0L;
        }
        final CdbType type = types[column];
        final Mapped m = acquire(column, type);
        try {
            final MemorySegment data = filed(m, column).data();
            final long start = row == 0L ? 0L : decodeEnd(m.index().get(LONG_LE, (row - 1L) * Long.BYTES));
            return checkedEnd(column, row, m.index().get(LONG_LE, row * Long.BYTES), start, data,
                    TableFiles.unit(type));
        } finally {
            release();
        }
    }

    /**
     * Writes the index entries of rows {@code [from, from + n)} of the variable-length {@code column} into {@code dst}
     * at {@code at}, little-endian, as a file whose row {@code from} starts at byte {@code base} holds them: every end
     * moved by the same distance, a NULL's still the complement of its end. Each entry is checked as {@link #read}
     * checks it. Returns the end in this version of row {@code from + n - 1}. The column has its files in this version.
     */
    long copyEnds(final int column, final long from, final int n, final byte[] dst, final int at, final long base) {
        final CdbType type = types[column];
        final int unit = TableFiles.unit(type);
        final Mapped m = acquire(column, type);
        try {
            final MemorySegment data = filed(m, column).data();
            final MemorySegment ends = m.index();
            final long first = from == 0L ? 0L : decodeEnd(ends.get(LONG_LE, (from - 1L) * Long.BYTES));
            long start = first;
            for (int i = 0; i < n; i++) {
                final long raw = ends.get(LONG_LE, (from + i) * Long.BYTES);
                final long end = checkedEnd(column, from + i, raw, start, data, unit);
                final long moved = base + (end - first);
                BYTES_AS_LONGS.set(dst, at + i * Long.BYTES, raw < 0L ? ~moved : moved);
                start = end;
            }
            return start;
        } finally {
            release();
        }
    }

    @Override
    public void longs(final int column, final long from, final int n, final long[] dst) {
        final Mapped m = acquire(column, CdbType.LONG, CdbType.TIMESTAMP);
        try {
            if (m == null) {
                Arrays.fill(dst, 0, n, Long.MIN_VALUE);
                return;
            }
            if (m.packed() != null) {
                m.packed().longs(from, n, dst, 0);
                return;
            }
            MemorySegment.copy(m.data(), LONG_LE, from * Long.BYTES, dst, 0, n);
        } finally {
            release();
        }
    }

    @Override
    public void uuids(final int column, final long from, final int n, final long[] dst) {
        final Mapped m = acquire(column, CdbType.UUID);
        try {
            if (m == null) {
                Arrays.fill(dst, 0, 2 * n, Uuids.NULL_HALF);
                return;
            }
            MemorySegment.copy(m.data(), LONG_LE, from * Uuids.BYTES, dst, 0, 2 * n);
        } finally {
            release();
        }
    }

    @Override
    public void doubles(final int column, final long from, final int n, final double[] dst) {
        final Mapped m = acquire(column, CdbType.DOUBLE, CdbType.DOUBLE);
        try {
            if (m == null) {
                Arrays.fill(dst, 0, n, Double.NaN);
                return;
            }
            if (m.packed() != null) {
                m.packed().doubles(from, n, dst, 0);
                return;
            }
            MemorySegment.copy(m.data(), DOUBLE_LE, from * Double.BYTES, dst, 0, n);
        } finally {
            release();
        }
    }

    @Override
    public void booleans(final int column, final long from, final int n, final byte[] dst) {
        final Mapped m = acquire(column, CdbType.BOOLEAN, CdbType.BOOLEAN);
        try {
            if (m == null) {
                Arrays.fill(dst, 0, n, nullBits(column));
                return;
            }
            MemorySegment.copy(m.data(), ValueLayout.JAVA_BYTE, from, dst, 0, n);
            Vector.repairBooleans(dst, 0, n, !nullAsFalse[column]);
        } finally {
            release();
        }
    }

    /**
     * A SYMBOL column is read once for a negative key, the answer kept for the life of the version (4 bytes a row,
     * sequential), from the rows the version appended to did not cover, or for one by its blocks' smallest keys when it
     * is packed; any other column answers true.
     */
    @Override
    public boolean mayHoldNull(final int column) {
        if (column >= types.length || types[column] != CdbType.SYMBOL || rowCount == 0L) {
            return rowCount != 0L;
        }
        final int known = nulls.get(column);
        if (known != NULL_UNKNOWN) {
            return known == NULL_SOME;
        }
        final Mapped m = acquire(column, CdbType.SYMBOL, CdbType.VARCHAR);
        try {
            boolean some = m == null || m.packed() != null && m.packed().holdsNullKey(rowCount);
            if (!some && m.packed() == null) {
                final MemorySegment segment = m.data();
                final long end = rowCount * Integer.BYTES;
                for (long at = nullFreeRows[column] * Integer.BYTES; at < end && !some; at += Integer.BYTES) {
                    some = segment.get(INT_LE, at) < 0;
                }
            }
            nulls.set(column, some ? NULL_SOME : NULL_NONE);
            return some;
        } finally {
            release();
        }
    }

    @Override
    public void texts(final int column, final long from, final int n, final String[] dst) {
        final Mapped m = acquire(column, CdbType.SYMBOL, CdbType.VARCHAR);
        try {
            if (m == null) {
                Arrays.fill(dst, 0, n, null);
                return;
            }
            if (m.packed() != null) {
                final int[] keys = new int[n];
                m.packed().keys(from, n, keys, 0);
                checkKeys(column, keys, from, n);
                final String[] values = symbols[column].values();
                for (int i = 0; i < n; i++) {
                    dst[i] = keys[i] < 0 ? null : values[keys[i]];
                }
                return;
            }
            final MemorySegment segment = m.data();
            if (types[column] == CdbType.SYMBOL) {
                checkKeys(column, segment, from, n);
                final String[] values = symbols[column].values();
                long at = from * Integer.BYTES;
                for (int i = 0; i < n; i++, at += Integer.BYTES) {
                    final int key = segment.get(INT_LE, at);
                    dst[i] = key < 0 ? null : values[key];
                }
                return;
            }
            final MemorySegment ends = m.index();
            final TextCache cache = textCache(column);
            long start = from == 0L ? 0L : decodeEnd(ends.get(LONG_LE, (from - 1L) * Long.BYTES));
            for (int i = 0; i < n; i++) {
                final long raw = ends.get(LONG_LE, (from + i) * Long.BYTES);
                final long end = checkedEnd(column, from + i, raw, start, segment, TEXT_UNIT);
                dst[i] = raw < 0L ? null : cache.text(segment, start, (int) (end - start));
                start = end;
            }
        } finally {
            release();
        }
    }

    /**
     * Reads the mapped segments straight into {@code dst}: a VARCHAR as its UTF-8 bytes, a SYMBOL as its key of the
     * table's dictionary; no String is made. LONG, TIMESTAMP, DOUBLE and SYMBOL values go in one bulk copy each, or are
     * decoded into {@code dst} when the column is packed.
     */
    @Override
    public void read(final int column, final long from, final int n, final Vector dst, final int at) {
        final Mapped m = acquire(column, dst.type);
        try {
            if (m == null) {
                setMissing(column, dst, at, n);
                return;
            }
            if (m.packed() != null) {
                readPacked(m.packed(), column, from, n, dst, at);
                return;
            }
            final MemorySegment segment = m.data();
            switch (types[column]) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> dst.readLongs(at, segment, from * Long.BYTES, n);
                case UUID -> dst.readUuids(at, segment, from * Uuids.BYTES, n);
                case DOUBLE -> dst.readDoubles(at, segment, from * Double.BYTES, n);
                case BOOLEAN -> dst.readBooleans(at, segment, from, n, !nullAsFalse[column]);
                case SYMBOL -> {
                    if (!dst.readSymbols(at, segment, from * Integer.BYTES, n, symbols[column],
                            keySizes[column])) {
                        throw corruptKeys(column, segment, from, n);
                    }
                }
                case VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> {
                    final int unit = TableFiles.unit(types[column]);
                    final MemorySegment ends = m.index();
                    long start = from == 0L ? 0L : decodeEnd(ends.get(LONG_LE, (from - 1L) * Long.BYTES));
                    for (int i = 0; i < n; i++) {
                        final long raw = ends.get(LONG_LE, (from + i) * Long.BYTES);
                        final long end = checkedEnd(column, from + i, raw, start, segment, unit);
                        setValue(dst, at + i, segment, raw, start, end);
                        start = end;
                    }
                }
            }
        } finally {
            release();
        }
    }

    // read of a packed column
    private void readPacked(final PackedColumn packedColumn, final int column, final long from, final int n,
            final Vector dst, final int at) {
        switch (types[column]) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> dst.readLongs(at, packedColumn, from, n);
            case DOUBLE -> dst.readDoubles(at, packedColumn, from, n);
            default -> {
                if (!dst.readSymbols(at, packedColumn, from, n, symbols[column], keySizes[column])) {
                    final int[] keys = new int[n];
                    packedColumn.keys(from, n, keys, 0);
                    throw corruptKeys(column, keys, from, n);
                }
            }
        }
    }

    // fetch of a packed column
    private void fetchPacked(final PackedColumn packedColumn, final int column, final long[] rows, final int from,
            final int n, final Vector dst, final int at) {
        switch (types[column]) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                for (int k = 0; k < n; k++) {
                    dst.setLong(at + k, packedColumn.longAt(rows[from + k]));
                }
            }
            case DOUBLE -> {
                for (int k = 0; k < n; k++) {
                    dst.setDouble(at + k, packedColumn.doubleAt(rows[from + k]));
                }
            }
            default -> {
                for (int k = 0; k < n; k++) {
                    final long row = rows[from + k];
                    setSymbol(dst, at + k, symbols[column], checkedKey(column, row, packedColumn.keyAt(row)));
                }
            }
        }
    }

    @Override
    public double sum(final int column, final long from, final int n) {
        final Mapped m = acquire(column, CdbType.DOUBLE);
        try {
            return m == null || m.packed() != null ? Double.NaN : Vector.sum(m.data(), from * Double.BYTES, n);
        } finally {
            release();
        }
    }

    /**
     * Counted where both columns are mapped and not packed, and neither term is a NE. Their blocks' bounds rule out
     * blocks as for a refine.
     */
    @Override
    public int countBoth(final NumberTerm a, final NumberTerm b, final long from, final int n) {
        if (a.op() == Compare.NE || b.op() == Compare.NE) {
            return NOT_COUNTED;
        }
        // a DOUBLE second: three loops serve the four pairs
        final NumberTerm first = a.doubles() ? b : a;
        final NumberTerm second = a.doubles() ? a : b;
        final Mapped m = acquire(first.column(), first.doubles() ? CdbType.DOUBLE : CdbType.LONG);
        try {
            if (m == null) {
                return 0;
            }
            final Mapped other = second.column() < types.length ? columns.get(second.column()) : null;
            if (other != null) {
                return m.packed() != null || other.packed() != null ? NOT_COUNTED
                        : countBoth(m.data(), first, other.data(), second, from, n);
            }
        } finally {
            release();
        }
        // mapped without the first's pin, as a reader that waits for room keeps nothing others may need
        final boolean missing = acquire(second.column(), second.doubles() ? CdbType.DOUBLE : CdbType.LONG) == null;
        release();
        return missing ? 0 : NOT_COUNTED;
    }

    private int countBoth(
            final MemorySegment a,
            final NumberTerm first,
            final MemorySegment b,
            final NumberTerm second,
            final long from,
            final int n
    ) {
        final long keyA = key(first);
        final long keyB = key(second);
        final long loA = keepLow(first.op(), keyA);
        final long hiA = keepHigh(first.op(), keyA);
        final long loB = keepLow(second.op(), keyB);
        final long hiB = keepHigh(second.op(), keyB);
        final ZoneMap zonesA = zoneMap(first.column(), first.doubles() ? ZoneMap.Keys.DOUBLE : ZoneMap.Keys.LONG);
        final ZoneMap zonesB = zoneMap(second.column(), second.doubles() ? ZoneMap.Keys.DOUBLE : ZoneMap.Keys.LONG);
        final long to = from + n;
        int kept = 0;
        long row = from;
        while (row < to) {
            final int block = (int) (row >>> ZoneMap.BLOCK_SHIFT);
            final long end = Math.min(to, (long) (block + 1) << ZoneMap.BLOCK_SHIFT);
            final ZoneMap.Zone zoneA = zonesA.zone(a, block);
            if (meets(zoneA, loA, hiA)) {
                final ZoneMap.Zone zoneB = zonesB.zone(b, block);
                if (meets(zoneB, loB, hiB)) {
                    // within the block's bounds a range is most often short enough for the loops
                    final long lowA = Math.max(loA, zoneA.min());
                    final long spanA = Math.min(hiA, zoneA.max()) - lowA;
                    final long lowB = Math.max(loB, zoneB.min());
                    final long spanB = Math.min(hiB, zoneB.max()) - lowB;
                    if (spanA < 0L || spanB < 0L) {
                        return NOT_COUNTED;
                    }
                    final long at = row * Long.BYTES;
                    final int rows = (int) (end - row);
                    if (first.doubles()) {
                        kept += RangeLoops.countDoubles(a, lowA, spanA, b, lowB, spanB, at, rows);
                    } else if (second.doubles()) {
                        kept += RangeLoops.countLongDouble(a, lowA, spanA, b, lowB, spanB, at, rows);
                    } else {
                        kept += RangeLoops.countLongs(a, lowA, spanA, b, lowB, spanB, at, rows);
                    }
                }
            }
            row = end;
        }
        return kept;
    }

    // whether a key of zone can be in [lo, hi]; a zone of NULLs alone has none
    private static boolean meets(final ZoneMap.Zone zone, final long lo, final long hi) {
        return zone.min() <= zone.max() && zone.min() <= hi && zone.max() >= lo;
    }

    /**
     * The distance between two ends of the index, without a read of the texts. A corrupt index gives a wrong number,
     * which {@link #read} and {@link #fetch} of the rows then refuse.
     */
    @Override
    public long textBytes(final int column, final long from, final int n) {
        if (n <= 0) {
            return 0L;
        }
        final Mapped m = acquire(column, column < types.length ? types[column] : CdbType.VARCHAR);
        try {
            if (m == null) {
                return 0L;
            }
            final MemorySegment ends = m.index();
            final long start = from == 0L ? 0L : decodeEnd(ends.get(LONG_LE, (from - 1L) * Long.BYTES));
            return decodeEnd(ends.get(LONG_LE, (from + n - 1L) * Long.BYTES)) - start;
        } finally {
            release();
        }
    }

    /** {@link #read} of the rows {@code rows[from + k]}, each read where it lies. */
    @Override
    public void fetch(final int column, final long[] rows, final int from, final int n, final Vector dst,
            final int at) {
        final Mapped m = acquire(column, dst.type);
        try {
            if (m == null) {
                setMissing(column, dst, at, n);
                return;
            }
            if (m.packed() != null) {
                fetchPacked(m.packed(), column, rows, from, n, dst, at);
                return;
            }
            final MemorySegment segment = m.data();
            switch (types[column]) {
                case LONG, TIMESTAMP, TIMESTAMP_NS -> {
                    for (int k = 0; k < n; k++) {
                        dst.setLong(at + k, segment.get(LONG_LE, rows[from + k] * Long.BYTES));
                    }
                }
                case UUID -> {
                    for (int k = 0; k < n; k++) {
                        final long offset = rows[from + k] * Uuids.BYTES;
                        dst.setUuid(at + k, segment.get(LONG_LE, offset), segment.get(LONG_LE, offset + Long.BYTES));
                    }
                }
                case DOUBLE -> {
                    for (int k = 0; k < n; k++) {
                        dst.setDouble(at + k, segment.get(DOUBLE_LE, rows[from + k] * Double.BYTES));
                    }
                }
                case BOOLEAN -> {
                    final boolean nullable = !nullAsFalse[column];
                    for (int k = 0; k < n; k++) {
                        dst.setBits(at + k,
                                Vector.repairBoolean(segment.get(ValueLayout.JAVA_BYTE, rows[from + k]), nullable));
                    }
                }
                case SYMBOL -> {
                    final SymbolTable dictionary = symbols[column];
                    for (int k = 0; k < n; k++) {
                        final long row = rows[from + k];
                        final int key = checkedKey(column, row, segment.get(INT_LE, row * Integer.BYTES));
                        setSymbol(dst, at + k, dictionary, key);
                    }
                }
                case VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> {
                    final int unit = TableFiles.unit(types[column]);
                    final MemorySegment ends = m.index();
                    for (int k = 0; k < n; k++) {
                        final long row = rows[from + k];
                        final long start = row == 0L ? 0L : decodeEnd(ends.get(LONG_LE, (row - 1L) * Long.BYTES));
                        final long raw = ends.get(LONG_LE, row * Long.BYTES);
                        final long end = checkedEnd(column, row, raw, start, segment, unit);
                        setValue(dst, at + k, segment, raw, start, end);
                    }
                }
            }
        } finally {
            release();
        }
    }

    @Override
    public long rowAtOrAfter(final int timestampColumn, final long micros) {
        final Mapped m = acquire(timestampColumn, CdbType.LONG, CdbType.TIMESTAMP);
        try {
            if (m == null) {
                // every row reads NULL, Long.MIN_VALUE, the smallest timestamp there is
                return micros > Long.MIN_VALUE ? rowCount : 0L;
            }
            final MemorySegment segment = m.data();
            final PackedColumn packedColumn = m.packed();
            long lo = 0L;
            long hi = rowCount;
            while (lo < hi) {
                final long mid = (lo + hi) >>> 1;
                if ((packedColumn == null ? segment.get(LONG_LE, mid * Long.BYTES) : packedColumn.longAt(mid))
                        < micros) {
                    lo = mid + 1L;
                } else {
                    hi = mid;
                }
            }
            return lo;
        } finally {
            release();
        }
    }

    @Override
    public int refineLong(
            final int column,
            final long from,
            final int n,
            final int[] sel,
            final int count,
            final Compare op,
            final long constant,
            final boolean nulls
    ) {
        final Mapped m = acquire(column, CdbType.LONG, CdbType.TIMESTAMP);
        try {
            if (m == null) {
                // every row NULL
                return nulls ? PartitionReader.keepAll(sel, n, count) : 0;
            }
            if (m.packed() != null) {
                return refine(m.packed(), from, n, sel, count, op, constant, nulls);
            }
            return refine(m.data(), zoneMap(column, ZoneMap.Keys.LONG), false, from, n, sel, count, op, constant,
                    nulls);
        } finally {
            release();
        }
    }

    @Override
    public int refineDouble(
            final int column,
            final long from,
            final int n,
            final int[] sel,
            final int count,
            final Compare op,
            final double constant,
            final boolean nulls
    ) {
        final Mapped m = acquire(column, CdbType.DOUBLE, CdbType.DOUBLE);
        try {
            if (m == null) {
                return nulls ? PartitionReader.keepAll(sel, n, count) : 0;
            }
            final long key = doubleKey(constant);
            if (m.packed() != null) {
                return refine(m.packed(), from, n, sel, count, op, key, nulls);
            }
            return refine(m.data(), zoneMap(column, ZoneMap.Keys.DOUBLE), true, from, n, sel, count, op, key, nulls);
        } finally {
            release();
        }
    }

    /** The zone map's keys are the high halves: enough to rule a block out, never to keep one unread. */
    @Override
    public int refineUuid(
            final int column,
            final long from,
            final int n,
            final int[] sel,
            final int count,
            final long high,
            final long low
    ) {
        final Mapped m = acquire(column, CdbType.UUID);
        try {
            if (m == null) {
                return 0;
            }
            final MemorySegment segment = m.data();
            final ZoneMap zoneMap = zoneMap(column, ZoneMap.Keys.UUID_HIGH);
            PartitionReader.keepAll(sel, n, count);
            int kept = 0;
            int i = 0;
            while (i < count) {
                final int block = (int) ((from + sel[i]) >>> ZoneMap.BLOCK_SHIFT);
                final long blockEnd = (long) (block + 1) << ZoneMap.BLOCK_SHIFT;
                int end = i + 1;
                while (end < count && from + sel[end] < blockEnd) {
                    end++;
                }
                if (zoneMap.verdict(segment, block, high, high, false, false) != ZoneMap.Verdict.NONE) {
                    kept = refineUuids(segment, from, sel, i, end, high, low, kept);
                }
                i = end;
            }
            return kept;
        } finally {
            release();
        }
    }

    @Override
    public int refineText(
            final int column,
            final long from,
            final int n,
            final int[] sel,
            final int count,
            final Compare op,
            final String constant
    ) {
        final Mapped m = acquire(column, CdbType.SYMBOL, CdbType.VARCHAR);
        try {
            if (m == null) {
                // a column added after this partition was written: every row NULL, which no comparison keeps
                return 0;
            }
            final MemorySegment segment = m.data();
            final boolean keepEqual = op.holds(0);
            final boolean keepOther = op.holds(1);
            final Probe probe = probe(column, constant);
            if (m.packed() != null) {
                checkColumnKeys(column, m);
                return m.packed().refineKeys(from, n, sel, count, probe.key(), keepEqual, keepOther);
            }
            // one small method per loop: an uncommon trap in one discards only its own compiled code, not the others'
            if (types[column] == CdbType.SYMBOL) {
                checkColumnKeys(column, m);
                return count == n
                        ? symbolChunk(segment, from, n, sel, probe.key(), keepEqual, keepOther)
                        : symbolSurvivors(segment, from, sel, count, probe.key(), keepEqual, keepOther);
            }
            final MemorySegment ends = m.index();
            if (count == n) {
                return textChunk(column, segment, ends, from, n, sel, probe, keepEqual, keepOther);
            }
            // every row's end offset, survivor or not, so the survivors read between checked offsets
            checkEnds(column, ends, segment, from, n);
            return textSurvivors(segment, ends, from, sel, count, probe, keepEqual, keepOther);
        } finally {
            release();
        }
    }

    @Override
    public SymbolDictionary symbolKeys(final int column, final long from, final int n, final int[] dst) {
        final Mapped m = acquire(column, CdbType.SYMBOL);
        try {
            if (m == null) {
                return null;
            }
            if (m.packed() != null) {
                m.packed().keys(from, n, dst, 0);
            } else {
                MemorySegment.copy(m.data(), INT_LE, from * Integer.BYTES, dst, 0, n);
            }
            return symbols[column];
        } finally {
            release();
        }
    }

    // refineText of every row of a SYMBOL chunk: a NULL row (key below 0) is never kept, a key of -1 equals no row
    private static int symbolChunk(
            final MemorySegment segment,
            final long from,
            final int n,
            final int[] sel,
            final int key,
            final boolean keepEqual,
            final boolean keepOther
    ) {
        int kept = 0;
        int first = 0;
        if (keepEqual && !keepOther) {
            if (key < 0) {
                // no value of the dictionary is the constant
                return 0;
            }
            // a group without the key is known from one loop with no branch in it, and most groups of a rare key are
            // such; a group with the key is read twice, so once most have it the rest of the chunk goes row by row
            int found = 0;
            while (first + KEY_GROUP <= n && 2 * found <= Math.max(first / KEY_GROUP, 2)) {
                final long at = (from + first) * Integer.BYTES;
                if (otherKeys(segment, at, key) < KEY_GROUP) {
                    found++;
                    for (int i = 0; i < KEY_GROUP; i++) {
                        sel[kept] = first + i;
                        kept += segment.get(INT_LE, at + (long) i * Integer.BYTES) == key ? 1 : 0;
                    }
                }
                first += KEY_GROUP;
            }
        }
        // from the sign bits, without a comparison that the JIT may compile to a jump: with ten symbols in the column
        // the loop then takes 0.7 ns a row in place of 1.3
        final int other = keepOther ? 1 : 0;
        final int turn = keepEqual == keepOther ? 0 : 1;
        final long at = (from + first) * Integer.BYTES;
        for (int i = 0; i < n - first; i++) {
            final int k = segment.get(INT_LE, at + (long) i * Integer.BYTES);
            final int differ = k ^ key;
            final int equal = 1 ^ (differ | -differ) >>> 31;
            sel[kept] = first + i;
            kept += ~k >>> 31 & (other ^ equal & turn);
        }
        return kept;
    }

    // how many of the KEY_GROUP keys from byte at are not key: 1 for each whose difference has a bit, summed
    private static int otherKeys(final MemorySegment segment, final long at, final int key) {
        int others = 0;
        for (int i = 0; i < KEY_GROUP; i++) {
            final int differ = segment.get(INT_LE, at + (long) i * Integer.BYTES) ^ key;
            others += (differ | -differ) >>> 31;
        }
        return others;
    }

    // symbolChunk over the survivors sel[0, count)
    private static int symbolSurvivors(
            final MemorySegment segment,
            final long from,
            final int[] sel,
            final int count,
            final int key,
            final boolean keepEqual,
            final boolean keepOther
    ) {
        int kept = 0;
        for (int i = 0; i < count; i++) {
            final int offset = sel[i];
            final int k = segment.get(INT_LE, (from + offset) * Integer.BYTES);
            sel[kept] = offset;
            kept += k >= 0 && (k == key ? keepEqual : keepOther) ? 1 : 0;
        }
        return kept;
    }

    // refineText of every row of a VARCHAR or JSON chunk, each end offset checked as it is read
    private int textChunk(
            final int column,
            final MemorySegment segment,
            final MemorySegment ends,
            final long from,
            final int n,
            final int[] sel,
            final Probe probe,
            final boolean keepEqual,
            final boolean keepOther
    ) {
        final byte[] utf8 = probe.utf8();
        final long length = utf8 == null ? -1L : utf8.length;
        final long tail = probe.tail();
        int kept = 0;
        long start = from == 0L ? 0L : decodeEnd(ends.get(LONG_LE, (from - 1L) * Long.BYTES));
        for (int i = 0; i < n; i++) {
            final long raw = ends.get(LONG_LE, (from + i) * Long.BYTES);
            final long end = checkedEnd(column, from + i, raw, start, segment, TEXT_UNIT);
            final boolean equal = end - start == length && equalBytes(segment, start, utf8, tail);
            sel[kept] = i;
            kept += raw >= 0L && (equal ? keepEqual : keepOther) ? 1 : 0;
            start = end;
        }
        return kept;
    }

    // textChunk over the survivors sel[0, count), whose end offsets the caller checked
    private static int textSurvivors(
            final MemorySegment segment,
            final MemorySegment ends,
            final long from,
            final int[] sel,
            final int count,
            final Probe probe,
            final boolean keepEqual,
            final boolean keepOther
    ) {
        final byte[] utf8 = probe.utf8();
        final long length = utf8 == null ? -1L : utf8.length;
        final long tail = probe.tail();
        int kept = 0;
        for (int i = 0; i < count; i++) {
            final int offset = sel[i];
            final long row = from + offset;
            final long start = row == 0L ? 0L : decodeEnd(ends.get(LONG_LE, (row - 1L) * Long.BYTES));
            final long raw = ends.get(LONG_LE, row * Long.BYTES);
            final boolean equal = decodeEnd(raw) - start == length && equalBytes(segment, start, utf8, tail);
            sel[kept] = offset;
            kept += raw >= 0L && (equal ? keepEqual : keepOther) ? 1 : 0;
        }
        return kept;
    }

    @Override
    public void checkRows(final int column, final long from, final int[] sel, final int count) {
        final Mapped m = acquire(column, column < types.length ? types[column] : CdbType.VARCHAR);
        try {
            if (m == null || count == 0 || types[column] == CdbType.SYMBOL && soundKeyRows.get(column) >= rowCount) {
                return;
            }
            final int[] keys = m.packed() == null ? null : new int[count];
            int i = 0;
            while (i < count) {
                final int first = i++;
                while (i < count && sel[i] == sel[i - 1] + 1) {
                    i++;
                }
                final long row = from + sel[first];
                if (types[column] != CdbType.SYMBOL) {
                    checkEnds(column, m.index(), m.data(), row, i - first);
                } else if (keys == null) {
                    checkKeys(column, m.data(), row, i - first);
                } else {
                    m.packed().keys(row, i - first, keys, 0);
                    checkKeys(column, keys, row, i - first);
                }
            }
        } finally {
            release();
        }
    }

    @Override
    public void checkText(final int column, final long from, final int n) {
        final Mapped m = acquire(column, column < types.length ? types[column] : CdbType.VARCHAR);
        try {
            // a missing column is all NULL and a SYMBOL column holds fixed-width keys: neither has end offsets
            if (m != null && types[column] != CdbType.SYMBOL) {
                checkEnds(column, m.index(), m.data(), from, n);
            }
        } finally {
            release();
        }
    }

    @Override
    public void longsAt(final int column, final long from, final int[] sel, final int count, final long[] dst) {
        final Mapped m = acquire(column, CdbType.LONG, CdbType.TIMESTAMP);
        try {
            if (m == null) {
                Arrays.fill(dst, 0, count, Long.MIN_VALUE);
                return;
            }
            if (m.packed() != null) {
                for (int i = 0; i < count; i++) {
                    dst[i] = m.packed().longAt(from + sel[i]);
                }
                return;
            }
            final MemorySegment segment = m.data();
            for (int i = 0; i < count; i++) {
                dst[i] = segment.get(LONG_LE, (from + sel[i]) * Long.BYTES);
            }
        } finally {
            release();
        }
    }

    @Override
    public void doublesAt(final int column, final long from, final int[] sel, final int count, final double[] dst) {
        final Mapped m = acquire(column, CdbType.DOUBLE, CdbType.DOUBLE);
        try {
            if (m == null) {
                Arrays.fill(dst, 0, count, Double.NaN);
                return;
            }
            if (m.packed() != null) {
                for (int i = 0; i < count; i++) {
                    dst[i] = m.packed().doubleAt(from + sel[i]);
                }
                return;
            }
            final MemorySegment segment = m.data();
            for (int i = 0; i < count; i++) {
                dst[i] = segment.get(DOUBLE_LE, (from + sel[i]) * Double.BYTES);
            }
        } finally {
            release();
        }
    }

    @Override
    @TestOnly
    public void booleansAt(final int column, final long from, final int[] sel, final int count,
            final byte[] dst) {
        final Mapped m = acquire(column, CdbType.BOOLEAN, CdbType.BOOLEAN);
        try {
            if (m == null) {
                Arrays.fill(dst, 0, count, nullBits(column));
                return;
            }
            final MemorySegment segment = m.data();
            for (int i = 0; i < count; i++) {
                dst[i] = segment.get(ValueLayout.JAVA_BYTE, from + sel[i]);
            }
            Vector.repairBooleans(dst, 0, count, !nullAsFalse[column]);
        } finally {
            release();
        }
    }

    @Override
    @TestOnly
    public void textsAt(final int column, final long from, final int[] sel, final int count, final String[] dst) {
        final Mapped m = acquire(column, CdbType.SYMBOL, CdbType.VARCHAR);
        try {
            if (m == null) {
                Arrays.fill(dst, 0, count, null);
                return;
            }
            final MemorySegment segment = m.data();
            if (types[column] == CdbType.SYMBOL) {
                final String[] values = symbols[column].values();
                for (int i = 0; i < count; i++) {
                    final long row = from + sel[i];
                    final int key = checkedKey(column, row, m.packed() != null
                            ? m.packed().keyAt(row) : segment.get(INT_LE, row * Integer.BYTES));
                    dst[i] = key < 0 ? null : values[key];
                }
                return;
            }
            final MemorySegment ends = m.index();
            final TextCache cache = textCache(column);
            for (int i = 0; i < count; i++) {
                final long row = from + sel[i];
                final long start = row == 0L ? 0L : decodeEnd(ends.get(LONG_LE, (row - 1L) * Long.BYTES));
                final long raw = ends.get(LONG_LE, row * Long.BYTES);
                final long end = checkedEnd(column, row, raw, start, segment, TEXT_UNIT);
                dst[i] = raw < 0L ? null : cache.text(segment, start, (int) (end - start));
            }
        } finally {
            release();
        }
    }

    /** The end offset an index entry holds: a NULL's entry is the complement of its end, so negative. */
    public static long decodeEnd(final long entry) {
        return entry < 0L ? ~entry : entry;
    }

    private static void setSymbol(final Vector dst, final int i, final SymbolTable dictionary, final int key) {
        if (key < 0) {
            dst.setNull(i);
        } else {
            dst.setSymbol(i, dictionary, key);
        }
    }

    private static void setValue(final Vector dst, final int i, final MemorySegment segment, final long raw,
            final long start, final long end) {
        if (raw < 0L) {
            dst.setNull(i);
        } else {
            dst.setBytes(i, segment, start, (int) (end - start));
        }
    }

    /**
     * The filter of an 8-byte column over its keys (a DOUBLE's by {@link ZoneMap#doubleKey}) and the rows an
     * earlier term kept, the offsets {@code sel[0, count)} from {@code from}, ascending, in a chunk of {@code n}
     * rows: the survivors of a block the zone map rules out are dropped, those of a block it rules in kept without a
     * read, and the others compared one by one; the kept offsets stay in place, in order. Every row of the chunk, a
     * {@code count} of {@code n}, is read in sequence, as {@code sel} does not hold them.
     */
    private static int refine(
            final MemorySegment segment,
            final ZoneMap zones,
            final boolean doubles,
            final long from,
            final int n,
            final int[] sel,
            final int count,
            final Compare op,
            final long key,
            final boolean nulls
    ) {
        final long lo = keepLow(op, key);
        final long hi = keepHigh(op, key);
        final boolean outside = op == Compare.NE;
        // two methods, so an uncommon trap in one loop leaves the other's compiled code in place
        return count == n
                ? refineChunk(segment, zones, doubles, from, n, sel, lo, hi, outside, nulls)
                : refineSurvivors(segment, zones, doubles, from, sel, count, lo, hi, outside, nulls);
    }

    // refine of a packed column, which has its blocks' bounds itself
    private static int refine(final PackedColumn packedColumn, final long from, final int n, final int[] sel,
            final int count, final Compare op, final long key, final boolean nulls) {
        return packedColumn.refine(from, n, sel, count, keepLow(op, key), keepHigh(op, key), op == Compare.NE, nulls);
    }

    // refine of the survivors sel[0, count): grouped by block, so each block's verdict is read once
    private static int refineSurvivors(
            final MemorySegment segment,
            final ZoneMap zones,
            final boolean doubles,
            final long from,
            final int[] sel,
            final int count,
            final long lo,
            final long hi,
            final boolean outside,
            final boolean nulls
    ) {
        int kept = 0;
        int i = 0;
        while (i < count) {
            final int block = (int) ((from + sel[i]) >>> ZoneMap.BLOCK_SHIFT);
            final long blockEnd = (long) (block + 1) << ZoneMap.BLOCK_SHIFT;
            int end = i + 1;
            while (end < count && from + sel[end] < blockEnd) {
                end++;
            }
            switch (zones.verdict(segment, block, lo, hi, outside, nulls)) {
                case NONE -> {
                }
                case ALL -> {
                    for (int k = i; k < end; k++) {
                        sel[kept++] = sel[k];
                    }
                }
                case SOME -> kept = RangeLoops.keepOf(segment, zones.zone(segment, block), doubles, from, sel, i, end,
                        lo, hi, outside, nulls, kept);
            }
            i = end;
        }
        return kept;
    }

    // refine of every row of the chunk: block by block, in sequence
    private static int refineChunk(
            final MemorySegment segment,
            final ZoneMap zones,
            final boolean doubles,
            final long from,
            final int n,
            final int[] sel,
            final long lo,
            final long hi,
            final boolean outside,
            final boolean nulls
    ) {
        final long to = from + n;
        int kept = 0;
        long row = from;
        while (row < to) {
            final int block = (int) (row >>> ZoneMap.BLOCK_SHIFT);
            final long blockEnd = Math.min(to, (long) (block + 1) << ZoneMap.BLOCK_SHIFT);
            switch (zones.verdict(segment, block, lo, hi, outside, nulls)) {
                case NONE -> {
                }
                case ALL -> {
                    for (long r = row; r < blockEnd; r++) {
                        sel[kept++] = (int) (r - from);
                    }
                }
                case SOME -> kept = RangeLoops.keep(segment, zones.zone(segment, block), doubles, from, row, blockEnd,
                        lo, hi, outside, nulls, sel, kept);
            }
            row = blockEnd;
        }
        return kept;
    }

    // writes the offsets of sel[start, end) whose UUID is the constant from sel[kept] on; kept is at most start, so
    // no unread offset is lost
    private static int refineUuids(final MemorySegment segment, final long from, final int[] sel, final int start,
            final int end, final long high, final long low, final int kept) {
        int out = kept;
        for (int k = start; k < end; k++) {
            final int offset = sel[k];
            final long at = (from + offset) * Uuids.BYTES;
            sel[out] = offset;
            out += segment.get(LONG_LE, at) == high && segment.get(LONG_LE, at + Long.BYTES) == low ? 1 : 0;
        }
        return out;
    }

    /**
     * The smallest key {@code op} keeps against {@code key}: the keys it keeps are one range
     * [{@code keepLow}, {@link #keepHigh}], empty when the low end is above the high one; NE keeps those outside it.
     */
    private static long keepLow(final Compare op, final long key) {
        if (keepsNone(op, key)) {
            return Long.MAX_VALUE;
        }
        return switch (op) {
            case EQ, NE, GE -> key;
            case LT, LE -> Long.MIN_VALUE;
            case GT -> key + 1L;
        };
    }

    /** The largest key {@code op} keeps against {@code key}; see {@link #keepLow}. */
    private static long keepHigh(final Compare op, final long key) {
        if (keepsNone(op, key)) {
            return Long.MIN_VALUE;
        }
        return switch (op) {
            case EQ, NE, LE -> key;
            case LT -> key - 1L;
            case GT, GE -> Long.MAX_VALUE;
        };
    }

    private static long key(final NumberTerm term) {
        return term.doubles() ? doubleKey(term.doubleValue()) : term.longValue();
    }

    // Double.compare puts NaN above every other value: its key goes above every key a value that is not NaN has
    private static long doubleKey(final double constant) {
        return Double.isNaN(constant) ? Long.MAX_VALUE : ZoneMap.doubleKey(Double.doubleToRawLongBits(constant));
    }

    private static boolean keepsNone(final Compare op, final long key) {
        return op == Compare.LT && key == Long.MIN_VALUE || op == Compare.GT && key == Long.MAX_VALUE;
    }

    /** The blocks of {@code column}'s zone map this version built itself, not counting those it carried. */
    @TestOnly
    int zoneBlocksBuilt(final int column) {
        final ZoneMap zoneMap = zones.get(column);
        return zoneMap == null ? 0 : zoneMap.built();
    }

    /** The rows below which {@code column} is known, from the version appended to, to hold no NULL. */
    @TestOnly
    long nullFreeRows(final int column) {
        return nullFreeRows[column];
    }

    // one map per column for every reader thread: it is empty until a scan meets a block, so a race costs no read
    private ZoneMap zoneMap(final int column, final ZoneMap.Keys keys) {
        final ZoneMap zoneMap = zones.get(column);
        if (zoneMap != null) {
            return zoneMap;
        }
        final ZoneMap empty = ZoneMap.of(rowCount, keys);
        return zones.compareAndSet(column, null, empty) ? empty : zones.get(column);
    }

    // called by the constructor, before the version is published: the zone maps, key checks and NULL answers of old,
    // the version appended to, for each column this version reads from the same file as the same type
    private void carry(final Version old) {
        if (!old.dir.equals(dir) || old.rowCount > rowCount) {
            return;
        }
        for (int c = 0; c < Math.min(types.length, old.types.length); c++) {
            if (old.types[c] != types[c] || dataFiles[c] == null || !dataFiles[c].equals(old.dataFiles[c])) {
                continue;
            }
            final ZoneMap zoneMap = old.zones.get(c);
            if (zoneMap != null) {
                zones.set(c, ZoneMap.carrying(zoneMap, rowCount));
            }
            soundKeyRows.set(c, old.soundKeyRows.get(c));
            final int known = old.nulls.get(c);
            if (known == NULL_SOME) {
                nulls.set(c, NULL_SOME);
            } else {
                nullFreeRows[c] = known == NULL_NONE ? old.rowCount : old.nullFreeRows[c];
            }
        }
    }

    private TextCache textCache(final int column) {
        final TextCache cache = textCaches.get(column);
        if (cache != null) {
            return cache;
        }
        final TextCache fresh = new TextCache();
        return textCaches.compareAndSet(column, null, fresh) ? fresh : textCaches.get(column);
    }

    /** The constant of a text filter, resolved for {@code column}: kept until the next constant replaces it. */
    private Probe probe(final int column, final String constant) {
        final Probe last = probes.get(column);
        if (last != null && Objects.equals(last.constant(), constant)) {
            return last;
        }
        final Probe probe = types[column] == CdbType.SYMBOL
                ? new Probe(constant, symbols[column].keyOf(constant), null, 0L)
                : probeText(constant);
        probes.set(column, probe);
        return probe;
    }

    /**
     * The end of the value at {@code row}, checked to lie between its start and the end of the data, a multiple of
     * {@code unit} bytes, a power of two, from its start.
     */
    private long checkedEnd(final int column, final long row, final long raw, final long start,
            final MemorySegment segment, final int unit) {
        final long end = decodeEnd(raw);
        if (end < start || end > segment.byteSize() || (end - start & unit - 1L) != 0L) {
            throw new CdbException("refuse corrupt " + TableFiles.valueName(types[column]) + " offsets [dir=" + dir
                    + ", column=" + column + ", row=" + row + ']', -1);
        }
        return end;
    }

    /** {@link #checkedEnd} of every row of the chunk {@code [from, from + n)}, reading only its end offsets. */
    private void checkEnds(final int column, final MemorySegment ends, final MemorySegment segment, final long from,
            final int n) {
        final int unit = TableFiles.unit(types[column]);
        long start = from == 0L ? 0L : decodeEnd(ends.get(LONG_LE, (from - 1L) * Long.BYTES));
        for (int i = 0; i < n; i++) {
            start = checkedEnd(column, from + i, ends.get(LONG_LE, (from + i) * Long.BYTES), start, segment, unit);
        }
    }

    /**
     * {@link #checkKeys} of every row of SYMBOL column {@code column}, once in the life of the version and from the
     * rows the version appended to did not cover: what compares keys alone, and so reads no value, asks it first.
     */
    private void checkColumnKeys(final int column, final Mapped m) {
        final long sound = soundKeyRows.get(column);
        if (sound < rowCount) {
            if (m.packed() == null) {
                checkKeys(column, m.data(), sound, Math.toIntExact(rowCount - sound));
            } else {
                final int[] keys = new int[ZoneMap.BLOCK_ROWS];
                for (long row = sound; row < rowCount; row += keys.length) {
                    final int n = (int) Math.min(keys.length, rowCount - row);
                    m.packed().keys(row, n, keys, 0);
                    checkKeys(column, keys, row, n);
                }
            }
            soundKeyRows.set(column, rowCount);
        }
    }

    /** {@link #checkedKey} of rows {@code [from, from + n)} of SYMBOL column {@code column}. */
    private void checkKeys(final int column, final MemorySegment segment, final long from, final int n) {
        final long first = from * Integer.BYTES;
        int most = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            most = Math.max(most, SymbolDictionary.rank(segment.get(INT_LE, first + (long) i * Integer.BYTES)));
        }
        if (most > SymbolDictionary.lastRank(keySizes[column])) {
            throw corruptKeys(column, segment, from, n);
        }
    }

    /** {@link #checkedKey} of {@code keys[0, n)}, those of the rows from {@code from} of column {@code column}. */
    private void checkKeys(final int column, final int[] keys, final long from, final int n) {
        int most = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            most = Math.max(most, SymbolDictionary.rank(keys[i]));
        }
        if (most > SymbolDictionary.lastRank(keySizes[column])) {
            throw corruptKeys(column, keys, from, n);
        }
    }

    // corruptKeys of keys already read
    private CdbException corruptKeys(final int column, final int[] keys, final long from, final int n) {
        int i = 0;
        while (i < n - 1 && SymbolDictionary.rank(keys[i]) <= SymbolDictionary.lastRank(keySizes[column])) {
            i++;
        }
        return corruptKey(column, from + i, keys[i]);
    }

    // the refusal of rows [from, from + n) of a SYMBOL column, one of whose keys is damaged: it names the first
    private CdbException corruptKeys(final int column, final MemorySegment segment, final long from, final int n) {
        long row = from;
        while (row < from + n - 1L && SymbolDictionary.rank(segment.get(INT_LE, row * Integer.BYTES))
                <= SymbolDictionary.lastRank(keySizes[column])) {
            row++;
        }
        return corruptKey(column, row, segment.get(INT_LE, row * Integer.BYTES));
    }

    private CdbException corruptKey(final int column, final long row, final int key) {
        return new CdbException("refuse corrupt SYMBOL key [file=" + dataFiles[column] + ", row=" + row + ", key=" + key
                + ", keys=" + keySizes[column] + ']', -1);
    }

    /**
     * {@code key}, that of row {@code row} of a SYMBOL column, checked to be -1 for NULL or one the dictionary had
     * given when this version was opened, which every key of its rows is: any other is damage, which would read as
     * NULL, as a value added since, or as an index out of an array. A damaged key that is another sound one is not
     * seen, nor is one an append in place to this partition gives a value later.
     */
    private int checkedKey(final int column, final long row, final int key) {
        if (SymbolDictionary.rank(key) > SymbolDictionary.lastRank(keySizes[column])) {
            throw corruptKey(column, row, key);
        }
        return key;
    }

    /**
     * Makes {@code column}, a {@link ColumnDef#nullAsFalse} one added to the table after this version was opened, read
     * false here. Only the replay of a log an earlier release wrote adds such a column.
     */
    public void addNullAsFalse(final int column) {
        final boolean[] added = Arrays.copyOf(nullAsFalse, Math.max(nullAsFalse.length, column + 1));
        added[column] = true;
        nullAsFalse = added;
    }

    // the byte a BOOLEAN column reads where it has no file
    private byte nullBits(final int column) {
        final boolean[] old = nullAsFalse;
        return column < old.length && old[column] ? 0 : Vector.NULL_BOOLEAN;
    }

    // the values [at, at + n) of dst, read from a column with no file here
    private void setMissing(final int column, final Vector dst, final int at, final int n) {
        if (dst.type == CdbType.BOOLEAN) {
            final byte bits = nullBits(column);
            for (int i = 0; i < n; i++) {
                dst.setBits(at + i, bits);
            }
            return;
        }
        for (int i = 0; i < n; i++) {
            dst.setNull(at + i);
        }
    }

    // m, the mapping a copy of a rewrite acquired: refused when the column has no files here
    private Mapped filed(final Mapped m, final int column) {
        if (m == null) {
            throw new IllegalStateException("refuse copy of a column without files [dir=" + dir + ", column=" + column
                    + ']');
        }
        return m;
    }

    /** {@link #acquire(int, CdbType, CdbType)} of a vector of {@code type}: the column types its read accepts. */
    private Mapped acquire(final int column, final CdbType type) {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> acquire(column, CdbType.LONG, CdbType.TIMESTAMP);
            case DOUBLE, BOOLEAN, UUID, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> acquire(column, type, type);
            case SYMBOL, VARCHAR, JSON -> acquire(column, CdbType.SYMBOL, CdbType.VARCHAR);
        };
    }

    /**
     * Pins the version and returns {@code column}'s mapping, mapped now when it is not; null for a column with no file
     * in this version. The caller calls {@link #release()} in a {@code finally} on every return; a throw leaves no pin.
     */
    private Mapped acquire(final int column, final CdbType a, final CdbType b) {
        if (parquetFile != null) {
            throw new IllegalStateException("refuse column read of a Parquet partition [dir=" + dir + ", column="
                    + column + ']');
        }
        if (column < types.length) {
            // a JSON column's files are a VARCHAR column's
            final CdbType type = types[column] == CdbType.JSON ? CdbType.VARCHAR : types[column];
            if (type != a && type != b && !(type == CdbType.TIMESTAMP_NS && b == CdbType.TIMESTAMP)) {
                throw new IllegalArgumentException("refuse read of column as another type [column=" + column
                        + ", type=" + type + ", asked=" + a + ']');
            }
        }
        pin();
        if (column >= types.length || dataFiles[column] == null) {
            return null;
        }
        final Mapped m = columns.get(column);
        if (m != null) {
            return m;
        }
        // room is made without the pin: a reader that waits for others keeps nothing they may need
        release();
        final int needed = types[column].isVariable() ? 2 : 1;
        mappings.reserve(needed);
        pin();
        try {
            return map(column, needed);
        } catch (final RuntimeException | Error e) {
            release();
            throw e;
        }
    }

    private void pin() {
        Pins held = pins;
        if (held == null) {
            synchronized (lock) {
                held = pins;
                if (held == null) {
                    held = new Pins(System.nanoTime());
                    pins = held;
                }
            }
        }
        while (!held.tryPin()) {
            // a release holds the lock while it closes the arena: wait for it there, then pin again
            synchronized (lock) {
                assert !held.shut;
            }
        }
    }

    // on the thread that pinned
    private void release() {
        pins.unpin(System.nanoTime());
    }

    /**
     * Maps {@code column}'s files into the arena, giving back what it does not use of the {@code reserved} mappings; a
     * column another reader mapped first is returned.
     */
    private Mapped map(final int column, final int reserved) {
        int made = 0;
        try {
            synchronized (lock) {
                final int before = mappedSegments;
                try {
                    return mapLocked(column);
                } finally {
                    made = mappedSegments - before;
                }
            }
        } finally {
            mappings.unmapped(reserved - made);
        }
    }

    private Mapped mapLocked(final int column) {
        final Mapped mapped = columns.get(column);
        if (mapped != null) {
            return mapped;
        }
        if (dropped) {
            throw new IllegalStateException("refuse read of an unmapped version [dir=" + dir + ']');
        }
        if (arena == null) {
            arena = Arena.ofShared();
            mappings.opened(this);
        }
        try {
            final MemorySegment index = types[column].isVariable()
                    ? committed(indexFiles[column], mapFile(indexFiles[column]), rowCount * Long.BYTES)
                    : null;
            final MemorySegment data = committed(dataFiles[column], mapFile(dataFiles[column]), dataLength[column]);
            final Mapped fresh = packedFiles[column]
                    ? new Mapped(null, null, PackedColumn.of(dataFiles[column], data, types[column], rowCount))
                    : new Mapped(data, index, null);
            columns.set(column, fresh);
            return fresh;
        } catch (final IOException e) {
            throw new CdbException("cannot map partition [dir=" + dir + ", column=" + column + ']', e);
        }
    }

    /** Maps {@code file}, reserved by the caller, into the arena; an empty file maps nothing. Under the lock. */
    private MemorySegment mapFile(final Path file) throws IOException {
        final MemorySegment segment = StoreFiles.map(file, arena);
        if (segment.byteSize() > 0L) {
            mappedSegments++;
        }
        return segment;
    }

    /** Detaches every column's mapping, then closes the arena and reports its mappings released. Under the lock. */
    private void closeArena() {
        final Arena closing = arena;
        if (closing == null) {
            return;
        }
        for (int c = 0; c < types.length; c++) {
            columns.set(c, null);
        }
        arena = null;
        mappings.closed(this);
        final int released = mappedSegments;
        mappedSegments = 0;
        try {
            closing.close();
        } finally {
            mappings.unmapped(released);
        }
    }

    private static CdbException missing(final TableDef def, final Path dir, final String file) {
        return new CdbException("refuse partition with a missing file [table=" + def.name() + ", partition="
                + dir.getFileName() + ", file=" + file + ']', -1);
    }

    /** Refuses {@code file} of {@code size} bytes when shorter than the {@code bytes} its committed rows need. */
    private static void checkCommitted(final Path file, final long size, final long bytes) {
        if (size < bytes) {
            throw new CdbException("refuse partition file shorter than its rows [file=" + file + ", bytes=" + size
                    + ", expected=" + bytes + ']', -1);
        }
    }

    /**
     * The first {@code bytes} of {@code segment}, mapped from {@code file}: a file shorter than its committed rows need
     * is refused, the bytes past them are not read.
     */
    private static MemorySegment committed(final Path file, final MemorySegment segment, final long bytes) {
        checkCommitted(file, segment.byteSize(), bytes);
        return segment.byteSize() == bytes ? segment : segment.asSlice(0L, bytes);
    }

    /**
     * A text filter's constant resolved for one column: a SYMBOL's dictionary key (-1 when absent), a VARCHAR's
     * UTF-8 bytes (null for a null constant).
     */
    private static Probe probeText(final String constant) {
        if (constant == null) {
            return new Probe(null, -1, null, 0L);
        }
        final byte[] utf8 = constant.getBytes(StandardCharsets.UTF_8);
        return new Probe(constant, -1, utf8, tailWord(utf8));
    }

    /**
     * One column's committed bytes, mapped: its data and, for VARCHAR, its end offsets; or {@code packed} alone, those
     * of a packed column.
     */
    private record Mapped(MemorySegment data, MemorySegment index, PackedColumn packed) {
    }

    /** A constant to compare a column with: its dictionary key (SYMBOL), or its UTF-8 bytes and their tail word. */
    private record Probe(String constant, int key, byte[] utf8, long tail) {
    }

    /**
     * {@link #equalBytes(MemorySegment, long, byte[], long)} with the tail word computed here.
     */
    @TestOnly
    static boolean equalBytes(final MemorySegment data, final long start, final byte[] bytes) {
        return equalBytes(data, start, bytes, tailWord(bytes));
    }

    /**
     * Whether the {@code bytes.length} bytes of {@code data} at {@code start} equal {@code bytes}: eight at a time, the
     * last one to seven against {@code tail} ({@link #tailWord}) in one masked word where the data runs on far enough,
     * else one at a time. A column's texts are short, and {@code MemorySegment.mismatch}'s set-up per call cost more
     * than the compare: 858 of 2,702 execution samples over the 2 M-row bench's text filters (M2 Max), before this.
     */
    static boolean equalBytes(final MemorySegment data, final long start, final byte[] bytes, final long tail) {
        final int length = bytes.length;
        int i = 0;
        for (; i + Long.BYTES <= length; i += Long.BYTES) {
            if (data.get(LONG_LE, start + i) != (long) BYTES_AS_LONGS.get(bytes, i)) {
                return false;
            }
        }
        if (i == length) {
            return true;
        }
        if (start + i + Long.BYTES <= data.byteSize()) {
            final long mask = -1L >>> (Long.SIZE - (length - i) * Byte.SIZE);
            return ((data.get(LONG_LE, start + i) ^ tail) & mask) == 0L;
        }
        for (; i < length; i++) {
            if (data.get(ValueLayout.JAVA_BYTE, start + i) != bytes[i]) {
                return false;
            }
        }
        return true;
    }

    /** The bytes after the last whole eight of {@code bytes}, little-endian in one word; 0 when there are none. */
    static long tailWord(final byte[] bytes) {
        long tail = 0L;
        for (int j = bytes.length - 1; j >= bytes.length / Long.BYTES * Long.BYTES; j--) {
            tail = tail << Byte.SIZE | bytes[j] & 0xFFL;
        }
        return tail;
    }

    /**
     * The reads in flight of one version and when the last ones ended. Each reader thread counts in one of several
     * stripes, chosen by its id and 128 bytes apart, so the threads of one scan write to no common cache line; a
     * release looks at all of them.
     */
    static final class Pins {

        /** The stripes: a power of two, one a processor up to 16, which bounds a version's pins to about 2 KB. */
        static final int STRIPES = Integer.highestOneBit(
                Math.clamp(2L * Runtime.getRuntime().availableProcessors() - 1L, 1, 16));
        // 128 bytes: a cache line where lines are longest, two where a processor fetches them in pairs
        private static final int STRIDE = 128 / Long.BYTES;

        // per stripe, from the second stride on, its pins and then the time its last read ended; written by the reader
        // threads of the stripe, read by a release
        private final AtomicLongArray stripes = new AtomicLongArray((STRIPES + 1) * STRIDE);
        // true while a release closes the arena; written by it under the version's lock, read by reader threads
        private volatile boolean shut;

        Pins(final long nowNanos) {
            for (int s = 1; s <= STRIPES; s++) {
                stripes.setPlain(s * STRIDE + 1, nowNanos);
            }
        }

        /** Counts a read of this thread in; false, and nothing counted, while a release has the pins shut. */
        boolean tryPin() {
            final int at = stripe();
            // volatile store, then volatile load; shut() does the same the other way round. So this read sees the
            // release, or the release sees this read, or both, and then both give way
            stripes.getAndIncrement(at);
            if (!shut) {
                return true;
            }
            stripes.getAndDecrement(at);
            return false;
        }

        /** Counts the read out, on the thread that pinned, its end at {@code nowNanos}. */
        void unpin(final long nowNanos) {
            final int at = stripe();
            // the time before the pin drops: a release that sees the drop sees the time
            stripes.setRelease(at + 1, nowNanos);
            stripes.getAndDecrement(at);
        }

        /** True when no read ended within {@code idleNanos} before {@code nowNanos}. */
        boolean idle(final long nowNanos, final long idleNanos) {
            for (int s = 1; s <= STRIPES; s++) {
                if (nowNanos - stripes.get(s * STRIDE + 1) < idleNanos) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Keeps new reads out; true when none is in flight and {@link #idle} holds. Under the version's lock, and
         * {@link #reopen} follows whatever it returned.
         */
        boolean shut(final long nowNanos, final long idleNanos) {
            shut = true;
            for (int s = 1; s <= STRIPES; s++) {
                if (stripes.get(s * STRIDE) != 0L) {
                    return false;
                }
            }
            // read after the pins: every read that ended before wrote its time first
            return idle(nowNanos, idleNanos);
        }

        /** Lets reads in again. */
        void reopen() {
            shut = false;
        }

        /** Where this thread counts its pins. */
        static int stripe() {
            return ((int) Thread.currentThread().threadId() & STRIPES - 1) * STRIDE + STRIDE;
        }
    }
}
