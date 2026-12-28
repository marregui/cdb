package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.StoreFiles;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;

/**
 * Writes the files of a compressed partition from those of a committed version, and back. A column of a type
 * {@link PackedColumn} packs becomes a {@code .z} file, a block at a time, each block in the smallest form that gives
 * back every value bit for bit; a column that would hardly shrink, and one of another type, keeps its files, shared
 * with the version read. Files are written unforced, as the commit's other files are.
 */
public final class ColumnPacker {

    // a packed file is kept when it takes at most 7 bytes for each 8 of the plain one: set, not measured, so that
    // values that do not pack are read by the plain copy rather than through blocks that save next to nothing
    private static final long WORTH_OF_EIGHT = 7L;
    // doubles as decimals: whole numbers below 2^52, which a double holds exactly and a division rounds once
    private static final double MOST_WHOLE = 1L << 52;
    private static final long MOST_CODE = 0xFFFF_FFFFL;
    private static final int BLOCK_ROWS = ZoneMap.BLOCK_ROWS;

    private final PartitionRewrite.Sink out = new PartitionRewrite.Sink();
    // the block being packed: its values, then its codes
    private final long[] longs = new long[BLOCK_ROWS];
    private final double[] doubles = new double[BLOCK_ROWS];
    private final int[] keys = new int[BLOCK_ROWS];
    private final BooleanSupplier stop;
    // what block found for the directory
    private int form;
    private long base;
    private long unit;
    private long most;
    private boolean stopped;

    private ColumnPacker(final BooleanSupplier stop) {
        this.stop = stop;
    }

    /** Writes into the existing folder {@code dir} the files of {@code from}, every column it can packed. */
    public static void compress(final Path dir, final TableDef def, final Version from) throws IOException {
        compress(dir, def, from, () -> false);
    }

    /**
     * {@link #compress(Path, TableDef, Version)} until {@code stop} answers true, asked before each block; false when
     * it did, the folder left as far as it got.
     */
    public static boolean compress(final Path dir, final TableDef def, final Version from, final BooleanSupplier stop)
            throws IOException {
        final ColumnPacker packer = new ColumnPacker(stop);
        for (int c = 0; c < from.fileColumns; c++) {
            packer.compress(dir, def.columns().get(c), from, c);
            if (packer.stopped) {
                return false;
            }
        }
        return true;
    }

    /**
     * Packs the columns {@code columns} of {@code written}, whose files a commit has just written plain and nothing
     * else reads yet, in its own folder: a column packed loses its plain file, so {@code written} is unmapped here and
     * the folder opened again after.
     */
    public static void compressInPlace(final TableDef def, final Version written, final int[] columns)
            throws IOException {
        final ColumnPacker packer = new ColumnPacker(() -> false);
        final List<Path> replaced = new ArrayList<>(columns.length);
        try {
            for (final int c : columns) {
                final ColumnDef column = def.columns().get(c);
                if (PackedColumn.packs(column.type())
                        && packer.pack(written.dir.resolve(column.name() + TableFiles.PACKED_SUFFIX), written, c,
                        column.type())) {
                    replaced.add(written.dir.resolve(column.name() + ".d"));
                }
            }
        } finally {
            written.unmap();
        }
        for (final Path plain : replaced) {
            StoreFiles.delete(plain);
        }
    }

    /** Writes into the existing folder {@code dir} the files of {@code from}, every column in its plain form. */
    public static void decompress(final Path dir, final TableDef def, final Version from) throws IOException {
        final ColumnPacker packer = new ColumnPacker(() -> false);
        for (int c = 0; c < from.fileColumns; c++) {
            final ColumnDef column = def.columns().get(c);
            if (from.isPacked(c)) {
                packer.unpack(dir.resolve(column.name() + ".d"), from, c, column.type());
            } else {
                from.linkColumn(c, dir, column.name());
            }
        }
    }

    // the NaN a decoded NULL is: one of other bits would not come back as it was
    private static boolean isNull(final double v) {
        return Double.doubleToRawLongBits(v) == Double.doubleToRawLongBits(Double.NaN);
    }

    private static int narrowest(final long last) {
        if (last == 0L) {
            return PackedColumn.SAME;
        }
        if (last <= 0xFFL) {
            return PackedColumn.BYTE;
        }
        return last <= 0xFFFFL ? PackedColumn.SHORT : PackedColumn.INT;
    }

    private static boolean whole(final double v, final int places) {
        final double power = PackedColumn.power(places);
        final double scaled = v * power;
        if (Double.isNaN(v)) {
            return isNull(v);
        }
        return Math.abs(scaled) < MOST_WHOLE
                && Double.doubleToRawLongBits(Math.round(scaled) / power) == Double.doubleToRawLongBits(v);
    }

    private long bits(final int kind, final int i) {
        return switch (kind) {
            case PackedColumn.KIND_LONG -> longs[i];
            case PackedColumn.KIND_DOUBLE -> Double.doubleToRawLongBits(doubles[i]);
            default -> keys[i];
        };
    }

