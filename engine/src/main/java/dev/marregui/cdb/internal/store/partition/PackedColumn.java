package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.CRC32C;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.vector.ColumnSource;

/**
 * One column of a compressed partition, its file {@code <col>.z} mapped: the values in blocks of
 * {@link ZoneMap#BLOCK_ROWS} rows, each block stored in the fewest whole bytes a value its range needs, so any value is
 * read where it lies and a block is decoded by one loop. {@link ColumnPacker} writes it.
 * <p>
 * The file, little-endian: a header of {@link #HEADER} bytes (u32 magic {@code CDBZ}, u32 version, u32 kind, u32 rows a
 * block, i64 rows, the raw bits of the first and of the last value, u32 CRC32C of the rest of the header and of the
 * directory, u32 zero), a directory of {@link #ENTRY} bytes a block (i64 base, i64 unit, i64 most, i64 the block's
 * offset in the file shifted left by 8 with its form in the low byte), then the blocks. A block's form says how a value
 * is stored:
 * <ul>
 * <li>{@link #PLAIN}: the value as a {@code .d} file holds it;</li>
 * <li>{@link #FLOAT}: a DOUBLE that is a 4-byte float exactly;</li>
 * <li>{@link #SAME}, {@link #BYTE}, {@link #SHORT}, {@link #INT}: a code of 0, 1, 2 or 4 bytes, unsigned, for the value
 * {@code base + unit * code} of a LONG or a timestamp, {@code (base + code) / 10^unit} of a DOUBLE,
 * {@code base + code} of a SYMBOL's key, which never takes {@link #INT}. {@code most} is the largest code.</li>
 * </ul>
 * With {@link #NULLS} added, code 0 is NULL and the smallest value has code 1; a SYMBOL's NULL is its key, -1. For
 * {@link #PLAIN} and {@link #FLOAT}, {@code base} and {@code most} are the smallest and the largest key of the block,
 * as {@link ZoneMap} orders them, and {@link #NULLS} says that a NULL is among the values; {@code base} is above
 * {@code most} when all are. So the directory answers what a zone map does without a read of the values.
 */
final class PackedColumn implements ColumnSource {

    static final int KIND_LONG = 1;
    static final int KIND_DOUBLE = 2;
    static final int KIND_SYMBOL = 3;

    static final int PLAIN = 0;
    static final int SAME = 1;
    static final int BYTE = 2;
    static final int SHORT = 3;
    static final int INT = 4;
    static final int FLOAT = 5;
    static final int NULLS = 0x10;

    static final int MAGIC = 0x5A424443;
    static final int VERSION = 1;
    static final int HEADER = 48;
    static final int ENTRY = 32;
    /** Where the header holds the raw bits of the first value and of the last. */
    static final int FIRST_AT = 24;
    static final int LAST_AT = 32;
    static final int CRC_AT = 40;
    /** The most decimal places tried: a code of 4 bytes at 10 places spans 0.4, and more places would span less. */
    static final int MAX_PLACES = 10;

    private static final double[] POWERS = {1e0, 1e1, 1e2, 1e3, 1e4, 1e5, 1e6, 1e7, 1e8, 1e9, 1e10};
    private static final ValueLayout.OfByte U8 = ValueLayout.JAVA_BYTE;
    private static final ValueLayout.OfShort U16 =
            ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt U32 = Version.INT_LE;
    private static final ValueLayout.OfFloat F32 =
            ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final int BLOCK_ROWS = ZoneMap.BLOCK_ROWS;
    private static final int IN_BLOCK = BLOCK_ROWS - 1;
    private static final int FORM_MASK = 0xFF;
    private static final long INT_MASK = 0xFFFF_FFFFL;

    private final MemorySegment segment;
    private final int kind;
    // per block, from the directory
    private final int[] forms;
    private final long[] bases;
    private final long[] units;
    private final long[] mosts;
    private final long[] offsets;

