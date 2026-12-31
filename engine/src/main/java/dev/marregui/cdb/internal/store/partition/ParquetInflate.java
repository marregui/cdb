package dev.marregui.cdb.internal.store.partition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.files.TableFiles;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.TableDef;

/**
 * Writes the column files of a partition from the rows of its Parquet file, in their order, as {@link Version} reads
 * them: one file per fixed-width column, a {@code .i} end-offset file beside the UTF-8 {@code .d} file of a text
 * column, a SYMBOL column as keys of the table's dictionary (values it lacks added). Every column of the current
 * definition gets files; one added after the file was written takes the codec's NULL, false for a BOOLEAN column that
 * keeps false for it. Memory is bounded by one buffer per file, whatever the partition's size. Files are written
 * unforced; the checkpoint naming the folder forces them.
 */
public final class ParquetInflate {

    // the bytes gathered for all files before writes, shared out among them: a sizing hint bounding the heap a wide
    // table takes; each file's share lies between the two bounds below, a multiple of 8 so no entry straddles writes
    private static final int ALL_BUFFER_BYTES = 8 << 20;
    private static final int MIN_BUFFER_BYTES = 4 << 10;
    private static final int MAX_BUFFER_BYTES = 64 << 10;

    private ParquetInflate() {
    }

    /**
     * Writes into the empty folder {@code dir} the rows of {@code rows}, which must yield {@code expectedRows} rows;
     * returns their count. A variable-length column over {@code maxTextBytes} is refused, and, unless {@code full} is
     * null, a SYMBOL value its dictionary lacks: {@code full} is the budget that was full as the statement began.
     * On a throw the files are left as far as they got: the caller deletes the folder.
     */
    public static long write(final Path dir, final TableDef def, final List<SymbolTable> symbols,
            final ParquetFormat.Rows rows, final long expectedRows, final long maxTextBytes,
            final SymbolBudget full) throws IOException {
        final List<ColumnDef> columns = def.columns();
        final int n = columns.size();
        final CdbType[] types = new CdbType[n];
        final PartitionRewrite.Sink[] data = new PartitionRewrite.Sink[n];
        final PartitionRewrite.Sink[] index = new PartitionRewrite.Sink[n];
        final long[] ends = new long[n];
        int files = 0;
        for (int c = 0; c < n; c++) {
            types[c] = columns.get(c).type();
            files += types[c].isVariable() ? 2 : 1;
        }
        final int bytes = Math.clamp(ALL_BUFFER_BYTES / Math.max(1, files), MIN_BUFFER_BYTES, MAX_BUFFER_BYTES) & ~7;
        long count = 0L;
        for (int c = 0; c < n; c++) {
            data[c] = new PartitionRewrite.Sink();
            data[c].open(dir.resolve(columns.get(c).name() + ".d"), bytes);
            if (types[c].isVariable()) {
                index[c] = new PartitionRewrite.Sink();
                index[c].open(dir.resolve(columns.get(c).name() + ".i"), bytes);
            }
        }
        while (rows.next()) {
            if (++count > expectedRows) {
                throw new CdbException("refuse Parquet partition with more rows than recorded [table=" + def.name()
                        + ", dir=" + dir + ", rows=" + expectedRows + ']', -1);
            }
            for (int c = 0; c < n; c++) {
                switch (types[c]) {
                    // null makes the switch one the compiler checks for every type
                    case null -> throw new IllegalStateException("refuse column without a type [column=" + c + ']');
                    case LONG, TIMESTAMP, TIMESTAMP_NS -> data[c].putLong(rows.longValue(c));
                    case UUID -> {
                        data[c].putLong(rows.uuidHigh(c));
                        data[c].putLong(rows.uuidLow(c));
                    }
                    case DOUBLE -> data[c].putLong(Double.doubleToRawLongBits(rows.doubleValue(c)));
                    case BOOLEAN -> data[c].putByte(rows.booleanValue(c));
                    case SYMBOL -> {
                        final String value = rows.textValue(c);
                        if (full != null && value != null && symbols.get(c).keyOf(value) < 0) {
                            throw full.refusal(def.name(), columns.get(c).name());
                        }
                        data[c].putInt(symbols.get(c).intern(value));
                    }
                    case VARCHAR, JSON, DOUBLE_ARRAY, LONG_ARRAY, BINARY -> {
                        final byte[] value = types[c].isText() ? utf8(rows.textValue(c)) : rows.arrayValue(c);
                        if (value == null) {
                            index[c].putLong(~ends[c]);
                        } else {
                            ends[c] += value.length;
                            if (ends[c] > maxTextBytes) {
                                throw new CdbException("refuse " + TableFiles.valueName(types[c])
                                        + " column over 2 GB in one partition [table=" + def.name() + ", dir=" + dir
                                        + ", column=" + columns.get(c).name() + ", bytes=" + ends[c] + ", limit="
                                        + maxTextBytes + ']', -1);
                            }
                            data[c].putBytes(value);
                            index[c].putLong(ends[c]);
                        }
                    }
                }
            }
        }
        if (count != expectedRows) {
            throw new CdbException("refuse Parquet partition with fewer rows than recorded [table=" + def.name()
                    + ", dir=" + dir + ", rows=" + count + ", expected=" + expectedRows + ']', -1);
        }
        for (int c = 0; c < n; c++) {
            data[c].finish();
            if (index[c] != null) {
                index[c].finish();
            }
        }
        return count;
    }

    private static byte[] utf8(final String text) {
        return text == null ? null : text.getBytes(StandardCharsets.UTF_8);
    }
}