    // chooses the form of the block's n values, leaving its codes in longs when it has codes
    private void block(final int kind, final int n) {
        switch (kind) {
            case PackedColumn.KIND_LONG -> {
                if (!codes(n, true)) {
                    plain(PackedColumn.PLAIN, n);
                }
            }
            case PackedColumn.KIND_DOUBLE -> {
                final int places = places(n);
                if (places >= 0 && codes(n, false)) {
                    unit = places;
                    return;
                }
                final boolean floats = floats(n);
                for (int i = 0; i < n; i++) {
                    final long bits = Double.doubleToRawLongBits(doubles[i]);
                    longs[i] = ZoneMap.isNaN(bits) ? Long.MIN_VALUE : ZoneMap.doubleKey(bits);
                }
                plain(floats ? PackedColumn.FLOAT : PackedColumn.PLAIN, n);
                unit = 0L;
            }
            default -> keyCodes(n);
        }
    }

    /**
     * Turns the {@code n} values in {@link #longs}, {@link Long#MIN_VALUE} for NULL, into codes there, counted in the
     * largest unit that divides every distance from the smallest when {@code scaled}, else in ones; false, the values
     * left as they are, when a code would not fit 4 bytes.
     */
    private boolean codes(final int n, final boolean scaled) {
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        boolean nulls = false;
        for (int i = 0; i < n; i++) {
            final long v = longs[i];
            if (v == Long.MIN_VALUE) {
                nulls = true;
            } else {
                min = Math.min(min, v);
                max = Math.max(max, v);
            }
        }
        if (min > max) {
            form = PackedColumn.SAME | PackedColumn.NULLS;
            base = 0L;
            unit = 1L;
            most = 0L;
            return true;
        }
        // a distance past the range of a long is negative here, one that never fits
        final long distance = max - min;
        if (distance < 0L) {
            return false;
        }
        final long step = scaled ? step(n, min) : 1L;
        final long first = nulls ? 1L : 0L;
        // compared before first is added: the distance can be the largest long
        if (distance / step > MOST_CODE - first || nulls && min - step > min) {
            return false;
        }
        final long last = distance / step + first;
        for (int i = 0; i < n; i++) {
            final long v = longs[i];
            longs[i] = v == Long.MIN_VALUE ? 0L : (v - min) / step + first;
        }
        form = narrowest(last) | (nulls ? PackedColumn.NULLS : 0);
        base = min - first * step;
        unit = step;
        most = last;
        return true;
    }

    private void compress(final Path dir, final ColumnDef column, final Version from, final int c)
            throws IOException {
        if (from.isPacked(c) || !PackedColumn.packs(column.type())
                || !pack(dir.resolve(column.name() + TableFiles.PACKED_SUFFIX), from, c, column.type())) {
            from.linkColumn(c, dir, column.name());
        }
    }

    private boolean floats(final int n) {
        for (int i = 0; i < n; i++) {
            if (Double.doubleToRawLongBits((float) doubles[i]) != Double.doubleToRawLongBits(doubles[i])) {
                return false;
            }
        }
        return true;
    }

