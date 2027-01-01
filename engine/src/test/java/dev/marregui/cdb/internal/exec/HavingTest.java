package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Group filters use input group keys and aggregates, including aggregates absent from the output.
class HavingTest {

    @TempDir
    private Path root;

    /// WHERE filters input rows, HAVING filters groups and LIMIT applies to the ordered survivors.
    @Test
    void filtersGroupsBeforeSortingAndLimiting() {
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
            final String sql = "select k, count_if(v > 50) slow from t where v > 0 group by k"
                    + " having count() >= 2 order by k desc limit 1";
            final String expanded = "select k, slow from (select k, count() n,"
                    + " sum(case when v > 50 then 1 else 0 end) slow from t where v > 0 group by k)"
                    + " where n >= 2 order by k desc limit 1";
            assertThat(rows(cdb.run(sql))).containsExactly("b|2").isEqualTo(rows(cdb.run(expanded)));
            assertThat(cdb.describe(sql).columnCount()).isEqualTo(2);
            assertThat(cdb.explain(sql)).contains("Filter", "Aggregate");
        }
    }

    /// An aggregate used only in HAVING supplies a global group and is kept out of the result columns.
    @Test
    void bindsAnUnprojectedAggregateInTheGlobalGroup() {
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
            assertThat(rows(cdb.run("select 1 from t having count_if(v > 50) = 4"))).containsExactly("1");
            assertThat(rows(cdb.run("select 1 from t having count() = 0"))).isEmpty();
            assertThat(rows(cdb.run("select k from t group by k having t.k = 'b'"))).containsExactly("b");
            assertThat(rows(cdb.run("select count() from t having null"))).isEmpty();
        }
    }

    /// False and unknown do not count, and an empty global aggregation answers zero.
    @Test
    void countsOnlyTrueEvenWhenTheInputIsEmptyOrContainsNull() {
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
            assertThat(rows(cdb.run("select count_if(v > 50), count_if(null), count_if(false) from t")))
                    .containsExactly("4|0|0");
            assertThat(rows(cdb.run("select count_if(v > 50), count_if(true) from t where v < 0")))
                    .containsExactly("0|0");
        }
    }

    /// A sampled fill row with a zero count is removed after sampling.
    @Test
    void filtersFilledSampleBucketsAfterAggregation() {
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
            final String sql = "select ts, count_if(v > 50) slow from t sample by 1d fill(0)"
                    + " having count_if(v > 50) > 0 order by ts";
            assertThat(rows(cdb.run(sql))).containsExactly("2026-01-01T00:00:00Z|1", "2026-01-03T00:00:00Z|3");
            final String hidden = "select ts, sum(v) total from t sample by 1d fill(-1, 0, 9)"
                    + " having count() > 0 order by max(v), ts";
            assertThat(rows(cdb.run(hidden))).containsExactly("2026-01-01T00:00:00Z|70", "2026-01-03T00:00:00Z|240");
        }
    }

    /// A conditional count merged across scan frames agrees with the expanded expression.
    @Test
    void mergesConditionalCountsAcrossFrames() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table t (v long)");
            cdb.run("insert into t select x from long_sequence(140000)");
            final String sql = "select count_if(v % 2 = 0) from t having count_if(v > 0) = 140000";
            assertThat(cdb.explain(sql)).contains("parallel over frames");
            assertThat(rows(cdb.run(sql))).containsExactly("70000");
            assertThat(rows(cdb.run("select sum(case when v % 2 = 0 then 1 else 0 end) from t")))
                    .isEqualTo(rows(cdb.run(sql)));
        }
    }

    /// Invalid predicates, non-grouping columns, output aliases and unsupported aggregate forms are rejected.
    @Test
    void rejectsExpressionsOutsideTheGroupedScope() {
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
            assertRejected(cdb, "select v from t having true", "without grouping");
            assertRejected(cdb, "select k from t group by k having count()", "non-boolean HAVING");
            assertRejected(cdb, "select k from t group by k having v > 0", "outside GROUP BY");
            assertRejected(cdb, "select count() n from t having n > 0", "cannot find column");
            assertRejected(cdb, "select count() from t having row_number() over () > 0", "window functions");
            assertRejected(cdb, "select count_if(v) from t", "non-boolean condition");
            assertRejected(cdb, "select count_if(*) from t", "exactly one boolean argument");
            assertRejected(cdb, "select count_if() from t", "exactly one boolean argument");
            assertRejected(cdb, "select count_if(true, false) from t", "exactly one boolean argument");
            assertRejected(cdb, "select count_if(distinct v > 50) from t", "exactly one boolean argument");
            assertRejected(cdb, "select count_if(v > 50) over () from t", "unknown window function");
        }
    }

    /// A column outside the group keys is the reason a query is refused for, whatever is wrong after it: a type, a
    /// name that comes twice, a later column. A function there is none of is named first, as the column may be right.
    @Test
    void aColumnOutsideTheKeysIsNamedBeforeWhatFollows() {
        try (final Cdb cdb = Cdb.open(root)) {
            seed(cdb);
            final String outside = "cannot select column outside GROUP BY [column=v]";
            assertRejected(cdb, "select k, count() from t group by k having v = 'x'", outside);
            assertRejected(cdb, "select v, gone, count() from t group by k", outside);
            assertRejected(cdb, "select v, upper(count()) from t group by k", outside);
            assertRejected(cdb, "select v a, k a from t group by k", outside);
            assertRejected(cdb, "select k from t group by k order by upper(v)", outside);
            assertRejected(cdb, "select v, no_such(k) from t group by k", outside);
            assertRejected(cdb, "select no_such(v) from t group by k", "[function=no_such, args=[LONG]]");
            assertRejected(cdb, "select gone, v from t group by k", "cannot find column [column=gone");
        }
    }

    private static void assertRejected(final Cdb cdb, final String sql, final String message) {
        assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class).hasMessageContaining(message);
    }

    private static void seed(final Cdb cdb) {
        cdb.run("create table t (ts timestamp, k symbol, v long) timestamp(ts) partition by day");
        cdb.run("insert into t values ('2026-01-01', 'a', 60), ('2026-01-01', 'b', 10),"
                + " ('2026-01-03', 'b', 70), ('2026-01-03', 'b', 80), ('2026-01-03', 'c', 90),"
                + " ('2026-01-03', 'c', null)");
    }
}
