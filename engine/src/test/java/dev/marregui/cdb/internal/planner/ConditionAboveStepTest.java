package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;

import static org.assertj.core.api.Assertions.assertThat;

/// Where a condition stays when it may not go below a step: dropping rows before the step would change what it answers,
/// or hide that it fails.
class ConditionAboveStepTest {

    @TempDir
    private static Path root;

    // read by every test, written only here
    private static Cdb db;

    /// Two tables and a view, each with a time and a LONG `x`.
    @BeforeAll
    static void open() {
        db = Cdb.open(root);
        db.run("create table t (ts timestamp, x long, s symbol, j json) timestamp(ts) partition by day");
        db.run("create table u (ts timestamp, x long, s symbol) timestamp(ts) partition by day");
        db.run("create materialized view h refresh on commit as select ts, s, sum(x) x from t sample by 1h");
    }

    /// The database is the class's own.
    @AfterAll
    static void close() {
        db.close();
    }

    private static List<String> steps(final String sql) {
        return db.explain(sql).lines().map(String::strip).toList();
    }

    /// The condition stands right above the step, and above an inner join that has the step on its left.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SampleBy 1h | select ts, max(x) x from t sample by 1h
            LatestOn    | select * from t latest on ts partition by s
            Distinct    | select distinct x from t
            Sort        | select * from t order by x
            Limit 0, 5  | select * from t limit 5
            SetOp union | select x from t union select x from u
            Aggregate   | select s, max(x) x from t group by s
            ViewScan h  | select * from h
            Source      | select * from long_sequence(3)
            """)
    void aConditionStaysAboveTheStep(final String step, final String query) {
        final List<String> alone = steps("select * from (" + query + ") a where a.x > 1");
        assertThat(alone.getFirst()).startsWith("Filter >(");
        assertThat(alone.get(1)).startsWith(step);
        final List<String> joined = steps("select u.s from (" + query + ") a join u on a.x = u.x where a.x > 1");
        assertThat(joined.get(1)).startsWith("Filter >(");
        assertThat(joined.get(2)).startsWith("Join inner");
        assertThat(joined.get(3)).startsWith(step);
    }

    /// An ASOF join gives one row per row of its left, so a condition on the left goes below the join, and stops above
    /// the step there; the time range of a view's rows still narrows the scan of what it keeps.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Project [   | select ts, x from t
            Limit 0, 5  | select * from t limit 5
            ViewScan h  | select * from h
            """)
    void aConditionOnTheLeftOfAnAsOfJoinStopsAboveTheStep(final String step, final String query) {
        final List<String> plan = steps("select u.s from (" + query + ") a asof join u where a.x > 1 and a.ts > "
                + "'2026-01-01'");
        assertThat(plan.get(1)).startsWith("AsOfJoin");
        assertThat(plan.get(2)).startsWith("Filter and(");
        assertThat(plan.get(3)).startsWith(step);
        assertThat(plan.stream().anyMatch(line -> line.startsWith("Scan h") && line.contains("[2026-01-01T")))
                .isEqualTo(step.startsWith("ViewScan"));
    }

    /// Below the joins and steps that pass each left row on, the condition reaches the scan, its time range too.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            t a asof join u b asof join u c
            t a join u b on a.x = b.x asof join u c
            t a cross join json_each(a.j) e asof join u c
            """)
    void aConditionReachesTheScanBelowSeveralSteps(final String from) {
        assertThat(db.explain("select a.x from " + from + " where a.x > 1 and a.ts > '2026-01-01'"))
                .contains("Scan t [0, 1, 2, 3] [2026-01-01T00:00:00.000001Z, +inf) terms [$1 > 1]");
    }
}
