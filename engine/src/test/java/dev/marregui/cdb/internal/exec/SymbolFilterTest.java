package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;

/// `symbol = constant` finds exactly the rows that hold the constant, whichever way its scan goes: values so rare that
/// whole groups of rows lack them, values in every group, values rare in one stretch and common in the next, NULLs, and
/// a constant no row holds. The rows are random; seed in the output, replay with `-Dcdb.symbol.seed=<seed>`.
class SymbolFilterTest {

    // past 64 pages of 1,024 rows, and no multiple of 64, so the last chunk ends inside a group
    private static final int ROWS = 70_001;
    private static final long SEED = Long.getLong("cdb.symbol.seed", System.nanoTime());
    private static final long START_MICROS = 1_763_719_200_000_000L;

    @TempDir
    private Path root;

    /// The count and the sum of the row numbers of each value, against those counted while writing.
    @Test
    void equalityKeepsTheRowsOfTheValue() {
        System.out.println("SymbolFilterTest seed=" + SEED);
        final Random random = new Random(SEED);
        final String[] values = {"rare", "common", "patchy", "other", null};
        final long[] counts = new long[values.length];
        final long[] sums = new long[values.length];
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table t (ts timestamp, s symbol, n long) timestamp(ts) partition by day");
            try (final CdbAppender appender = cdb.appender()) {
                for (int i = 0; i < ROWS; i++) {
                    final int value;
                    if (random.nextInt(1_000) == 0) {
                        value = 0;
                    } else if (i / 3_000 % 2 == 0 && random.nextInt(3) == 0) {
                        value = 2;
                    } else {
                        value = random.nextInt(20) == 0 ? 1 : random.nextInt(9) == 0 ? 4 : 3;
                    }
                    counts[value]++;
                    sums[value] += i;
                    appender.table("t");
                    if (values[value] != null) {
                        appender.symbol("s", values[value]);
                    }
                    appender.longColumn("n", i).at(START_MICROS + i);
                }
                appender.flush();
            }
            for (int v = 0; v < values.length - 1; v++) {
                assertThat(rows(cdb.run("select count(), sum(n) from t where s = '" + values[v] + "'")))
                        .as(values[v]).containsExactly(counts[v] + "|" + sums[v]);
                assertThat(rows(cdb.run("select count() from t where s != '" + values[v] + "'")))
                        .as("not %s, and not NULL", values[v])
                        .containsExactly(String.valueOf(ROWS - counts[v] - counts[values.length - 1]));
            }
            assertThat(rows(cdb.run("select count() from t where s = 'absent'"))).containsExactly("0");
        }
    }
}
