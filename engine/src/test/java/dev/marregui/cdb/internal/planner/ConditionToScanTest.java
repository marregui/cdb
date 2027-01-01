package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;

import static org.assertj.core.api.Assertions.assertThat;

/// What a scan takes of a WHERE clause: the time range and spans it reads, the terms it drops rows by, and the filter
/// that stays above it. A filter that is gone means the scan alone keeps the same rows.
class ConditionToScanTest {

    @TempDir
    private static Path root;

    // read by every test, written only here
    private static Cdb db;

    /// Table `t` has a microsecond timestamp and a column of each kind; `n` has a nanosecond one.
    @BeforeAll
    static void open() {
        db = Cdb.open(root);
        db.run("create table t (ts timestamp, x long, d double, s symbol, v varchar, b boolean, j json) "
                + "timestamp(ts) partition by day");
        db.run("create table n (ts timestamp_ns, x long, a uuid, at timestamp) timestamp(ts) partition by day");
    }

    /// The database is the class's own.
    @AfterAll
    static void close() {
        db.close();
    }

    /// Each row is a table, a condition, the range, spans and terms of the scan, and the filter above, `-` for none.
    /// Times the planner can fold (casts, `dateadd`, a constant added) narrow the range; what it cannot, NULLs
    /// included, leaves it open and the filter decides.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            t | ts >= '2026-01-02' | [2026-01-02T00:00:00Z, +inf) | -
            t | '2026-01-02' > ts | [-inf, 2026-01-02T00:00:00Z) | -
            t | ts = '2026-01-02' | [2026-01-02T00:00:00Z, 2026-01-02T00:00:00.000001Z) | -
            t | ts != '2026-01-02' | [-inf, +inf) terms [$0 != 1767312000000000] | !=($0, 2026-01-02T00:00:00Z)
            t | ts is null | [-inf, +inf) | is_null($0)
            t | ts = cast(null as timestamp) | [-inf, +inf) | =($0, NULL:TIMESTAMP)
            t | not (ts < '2026-01-02') | [-inf, +inf) | not(<($0, 2026-01-02T00:00:00Z))
            t | ts between '2026-01-01' and '2026-01-02' | [2026-01-01T00:00:00Z, 2026-01-02T00:00:00.000001Z) | -
            t | ts between '2026-01-01' and cast(null as timestamp) | [-inf, +inf) | between($0, \
            2026-01-01T00:00:00Z, NULL:TIMESTAMP)
            t | ts not between '2026-01-01' and '2026-01-02' | [-inf, +inf) | not(between($0, 2026-01-01T00:00:00Z, \
            2026-01-02T00:00:00Z))
            t | ts in ('2026-01-01', '2026-01-02') | [2026-01-01T00:00:00Z, 2026-01-03T00:00:00Z) | or(and(>=($0, \
            2026-01-01T00:00:00Z), <($0, 2026-01-02T00:00:00Z)), and(>=($0, 2026-01-02T00:00:00Z), <($0, \
            2026-01-03T00:00:00Z)))
            t | ts in '2026-01-01' or ts in '2026-01-03' | [2026-01-01T00:00:00Z, 2026-01-04T00:00:00Z) spans \
            [2026-01-01T00:00:00Z, 2026-01-02T00:00:00Z), [2026-01-03T00:00:00Z, 2026-01-04T00:00:00Z) | \
            or(and(>=($0, 2026-01-01T00:00:00Z), <($0, 2026-01-02T00:00:00Z)), and(>=($0, 2026-01-03T00:00:00Z), \
            <($0, 2026-01-04T00:00:00Z)))
            t | (ts < '2026-01-02' or ts > '2026-01-05') and ts < '2026-01-04' | [-inf, 2026-01-02T00:00:00Z) | \
            or(<($0, 2026-01-02T00:00:00Z), >($0, 2026-01-05T00:00:00Z))
            t | ts < '2026-01-02' or x = 1 | [-inf, +inf) | or(<($0, 2026-01-02T00:00:00Z), =($1, 1))
            t | ts < '2026-01-02' or false | [-inf, 2026-01-02T00:00:00Z) | or(<($0, 2026-01-02T00:00:00Z), false)
            t | false or ts < '2026-01-02' | [-inf, 2026-01-02T00:00:00Z) | or(false, <($0, 2026-01-02T00:00:00Z))
            t | ts in ('2026-01-01', ts) | [-inf, +inf) | in($0, 2026-01-01T00:00:00Z, $0)
            t | ts between '2026-01-01' and ts | [-inf, +inf) | between($0, 2026-01-01T00:00:00Z, $0)
            t | ts > cast(cast('2026-01-01' as timestamp_ns) as timestamp) | [2026-01-01T00:00:00.000001Z, +inf) | \
            >($0, cast(1767225600000000000)::TIMESTAMP)
            n | ts > cast(cast('2026-01-01' as timestamp) as timestamp_ns) | [2026-01-01T00:00:00.000000001Z, +inf) | \
            >($0, cast(2026-01-01T00:00:00Z)::TIMESTAMP_NS)
            n | ts > cast(cast(null as timestamp) + 5 as timestamp_ns) | [-inf, +inf) | >($0, \
            cast(+(NULL:TIMESTAMP, 5))::TIMESTAMP_NS)
            n | ts > cast(at as timestamp_ns) | [-inf, +inf) | >($0, cast($3)::TIMESTAMP_NS)
            n | ts > cast(5 as timestamp_ns) | [1970-01-01T00:00:00.000000006Z, +inf) | >($0, cast(5)::TIMESTAMP_NS)
            n | ts > cast(x as timestamp_ns) + 5 | [-inf, +inf) | >($0, +(cast($1)::TIMESTAMP_NS, 5))
            t | ts > cast('2026-01-01' as timestamp) + 5 | [2026-01-01T00:00:00.000006Z, +inf) | >($0, \
            +(2026-01-01T00:00:00Z, 5))
            t | ts > cast('2026-01-01' as timestamp) - 5 | [2025-12-31T23:59:59.999996Z, +inf) | >($0, \
            -(2026-01-01T00:00:00Z, 5))
            t | ts > 5 + cast('2026-01-01' as timestamp) | [-inf, +inf) | >($0, +(5, 2026-01-01T00:00:00Z))
            t | ts > cast('2026-01-01' as timestamp) + x | [-inf, +inf) | >($0, +(2026-01-01T00:00:00Z, $1))
            t | ts > dateadd('w', 1, '2026-01-01') | [2026-01-08T00:00:00.000001Z, +inf) | >($0, dateadd('w', 1, \
            2026-01-01T00:00:00Z))
            t | ts > dateadd('d', 1, '2026-01-01') | [2026-01-02T00:00:00.000001Z, +inf) | >($0, dateadd('d', 1, \
            2026-01-01T00:00:00Z))
            t | ts > dateadd('h', -1, '2026-01-01') | [2025-12-31T23:00:00.000001Z, +inf) | >($0, dateadd('h', -1, \
            2026-01-01T00:00:00Z))
            t | ts > dateadd('m', 1, '2026-01-01') | [2026-01-01T00:01:00.000001Z, +inf) | >($0, dateadd('m', 1, \
            2026-01-01T00:00:00Z))
            t | ts > dateadd('s', 1, '2026-01-01') | [2026-01-01T00:00:01.000001Z, +inf) | >($0, dateadd('s', 1, \
            2026-01-01T00:00:00Z))
            t | ts > dateadd('T', 1, '2026-01-01') | [2026-01-01T00:00:00.001001Z, +inf) | >($0, dateadd('T', 1, \
            2026-01-01T00:00:00Z))
            t | ts > dateadd('u', 1, '2026-01-01') | [2026-01-01T00:00:00.000002Z, +inf) | >($0, dateadd('u', 1, \
            2026-01-01T00:00:00Z))
            t | ts > dateadd('M', 1, '2026-01-31') | [2026-02-28T00:00:00.000001Z, +inf) | >($0, dateadd('M', 1, \
            2026-01-31T00:00:00Z))
            t | ts > dateadd('y', 1, '2026-01-01') | [2027-01-01T00:00:00.000001Z, +inf) | >($0, dateadd('y', 1, \
            2026-01-01T00:00:00Z))
            t | ts > dateadd('d', x, '2026-01-01') | [-inf, +inf) | >($0, dateadd('d', $1, 2026-01-01T00:00:00Z))
            t | ts > dateadd('d', 1, cast(null as timestamp)) | [-inf, +inf) | >($0, dateadd('d', 1, NULL:TIMESTAMP))
            t | ts > cast(cast('2026-01-01T00:00:00.000000001' as timestamp_ns) as timestamp) | \
            [2026-01-01T00:00:00.000001Z, +inf) | >($0, cast(1767225600000000001)::TIMESTAMP)
            t | ts >= cast('2026-01-01T00:00:00.000000001' as timestamp_ns) | [-inf, +inf) | >=($0, 1767225600000000001)
            n | ts >= cast('2026-01-02' as timestamp) | [2026-01-02T00:00:00.000000000Z, +inf) | >=($0, \
            2026-01-02T00:00:00Z)
            n | ts > cast('2026-01-02' as timestamp) | [2026-01-02T00:00:00.000000001Z, +inf) | >($0, \
            2026-01-02T00:00:00Z)
            n | ts = cast(null as timestamp) | [-inf, +inf) | =($0, NULL:TIMESTAMP)
            n | ts >= cast(cast('2026-01-01T00:00:00.000000001' as timestamp_ns) as timestamp_ns) | \
            [2026-01-01T00:00:00.000000001Z, +inf) | -
            n | ts > dateadd('d', 1, cast('2026-01-01' as timestamp_ns)) | [2026-01-02T00:00:00.000000001Z, +inf) | \
            >($0, dateadd('d', 1, 1767225600000000000))
            n | ts > dateadd('M', 1, cast('2026-01-31' as timestamp_ns)) | [2026-02-28T00:00:00.000000001Z, +inf) | \
            >($0, dateadd('M', 1, 1769817600000000000))
            n | ts > cast('2026-01-01' as timestamp_ns) + 5 | [2026-01-01T00:00:00.000000006Z, +inf) | >($0, \
            +(1767225600000000000, 5))
            n | ts > cast('2026-01-01' as timestamp_ns) - 5 | [2025-12-31T23:59:59.999999996Z, +inf) | >($0, \
            -(1767225600000000000, 5))
            n | at >= cast('2026-01-01T00:00:00.000000001' as timestamp_ns) | [-inf, +inf) | >=($3, 1767225600000000001)
            n | x > cast('2026-01-01' as timestamp_ns) | [-inf, +inf) | >($1, 1767225600000000000)
            n | a = '11111111-2222-3333-4444-555555555555' | [-inf, +inf) terms [$2 = \
            '11111111-2222-3333-4444-555555555555'] | =($2, 11111111-2222-3333-4444-555555555555)
            n | a != '11111111-2222-3333-4444-555555555555' | [-inf, +inf) | !=($2, \
            11111111-2222-3333-4444-555555555555)
            n | a > '11111111-2222-3333-4444-555555555555' | [-inf, +inf) | >($2, 11111111-2222-3333-4444-555555555555)
            t | x between 1 and 2 | [-inf, +inf) terms [$1 >= 1, $1 <= 2] | between($1, 1, 2)
            t | x between 1 and null | [-inf, +inf) | between($1, 1, NULL:LONG)
            t | x not between 1 and 2 | [-inf, +inf) | not(between($1, 1, 2))
            t | x in (1, 2) | [-inf, +inf) | in($1, 1, 2)
            t | not x = 1 | [-inf, +inf) | not(=($1, 1))
            t | 5 > x | [-inf, +inf) terms [$1 < 5] | >(5, $1)
            t | 5 <= x | [-inf, +inf) terms [$1 >= 5] | <=(5, $1)
            t | x > 1.5 | [-inf, +inf) terms [$1 > 1] | >($1, 1.5)
            t | 1.5 >= x | [-inf, +inf) terms [$1 <= 1] | >=(1.5, $1)
            t | d = 1 | [-inf, +inf) terms [$2 = 1.0] | =($2, 1)
            t | d > x | [-inf, +inf) | >($2, $1)
            t | b | [-inf, +inf) | $5
            t | b = false | [-inf, +inf) | =($5, false)
            t | s = 'a' | [-inf, +inf) terms [$3 = 'a'] | -
            t | 'a' != s | [-inf, +inf) terms [$3 != 'a'] | -
            t | s != 'a' | [-inf, +inf) terms [$3 != 'a'] | -
            t | s > 'a' | [-inf, +inf) | >($3, 'a')
            t | s is null | [-inf, +inf) | is_null($3)
            t | v = 'x' | [-inf, +inf) terms [$4 = 'x'] | -
            t | v between 'a' and 'b' | [-inf, +inf) | between($4, 'a', 'b')
            t | s in ('a', 'b') | [-inf, +inf) | in($3, 'a', 'b')
            t | s like 'a%' | [-inf, +inf) | like($3, 'a%')
            t | x = 1 and (d > 1 or s = 'a') | [-inf, +inf) terms [$1 = 1] | and(=($1, 1), or(>($2, 1), =($3, 'a')))
            t | x > 1 and null | [-inf, +inf) terms [$1 > 1] | and(>($1, 1), NULL:BOOLEAN)
            t | x = 1 or null | [-inf, +inf) | or(=($1, 1), NULL:BOOLEAN)
            t | (x > 1) is null | [-inf, +inf) | is_null(>($1, 1))
            t | (x > 1) = true | [-inf, +inf) | =(>($1, 1), true)
            t | coalesce(x > 1, false) | [-inf, +inf) | coalesce(>($1, 1), false)
            t | coalesce(x > 1, true) | [-inf, +inf) | coalesce(>($1, 1), true)
            t | case when x = 1 then true else false end | [-inf, +inf) | case(=($1, 1), true, false)
            t | ts in ('2026-01-01', ts) or ts < '2025-01-01' | [-inf, +inf) | or(in($0, 2026-01-01T00:00:00Z, $0), \
            <($0, 2025-01-01T00:00:00Z))
            t | ts in ('2026-01-01', null) or ts < '2025-01-01' | [-inf, +inf) | or(in($0, 2026-01-01T00:00:00Z, \
            NULL:TIMESTAMP), <($0, 2025-01-01T00:00:00Z))
            t | case when x > 1 then null else true end | [-inf, +inf) | case(>($1, 1), NULL:BOOLEAN, true)
            t | s = j | [-inf, +inf) | =(json_scalar($3), $6)
            t | s > 'é' | [-inf, +inf) | >($3, 'é')
            t | v = v | [-inf, +inf) | =($4, $4)
            t | ts > dateadd('d', cast(null as long), '2026-01-01') | [-inf, +inf) | >($0, dateadd('d', NULL:LONG, \
            2026-01-01T00:00:00Z))
            t | ts > dateadd(s, 1, '2026-01-01') | [-inf, +inf) | >($0, dateadd($3, 1, 2026-01-01T00:00:00Z))
            t | ts > cast('2026-01-01' as timestamp) + cast(null as long) | [-inf, +inf) | >($0, \
            +(2026-01-01T00:00:00Z, NULL:LONG))
            t | ts > cast(null as timestamp) + 1 | [-inf, +inf) | >($0, +(NULL:TIMESTAMP, 1))
            t | ts > cast(ts as timestamp_ns) | [-inf, +inf) | >($0, cast($0)::TIMESTAMP_NS)
            t | ts between ts and '2026-01-01' | [-inf, +inf) | between($0, $0, 2026-01-01T00:00:00Z)
            t | ts between '2026-01-01' and null | [-inf, +inf) | between($0, 2026-01-01T00:00:00Z, NULL:TIMESTAMP)
            t | ts < '2025-01-01' or true | [-inf, +inf) | or(<($0, 2025-01-01T00:00:00Z), true)
            t | ts < '2025-01-01' or cast(null as boolean) | [-inf, +inf) | or(<($0, \
            2025-01-01T00:00:00Z), NULL:BOOLEAN)
            t | x + 1 between 1 and 3 | [-inf, +inf) | between(+($1, 1), 1, 3)
            t | x between 1 and x | [-inf, +inf) | between($1, 1, $1)
            t | d between 0 and 1 | [-inf, +inf) | between($2, 0, 1)
            t | d between x and 1 | [-inf, +inf) | between($2, $1, 1)
            t | d between 1.5 and cast(null as long) | [-inf, +inf) | between($2, 1.5, NULL:LONG)
            t | d = cast(null as double) | [-inf, +inf) | =($2, NULL:DOUBLE)
            n | a < cast('11111111-2222-3333-4444-555555555555' as uuid) | [-inf, +inf) | <($2, \
            11111111-2222-3333-4444-555555555555)
            n | a = a | [-inf, +inf) | =($2, $2)
            n | x between 5 and cast('2026-01-01' as timestamp_ns) | [-inf, +inf) | between($1, 5, 1767225600000000000)
            t | x / 0 = 1 and x = 2 | [-inf, +inf) terms [$1 = 2] | and(=(/($1, 0), 1), =($1, 2))
            t | x + 1 = 2 | [-inf, +inf) | =(+($1, 1), 2)
            t | false | [-inf, +inf) | false
            t | 1 = 2 | [-inf, +inf) | =(1, 2)
            """)
    void theScanTakesWhatItCanDecide(
            final String table,
            final String condition,
            final String scan,
            final String filter
    ) {
        final String[] plan = db.explain("select x from " + table + " where " + condition)
                .replaceAll(" -- .*", "").strip().split("\n *");
        assertThat(plan[plan.length - 1].replaceFirst("Scan \\w+ \\[[^]]*] ", "")).isEqualTo(scan);
        assertThat(plan.length == 2 ? "-" : plan[1].replaceFirst("Filter ", "")).isEqualTo(filter);
    }

    /// A text whose bytes do not read back as itself is no term: a scan compares bytes, and a lone surrogate's is `?`.
    @Test
    void aTextThatIsNotItsBytesStaysInTheFilter() {
        db.run("create table q (v varchar)");
        db.run("insert into q values ('?')");
        assertThat(db.explain("select v from q where v = '\uD800'")).contains("Filter").doesNotContain("terms");
        assertThat(db.run("select count(*) from q where v = '\uD800'").getLong(0, 0)).isEqualTo(0);
        assertThat(db.run("select count(*) from q where v = '?'").getLong(0, 0)).isEqualTo(1);
    }
}
