package dev.marregui.cdb.internal.store;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static dev.marregui.cdb.internal.store.StoreRows.micros;
import static dev.marregui.cdb.internal.store.StoreRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// The last row of a key stands, whatever the types of the key's columns: a key differs from another by any one of
/// them, by either half of a UUID too, within a commit and between commits.
/// Seed in the output; replay with `-Dcdb.store.seed=<seed>`.
class KeyColumnTypesTest {

    private static final int VALUE = 5;
    private static final TableDef KEYED = new TableDef("k", List.of(
            new ColumnDef("l", CdbType.LONG),
            new ColumnDef("u", CdbType.UUID),
            new ColumnDef("d", CdbType.DOUBLE),
            new ColumnDef("b", CdbType.BOOLEAN),
            new ColumnDef("s", CdbType.VARCHAR),
            new ColumnDef("value", CdbType.LONG),
            new ColumnDef("ts", CdbType.TIMESTAMP)), 6, PartitionBy.DAY, List.of("ts", "l", "u", "d", "b", "s"), 0L);
    private static final long TS = micros("2026-11-01T10:00:00Z");
    private static final long SEED = Long.getLong("cdb.store.seed", System.nanoTime());
    private static final long WAIT_MILLIS = 5_000L;
    // two values of each key column and of the timestamp give 256 keys: a commit of 2,000 rows repeats each
    private static final int ROWS = 2_000;
    private static final int COMMITS = 3;

    /// Three commits of repeated keys leave one row a key, the last one written, also after the store reopens.
    @Test
    void theLastRowOfEachKeyStands(@TempDir final Path root) {
        System.out.println("KeyColumnTypesTest seed=" + SEED + " (replay with -Dcdb.store.seed)");
        final Random random = new Random(SEED);
        final Map<String, Long> expected = new LinkedHashMap<>();
        try (final Store store = Store.open(root)) {
            store.create(KEYED, false);
            for (int commit = 0; commit < COMMITS; commit++) {
                try (final TableWriter writer = store.writer("k", WAIT_MILLIS)) {
                    for (int r = 0; r < ROWS; r++) {
                        final long value = (long) commit * ROWS + r;
                        expected.put(write(writer, random.nextInt(256), value), value);
                    }
                    writer.commit();
                }
                assertThat(read(store)).isEqualTo(expected);
            }
        }
        try (final Store store = Store.open(root)) {
            assertThat(read(store)).isEqualTo(expected);
        }
    }

    // writes one row whose key is the low bits of key; returns the key as the rows read back have it
    private static String write(final TableWriter writer, final int key, final long value) {
        final long ts = TS + (key & 1);
        final long l = key >> 1 & 1;
        final long high = 1L + (key >> 2 & 1);
        final long low = 1L + (key >> 3 & 1);
        final double d = (key >> 4 & 1) == 0 ? 0.0 : -0.0;
        final boolean b = (key >> 5 & 1) == 1;
        final String s = (key >> 6 & 1) == 0 ? null : "s" + (key >> 7 & 1);
        writer.newRow(ts);
        writer.putLong(0, l);
        writer.putUuid(1, high, low);
        writer.putDouble(2, d);
        writer.putBoolean(3, b);
        writer.putText(4, s);
        writer.putLong(VALUE, value);
        writer.endRow();
        return l + "|" + new UUID(high, low) + '|' + d + '|' + b + '|' + (s == null ? "null" : '"' + s + '"') + '|'
                + ts;
    }

    // each row's value by its key
    private static Map<String, Long> read(final Store store) {
        final Map<String, Long> read = new LinkedHashMap<>();
        try (final TableReader reader = store.reader("k")) {
            for (final String row : rows(reader)) {
                final int ts = row.lastIndexOf('|');
                final int value = row.lastIndexOf('|', ts - 1);
                final Long twice = read.put(row.substring(0, value) + row.substring(ts),
                        Long.valueOf(row.substring(value + 1, ts)));
                assertThat(twice).as("a second row of the key of %s", row).isNull();
            }
        }
        return read;
    }
}
