package dev.marregui.cdb.internal.store.wal;

import java.io.IOException;
import java.util.List;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

/**
 * The rows that the benchmarks and the counting tests of this package share: readings of 64 devices, one a
 * microsecond, each with a state of its own. The same row number gives the same row everywhere. Every commit of a
 * log writes the same first rows.
 */
final class WalLoad {

    static final TableDef DEF = new TableDef("readings", List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("device", CdbType.SYMBOL),
            new ColumnDef("value", CdbType.DOUBLE),
            new ColumnDef("sequence", CdbType.LONG),
            new ColumnDef("valid", CdbType.BOOLEAN),
            new ColumnDef("state", CdbType.VARCHAR)
    ), 0, PartitionBy.DAY, List.of(), 0L);
    /** The rows of one pass: enough commits of one row to fill the space a log lays out more than once. */
    static final int ROWS = 10_000;

    private static final int DEVICES = 64;
    // 2026-01-01T00:00:00Z
    private static final long FIRST_MICROS = 1_767_225_600_000_000L;
    // made before any measurement, so that none holds the making of a string
    private static final String[] DEVICE_NAMES = names("device-", DEVICES);
    private static final String[] STATES = names("running, step ", ROWS);

    private WalLoad() {
    }

    /** A block of the first {@code rows} rows; the caller closes it. */
    static RowBlock block(final int rows) {
        final RowBlock block = new RowBlock(DEF.columns(), rows);
        fill(block, rows);
        return block;
    }

    /** A new block of the rows of {@code source} that {@code picked} numbers; the caller closes it. */
    static RowBlock copyPicked(final RowBlock source, final int[] picked) {
        final RowBlock copy = new RowBlock(DEF.columns(), picked.length);
        copy.copyRows(source, picked, picked.length);
        copy.size = picked.length;
        return copy;
    }

    /** A new block of the first {@code rows} rows of {@code source}; the caller closes it. */
    static RowBlock copyRange(final RowBlock source, final int rows) {
        final RowBlock copy = new RowBlock(DEF.columns(), rows);
        copy.copyRows(source, 0, 0, rows);
        copy.size = rows;
        return copy;
    }

    /** The numbers of every other row of the first {@code rows}. */
    static int[] everyOther(final int rows) {
        final int[] picked = new int[rows / 2];
        for (int i = 0; i < picked.length; i++) {
            picked[i] = i * 2;
        }
        return picked;
    }

    /** Sets the first {@code rows} rows of {@code block}, which has the columns of {@link #DEF}. */
    static void fill(final RowBlock block, final int rows) {
        for (int row = 0; row < rows; row++) {
            block.setLong(0, row, FIRST_MICROS + row);
            block.setText(1, row, DEVICE_NAMES[row % DEVICES]);
            block.setDouble(2, row, row * 0.5);
            block.setLong(3, row, row);
            block.setBoolean(4, row, (row & 1) == 0);
            block.setText(5, row, STATES[row]);
        }
        block.size = rows;
    }

    /** Writes {@link #ROWS} rows to {@code wal}, which is empty, in commits of {@code block}; forces nothing. */
    static void write(final Wal wal, final RowBlock block) throws IOException {
        final int commits = ROWS / block.size;
        for (int txn = 1; txn <= commits; txn++) {
            wal.write(txn, false, null, block);
        }
    }

    private static String[] names(final String prefix, final int count) {
        final String[] names = new String[count];
        for (int i = 0; i < count; i++) {
            names[i] = prefix + i;
        }
        return names;
    }
}
