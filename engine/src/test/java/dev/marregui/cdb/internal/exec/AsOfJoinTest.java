package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.exec.pool.QueryContext;
import dev.marregui.cdb.internal.plan.Bound;
import dev.marregui.cdb.internal.plan.ColumnUse;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.vector.Field;
import dev.marregui.cdb.internal.vector.Vector;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Timestamp joins through the SQL entry point and the native store.
class AsOfJoinTest {

    @TempDir
    private Path root;

    /// Late inserts, distinct symbol dictionaries, equal timestamps, NULL keys and the age boundary.
    @Test
    void joinsEachReadingToItsLatestEligibleState() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table readings (ts timestamp, device symbol, line long, id long) timestamp(ts)"
                    + " partition by day");
            cdb.run("create table recipes (ts timestamp, device symbol, line long, state varchar) timestamp(ts)"
                    + " partition by day");
            cdb.run("""
                    insert into readings values
                    (1, 'a', 1, 1), (2000000, 'a', 2, 2), (3000000, 'a', 1, 3),
                    (4000000, null, 1, 4), (4000001, 'a', 1, 5), (5000000, 'z', 1, 6)
                    """);
            cdb.run("""
                    insert into recipes values
                    (1000000, 'b', 1, 'other'), (2000000, 'a', 1, 'old'),
                    (4000000, null, 1, 'unknown'), (6000000, 'z', 1, 'future')
                    """);
            cdb.run("insert into recipes values (2000000, 'a', 1, 'revision')");

            final String select = "select r.id, s.state from readings r asof join recipes s ";
            assertThat(rows(cdb.run(select + "on (device, line) tolerance 1s")))
                    .containsExactly("1|", "2|", "3|revision", "4|unknown", "5|", "6|");
            assertThat(rows(cdb.run(select + "on s.device = r.device and r.line = s.line where r.id = 3")))
                    .containsExactly("3|revision");
            assertThat(rows(cdb.run(select + "on (device, line) where s.state = 'old'"))).isEmpty();
            assertThat(rows(cdb.run(select + "where r.id <= 2"))).containsExactly("1|", "2|revision");
            assertThat(rows(cdb.run(select + "tolerance 1n where r.id in (3, 4)")))
                    .containsExactly("3|", "4|unknown");
            for (final String period : new String[] {"1000000U", "1000T", "1s"}) {
                assertThat(rows(cdb.run(select + "on (device, line) tolerance " + period + " where r.id = 3")))
                        .containsExactly("3|revision");
            }
            for (final String period : new String[] {"1m", "1h", "1d", "1w"}) {
                assertThat(rows(cdb.run(select + "on (device, line) tolerance " + period + " where r.id = 5")))
                        .containsExactly("5|revision");
            }
        }
    }

    /// One microsecond admits a 1000 ns age but excludes 1001 ns, also for pre-epoch values.
    @Test
    void comparesMixedTimestampsAtTheToleranceBoundary() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE r (ts TIMESTAMP_NS, id LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE s (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO r VALUES (-1000, 1), (-999, 2)");
            cdb.run("INSERT INTO s VALUES (-2, 8)");
            assertThat(rows(cdb.run("SELECT r.id, s.v FROM r ASOF JOIN s TOLERANCE 1U")))
                    .containsExactly("1|8", "2|");
        }
    }

    /// A right row survives input page turnover, and a left timestamp filter keeps right-side history.
    @Test
    void carriesStateAcrossPagesAndTheLeftTimeWindow() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table readings (ts timestamp, id long) timestamp(ts) partition by day");
            cdb.run("create table recipes (ts timestamp, state long) timestamp(ts) partition by day");
            cdb.run("insert into readings select cast(x + 2000 as timestamp), x from long_sequence(1030)");
            cdb.run("insert into recipes select cast(x as timestamp), x from long_sequence(2050)");
            assertThat(rows(cdb.run("""
                    select r.id, s.state
                    from (select * from readings where ts >= cast(2049 as timestamp)) r
                    asof join recipes s
                    where r.id <= 52
                    """))).containsExactly("49|2049", "50|2050", "51|2050", "52|2050");
            assertThat(rows(cdb.run("select count() from readings asof join recipes"))).containsExactly("1030");
        }
    }

    /// A WHERE term on the left's columns runs below the join, so its time range bounds the left scan; a term on the
    /// right's columns stays above and drops rows after the match, so a left row still matches the right row it drops.
    @Test
    void runsLeftTermsBelowTheJoinAndRightTermsAbove() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table r (ts timestamp, id long) timestamp(ts) partition by day");
            cdb.run("create table s (ts timestamp, state long) timestamp(ts) partition by day");
            cdb.run("insert into r select cast(x * 1000000 as timestamp), x from long_sequence(10)");
            cdb.run("insert into s select cast(x * 2000000 as timestamp), x from long_sequence(5)");
            final String query = "select r.id, s.state from r asof join s"
                    + " where r.ts >= '1970-01-01T00:00:08Z' and (s.state is null or s.state < 5)";
            assertThat(rows(cdb.run(query))).containsExactly("8|4", "9|4");
            final List<String> plan = rows(cdb.run("explain " + query));
            assertThat(plan).filteredOn(line -> line.contains("Scan r")).singleElement().asString()
                    .contains("[1970-01-01T00:00:08Z, +inf)");
            assertThat(plan).filteredOn(line -> line.contains("Scan s")).singleElement().asString()
                    .contains("[-inf, +inf)");
        }
    }

    /// More keys than fit in the initial hash table, with a second revision and unmatched probes.
    @Test
    void growsTheKeyTableAcrossPartitions() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table readings (ts timestamp, id long) timestamp(ts) partition by day");
            cdb.run("create table recipes (id long, spare varchar, ts timestamp, state long) timestamp(ts)"
                    + " partition by day");
            cdb.run("""
                    insert into readings select cast(x + 172800000000 as timestamp), x from long_sequence(1030)
                    """);
            cdb.run("insert into recipes select x, 'unused', cast(x as timestamp), x from long_sequence(1029)");
            cdb.run("""
                    insert into recipes select x, 'unused', cast(x + 86400000000 as timestamp), -x
                    from long_sequence(1029)
                    """);
            assertThat(rows(cdb.run("""
                    select count(), count(s.state), sum(s.state)
                    from readings r asof join recipes s on id
                    """))).containsExactly("1030|1029|-529935");
            assertThat(rows(cdb.run("""
                    select count(), count(s.state)
                    from readings r asof join recipes s on (id) tolerance 1d
                    """))).containsExactly("1030|1029");
            assertThat(rows(cdb.run("""
                    select r.id, t.state from readings r asof join recipes s on id
                    asof join recipes t on s.id = t.id
                    where s.state = -1029
                    """))).containsExactly("1029|-1029");
        }
    }

    /// Typed JSON fields hide the raw fields of the same name and can be joined once projected into columns.
    @Test
    void doesNotBindTypedJsonKeysToHiddenColumns() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table r (ts timestamp, id long, doc varchar) timestamp(ts) partition by day");
            cdb.run("create table s (ts timestamp, k varchar, v long) timestamp(ts) partition by day");
            cdb.run("insert into r values (10, 1, '[{\"key\":\"a\"}]')");
            cdb.run("insert into s values (1, 'a', 100), (2, null, 999)");
            final String each = "from r cross join json_each(r.doc columns(key varchar)) e";
            assertThatThrownBy(() -> cdb.run("select r.id, e.key, s.v " + each + " asof join s on e.key = s.k"))
                    .isInstanceOf(CdbException.class)
                    .hasMessageContaining("select it in a subquery first [column=e.key]");
            assertThatThrownBy(() -> cdb.run("select r.id, e.key, s.v " + each + " asof join s on key"))
                    .isInstanceOf(CdbException.class)
                    .hasMessageContaining("select it in a subquery first [column=key]");
            assertThatThrownBy(() -> cdb.run("select r.id, e.key, s.v " + each + " asof join s on e.missing = s.k"))
                    .isInstanceOf(CdbException.class)
                    .hasMessageContaining("cannot find column [column=e.missing]");
            assertThat(rows(cdb.run("select l.id, l.key, s.v from (select r.ts, r.id, e.key " + each
                    + ") l asof join s on l.key = s.k"))).containsExactly("1|a|100");
        }
    }

    /// A discarded right column is never copied, even as the timestamp and key stay available to the join.
    @Test
    void retainsOnlyTheRightColumnsUsedByTheJoinOrItsParent() {
        final Field time = new Field("ts", CdbType.TIMESTAMP);
        final Field key = new Field("id", CdbType.LONG);
        final Field unused = new Field("unused", CdbType.LONG);
        final List<Field> leftFields = List.of(time, key);
        final List<Field> rightFields = List.of(time, unused, key);
        final Plan left = new Plan.Source("left", List.of(), leftFields);
        final Plan right = new Plan.Source("right", List.of(), rightFields);
        final Plan.AsOfJoin join = new Plan.AsOfJoin(left, right, 0, 0, List.of(new Plan.AsOfKey(1, 2)), 5,
                List.of(time, key, time, unused, key));
        final Plan project = new Plan.Project(join, List.of(new Bound.Column(4, CdbType.LONG)), List.of(key));
        final RowsFakes.ListCursor lhs = RowsFakes.cursor(leftFields, 1, 1, _ -> new Object[] {10L, 7L});
        final RowsFakes.ListCursor rhs = RowsFakes.cursor(rightFields, 1, 1, _ -> new Object[] {5L, 9L, 7L});
        rhs.pages().getFirst().columns[1] = Vector.of(CdbType.LONG, 0);

        final RowsFakes.Drained out = RowsFakes.drain(new AsOfJoinCursor(lhs, rhs, join,
                ColumnUse.analyse(project).asOfOutput(join), QueryContext.uncancellable()));
        assertThat(out.sizes()).containsExactly(1);
        assertThat(out.pages().getFirst().columns[4].getLong(0)).isEqualTo(7L);
    }

    /// Ascending ordered subqueries may designate a timestamp through ORDER BY. Invalid join inputs fail planning.
    @Test
    void requiresAnAscendingTimestampAndEqualityKeys() {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("create table r (ts timestamp, id long) timestamp(ts) partition by day");
            cdb.run("create table s (ts timestamp, id long) timestamp(ts) partition by day");
            cdb.run("insert into r values (1, 1)");
            final String select = "select r.id, s.id from r asof join ";
            assertThat(rows(cdb.run(select + "(select id, ts as event_at from s order by event_at) s")))
                    .containsExactly("1|");
            assertThat(rows(cdb.run(select
                    + "(select id, ts as event_at from s order by event_at) timestamp(event_at) s")))
                    .containsExactly("1|");
            assertThat(rows(cdb.run("select r.id, s.id from (select * from r where id > 0 limit 5) r asof join s")))
                    .containsExactly("1|");
            assertThat(rows(cdb.run("select r.id, s.id from r join r q on r.id = q.id asof join s")))
                    .containsExactly("1|");
            assertThatThrownBy(() -> cdb.run(select + "s timestamp(id)"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("ascending designated timestamp");
            assertThatThrownBy(() -> cdb.run(select + "(select * from s order by ts desc) s"))
                    .isInstanceOf(CdbException.class).hasMessageContaining("ascending designated timestamp");
            assertThatThrownBy(() -> cdb.run(select + "s on r.id = s.ts")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("[key=r.id = s.ts, left=LONG, right=TIMESTAMP]");
            for (final String invalid : new String[] {"on r.id > s.id", "on r.id = r.ts", "on (unknown, id)",
                    "tolerance 0n", "tolerance 0s", "tolerance -1s", "tolerance 9223372036854775807w",
                    "tolerance 1q"}) {
                assertThatThrownBy(() -> cdb.run(select + "s " + invalid)).isInstanceOf(CdbException.class);
            }
        }
    }
}
