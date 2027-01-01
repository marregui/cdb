package dev.marregui.cdb.internal.store.partition;

import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.wal.RowBlock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [Dedup] against its definition, written the plain way: the rows in timestamp order, those of one timestamp as they
/// were written, without each row a later one of the same timestamp and keys replaces.
class DedupTest {

    private static final List<ColumnDef> COLUMNS = List.of(
            new ColumnDef("ts", CdbType.TIMESTAMP),
            new ColumnDef("l", CdbType.LONG),
            new ColumnDef("u", CdbType.UUID),
            new ColumnDef("d", CdbType.DOUBLE),
            new ColumnDef("b", CdbType.BOOLEAN),
            new ColumnDef("s", CdbType.SYMBOL),
            new ColumnDef("v", CdbType.VARCHAR),
            new ColumnDef("j", CdbType.JSON),
            new ColumnDef("n", CdbType.TIMESTAMP_NS),
            new ColumnDef("a", CdbType.DOUBLE_ARRAY));
    private static final int KEY_TYPES = 8;
    private static final int ROUNDS = 400;

    /// Random blocks of few distinct values and NULLs, under random keys of every type that can be one.
    @Test
    void orderGivesTheRowsItsDefinitionGives() {
        final long seed = Long.getLong("cdb.store.seed", System.nanoTime());
        System.out.println("orderGivesTheRowsItsDefinitionGives seed=" + seed);
        final Random random = new Random(seed);
        for (int round = 0; round < ROUNDS; round++) {
            final int n = random.nextInt(40);
            final int values = 1 + random.nextInt(3);
            final int times = 1 + random.nextInt(20);
            final int[][] model = new int[n][COLUMNS.size()];
            try (final RowBlock block = new RowBlock("t", COLUMNS, Math.max(1, n))) {
                for (int row = 0; row < n; row++) {
                    for (int c = 0; c <= KEY_TYPES; c++) {
                        model[row][c] = c == 0 ? random.nextInt(times) : random.nextInt(values + 1);
                        set(block, c, row, model[row][c]);
                    }
                    block.setNull(KEY_TYPES + 1, row);
                    block.size = row + 1;
                }
                final int[] keys = IntStream.rangeClosed(1, KEY_TYPES).filter(_ -> random.nextInt(3) == 0).toArray();
                assertThat(Dedup.order(block, 0, keys)).as("round %d, keys %s", round, keys)
                        .containsExactly(expected(model, keys));
            }
        }
    }

    /// A table without a designated timestamp keeps its rows as they were written, its keys unread.
    @Test
    void rowsWithoutATimestampStayAsWritten() {
        try (final RowBlock block = new RowBlock("t", COLUMNS, 3)) {
            block.size = 3;
            assertThat(Dedup.order(block, -1, new int[] {1})).containsExactly(0, 1, 2);
        }
    }

    /// An array is no key: a block that names one is refused where its rows would be compared.
    @Test
    void anArrayKeyIsRefused() {
        final int array = KEY_TYPES + 1;
        try (final RowBlock block = new RowBlock("t", COLUMNS, 2)) {
            for (int row = 0; row < 2; row++) {
                block.setLong(0, row, 5L);
                block.setNull(array, row);
            }
            block.size = 2;
            assertThatThrownBy(() -> Dedup.order(block, 0, new int[] {array}))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("column=" + array);
        }
    }

    // value 0 of a key is NULL
    private static void set(final RowBlock block, final int c, final int row, final int value) {
        if (c > 0 && value == 0) {
            block.setNull(c, row);
            return;
        }
        switch (COLUMNS.get(c).type()) {
            case UUID -> block.setUuid(c, row, value % 2, value);
            case DOUBLE -> block.setDouble(c, row, value - 1.5);
            case BOOLEAN -> block.setBoolean(c, row, value % 2 == 0);
            case SYMBOL, VARCHAR, JSON -> block.setText(c, row, "\"" + value + '"');
            default -> block.setLong(c, row, value);
        }
    }

    private static int[] expected(final int[][] model, final int[] keys) {
        return IntStream.range(0, model.length).filter(row -> IntStream.range(row + 1, model.length)
                        .noneMatch(later -> same(model[row], model[later], keys))).boxed()
                .sorted((a, b) -> Integer.compare(model[a][0], model[b][0])).mapToInt(Integer::intValue).toArray();
    }

    // without keys no row replaces another
    private static boolean same(final int[] a, final int[] b, final int[] keys) {
        if (keys.length == 0 || a[0] != b[0]) {
            return false;
        }
        for (final int key : keys) {
            final boolean bool = COLUMNS.get(key).type() == CdbType.BOOLEAN;
            // a BOOLEAN has two values and NULL
            final boolean equal = bool && a[key] > 0 && b[key] > 0 ? a[key] % 2 == b[key] % 2 : a[key] == b[key];
            if (!equal) {
                return false;
            }
        }
        return true;
    }
}
