package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the planner says when it refuses a statement: the message names the table, column or value at fault, and the
/// position is that of the expression where the statement has one, 0 for a statement as a whole and -1 for a value read
/// while the plan is made.
class StatementRefusalTest {

    @TempDir
    private static Path root;

    // read by every test, written only here
    private static Cdb db;

    /// A table of each kind the statements name: with JSON, with a generated column, and without a timestamp.
    @BeforeAll
    static void open() {
        db = Cdb.open(root);
        db.run("create table t (ts timestamp, x long, d double, s symbol, v varchar, b boolean, j json) "
                + "timestamp(ts) partition by day");
        db.run("create table g (ts timestamp, j json, n long generated always as (cast(j ->> 'n' as long)) "
                + "stored, k json generated always as (j -> 'k') stored) timestamp(ts) partition by day");
        db.run("create table u (ts timestamp, x long, s symbol) timestamp(ts) partition by day");
        db.run("create table plain (a long, b long)");
        db.run("create materialized view h refresh on commit as select ts, s, sum(x) n from t sample by 1h");
    }

    /// The database is the class's own.
    @AfterAll
    static void close() {
        db.close();
    }

    /// A table is refused when its columns, timestamp, partitions, TTL, keys or capacities do not fit together.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            create table c (a long, a long) | 0 | cannot repeat column name [name=a]
            create table c (a long, k long generated always as (cast(j ->> 'k' as long)) stored, j json) timestamp(k) \
            | 0 | cannot designate non-timestamp column [column=k, type=LONG]
            create table c (a long) partition by day | 0 | cannot partition table without designated timestamp [table=c]
            create table c (a long) timestamp(a) | 0 | cannot designate non-timestamp column [column=a, type=LONG]
            create table c (a long) timestamp(zz) | 0 | cannot designate non-timestamp column [column=zz]
            create table c (j json, k long generated always as (cast(j ->> 'k' as double)) stored) | 0 | cannot \
            generate column by a cast to another type [column=k, type=LONG, cast=DOUBLE]
            create table c (a long, k long generated always as (cast(zz ->> 'k' as long)) stored) | 0 | cannot find \
            source of generated column [column=k, source=zz]
            create table c (a long, k long generated always as (cast(a ->> 'k' as long)) stored) | 0 | cannot \
            generate column from a column other than JSON [column=k, source=a, type=LONG]
            create table c (j json, k binary generated always as (j ->> 'b') stored) | 0 | cannot generate a BINARY \
            column [column=k, type=BINARY]
            create table c (j json, k double[] generated always as (j ->> 'b') stored) | 0 | cannot generate an array \
            column [column=k, type=DOUBLE[]]
            create table c (j json, k varchar generated always as (j ->> -1) stored) | 0 | cannot generate column by \
            an index that names no element [column=k]
            create table c (s symbol capacity 1) | 0 | symbol capacity out of range [column=s, capacity=1, min=2, \
            max=1073741824]
            create table c (s symbol capacity 134217728 cache) | 0 | cached symbol capacity out of range [column=s, \
            capacity=134217728, max=33554432]
            create table c (s symbol index capacity 1) | 0 | index block capacity out of range [column=s, capacity=1, \
            min=2, max=8388608]
            create table c (a long) ttl 2 days | 0 | cannot set TTL on a non-partitioned table [table=c]
            create table c (ts timestamp) timestamp(ts) partition by day ttl 2 foos | 0 | cannot read TTL unit [ttl=2 \
            foos]
            create table c (ts timestamp) timestamp(ts) partition by day ttl 99999999999 hours | 0 | cannot read TTL \
            out of range [ttl=99999999999 hours, maxHoursOrMonths=2147483647]
            create table c (ts timestamp) timestamp(ts) partition by day ttl 2147483647 days | 0 | cannot read TTL \
            out of range [ttl=2147483647 days, maxHoursOrMonths=2147483647]
            create table c (ts timestamp) timestamp(ts) partition by foo | 0 | cannot partition by unknown unit \
            [unit=FOO]
            create table c (ts timestamp, a long) timestamp(ts) partition by day dedup upsert keys(ts, zz) | 0 | \
            cannot find dedup key [column=zz]
            create table c (ts timestamp, a long) timestamp(ts) partition by day dedup upsert keys(ts, a, a) | 0 | \
            cannot repeat dedup key [column=a]
            create table c (a long) dedup upsert keys(a) | 0 | cannot dedup without designated timestamp key [table=c]
            create table c (ts timestamp, a long) timestamp(ts) partition by day dedup upsert keys(a) | 0 | \
            cannot dedup without designated timestamp key [table=c]
            create table c (ts timestamp) timestamp(ts) partition by year ttl 1 day | 0 | cannot set TTL that is not a \
            multiple of the partition size [table=c, ttl=1 day, partitionBy=YEAR]
            create table c (ts timestamp) timestamp(ts) partition by year ttl 6 months | 0 | cannot set TTL that is \
            not a multiple of the partition size [table=c, ttl=6 months, partitionBy=YEAR]
            create table t (a long) | 0 | cannot create existing table [table=t]
            """)
    void aTableThatCannotBeIsRefused(final String sql, final int position, final String message) {
        assertRefused(sql, position, message);
    }

    /// A change is refused when it names what is not there, would name one thing twice, or takes away what others need.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            alter table t add column x long | 0 | cannot add existing column [table=t, column=x]
            alter table t add column x double | 0 | cannot add existing column [table=t, column=x]
            alter table t add column if not exists x double | 0 | cannot add existing column of other type [table=t, \
            column=x, type=LONG, requested=DOUBLE]
            alter table t add column q long, q long | 0 | cannot repeat column name [name=q]
            alter table plain set ttl 2 days | 0 | cannot set TTL on a non-partitioned table [table=plain]
            alter table t drop column zz | 0 | cannot find column [table=t, column=zz]
            alter table t drop column ts | 0 | cannot drop the designated timestamp [table=t, column=ts]
            alter table g drop column j | 0 | cannot drop a column a generated column reads [table=g, column=j, \
            generated=n]
            alter table t rename column zz to y | 0 | cannot find column [table=t, column=zz]
            alter table t rename column ts to y | 0 | cannot rename the designated timestamp [table=t, column=ts]
            alter table t rename column x to s | 0 | cannot rename to an existing column [table=t, column=x, to=s]
            alter table t alter column x set schema ({"type":"object"}) | 0 | cannot change schema of a column other \
            than JSON [table=t, column=x]
            alter table t alter column zz set schema ({"type":"object"}) | 0 | cannot find column [table=t, column=zz]
            alter table t alter column x drop schema | 0 | cannot change schema of a column other than JSON [table=t, \
            column=x]
            alter table u drop partition list 'zz' | 0 | cannot parse partition name [table=u, name=zz, partitionBy=DAY]
            alter table plain drop partition list '2026-01-01' | 0 | cannot drop partitions of a table without \
            designated timestamp [table=plain]
            alter table plain drop partition where a = 1 | 0 | cannot drop partitions of a table without designated \
            timestamp [table=plain]
            alter table t drop partition where x = 1 | 0 | cannot drop partitions by a condition on other columns \
            [table=t]
            alter table t drop partition where ts < '2026-01-02' and x = 1 | 0 | cannot drop partitions by a \
            condition on other columns [table=t]
            alter table nope drop column x | 0 | cannot find table [table=nope]
            alter table nope alter column j drop schema | 0 | cannot find table [table=nope]
            alter table t alter column j validate schema | 0 | cannot validate absent JSON schema [table=t, column=j]
            alter table g alter column n drop schema | 0 | cannot change schema of a column other than JSON [table=g, \
            column=n]
            alter table g alter column k drop schema | 0 | cannot change schema of a generated column [table=g, \
            column=k]
            alter table h alter column n drop schema | 0 | cannot alter the columns of a materialized view [view=h]
            truncate table h | 0 | cannot truncate a materialized view [view=h]
            drop table h | 0 | cannot drop as a table a materialized view [view=h]
            drop table nope | 0 | cannot find table [table=nope]
            alter table t drop partition where ts in '2026-01-01' or ts in '2026-01-03' | 0 | cannot drop partitions \
            by a condition other than a time range [table=t]
            alter table t drop partition where ts between null and '2026-01-02' | 0 | cannot drop partitions by a \
            condition other than a time range [table=t]
            alter table t drop partition where ts between '2026-01-01' and null | 0 | cannot drop partitions by a \
            condition other than a time range [table=t]
            alter table t drop partition where '2026-01-01' between ts and ts | 0 | cannot drop partitions by a \
            condition other than a time range [table=t]
            alter table t drop partition where max(ts) > '2026-01-01' | 35 | cannot use aggregate here [function=max]
            alter table t drop partition where lag(ts) over (order by ts) > '2026-01-01' | 35 | cannot use window \
            function here [function=lag]
            alter table t drop partition where false | 0 | cannot drop partitions by a condition other than a time \
            range [table=t]
            alter table t drop partition list '2026-01' | 0 | cannot parse partition name [table=t, name=2026-01, \
            partitionBy=DAY]
            """)
    void aChangeThatCannotBeIsRefused(final String sql, final int position, final String message) {
        assertRefused(sql, position, message);
    }

    /// A query is refused when a name is ambiguous, missing or used twice, or a time cannot be read.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            select x from t where ts > dateadd('q', 1, '2026-01-01') | -1 | cannot add unknown unit [unit=q]
            select x from t where ts > '2026-13-01' | 22 | cannot parse timestamp [value=2026-13-01]
            select x from t where ts in '2026-13' | 22 | cannot parse timestamp [value=2026-13]
            select x from (select x from t a join t b on a.x = b.x) | 22 | cannot resolve ambiguous column [column=x]
            select x as "A", d as a from t | 0 | cannot repeat column name [name=a]
            select x in (select x from u) from t | 7 | cannot plan unsupported IN subquery
            select count(*) from t group by x in (select x from u) | 32 | cannot plan unsupported IN subquery
            select count(*) from t group by x having max(x) in (select x from u) | 41 | cannot plan unsupported IN \
            subquery
            select e.b from t cross join json_each(t.j columns(a long)) e | 7 | cannot find column [column=e.b]
            """)
    void aQueryThatCannotBeIsRefused(final String sql, final int position, final String message) {
        assertRefused(sql, position, message);
    }

    /// A generated column is one lookup in a JSON column: anything else is refused with what is allowed.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            1
            a + 1
            json_extract(j)
            json_extract(distinct j, '$.a')
            json_extract(j, '$.a') over ()
            json_extract(j, j)
            json_extract(j, 1)
            json_extract(json_extract(j, '$.a'), '$.b')
            upper(j, 'a')
            c.j ->> 'a'
            j ->> j
            j || 'a'
            j ->> 1.5
            (j ->> 'a') ->> 'b'
            '{}' ->> 'b'
            """)
    void anotherGeneratedExpressionIsRefused(final String expression) {
        assertRefused("create table c (j json, a long, k varchar generated always as (" + expression + ") stored)", 0,
                "cannot generate column by this expression [column=k, allowed=one lookup with constant steps in a JSON "
                        + "column of the table: ->, ->>, json_extract or json_extract_json, alone or in a CAST to the "
                        + "column's type]");
    }

    private static void assertRefused(final String sql, final int position, final String message) {
        assertThatThrownBy(() -> db.explain(sql))
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.position()).isEqualTo(position))
                .hasMessage(message);
    }
}