    private PackedColumn(final MemorySegment segment, final int kind, final int blocks) {
        this.segment = segment;
        this.kind = kind;
        this.forms = new int[blocks];
        this.bases = new long[blocks];
        this.units = new long[blocks];
        this.mosts = new long[blocks];
        this.offsets = new long[blocks];
    }

    @Override
    public void doubles(final long from, final int n, final double[] dst, final int at) {
        int done = 0;
        while (done < n) {
            final long row = from + done;
            final int count = inBlock(row, n - done);
            blockDoubles(block(row), offset(row), count, dst, at + done);
            done += count;
        }
    }

    @Override
    public void keys(final long from, final int n, final int[] dst, final int at) {
        int done = 0;
        while (done < n) {
            final long row = from + done;
            final int count = inBlock(row, n - done);
            blockKeys(block(row), offset(row), count, dst, at + done);
            done += count;
        }
    }

    @Override
    public void longs(final long from, final int n, final long[] dst, final int at) {
        int done = 0;
        while (done < n) {
            final long row = from + done;
            final int count = inBlock(row, n - done);
            blockLongs(block(row), offset(row), count, dst, at + done);
            done += count;
        }
    }

    static int blocks(final long rows) {
        return Math.toIntExact(rows + IN_BLOCK >>> ZoneMap.BLOCK_SHIFT);
    }

    /** The CRC of {@code head}, a file's header and directory, without the header's CRC field and the word after. */
    static int crc(final ByteBuffer head) {
        final CRC32C crc = new CRC32C();
        crc.update(head.duplicate().position(0).limit(CRC_AT));
        crc.update(head.duplicate().position(HEADER));
        return (int) crc.getValue();
    }

    /** The value of row {@code row} of a DOUBLE column. */
    double doubleAt(final long row) {
        final int block = block(row);
        final int offset = offset(row);
        final int bare = forms[block] & ~NULLS;
        if (bare == PLAIN) {
            return segment.get(Version.DOUBLE_LE, offsets[block] + (long) offset * Double.BYTES);
        }
        if (bare == FLOAT) {
            return segment.get(F32, offsets[block] + (long) offset * Float.BYTES);
        }
        final long code = codeAt(block, offset);
        return code == 0L && (forms[block] & NULLS) != 0
                ? Double.NaN : (bases[block] + code) / POWERS[(int) units[block]];
    }

    /**
     * The first and the last value, as raw bits, of the column of {@code type} and {@code rows} rows that {@code file},
     * of {@code bytes} bytes, holds: read from its header. The header and the directory are checked, and that the file
     * is long enough for every block, so a file cut or damaged there is refused before a row is read.
     */
    static long[] ends(final Path file, final CdbType type, final long rows, final long bytes) throws IOException {
        if (bytes < headBytes(rows)) {
            throw corrupt(file, "bytes", bytes);
        }
        final ByteBuffer in = ByteBuffer.allocate(headBytes(rows)).order(ByteOrder.LITTLE_ENDIAN);
        try (final FileChannel channel = StoreFiles.openForRead(file)) {
            while (in.hasRemaining()) {
                if (channel.read(in, in.position()) < 0) {
                    throw corrupt(file, "bytes", in.position());
                }
            }
        }
        checkHead(file, in, kind(type), rows, bytes);
        return new long[] {in.getLong(FIRST_AT), in.getLong(LAST_AT)};
    }

