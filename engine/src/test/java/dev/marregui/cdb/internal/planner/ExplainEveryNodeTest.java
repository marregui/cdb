package dev.marregui.cdb.internal.planner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbOptions;

import static org.assertj.core.api.Assertions.assertThat;

/// What `EXPLAIN` answers for every kind of plan node, without the notes of the run after each line (`-- ...`): the
/// text a user reads to see what a statement does, and where a condition or a shared query ended up.
class ExplainEveryNodeTest {

    @TempDir
    private static Path root;

    // read by every test, written only here
    private static Cdb db;

    /// Tables `t` and `u`, a view over `t`, and a files folder with one CSV file and a set of ten.
    @BeforeAll
    static void open() throws IOException {
        final Path files = root.resolve("files");
        Files.createDirectories(files.resolve("many"));
        Files.writeString(files.resolve("one.csv"), "a,b\n1,x\n");
        for (int i = 10; i < 20; i++) {
            Files.writeString(files.resolve("many").resolve(i + ".csv"), "a\n1\n");
        }
        db = Cdb.open(root.resolve("db"), new CdbOptions(0L, 0L, files));
        db.run("create table t (ts timestamp, x long, s symbol, j json) timestamp(ts) partition by day");
        db.run("create table u (ts timestamp, x long, s symbol) timestamp(ts) partition by day");
        db.run("create materialized view hourly refresh on commit as select ts, s, sum(x) n from t sample by 1h");
    }

    /// The database is the class's own.
    @AfterAll
    static void close() {
        db.close();
    }

    private static void assertExplains(final String sql, final String plan) {
        assertThat(db.explain(sql).replaceAll(" -- .*", "")).as(sql).isEqualTo(plan);
    }