    private void keyCodes(final int n) {
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            min = Math.min(min, keys[i]);
            max = Math.max(max, keys[i]);
        }
        final long last = (long) max - min;
        base = min;
        unit = 1L;
        if (last > 0xFFFFL) {
            form = PackedColumn.PLAIN;
            most = max;
            return;
        }
        form = narrowest(last);
        most = last;
        for (int i = 0; i < n; i++) {
            longs[i] = (long) keys[i] - min;
        }
    }

    // packs column c into file; false, and no file left, when that gains too little; true, the file unfinished, when
    // stopped
    private boolean pack(final Path file, final Version from, final int c, final CdbType type) throws IOException {
        final long rows = from.rowCount();
        final int kind = PackedColumn.kind(type);
        final int blocks = PackedColumn.blocks(rows);
        final ByteBuffer head = ByteBuffer.allocate(PackedColumn.HEADER + blocks * PackedColumn.ENTRY)
                .order(ByteOrder.LITTLE_ENDIAN);
        final long plainBytes = TableFiles.fixedBytes(type, rows);
        out.open(file, plainBytes);
        // the header's place, written over once the blocks are known
        out.putBytes(head.array());
        long at = head.capacity();
        for (int b = 0; b < blocks; b++) {
            if (stop.getAsBoolean()) {
                stopped = true;
                out.finish();
                return true;
            }
            final long row = (long) b << ZoneMap.BLOCK_SHIFT;
            final int n = (int) Math.min(BLOCK_ROWS, rows - row);
            read(from, c, kind, row, n);
            if (b == 0) {
                head.putLong(PackedColumn.FIRST_AT, bits(kind, 0));
            }
            if (b == blocks - 1) {
                head.putLong(PackedColumn.LAST_AT, bits(kind, n - 1));
            }
            block(kind, n);
            final int entry = PackedColumn.HEADER + b * PackedColumn.ENTRY;
            head.putLong(entry, base).putLong(entry + 8, unit).putLong(entry + 16, most)
                    .putLong(entry + 24, at << Byte.SIZE | form);
            write(kind, n);
            at += (long) n * PackedColumn.width(form, kind);
        }
        out.finish();
        if (at > plainBytes / Long.BYTES * WORTH_OF_EIGHT) {
            StoreFiles.delete(file);
            return false;
        }
        head.putInt(0, PackedColumn.MAGIC).putInt(4, PackedColumn.VERSION).putInt(8, kind).putInt(12, BLOCK_ROWS)
                .putLong(16, rows);
        head.putInt(PackedColumn.CRC_AT, PackedColumn.crc(head));
        StoreFiles.writeAt(file, 0L, head.position(0), false);
        return true;
    }

    /**
     * The fewest decimal places at which every one of the {@code n} doubles is a whole number divided by a power of
     * ten, bit for bit, those numbers left in {@link #longs} with {@link Long#MIN_VALUE} for NULL; -1 when there is
     * none.
     */
    private int places(final int n) {
        int places = 0;
        for (int i = 0; i < n; i++) {
            while (!whole(doubles[i], places)) {
                if (++places > PackedColumn.MAX_PLACES) {
                    return -1;
                }
            }
        }
        // a value that was whole at fewer places is checked again at these: its rounding may differ
        final double power = PackedColumn.power(places);
        for (int i = 0; i < n; i++) {
            final double v = doubles[i];
            if (!whole(v, places)) {
                return -1;
            }
            longs[i] = Double.isNaN(v) ? Long.MIN_VALUE : Math.round(v * power);
        }
        return places;
    }

    // the directory of a block stored value by value, whose keys are in longs, Long.MIN_VALUE for NULL
    private void plain(final int bare, final int n) {
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        boolean nulls = false;
        for (int i = 0; i < n; i++) {
            final long key = longs[i];
            if (key == Long.MIN_VALUE) {
                nulls = true;
            } else {
                min = Math.min(min, key);
                max = Math.max(max, key);
            }
        }
        form = bare | (nulls ? PackedColumn.NULLS : 0);
        base = min;
        unit = 1L;
        most = max;
    }

    private void read(final Version from, final int c, final int kind, final long row, final int n) {
        switch (kind) {
            case PackedColumn.KIND_LONG -> from.longs(c, row, n, longs);
            case PackedColumn.KIND_DOUBLE -> from.doubles(c, row, n, doubles);
            default -> from.keys(c, row, n, keys);
        }
    }

    // the largest number that divides the distance of every value from min, 1 when all are min
    private long step(final int n, final long min) {
        long step = 0L;
        for (int i = 0; i < n && step != 1L; i++) {
            if (longs[i] == Long.MIN_VALUE) {
                continue;
            }
            long rest = longs[i] - min;
            // most values are whole steps already: one remainder tells
            if (step != 0L && rest % step == 0L) {
                continue;
            }
            while (rest != 0L) {
                final long left = step % rest;
                step = rest;
                rest = left;
            }
        }
        return Math.max(1L, step);
    }

    private void unpack(final Path file, final Version from, final int c, final CdbType type) throws IOException {
        final long bytes = TableFiles.fixedBytes(type, from.rowCount());
        final int width = TableFiles.width(type);
        out.open(file, bytes);
        long at = 0L;
        while (at < bytes) {
            final int n = (int) Math.min(bytes - at, out.room(width) / width * (long) width);
            if (type == CdbType.SYMBOL) {
                from.copyKeys(c, at / width, n / width, out.bytes(), out.at());
            } else {
                from.copyData(c, type, at, out.bytes(), out.at(), n);
            }
            out.advance(n);
            at += n;
        }
        out.finish();
    }

    // the block's n values in its form
    private void write(final int kind, final int n) throws IOException {
        switch (form & ~PackedColumn.NULLS) {
            case PackedColumn.PLAIN -> {
                for (int i = 0; i < n; i++) {
                    if (kind == PackedColumn.KIND_SYMBOL) {
                        out.putInt(keys[i]);
                    } else {
                        out.putLong(bits(kind, i));
                    }
                }
            }
            case PackedColumn.SAME -> {
            }
            case PackedColumn.BYTE -> {
                for (int i = 0; i < n; i++) {
                    out.putByte((byte) longs[i]);
                }
            }
            case PackedColumn.SHORT -> {
                for (int i = 0; i < n; i++) {
                    out.putByte((byte) longs[i]);
                    out.putByte((byte) (longs[i] >>> Byte.SIZE));
                }
            }
            case PackedColumn.INT -> {
                for (int i = 0; i < n; i++) {
                    out.putInt((int) longs[i]);
                }
            }
            default -> {
                for (int i = 0; i < n; i++) {
                    out.putInt(Float.floatToRawIntBits((float) doubles[i]));
                }
            }
        }
    }
}
