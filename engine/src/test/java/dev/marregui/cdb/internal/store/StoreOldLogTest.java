package dev.marregui.cdb.internal.store;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;
import dev.marregui.cdb.internal.store.wal.Wal;

import static org.assertj.core.api.Assertions.assertThat;

/// A log with the entries only older releases wrote: a truncate, and a commit that changes the table's definition.
/// An open replays them as the commits they were.
class StoreOldLogTest {

    private static final TableDef DEF = new TableDef("t", List.of(new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("x", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0L);
    private static final List<ColumnDef> ADDED = List.of(new ColumnDef("d", CdbType.DOUBLE),
            new ColumnDef("b", CdbType.BOOLEAN), new ColumnDef("s", CdbType.VARCHAR),
            new ColumnDef("u", CdbType.UUID), new ColumnDef("da", CdbType.DOUBLE_ARRAY),
            new ColumnDef("la", CdbType.LONG_ARRAY), new ColumnDef("bin", CdbType.BINARY));
    // longer than the rows are old, so that none of them expires
    private static final long TTL_MICROS = 200L * 365L * 86_400_000_000L;

    /// The rows before the truncate are gone, those after it are there, and the columns and the TTL of the changed
    /// definition are the table's, every type with a value and a NULL. The next open finds them in the files alone.
    @Test
    void aTruncateAndAChangedDefinitionAreReplayed(@TempDir final Path root) throws IOException {
        try (final Store store = Store.open(root)) {
            store.create(DEF, false);
        }
        TableDef changed = DEF.withTtlMicrosOrMonths(TTL_MICROS);
        for (final ColumnDef column : ADDED) {
            changed = changed.withColumn(column);
        }
        final Wal wal = Wal.open(root.resolve("t"));
        try {
            appendOld(wal, 1L, false, 1L);
            appendOld(wal, 2L, true, 2L);
            appendOld(wal, 3L, false, 3L);
            appendChanged(wal, 4L, changed);
        } finally {
            wal.close();
        }
        final String nulls = "|null|null|null|null|null|null|null";
        for (int open = 0; open < 2; open++) {
            try (final Store store = Store.open(root); final TableReader reader = store.reader("t")) {
                assertThat(store.walStatus().getFirst().suspended()).isFalse();
                assertThat(reader.def().columns()).extracting(ColumnDef::name)
                        .containsExactly("ts", "x", "d", "b", "s", "u", "da", "la", "bin");
                assertThat(reader.def().ttlMicrosOrMonths()).isEqualTo(TTL_MICROS);
                assertThat(StoreRows.rows(reader)).hasSize(4).startsWith("2|2" + nulls, "3|3" + nulls)
                        .contains("41|null" + nulls)
                        .anyMatch(row -> row.startsWith("40|4|1.5|true|\"text\"|00000000-0000-0001-0000-000000000002|")
                                && !row.contains("null"));
            }
        }
    }

    private static void appendOld(final Wal wal, final long txn, final boolean truncate, final long value)
            throws IOException {
        try (final RowBlock rows = new RowBlock(DEF.columns(), 1)) {
            rows.size = 1;
            rows.setLong(0, 0, value);
            rows.setLong(1, 0, value);
            wal.append(txn, truncate, null, rows);
        }
    }

    // one row with a value in every column, one with none but its timestamp
    private static void appendChanged(final Wal wal, final long txn, final TableDef def) throws IOException {
        try (final RowBlock rows = new RowBlock(def.columns(), 2)) {
            rows.size = 2;
            rows.setLong(0, 0, 40L);
            rows.setLong(1, 0, 4L);
            rows.setDouble(2, 0, 1.5);
            rows.setBoolean(3, 0, true);
            rows.setText(4, 0, "text");
            rows.setUuid(5, 0, 1L, 2L);
            rows.setDoubleArray(6, 0, new double[] {1.5});
            rows.setLongArray(7, 0, new long[] {7L});
            rows.setArray(8, 0, new byte[] {1, 2});
            rows.setLong(0, 1, 41L);
            for (int c = 1; c < def.columns().size(); c++) {
                rows.setNull(c, 1);
            }
            wal.append(txn, false, def, rows);
        }
    }
}