    /// A scan shows its columns, its time range, the spans of an OR, its terms and that it reads newest first.
    @Test
    void aScanShowsItsRangeSpansTermsAndOrder() {
        assertExplains("select * from t", """
                Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select x from t where ts >= '2026-01-01' and ts < '2026-01-02' and s = 'a' and x > 2", """
                Project [x:LONG=$1]
                  Filter >($1, 2)
                    Scan t [0, 1, 2, 3] [2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z) terms [$2 = 'a', $1 > 2]
                """);
        assertExplains("select x from t where ts < '2026-01-02' or ts > '2026-01-05'", """
                Project [x:LONG=$1]
                  Filter or(<($0, 2026-01-02T00:00:00Z), >($0, 2026-01-05T00:00:00Z))
                    Scan t [0, 1, 2, 3] [-inf, +inf) spans [-inf, 2026-01-02T00:00:00Z), \
                [2026-01-05T00:00:00.000001Z, +inf)
                """);
        assertExplains("select * from t latest on ts partition by s", """
                LatestOn ts=$0 partition=[2]
                  Scan t [0, 1, 2, 3] [-inf, +inf) newest first
                """);
        assertExplains("select ts from t order by ts desc limit 2", """
                Limit 0, 2
                  Project [ts:TIMESTAMP=$0]
                    Scan t [0, 1, 2, 3] [-inf, +inf) newest first
                """);
    }

    /// A table function, a file reader and a view are sources of their own kind: a reader names its files, eight of
    /// them at most, and a view its inputs, its stored rows and its query.
    @Test
    void aSourceShowsItsArguments() {
        assertExplains("select x from long_sequence(5) where x > 2", """
                Filter >($0, 2)
                  Source long_sequence[5]
                """);
        assertExplains("show columns from t", """
                Source show_columns[t]
                """);
        assertExplains("select a from read_csv('one.csv', 'a LONG, b VARCHAR') where a >= 1 and b = 'x'", """
                Project [a:LONG=$0]
                  Filter and(>=($0, 1), =($1, 'x'))
                    FileScan read_csv[one.csv] terms [$0 >= 1, $1 = 'x']
                """);
        assertExplains("select a from read_csv('many/*.csv')", """
                FileScan read_csv[many/10.csv, many/11.csv, many/12.csv, many/13.csv, many/14.csv, many/15.csv, \
                many/16.csv, many/17.csv] and 2 more
                """);
        assertExplains("select * from hourly where s = 'a'", """
                Filter =($1, 'a')
                  ViewScan hourly ts=$0
                    Input t EXACT bucket=1h before=0us after=0us
                    Scan hourly [0, 1, 2] [-inf, +inf)
                    SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                      Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// Each step over the rows shows the expressions, keys and order it works with.
    @Test
    void aStepShowsItsExpressions() {
        assertExplains("select s, sum(x), count(distinct x) from t group by s having sum(x) > 1", """
                Filter >($1, 1)
                  Aggregate keys=[s:SYMBOL=$2] aggs=[sum(x):LONG=sum($1), count_distinct(x):LONG=count_distinct($1)]
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select ts, s, sum(x) from t sample by 1m fill(prev)", """
                SampleBy 1m ts=$0 keys=[s:SYMBOL=$2] aggs=[sum(x):LONG=sum($1)] fill=[prev]
                  Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select ts, sum(x), max(x) from t sample by 1h fill(null, 3)", """
                SampleBy 1h ts=$0 keys=[] aggs=[sum(x):LONG=sum($1), max(x):LONG=max($1)] fill=[null, 3]
                  Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select ts, sum(x) n from t sample by 1h order by ts desc limit 2", """
                Limit 0, 2
                  Sort [$0 desc]
                    SampleBy 1h ts=$0 keys=[] aggs=[n:LONG=sum($1)] latest=2
                      Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select distinct s from t", """
                Distinct
                  Project [s:SYMBOL=$2]
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select s from t order by x desc, s limit 1, 3", """
                Project [s:SYMBOL=$0]
                  Limit 1, 3
                    Sort [$1 desc, $0]
                      Project [s:SYMBOL=$2, $order0:LONG=$1]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select s from t limit -2", """
                Limit -2, 0
                  Project [s:SYMBOL=$2]
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select x, row_number() over (partition by s order by ts desc), sum(x) over () from t", """
                Project [x:LONG=$1, row_number():LONG=$4, sum(x):DOUBLE=$5]
                  Window [row_number():LONG=row_number() over(partition=[$2] order=[$0 desc]), sum(x):DOUBLE=sum($1) \
                over(partition=[] order=[])]
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// A set operation shows its kind over both sides.
    @Test
    void aSetOperationShowsBothSides() {
        assertExplains("select s from t union all select s from u", """
                SetOp union all
                  Project [s:SYMBOL=$2]
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                  Project [s:SYMBOL=$2]
                    Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("select s from t union select s from u", """
                SetOp union
                  Project [s:SYMBOL=$2]
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                  Project [s:SYMBOL=$2]
                    Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("select s from t intersect select s from u", """
                SetOp intersect
                  Project [s:SYMBOL=$2]
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                  Project [s:SYMBOL=$2]
                    Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("select s from t except select s from u", """
                SetOp except
                  Project [s:SYMBOL=$2]
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                  Project [s:SYMBOL=$2]
                    Scan u [0, 1, 2] [-inf, +inf)
                """);
    }

    /// A join shows its kind, condition and, for ASOF, the timestamps, keys and tolerance; a json_each its expression.
    @Test
    void aJoinShowsItsKindAndCondition() {
        assertExplains("select t.x from t left join u on t.s = u.s and t.x > u.x", """
                Project [x:LONG=$1]
                  Join left on and(=($2, $6), >($1, $5))
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                    Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("select t.x from t cross join u", """
                Project [x:LONG=$1]
                  Join cross
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                    Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("select t.x from t asof join u on t.s = u.s tolerance 5s", """
                Project [x:LONG=$1]
                  AsOfJoin left ts=$0 right ts=$0 key=$2=$2 tolerance=5000000us
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                    Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("select t.x from t asof join u", """
                Project [x:LONG=$1]
                  AsOfJoin left ts=$0 right ts=$0
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                    Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("select t.x from t cross join json_each(t.j -> 'n') e", """
                Project [x:LONG=$1]
                  JsonEach ->($3, 'n')
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select e.a from t left join json_each(t.j -> 'n' columns(a long)) e on true", """
                Project [a:LONG=case(=(json_type($6), 'object'), cast(->>($6, 'a'))::LONG, cast(json_extract($6, \
                '$'))::LONG)]
                  JsonEach left ->($3, 'n')
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// A subquery stands under the filter that reads it; one over json_each is shown in its expression.
    @Test
    void aSubqueryIsShownUnderItsReader() {
        assertExplains("select x from t where x in (select x from u)", """
                Project [x:LONG=$1]
                  Filter in_query($1, subquery)
                    Subquery
                      Project [x:LONG=$1]
                        Scan u [0, 1, 2] [-inf, +inf)
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("delete from t where x in (select x from u)", """
                Delete t where in_query($1, subquery)
                  Subquery
                    Project [x:LONG=$1]
                      Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("update t set x = 1 where x in (select x from u)", """
                Update t set $1=1 where in_query($1, subquery)
                  Subquery
                    Project [x:LONG=$1]
                      Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("select (select max(value) from json_each(t.j) where value is not null) from t", """
                Project [max(value):VARCHAR=each_query($0 of [max($4)] from json_each($1) filter is_not_null($4), $3)]
                  Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select (select count(*) m from json_each(t.j -> 'n')) from t", """
                Project [m:LONG=each_query($0 of [count()] from json_each(->($1, 'n')), $3)]
                  Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// Each change of a table shows the table and what the statement says of it.
    @Test
    void aTableChangeShowsWhatItChanges() {
        assertExplains("create table c (ts timestamp, s symbol, j json, k long generated always as (cast(j ->> "
                + "'n' as long)) stored) timestamp(ts) partition by day ttl 3 days dedup upsert keys(ts, s)", """
                CreateTable c (ts:TIMESTAMP, s:SYMBOL, j:JSON, k:LONG GENERATED ALWAYS AS (json_extract(j, '$.n')) \
                STORED) timestamp=0 partition=DAY dedup=[ts, s] ttlMicros=259200000000
                """);
        assertExplains("create table if not exists c (ts timestamp) timestamp(ts) partition by month ttl 3 "
                + "months compression on", """
                CreateTable c if not exists (ts:TIMESTAMP) timestamp=0 partition=MONTH dedup=[] ttlMonths=3 compressed
                """);
        assertExplains("insert into t (ts, x) values ('2026-01-01', 1), ('2026-01-02', 2)", """
                Insert t [0, 1]
                  Project [ts:TIMESTAMP=2026-01-01T00:00:00Z, x:LONG=1]
                    Source one_row[]
                  Project [ts:TIMESTAMP=2026-01-02T00:00:00Z, x:LONG=2]
                    Source one_row[]
                """);
        assertExplains("insert into u replace where ts in '2026-01-01' select ts, x, s from t", """
                Insert u [0, 1, 2] replacing [2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z)
                  Project [ts:TIMESTAMP=$0, x:LONG=$1, s:SYMBOL=$2]
                    Project [ts:TIMESTAMP=$0, x:LONG=$1, s:SYMBOL=$2]
                      Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("update t set x = x + 1, s = 'b' where s = 'a'", """
                Update t set $1=+($1, 1), $2=cast('b')::SYMBOL where =($2, 'a')
                """);
        assertExplains("update t set x = 1", """
                Update t set $1=1
                """);
        assertExplains("delete from t", """
                Delete t
                """);
        assertExplains("delete from t where x = 1", """
                Delete t where =($1, 1)
                """);
        assertExplains("alter table t add column z long, k json", """
                AddColumns t (z:LONG, k:JSON)
                """);
        assertExplains("alter table t set ttl 2 days", """
                SetTtl t ttlMicros=172800000000
                """);
        assertExplains("alter table t set ttl 2 months", """
                SetTtl t ttlMonths=2
                """);
        assertExplains("alter table t set compression on", """
                SetCompression t on
                """);
        assertExplains("alter table t set compression off", """
                SetCompression t off
                """);
        assertExplains("alter table t alter column j set schema ({\"type\":\"object\"})", """
                SetJsonSchema t.j
                """);
        assertExplains("alter table t alter column j set schema ({\"type\":\"object\"}) for new writes", """
                SetJsonSchema t.j for new writes
                """);
        assertExplains("alter table t alter column j drop schema", """
                DropJsonSchema t.j
                """);
        assertExplains("alter table t drop column x", """
                DropColumn t x
                """);
        assertExplains("alter table t rename column x to y", """
                RenameColumn t x to y
                """);
        assertExplains("drop table t", """
                DropTable t
                """);
        assertExplains("drop table if exists nope", """
                DropTable nope ifExists
                """);
        assertExplains("truncate table t", """
                Truncate t
                """);
        assertExplains("backup database to 'copy'", """
                Backup to copy
                """);
        assertExplains("explain truncate table t", """
                Truncate t
                """);
    }

    /// Each statement over partitions shows its own action and the time it covers.
    @Test
    void aPartitionChangeShowsItsRanges() {
        assertExplains("alter table t drop partition list '2026-01-01', '2026-01-03'", """
                DropPartitions t [2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z), [2026-01-03T00:00:00Z, \
                2026-01-04T00:00:00Z)
                """);
        assertExplains("alter table t drop partition where ts < '2026-01-02'", """
                DropPartitions t [-inf, 2026-01-02T00:00:00Z)
                """);
        assertExplains("alter table t detach partition list '2026-01-01'", """
                DetachPartitions t [2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z)
                """);
        assertExplains("alter table t detach partition list '2026-01-01' to parquet", """
                DetachPartitionsToParquet t [2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z)
                """);
        assertExplains("alter table t attach partition list '2026-01-01'", """
                AttachPartitions t [2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z)
                """);
        assertExplains("alter table t drop detached partition list '2026-01-01'", """
                DropDetachedPartitions t [2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z)
                """);
        assertExplains("alter table t compress partition list '2026-01-01'", """
                CompressPartitions t [2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z)
                """);
        assertExplains("alter table t decompress partition list '2026-01-01'", """
                DecompressPartitions t [2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z)
                """);
    }

    /// A statement over a materialised view shows when it refreshes, in the unit the user wrote, and what it reads.
    @Test
    void aViewChangeShowsItsRefresh() {
        assertExplains("create materialized view if not exists v refresh on read as select ts, sum(x) n from t "
                + "sample by 1h", """
                CreateView v if not exists (ts:TIMESTAMP, n:LONG) timestamp=0 partition=DAY dedup=[] ttlMicros=0 \
                REFRESH ON READ
                  Input t EXACT bucket=1h before=0us after=0us
                  SampleBy 1h ts=$0 keys=[] aggs=[n:LONG=sum($1)]
                    Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("create materialized view v refresh on close delay 5s as select t.ts, sum(u.x) n from t "
                + "asof join u on t.s = u.s tolerance 5s sample by 1h", """
                CreateView v (ts:TIMESTAMP, n:LONG) timestamp=0 partition=DAY dedup=[] ttlMicros=0 REFRESH ON CLOSE \
                DELAY 5s
                  Input t BOUNDED bucket=1h before=0us after=0us
                  Input u BOUNDED bucket=1h before=0us after=5000000us
                  SampleBy 1h ts=$0 keys=[] aggs=[n:LONG=sum($5)]
                    AsOfJoin left ts=$0 right ts=$0 key=$2=$2 tolerance=5000000us
                      Scan t [0, 1, 2, 3] [-inf, +inf)
                      Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("alter materialized view hourly set refresh on commit", """
                SetRefresh hourly REFRESH ON COMMIT
                """);
        assertExplains("alter materialized view hourly set refresh on close", """
                SetRefresh hourly REFRESH ON CLOSE
                """);
        assertExplains("alter materialized view hourly set refresh every 2w", """
                SetRefresh hourly REFRESH EVERY 2w
                """);
        assertExplains("alter materialized view hourly set refresh every 1d", """
                SetRefresh hourly REFRESH EVERY 1d
                """);
        assertExplains("alter materialized view hourly set refresh every 3h", """
                SetRefresh hourly REFRESH EVERY 3h
                """);
        assertExplains("alter materialized view hourly set refresh every 10m", """
                SetRefresh hourly REFRESH EVERY 10m
                """);
        assertExplains("alter materialized view hourly set refresh every 30s", """
                SetRefresh hourly REFRESH EVERY 30s
                """);
        assertExplains("alter materialized view hourly set refresh every 7T", """
                SetRefresh hourly REFRESH EVERY 7T
                """);
        assertExplains("alter materialized view hourly set refresh every 7U", """
                SetRefresh hourly REFRESH EVERY 7U
                """);
        assertExplains("drop materialized view hourly", """
                DropView hourly
                """);
        assertExplains("drop materialized view if exists nope", """
                DropView nope ifExists
                """);
        assertExplains("refresh materialized view hourly", """
                RefreshView hourly changed
                """);
        assertExplains("refresh materialized view hourly full", """
                RefreshView hourly full
                """);
        assertExplains("refresh materialized view hourly range '2026-01-01' to '2026-01-02'", """
                RefreshView hourly [2026-01-01T00:00:00Z, 2026-01-02T00:00:00.000001Z)
                """);
    }

    /// A WITH query used twice is run once, whatever its steps are: both uses stand under one name.
    @Test
    void aQueryUsedTwiceIsSharedWhateverItsSteps() {
        assertExplains("with w as (select * from hourly) select a.s from w a join w b on a.s = b.s", """
                Project [s:SYMBOL=$1]
                  Join inner on =($1, $4)
                    Shared w
                      ViewScan hourly ts=$0
                        Input t EXACT bucket=1h before=0us after=0us
                        Scan hourly [0, 1, 2] [-inf, +inf)
                        SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                    Shared w
                      ViewScan hourly ts=$0
                        Input t EXACT bucket=1h before=0us after=0us
                        Scan hourly [0, 1, 2] [-inf, +inf)
                        SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select ts, s, sum(x) n from t sample by 1h) select a.s from w a join w b on "
                + "a.s = b.s", """
                Project [s:SYMBOL=$1]
                  Join inner on =($1, $4)
                    Shared w
                      SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                    Shared w
                      SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select * from t latest on ts partition by s) select a.s from w a join w b on "
                + "a.s = b.s", """
                Project [s:SYMBOL=$2]
                  Join inner on =($2, $6)
                    Shared w
                      LatestOn ts=$0 partition=[2]
                        Scan t [0, 1, 2, 3] [-inf, +inf) newest first
                    Shared w
                      LatestOn ts=$0 partition=[2]
                        Scan t [0, 1, 2, 3] [-inf, +inf) newest first
                """);
        assertExplains("with w as (select distinct s from t) select a.s from w a join w b on a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $1)
                    Shared w
                      Distinct
                        Project [s:SYMBOL=$2]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                    Shared w
                      Distinct
                        Project [s:SYMBOL=$2]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select s from t order by x limit 3) select a.s from w a join w b on a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $1)
                    Shared w
                      Project [s:SYMBOL=$0]
                        Limit 0, 3
                          Sort [$1]
                            Project [s:SYMBOL=$2, $order0:LONG=$1]
                              Scan t [0, 1, 2, 3] [-inf, +inf)
                    Shared w
                      Project [s:SYMBOL=$0]
                        Limit 0, 3
                          Sort [$1]
                            Project [s:SYMBOL=$2, $order0:LONG=$1]
                              Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select s from t union select s from u) select a.s from w a join w b on a.s = "
                + "b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $1)
                    Shared w
                      SetOp union
                        Project [s:SYMBOL=$2]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                        Project [s:SYMBOL=$2]
                          Scan u [0, 1, 2] [-inf, +inf)
                    Shared w
                      SetOp union
                        Project [s:SYMBOL=$2]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                        Project [s:SYMBOL=$2]
                          Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("with w as (select t.s from t join u on t.s = u.s) select a.s from w a join w b on a.s = "
                + "b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $1)
                    Shared w
                      Project [s:SYMBOL=$2]
                        Join inner on =($2, $6)
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                          Scan u [0, 1, 2] [-inf, +inf)
                    Shared w
                      Project [s:SYMBOL=$2]
                        Join inner on =($2, $6)
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                          Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("with w as (select t.s from t asof join u on t.s = u.s) select a.s from w a join w b on "
                + "a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $1)
                    Shared w
                      Project [s:SYMBOL=$2]
                        AsOfJoin left ts=$0 right ts=$0 key=$2=$2
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                          Scan u [0, 1, 2] [-inf, +inf)
                    Shared w
                      Project [s:SYMBOL=$2]
                        AsOfJoin left ts=$0 right ts=$0 key=$2=$2
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                          Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("with w as (select t.s from t cross join json_each(t.j) e) select a.s from w a join w b "
                + "on a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $1)
                    Shared w
                      Project [s:SYMBOL=$2]
                        JsonEach $3
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                    Shared w
                      Project [s:SYMBOL=$2]
                        JsonEach $3
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select s, row_number() over (order by ts) n from t) select a.s from w a join "
                + "w b on a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $2)
                    Shared w
                      Project [s:SYMBOL=$2, n:LONG=$4]
                        Window [row_number():LONG=row_number() over(partition=[] order=[$0])]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                    Shared w
                      Project [s:SYMBOL=$2, n:LONG=$4]
                        Window [row_number():LONG=row_number() over(partition=[] order=[$0])]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select b s from read_csv('one.csv') where b != 'z') select a.s from w a join "
                + "w b on a.s = b.s", """
                Project [s:VARCHAR=$0]
                  Join inner on =($0, $1)
                    Shared w
                      Project [s:VARCHAR=$1]
                        Filter !=($1, 'z')
                          FileScan read_csv[one.csv] terms [$1 != 'z']
                    Shared w
                      Project [s:VARCHAR=$1]
                        Filter !=($1, 'z')
                          FileScan read_csv[one.csv] terms [$1 != 'z']
                """);
        assertExplains("with w as (select s, max((select max(value) from json_each(t.j))) m from t group by s) "
                + "select a.s from w a join w b on a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $2)
                    Shared w
                      Aggregate keys=[s:SYMBOL=$2] aggs=[m:VARCHAR=max(each_query($0 of [max($4)] from json_each($1), \
                $3))]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                    Shared w
                      Aggregate keys=[s:SYMBOL=$2] aggs=[m:VARCHAR=max(each_query($0 of [max($4)] from json_each($1), \
                $3))]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select s, count() n from t where x in (select x from u) group by s) select "
                + "a.s from w a join w b on a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $2)
                    Shared w
                      Aggregate keys=[s:SYMBOL=$2] aggs=[n:LONG=count()]
                        Filter in_query($1, subquery)
                          Subquery
                            Project [x:LONG=$1]
                              Scan u [0, 1, 2] [-inf, +inf)
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                    Shared w
                      Aggregate keys=[s:SYMBOL=$2] aggs=[n:LONG=count()]
                        Filter in_query($1, subquery)
                          Subquery
                            Project [x:LONG=$1]
                              Scan u [0, 1, 2] [-inf, +inf)
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with v as (select distinct s from t), w as (select a.s from v a join v b on a.s = b.s) "
                + "select a.s from w a join w b on a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $1)
                    Shared w
                      Project [s:SYMBOL=$0]
                        Join inner on =($0, $1)
                          Shared v
                            Distinct
                              Project [s:SYMBOL=$2]
                                Scan t [0, 1, 2, 3] [-inf, +inf)
                          Shared v
                            Distinct
                              Project [s:SYMBOL=$2]
                                Scan t [0, 1, 2, 3] [-inf, +inf)
                    Shared w
                      Project [s:SYMBOL=$0]
                        Join inner on =($0, $1)
                          Shared v
                            Distinct
                              Project [s:SYMBOL=$2]
                                Scan t [0, 1, 2, 3] [-inf, +inf)
                          Shared v
                            Distinct
                              Project [s:SYMBOL=$2]
                                Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// A shared query is run once wherever its uses stand: under each kind of step of another query.
    @Test
    void aSharedQueryIsFoundUnderEveryStep() {
        assertExplains("with w as (select ts, s, sum(x) n from t sample by 1h) select s from (select s, sum(n) "
                + "m from w group by s) union all select s from w", """
                SetOp union all
                  Project [s:SYMBOL=$0]
                    Aggregate keys=[s:SYMBOL=$1] aggs=[m:LONG=sum($2)]
                      Shared w
                        SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                  Project [s:SYMBOL=$1]
                    Shared w
                      SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select ts, s, sum(x) n from t sample by 1h) select s from (select distinct s "
                + "from w) union all select s from w", """
                SetOp union all
                  Distinct
                    Project [s:SYMBOL=$1]
                      Shared w
                        SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                  Project [s:SYMBOL=$1]
                    Shared w
                      SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select ts, s, sum(x) n from t sample by 1h) select s from (select * from w "
                + "latest on ts partition by s) union all select s from w", """
                SetOp union all
                  Project [s:SYMBOL=$1]
                    LatestOn ts=$0 partition=[1]
                      Shared w
                        SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                  Project [s:SYMBOL=$1]
                    Shared w
                      SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select ts, s, sum(x) n from t sample by 1h) select s from (select s from w "
                + "order by n limit 1) union all select s from w", """
                SetOp union all
                  Project [s:SYMBOL=$0]
                    Limit 0, 1
                      Sort [$1]
                        Project [s:SYMBOL=$1, $order0:LONG=$2]
                          Shared w
                            SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                              Scan t [0, 1, 2, 3] [-inf, +inf)
                  Project [s:SYMBOL=$1]
                    Shared w
                      SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select ts, s, sum(x) n from t sample by 1h) select s from (select ts, s, "
                + "sum(n) m from w sample by 1d) union all select s from w", """
                SetOp union all
                  Project [s:SYMBOL=$1]
                    SampleBy 1d ts=$0 keys=[s:SYMBOL=$1] aggs=[m:LONG=sum($2)]
                      Shared w
                        SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                  Project [s:SYMBOL=$1]
                    Shared w
                      SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select ts, s, sum(x) n from t sample by 1h) select s from (select s, "
                + "row_number() over (order by n) r from w) union all select s from w", """
                SetOp union all
                  Project [s:SYMBOL=$0]
                    Project [s:SYMBOL=$1, r:LONG=$3]
                      Window [row_number():LONG=row_number() over(partition=[] order=[$2])]
                        Shared w
                          SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                            Scan t [0, 1, 2, 3] [-inf, +inf)
                  Project [s:SYMBOL=$1]
                    Shared w
                      SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select ts, s, sum(x) n from t sample by 1h) select s from w cross join "
                + "json_each('[1]') e union all select s from w", """
                SetOp union all
                  Project [s:SYMBOL=$1]
                    JsonEach '[1]'
                      Shared w
                        SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                  Project [s:SYMBOL=$1]
                    Shared w
                      SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select * from hourly) select w.s from w asof join u on w.s = u.s union all "
                + "select s from w", """
                SetOp union all
                  Project [s:SYMBOL=$1]
                    AsOfJoin left ts=$0 right ts=$0 key=$1=$2
                      Shared w
                        ViewScan hourly ts=$0
                          Input t EXACT bucket=1h before=0us after=0us
                          Scan hourly [0, 1, 2] [-inf, +inf)
                          SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                            Scan t [0, 1, 2, 3] [-inf, +inf)
                      Scan u [0, 1, 2] [-inf, +inf)
                  Project [s:SYMBOL=$1]
                    Shared w
                      ViewScan hourly ts=$0
                        Input t EXACT bucket=1h before=0us after=0us
                        Scan hourly [0, 1, 2] [-inf, +inf)
                        SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// A plain read is cheap to repeat and a random value is another one at each use, so neither is shared; a UNION ALL
    /// is shared when one of its sides is worth it.
    @Test
    void aQueryThatIsCheapOrDiffersEachTimeIsNotShared() {
        assertExplains("with w as (select s from t where x > 1) select a.s from w a join w b on a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $1)
                    Project [s:SYMBOL=$2]
                      Filter >($1, 1)
                        Scan t [0, 1, 2, 3] [-inf, +inf) terms [$1 > 1]
                    Project [s:SYMBOL=$2]
                      Filter >($1, 1)
                        Scan t [0, 1, 2, 3] [-inf, +inf) terms [$1 > 1]
                """);
        assertExplains("with w as (select s, max(rnd_double()) n from t group by s) select a.s from w a join w "
                + "b on a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $2)
                    Aggregate keys=[s:SYMBOL=$2] aggs=[n:DOUBLE=max(rnd_double())]
                      Scan t [0, 1, 2, 3] [-inf, +inf)
                    Aggregate keys=[s:SYMBOL=$2] aggs=[n:DOUBLE=max(rnd_double())]
                      Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("with w as (select s, x n from t union all select s, x from u) select a.s from w a join "
                + "w b on a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $2)
                    SetOp union all
                      Project [s:SYMBOL=$2, n:LONG=$1]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                      Project [s:SYMBOL=$2, x:LONG=$1]
                        Scan u [0, 1, 2] [-inf, +inf)
                    SetOp union all
                      Project [s:SYMBOL=$2, n:LONG=$1]
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                      Project [s:SYMBOL=$2, x:LONG=$1]
                        Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("with w as (select s, x n from t union all select s, sum(x) from u group by s) select "
                + "a.s from w a join w b on a.s = b.s", """
                Project [s:SYMBOL=$0]
                  Join inner on =($0, $2)
                    Shared w
                      SetOp union all
                        Project [s:SYMBOL=$2, n:LONG=$1]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                        Aggregate keys=[s:SYMBOL=$2] aggs=[sum(x):LONG=sum($1)]
                          Scan u [0, 1, 2] [-inf, +inf)
                    Shared w
                      SetOp union all
                        Project [s:SYMBOL=$2, n:LONG=$1]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                        Aggregate keys=[s:SYMBOL=$2] aggs=[sum(x):LONG=sum($1)]
                          Scan u [0, 1, 2] [-inf, +inf)
                """);
    }

    /// A condition over a join runs on the side it reads, in its scan where it can; one that reads both sides, no
    /// column, or the right of a LEFT JOIN stays above.
    @Test
    void aConditionOverAJoinIsReadWhereItCanBe() {
        assertExplains("select a.x from t a join t b on a.s = b.s where a.ts < '2026-01-02' and b.x > 1 and a.x "
                + "> b.x and 1 = 1", """
                Project [x:LONG=$1]
                  Filter and(>($1, $5), =(1, 1))
                    Join inner on =($2, $6)
                      Scan t [0, 1, 2, 3] [-inf, 2026-01-02T00:00:00Z)
                      Filter >($1, 1)
                        Scan t [0, 1, 2, 3] [-inf, +inf) terms [$1 > 1]
                """);
        assertExplains("select a.x from t a left join t b on a.s = b.s where a.ts < '2026-01-02' and b.x > 1", """
                Project [x:LONG=$1]
                  Filter >($5, 1)
                    Join left on =($2, $6)
                      Scan t [0, 1, 2, 3] [-inf, 2026-01-02T00:00:00Z)
                      Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select u.x from u join read_csv('one.csv', 'a LONG, b VARCHAR') f on u.x = f.a where "
                + "u.ts < '2026-01-02' and f.b = 'x'", """
                Project [x:LONG=$1]
                  Join inner on =($1, $3)
                    Scan u [0, 1, 2] [-inf, 2026-01-02T00:00:00Z)
                    Filter =($1, 'x')
                      FileScan read_csv[one.csv] terms [$1 = 'x']
                """);
        assertExplains("select t.x from t cross join json_each(t.j -> 'n') e where t.ts < '2026-01-02' and "
                + "e.value is not null", """
                Project [x:LONG=$1]
                  Filter is_not_null($6)
                    JsonEach ->($3, 'n')
                      Scan t [0, 1, 2, 3] [-inf, 2026-01-02T00:00:00Z)
                """);
        assertExplains("select t.x from t asof join u on t.s = u.s where t.ts < '2026-01-02' and u.x = 1", """
                Project [x:LONG=$1]
                  Filter =($5, 1)
                    AsOfJoin left ts=$0 right ts=$0 key=$2=$2
                      Scan t [0, 1, 2, 3] [-inf, 2026-01-02T00:00:00Z)
                      Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("select a.x from t a join u b on a.x = b.x join u c on a.x = c.x where a.ts < "
                + "'2026-01-02' and c.ts > '2026-01-03'", """
                Project [x:LONG=$1]
                  Join inner on =($1, $8)
                    Join inner on =($1, $5)
                      Scan t [0, 1, 2, 3] [-inf, 2026-01-02T00:00:00Z)
                      Scan u [0, 1, 2] [-inf, +inf)
                    Scan u [0, 1, 2] [2026-01-03T00:00:00.000001Z, +inf)
                """);
    }

    /// A condition below a join would hide the rows an error comes from, so none moves when the condition or a side
    /// can fail: a view and an ASOF join count as sides that can, and so does a dateadd by months or years.
    @Test
    void nothingMovesBelowAJoinOverWhatCanFail() {
        assertExplains("select a.x from hourly h join t a on a.s = h.s where h.ts < '2026-01-02' and a.ts > "
                + "'2026-01-01'", """
                Project [x:LONG=$4]
                  Filter and(<($0, 2026-01-02T00:00:00Z), >($3, 2026-01-01T00:00:00Z))
                    Join inner on =($5, $1)
                      ViewScan hourly ts=$0
                        Input t EXACT bucket=1h before=0us after=0us
                        Scan hourly [0, 1, 2] [-inf, +inf)
                        SampleBy 1h ts=$0 keys=[s:SYMBOL=$2] aggs=[n:LONG=sum($1)]
                          Scan t [0, 1, 2, 3] [-inf, +inf)
                      Scan t [0, 1, 2, 3] [-inf, +inf)
                """);
        assertExplains("select a.x from (select * from t asof join u) a join u b on a.x = b.x where a.ts < "
                + "'2026-01-02' and b.x = 1", """
                Project [x:LONG=$1]
                  Filter and(<($0, 2026-01-02T00:00:00Z), =($8, 1))
                    Join inner on =($1, $8)
                      AsOfJoin left ts=$0 right ts=$0
                        Scan t [0, 1, 2, 3] [-inf, +inf)
                        Scan u [0, 1, 2] [-inf, +inf)
                      Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("select a.x from t a join u b on a.x = b.x where a.ts < '2026-01-02' and b.x / 0 = 1", """
                Project [x:LONG=$1]
                  Join inner on =($1, $5)
                    Scan t [0, 1, 2, 3] [-inf, 2026-01-02T00:00:00Z)
                    Filter =(/($1, 0), 1)
                      Scan u [0, 1, 2] [-inf, +inf)
                """);
        assertExplains("select a.x from t a join u b on a.x = b.x where a.ts < dateadd('y', 1, '2026-01-02')", """
                Project [x:LONG=$1]
                  Filter <($0, dateadd('y', 1, 2026-01-02T00:00:00Z))
                    Join inner on =($1, $5)
                      Scan t [0, 1, 2, 3] [-inf, +inf)
                      Scan u [0, 1, 2] [-inf, +inf)
                """);
    }

    /// The range of partitions to drop of a table with nanosecond timestamps is in microseconds, and an open end stays
    /// open.
    @Test
    void aDropOfNanosecondPartitionsKeepsItsOpenEnd() {
        db.run("create table ns_days (ts timestamp_ns, x long) timestamp(ts) partition by day");
        assertExplains("alter table ns_days drop partition where ts >= '2026-01-01'", """
                DropPartitions ns_days [2026-01-01T00:00:00Z, +inf)
                """);
        assertExplains("alter table ns_days drop partition where ts < '2026-01-02'", """
                DropPartitions ns_days [-inf, 2026-01-02T00:00:00Z)
                """);
    }
}
