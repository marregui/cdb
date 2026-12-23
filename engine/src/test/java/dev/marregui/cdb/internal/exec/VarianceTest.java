package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/// Sample and population statistics over existing numeric types through the SQL entry point.
class VarianceTest {

    @TempDir
    private Path root;

    /// Sample statistics require two non-null values; the population of one has zero variance.
    @Test
    void sampleAndPopulationIgnoreNulls() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(rows(cdb.run("SELECT stddev(x), stddev_samp(x), var_samp(x), variance(x),"
                    + " stddev_pop(x), var_pop(x) FROM long_sequence(3)")))
                    .containsExactly("1.0|1.0|1.0|1.0|0.816496580927726|0.6666666666666666");
            assertThat(rows(cdb.run("SELECT stddev(v), var_pop(v) FROM"
                    + " (SELECT CASE WHEN x = 1 THEN 1.0 END v FROM long_sequence(3))")))
                    .containsExactly("|0.0");
            assertThat(rows(cdb.run("SELECT stddev(x), var_pop(x) FROM long_sequence(0)"))).containsExactly("|");
        }
    }

    /// Adjacent large integers retain their differences; partition frames merge into one group or time bucket.
    @Test
    void mergesStatisticsAcrossPartitions() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY HOUR");
            cdb.run("INSERT INTO t SELECT CAST(x * 3600000000 AS TIMESTAMP), 9007199254740992 + x"
                    + " FROM long_sequence(4)");
            final double sample = cdb.run("SELECT var_samp(v) FROM t").getDouble(0, 0);
            assertThat(sample).isCloseTo(5.0 / 3.0, within(1e-14));
            assertThat(rows(cdb.run("SELECT v % 2 k, var_pop(v) FROM t ORDER BY k")))
                    .containsExactly("0|1.0", "1|1.0");
            assertThat(rows(cdb.run("SELECT ts, var_pop(v) FROM t SAMPLE BY 2h")))
                    .containsExactly("1970-01-01T00:00:00Z|0.0", "1970-01-01T02:00:00Z|0.25",
                            "1970-01-01T04:00:00Z|0.0");
        }
    }

    /// The sum of squares can exceed DOUBLE's range while its mean or square root is representable.
    @Test
    void scalesExtremeDoublesBeforeSquaring() {
        try (final Cdb cdb = Cdb.open(root)) {
            final double stddev = cdb.run("SELECT stddev_pop((2 * x - 3) * 1.0e308)"
                    + " FROM long_sequence(2)").getDouble(0, 0);
            assertThat(stddev).isCloseTo(1.0e308, within(1.0e294));
            final double variance = cdb.run("SELECT var_pop((2 * x - 3) * 1.0e154)"
                    + " FROM long_sequence(2)").getDouble(0, 0);
            assertThat(variance).isCloseTo(1.0e308, within(1.0e294));
            final double small = cdb.run("SELECT stddev_pop((2 * x - 3) * 1.0e-308)"
                    + " FROM long_sequence(2)").getDouble(0, 0);
            assertThat(small).isCloseTo(1.0e-308, within(1.0e-322));
        }
    }
}