    /**
     * Whether one of the {@code rows} rows of a SYMBOL column is NULL: a block's base is its smallest key, and a NULL's
     * is negative. The keys of a block that holds them whole are read, so that one damaged into a NULL is not denied.
     */
    boolean holdsNullKey(final long rows) {
        for (int b = 0; b < bases.length; b++) {
            if (bases[b] < 0L) {
                return true;
            }
            final long first = (long) b << ZoneMap.BLOCK_SHIFT;
            for (long row = first; forms[b] == PLAIN && row < Math.min(rows, first + BLOCK_ROWS); row++) {
                if (keyAt(row) < 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The key of row {@code row} of a SYMBOL column, -1 for NULL, unchecked as {@link #keys} leaves them. */
    int keyAt(final long row) {
        final int block = block(row);
        final int offset = offset(row);
        return forms[block] == PLAIN
                ? segment.get(U32, offsets[block] + (long) offset * Integer.BYTES)
                : (int) (bases[block] + codeAt(block, offset));
    }

    static int kind(final CdbType type) {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS -> KIND_LONG;
            case DOUBLE -> KIND_DOUBLE;
            case SYMBOL -> KIND_SYMBOL;
            case BOOLEAN, UUID, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> throw new IllegalArgumentException(
                    "refuse to pack a column of this type [type=" + type + ']');
        };
    }

    /** The value of row {@code row} of a LONG or timestamp column. */
    long longAt(final long row) {
        final int block = block(row);
        final int offset = offset(row);
        if ((forms[block] & ~NULLS) == PLAIN) {
            return segment.get(Version.LONG_LE, offsets[block] + (long) offset * Long.BYTES);
        }
        final long code = codeAt(block, offset);
        return code == 0L && (forms[block] & NULLS) != 0 ? Long.MIN_VALUE : bases[block] + units[block] * code;
    }

    /**
     * The column of {@code type} and {@code rows} rows whose file {@code file} is mapped as {@code segment}. The header
     * and the directory are checked whole, so that no read of a row leaves the mapping.
     */
    static PackedColumn of(final Path file, final MemorySegment segment, final CdbType type, final long rows) {
        final int blocks = blocks(rows);
        final int start = headBytes(rows);
        if (segment.byteSize() < start) {
            throw corrupt(file, "bytes", segment.byteSize());
        }
        final byte[] head = new byte[start];
        MemorySegment.copy(segment, U8, 0L, head, 0, head.length);
        final ByteBuffer in = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        final int kind = kind(type);
        checkHead(file, in, kind, rows, segment.byteSize());
        final PackedColumn column = new PackedColumn(segment, kind, blocks);
        for (int b = 0; b < blocks; b++) {
            final int at = HEADER + b * ENTRY;
            column.forms[b] = (int) (in.getLong(at + 24) & FORM_MASK);
            column.bases[b] = in.getLong(at);
            column.units[b] = in.getLong(at + 8);
            column.mosts[b] = in.getLong(at + 16);
            column.offsets[b] = in.getLong(at + 24) >>> Byte.SIZE;
        }
        return column;
    }

    /** Whether a column of {@code type} has a packed form; the others keep their files in a compressed partition. */
    static boolean packs(final CdbType type) {
        return switch (type) {
            case LONG, TIMESTAMP, TIMESTAMP_NS, DOUBLE, SYMBOL -> true;
            case BOOLEAN, UUID, VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> false;
        };
    }

    /** 10 to the power {@code places}, at most {@link #MAX_PLACES}. */
    static double power(final int places) {
        return POWERS[places];
    }

    /**
     * The filter of a LONG, timestamp or DOUBLE column, as {@link Version} runs it over a {@code .d} file: keeps in
     * {@code sel} the offsets from {@code from} of the rows whose key lies in {@code [lo, hi]}, or outside it when
     * {@code outside}, and of those that are NULL when {@code nulls}. The rows are {@code sel[0, count)}, or all
     * {@code n} when {@code count} is {@code n}, which {@code sel} then does not hold. A block is dropped or kept
     * by its bounds when they decide it; else the bounds become codes, and codes are compared, no value decoded.
     */
    int refine(final long from, final int n, final int[] sel, final int count, final long lo, final long hi,
            final boolean outside, final boolean nulls) {
        final boolean all = count == n;
        int kept = 0;
        int i = 0;
        while (i < count) {
            final int block = block(from + (all ? i : sel[i]));
            final int end = blockEnd(block, from, sel, i, count, all);
            switch (ZoneMap.verdict(least(block), greatest(block), (forms[block] & NULLS) != 0, lo, hi, outside,
                    nulls)) {
                case NONE -> {
                }
                case ALL -> {
                    for (int k = i; k < end; k++) {
                        sel[kept++] = all ? k : sel[k];
                    }
                }
                case SOME -> kept = refineBlock(block, from, sel, i, end, all, lo, hi, outside, nulls, kept);
            }
            i = end;
        }
        return kept;
    }

    /**
     * The filter of a SYMBOL column against {@code key}, -1 for a constant its dictionary lacks, which no row
     * equals: takes and keeps rows as {@link #refine} does, those of {@code key} when {@code keepEqual}, the other
     * values when {@code keepOther}, and never a NULL.
     */
    int refineKeys(final long from, final int n, final int[] sel, final int count, final int key,
            final boolean keepEqual, final boolean keepOther) {
        final boolean all = count == n;
        int kept = 0;
        int i = 0;
        while (i < count) {
            final int block = block(from + (all ? i : sel[i]));
            final int end = blockEnd(block, from, sel, i, count, all);
            final boolean plain = forms[block] == PLAIN;
            final long base = plain ? 0L : bases[block];
            final boolean absent = key < 0 || key < bases[block] || key > base + mosts[block];
            if (keepOther || !absent) {
                final int blockAt = (int) (((long) block << ZoneMap.BLOCK_SHIFT) - from);
                // the code of key -1, a NULL's: no code of a block without one
                final long none = -1L - base;
                final boolean keepAll = keepOther && (keepEqual || absent);
                if (keepOther && !keepAll && bases[block] < 0L) {
                    kept = refineOthers(block, blockAt, sel, i, end, all, key - base, none, kept);
                    i = end;
                    continue;
                }
                // one comparison a row: where every value is kept, only a NULL has to go
                final long wanted = keepAll ? none : key - base;
                final int other = keepOther ? 1 : 0;
                final int turn = (keepEqual && !keepAll) == keepOther ? 0 : 1;
                for (int k = i; k < end; k++) {
                    final int offset = all ? k : sel[k];
                    final long at = offsets[block] + 4L * (offset - blockAt);
                    final long code = plain ? segment.get(U32, at) : codeAt(block, offset - blockAt);
                    sel[kept] = offset;
                    kept += other ^ RangeLoops.within(code, wanted, 0L) & turn;
                }
            }
            i = end;
        }
        return kept;
    }

    // refineKeys of the rows i to end of a block that holds a NULL, for the values that are not the one of code wanted:
    // the one case that compares a row twice, in a loop of its own so that the others do not pay for it
    private int refineOthers(final int block, final int blockAt, final int[] sel, final int i, final int end,
            final boolean all, final long wanted, final long none, final int from) {
        final boolean plain = forms[block] == PLAIN;
        int kept = from;
        for (int k = i; k < end; k++) {
            final int offset = all ? k : sel[k];
            final int at = offset - blockAt;
            final long code = plain ? segment.get(U32, offsets[block] + 4L * at) : codeAt(block, at);
            sel[kept] = offset;
            kept += 1 ^ (RangeLoops.within(code, wanted, 0L) | RangeLoops.within(code, none, 0L));
        }
        return kept;
    }

    /** The bytes a value of {@code form} takes in a block of a column of {@code kind}. */
    static int width(final int form, final int kind) {
        return switch (form & ~NULLS) {
            case PLAIN -> kind == KIND_SYMBOL ? Integer.BYTES : Long.BYTES;
            case SAME -> 0;
            case BYTE -> Byte.BYTES;
            case SHORT -> Short.BYTES;
            default -> Integer.BYTES;
        };
    }

    private static int block(final long row) {
        return (int) (row >>> ZoneMap.BLOCK_SHIFT);
    }

    // the index after the last of the rows from index i on that lie in block
    private static int blockEnd(final int block, final long from, final int[] sel, final int i, final int count,
            final boolean all) {
        final long limit = ((long) (block + 1) << ZoneMap.BLOCK_SHIFT) - from;
        if (all) {
            return (int) Math.min(count, limit);
        }
        int end = i + 1;
        while (end < count && sel[end] < limit) {
            end++;
        }
        return end;
    }

    // refuses the header and directory in, of a file of bytes bytes that is not a whole one of a column of kind and
    // rows rows
    private static void checkHead(final Path file, final ByteBuffer in, final int kind, final long rows,
            final long bytes) {
        if (in.getInt(0) != MAGIC) {
            throw corrupt(file, "magic", in.getInt(0));
        }
        if (in.getInt(4) != VERSION) {
            throw new CdbException("refuse compressed column of unknown version [file=" + file + ", version="
                    + in.getInt(4) + ", supported=" + VERSION + ']', -1);
        }
        if (in.getInt(CRC_AT) != crc(in)) {
            throw corrupt(file, "crc", in.getInt(CRC_AT));
        }
        if (in.getInt(8) != kind) {
            throw corrupt(file, "kind", in.getInt(8));
        }
        if (in.getInt(12) != BLOCK_ROWS || in.getLong(16) != rows) {
            throw corrupt(file, "rows", in.getLong(16));
        }
        for (int b = 0; b < blocks(rows); b++) {
            final int at = HEADER + b * ENTRY;
            final int form = (int) (in.getLong(at + 24) & FORM_MASK);
            final long offset = in.getLong(at + 24) >>> Byte.SIZE;
            final long inBlock = Math.min(BLOCK_ROWS, rows - ((long) b << ZoneMap.BLOCK_SHIFT));
            if (!known(form, kind, in.getLong(at + 8)) || offset < headBytes(rows)
                    || offset > bytes - inBlock * width(form, kind)) {
                throw corrupt(file, "block", b);
            }
        }
    }

    private static CdbException corrupt(final Path file, final String what, final long value) {
        return new CdbException("refuse corrupt compressed column [file=" + file + ", " + what + '=' + value + ']', -1);
    }

    private static void doubleBytes(final MemorySegment in, final long src, final int n, final long base,
            final double power, final boolean nulls, final double[] dst, final int at) {
        if (nulls) {
            for (int i = 0; i < n; i++) {
                final int code = in.get(U8, src + i) & 0xFF;
                dst[at + i] = code == 0 ? Double.NaN : (base + code) / power;
            }
            return;
        }
        for (int i = 0; i < n; i++) {
            dst[at + i] = (base + (in.get(U8, src + i) & 0xFF)) / power;
        }
    }

    private static void doubleInts(final MemorySegment in, final long src, final int n, final long base,
            final double power, final boolean nulls, final double[] dst, final int at) {
        if (nulls) {
            for (int i = 0; i < n; i++) {
                final long code = in.get(U32, src + 4L * i) & INT_MASK;
                dst[at + i] = code == 0L ? Double.NaN : (base + code) / power;
            }
            return;
        }
        for (int i = 0; i < n; i++) {
            dst[at + i] = (base + (in.get(U32, src + 4L * i) & INT_MASK)) / power;
        }
    }

    private static void doubleShorts(final MemorySegment in, final long src, final int n, final long base,
            final double power, final boolean nulls, final double[] dst, final int at) {
        if (nulls) {
            for (int i = 0; i < n; i++) {
                final int code = in.get(U16, src + 2L * i) & 0xFFFF;
                dst[at + i] = code == 0 ? Double.NaN : (base + code) / power;
            }
            return;
        }
        for (int i = 0; i < n; i++) {
            dst[at + i] = (base + (in.get(U16, src + 2L * i) & 0xFFFF)) / power;
        }
    }

    private static int headBytes(final long rows) {
        return HEADER + blocks(rows) * ENTRY;
    }

    // the rows from row on that lie in its block, at most n
    private static int inBlock(final long row, final int n) {
        return Math.min(n, BLOCK_ROWS - offset(row));
    }

    // whether a block of a column of kind can have form, its values counted in unit
    private static boolean known(final int form, final int kind, final long unit) {
        final int bare = form & ~NULLS;
        return switch (kind) {
            case KIND_LONG -> bare <= INT;
            case KIND_DOUBLE -> bare <= FLOAT && unit >= 0L && unit <= MAX_PLACES;
            default -> form <= SHORT;
        };
    }

    // one method a width, its loops without a call or a test of the form, so each compiles to a tight loop
    private static void longBytes(final MemorySegment in, final long src, final int n, final long base,
            final long unit, final boolean nulls, final long[] dst, final int at) {
        if (nulls) {
            for (int i = 0; i < n; i++) {
                final int code = in.get(U8, src + i) & 0xFF;
                dst[at + i] = code == 0 ? Long.MIN_VALUE : base + unit * code;
            }
            return;
        }
        for (int i = 0; i < n; i++) {
            dst[at + i] = base + unit * (in.get(U8, src + i) & 0xFF);
        }
    }

    private static void longInts(final MemorySegment in, final long src, final int n, final long base,
            final long unit, final boolean nulls, final long[] dst, final int at) {
        if (nulls) {
            for (int i = 0; i < n; i++) {
                final long code = in.get(U32, src + 4L * i) & INT_MASK;
                dst[at + i] = code == 0L ? Long.MIN_VALUE : base + unit * code;
            }
            return;
        }
        for (int i = 0; i < n; i++) {
            dst[at + i] = base + unit * (in.get(U32, src + 4L * i) & INT_MASK);
        }
    }

    private static void longShorts(final MemorySegment in, final long src, final int n, final long base,
            final long unit, final boolean nulls, final long[] dst, final int at) {
        if (nulls) {
            for (int i = 0; i < n; i++) {
                final int code = in.get(U16, src + 2L * i) & 0xFFFF;
                dst[at + i] = code == 0 ? Long.MIN_VALUE : base + unit * code;
            }
            return;
        }
        for (int i = 0; i < n; i++) {
            dst[at + i] = base + unit * (in.get(U16, src + 2L * i) & 0xFFFF);
        }
    }

    // where row lies in its block
    private static int offset(final long row) {
        return (int) (row & IN_BLOCK);
    }

    private static int scanBytes(final MemorySegment in, final long src, final int from, final int to,
            final RangeLoops.Range range, final int[] sel, final int kept) {
        final long low = range.low();
        final long span = range.span();
        final int flip = range.flip();
        final boolean nullsDiffer = range.nullsDiffer();
        int out = kept;
        for (int k = from; k < to; k++) {
            final long code = in.get(U8, src + k) & 0xFF;
            sel[out] = k;
            final int keep = RangeLoops.within(code, low, span) ^ flip;
            out += nullsDiffer && code == 0L ? keep ^ 1 : keep;
        }
        return out;
    }

    private static int scanInts(final MemorySegment in, final long src, final int from, final int to,
            final RangeLoops.Range range, final int[] sel, final int kept) {
        final long low = range.low();
        final long span = range.span();
        final int flip = range.flip();
        final boolean nullsDiffer = range.nullsDiffer();
        int out = kept;
        for (int k = from; k < to; k++) {
            final long code = in.get(U32, src + 4L * k) & INT_MASK;
            sel[out] = k;
            final int keep = RangeLoops.within(code, low, span) ^ flip;
            out += nullsDiffer && code == 0L ? keep ^ 1 : keep;
        }
        return out;
    }

    private static int scanShorts(final MemorySegment in, final long src, final int from, final int to,
            final RangeLoops.Range range, final int[] sel, final int kept) {
        final long low = range.low();
        final long span = range.span();
        final int flip = range.flip();
        final boolean nullsDiffer = range.nullsDiffer();
        int out = kept;
        for (int k = from; k < to; k++) {
            final long code = in.get(U16, src + 2L * k) & 0xFFFF;
            sel[out] = k;
            final int keep = RangeLoops.within(code, low, span) ^ flip;
            out += nullsDiffer && code == 0L ? keep ^ 1 : keep;
        }
        return out;
    }

    private void blockDoubles(final int block, final int first, final int n, final double[] dst, final int at) {
        final int form = forms[block];
        final long base = bases[block];
        final double power = POWERS[(int) units[block]];
        final long src = offsets[block] + (long) first * width(form, kind);
        final boolean nulls = (form & NULLS) != 0;
        switch (form & ~NULLS) {
            case PLAIN -> MemorySegment.copy(segment, Version.DOUBLE_LE, src, dst, at, n);
            case SAME -> Arrays.fill(dst, at, at + n, nulls ? Double.NaN : base / power);
            case BYTE -> doubleBytes(segment, src, n, base, power, nulls, dst, at);
            case SHORT -> doubleShorts(segment, src, n, base, power, nulls, dst, at);
            case INT -> doubleInts(segment, src, n, base, power, nulls, dst, at);
            default -> {
                for (int i = 0; i < n; i++) {
                    dst[at + i] = segment.get(F32, src + 4L * i);
                }
            }
        }
    }

    private void blockKeys(final int block, final int first, final int n, final int[] dst, final int at) {
        final int form = forms[block];
        final int base = (int) bases[block];
        final long src = offsets[block] + (long) first * width(form, kind);
        switch (form) {
            case PLAIN -> MemorySegment.copy(segment, U32, src, dst, at, n);
            case SAME -> Arrays.fill(dst, at, at + n, base);
            case BYTE -> {
                for (int i = 0; i < n; i++) {
                    dst[at + i] = base + (segment.get(U8, src + i) & 0xFF);
                }
            }
            default -> {
                for (int i = 0; i < n; i++) {
                    dst[at + i] = base + (segment.get(U16, src + 2L * i) & 0xFFFF);
                }
            }
        }
    }

    private void blockLongs(final int block, final int first, final int n, final long[] dst, final int at) {
        final int form = forms[block];
        final long base = bases[block];
        final long unit = units[block];
        final long src = offsets[block] + (long) first * width(form, kind);
        final boolean nulls = (form & NULLS) != 0;
        switch (form & ~NULLS) {
            case PLAIN -> MemorySegment.copy(segment, Version.LONG_LE, src, dst, at, n);
            case SAME -> Arrays.fill(dst, at, at + n, nulls ? Long.MIN_VALUE : base);
            case BYTE -> longBytes(segment, src, n, base, unit, nulls, dst, at);
            case SHORT -> longShorts(segment, src, n, base, unit, nulls, dst, at);
            default -> longInts(segment, src, n, base, unit, nulls, dst, at);
        }
    }

    // the code of the row at offset of a block that holds codes
    private long codeAt(final int block, final int offset) {
        final long at = offsets[block];
        return switch (forms[block] & ~NULLS) {
            case SAME -> 0L;
            case BYTE -> segment.get(U8, at + offset) & 0xFF;
            case SHORT -> segment.get(U16, at + 2L * offset) & 0xFFFF;
            default -> segment.get(U32, at + 4L * offset) & INT_MASK;
        };
    }

    // the first code of the block, not NULL's, whose key is not below key, or not at it either when through; one past
    // the largest when there is none. Keys rise with codes, so a binary search over the codes finds it
    private long codesBelow(final int block, final long key, final boolean through) {
        long low = (forms[block] & NULLS) != 0 ? 1L : 0L;
        long high = mosts[block] + 1L;
        while (low < high) {
            final long mid = low + high >>> 1;
            final long at = keyOf(block, mid);
            if (at < key || through && at == key) {
                low = mid + 1L;
            } else {
                high = mid;
            }
        }
        return low;
    }

    private long greatest(final int block) {
        final int bare = forms[block] & ~NULLS;
        if (bare == PLAIN || bare == FLOAT) {
            return mosts[block];
        }
        return (forms[block] & NULLS) != 0 && mosts[block] == 0L ? Long.MIN_VALUE : keyOf(block, mosts[block]);
    }

    // the key of a code that is not NULL's
    private long keyOf(final int block, final long code) {
        return kind == KIND_DOUBLE
                ? ZoneMap.doubleKey(Double.doubleToRawLongBits((bases[block] + code) / POWERS[(int) units[block]]))
                : bases[block] + units[block] * code;
    }

    // the smallest key of a block's values, as ZoneMap orders them, above greatest when every value is NULL
    private long least(final int block) {
        final int bare = forms[block] & ~NULLS;
        if (bare == PLAIN || bare == FLOAT) {
            return bases[block];
        }
        final long first = (forms[block] & NULLS) != 0 ? 1L : 0L;
        return first > mosts[block] ? Long.MAX_VALUE : keyOf(block, first);
    }

    // the key of a value stored as itself or as a float; Long.MIN_VALUE for NULL, which is no other DOUBLE's key
    private long plainKey(final int block, final int bare, final int offset) {
        if (kind == KIND_LONG) {
            return segment.get(Version.LONG_LE, offsets[block] + (long) offset * Long.BYTES);
        }
        final long bits = bare == FLOAT
                ? Double.doubleToRawLongBits(segment.get(F32, offsets[block] + (long) offset * Float.BYTES))
                : segment.get(Version.LONG_LE, offsets[block] + (long) offset * Long.BYTES);
        return ZoneMap.isNaN(bits) ? Long.MIN_VALUE : ZoneMap.doubleKey(bits);
    }

    // refine of the rows at indexes [i, end), all of one block, which its bounds do not decide
    private int refineBlock(final int block, final long from, final int[] sel, final int i, final int end,
            final boolean all, final long lo, final long hi, final boolean outside, final boolean nulls,
            final int kept) {
        final int bare = forms[block] & ~NULLS;
        // the block's first row as an offset from from: negative when the chunk starts inside the block
        final int blockAt = (int) (((long) block << ZoneMap.BLOCK_SHIFT) - from);
        int out = kept;
        final boolean hasNull = (forms[block] & NULLS) != 0;
        if (bare == PLAIN || bare == FLOAT) {
            final RangeLoops.Range range =
                    RangeLoops.Range.of(Long.MIN_VALUE + 1L, Long.MAX_VALUE, lo, hi, hasNull, outside, nulls);
            final long low = range.low();
            final long span = range.span();
            final int flip = range.flip();
            final boolean nullsDiffer = range.nullsDiffer();
            for (int k = i; k < end; k++) {
                final int offset = all ? k : sel[k];
                final long key = plainKey(block, bare, offset - blockAt);
                sel[out] = offset;
                final int keep = RangeLoops.within(key, low, span) ^ flip;
                out += nullsDiffer && key == Long.MIN_VALUE ? keep ^ 1 : keep;
            }
            return out;
        }
        // code 0 is NULL in a block that has one
        final RangeLoops.Range range = RangeLoops.Range.of(hasNull ? 1L : 0L, INT_MASK, codesBelow(block, lo, false),
                codesBelow(block, hi, true) - 1L, hasNull, outside, nulls);
        if (!all) {
            final long low = range.low();
            final long span = range.span();
            final int flip = range.flip();
            final boolean nullsDiffer = range.nullsDiffer();
            for (int k = i; k < end; k++) {
                final int offset = sel[k];
                final long code = codeAt(block, offset - blockAt);
                sel[out] = offset;
                final int keep = RangeLoops.within(code, low, span) ^ flip;
                out += nullsDiffer && code == 0L ? keep ^ 1 : keep;
            }
            return out;
        }
        final long src = offsets[block] - (long) blockAt * width(bare, kind);
        return switch (bare) {
            case BYTE -> scanBytes(segment, src, i, end, range, sel, out);
            case SHORT -> scanShorts(segment, src, i, end, range, sel, out);
            case INT -> scanInts(segment, src, i, end, range, sel, out);
            default -> throw new IllegalStateException("refuse a block of one value its bounds did not decide [block="
                    + block + ']');
        };
    }
}
