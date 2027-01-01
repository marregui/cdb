package dev.marregui.cdb.internal.sql;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.CdbException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the parser and the lexer say of a statement they refuse, and where: clients show both.
class SqlErrorsTest {

    /// Each statement is refused with exactly this message, at this offset into its text.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            9 | SELECT 1 /* open | unterminated comment [position=9]
            7 | SELECT 'open | unterminated string [position=7]
            7 | SELECT "open | unterminated identifier [position=7]
            7 | SELECT {"a":} | invalid JSON literal [position=7]
            12 | SELECT json 1x | unexpected token [expected=end of statement, found=1, position=12]
            7 | SELECT 1.5L | invalid number [number=1.5L, position=7]
            7 | SELECT 1e3l | invalid number [number=1e3l, position=7]
            7 | SELECT 12Lx | invalid number [number=12Lx, position=7]
            7 | SELECT # | unexpected character [char=#, position=7]
            8 | SELECT é§ | unexpected character [char=U+00A7, position=8]
            7 | SELECT $1 | unexpected character [char=$, position=7]
            7 | SELECT $ | unexpected character [char=$, position=7]
            9 | SELECT a : b | unexpected character [char=:, position=9]
            9 | SELECT 1 2 3 | unexpected token [expected=end of statement, found=2, position=9]
            6 | SELECT | unexpected end of statement [expected=expression, position=6]
            10 | SELECT 1 + | unexpected end of statement [expected=expression, position=10]
            7 | SELECT FROM t | unexpected token [expected=expression, found=FROM, position=7]
            12 | SELECT a AS 1 | unexpected token [expected=name, found=1, position=12]
            8 | SELECT t.1 FROM t | unexpected token [expected=end of statement, found=.1, position=8]
            14 | SELECT 1 FROM 2 | unexpected token [expected=name, found=2, position=14]
            7 | SELECT 99999999999999999999 | number out of range [number=99999999999999999999, position=7]
            7 | SELECT -99999999999999999999 | number out of range [number=-99999999999999999999, position=7]
            12 | SELECT case end | unexpected token [expected=expression, found=end, position=12]
            21 | SELECT case 1 when 1 2 | unexpected token [expected=THEN, found=2, position=21]
            25 | SELECT case when 1 then 2 | unexpected end of statement [expected=END, position=25]
            14 | SELECT cast(1 2) | unexpected token [expected=AS, found=2, position=14]
            17 | SELECT cast(1 AS 3) | unexpected token [expected=type name, found=3, position=17]
            32 | SELECT cast(1 AS timestamp with zone) | unexpected token [expected=TIME, found=zone, position=32]
            24 | SELECT cast(1 AS double[2]) | unexpected token [expected=']', found=2, position=24]
            10 | SELECT 1:: | unexpected end of statement [expected=type name, position=10]
            9 | SELECT (1 | unexpected end of statement [expected=')', position=9]
            10 | SELECT f(1 | unexpected end of statement [expected=')', position=10]
            14 | SELECT array[1 | unexpected end of statement [expected=']', position=14]
            12 | SELECT a IS b | unexpected token [expected=NULL, found=b, position=12]
            9 | SELECT a NOT b | unexpected token [expected=end of statement, found=NOT, position=9]
            19 | SELECT a BETWEEN 1 OR 2 | unexpected token [expected=AND, found=OR, position=19]
            14 | SELECT a IN (1 | unexpected end of statement [expected=')', position=14]
            21 | SELECT a IN (SELECT 1 | unexpected end of statement [expected=')', position=21]
            49 | SELECT a IN (WITH b AS (SELECT 1) SELECT * FROM b | unexpected end of statement [expected=')', \
            position=49]
            22 | SELECT * FROM t GROUP x | unexpected token [expected=BY, found=x, position=22]
            22 | SELECT * FROM t ORDER x | unexpected token [expected=BY, found=x, position=22]
            23 | SELECT * FROM (SELECT 1 | unexpected end of statement [expected=')', position=23]
            20 | SELECT * FROM t JOIN | unexpected end of statement [expected=name, position=20]
            22 | SELECT * FROM t JOIN u | unexpected end of statement [expected=ON, position=22]
            21 | SELECT * FROM t LEFT u | unexpected token [expected=JOIN, found=u, position=21]
            28 | SELECT * FROM t JOIN u ON (a, | unexpected token [expected=')', found=,, position=28]
            28 | SELECT * FROM t JOIN u ON (a, b | unexpected token [expected=')', found=,, position=28]
            45 | SELECT * FROM t ASOF JOIN u ON (a) TOLERANCE x | unexpected token [expected=tolerance count, \
            found=x, position=45]
            47 | SELECT * FROM t ASOF JOIN u ON (a) TOLERANCE 1 M | unexpected token [expected=fixed tolerance unit, \
            found=M, position=47]
            47 | SELECT * FROM t ASOF JOIN u ON (a) TOLERANCE 1 'm' | unexpected token [expected=fixed tolerance \
            unit, found=m, position=47]
            45 | SELECT * FROM t ASOF JOIN u ON (a) TOLERANCE 0 s | invalid ASOF tolerance [count=0, unit=s]
            45 | SELECT * FROM t ASOF JOIN u ON (a) TOLERANCE -1 s | unexpected token [expected=tolerance count, \
            found=-, position=45]
            45 | SELECT * FROM t ASOF JOIN u ON (a) TOLERANCE 99999999999999 w | invalid ASOF tolerance \
            [count=99999999999999, unit=w]
            16 | SELECT * FROM t AS OF NOW | AS OF NOW is not supported yet [position=16]
            30 | SELECT * FROM t timestamp(ts) AS OF NOW | AS OF NOW is not supported yet [position=30]
            26 | SELECT * FROM t TIMESTAMP(1) | unexpected token [expected=name, found=1, position=26]
            23 | SELECT * FROM t LATEST BY a | unexpected token [expected=ON, found=BY, position=23]
            29 | SELECT * FROM t LATEST ON ts a | unexpected token [expected=PARTITION, found=a, position=29]
            23 | SELECT * FROM t SAMPLE 1 | unexpected token [expected=BY, found=1, position=23]
            26 | SELECT * FROM t SAMPLE BY x | unexpected token [expected=sample count, found=x, position=26]
            28 | SELECT * FROM t SAMPLE BY 1 w | unexpected token [expected=sample unit, found=w, position=28]
            28 | SELECT * FROM t SAMPLE BY 1 'h' | unexpected token [expected=sample unit, found=h, position=28]
            34 | SELECT * FROM t SAMPLE BY 1h FILL('x') | unexpected token [expected=fill value, found=x, position=34]
            34 | SELECT * FROM t SAMPLE BY 1h FILL(-x) | unexpected token [expected=fill value, found=-, position=34]
            38 | SELECT * FROM t SAMPLE BY 1h ALIGN TO FIRST OBSERVATION | cannot sample ALIGN TO FIRST OBSERVATION, \
            only ALIGN TO CALENDAR [position=38]
            38 | SELECT * FROM t SAMPLE BY 1h ALIGN TO x | unexpected token [expected=FIRST, found=x, position=38]
            19 | SELECT sum(a) OVER x FROM t | unexpected token [expected='(', found=x, position=19]
            7 | WITH a SELECT 1 | unexpected token [expected=AS, found=SELECT, position=7]
            20 | WITH a AS (SELECT 1) | unexpected end of statement [expected=SELECT, position=20]
            15 | SELECT 1 UNION 2 | unexpected token [expected=SELECT, found=2, position=15]
            7 | CREATE x | unexpected token [expected=TABLE, found=x, position=7]
            13 | CREATE TABLE 1 (a LONG) | unexpected token [expected=name, found=1, position=13]
            14 | CREATE TABLE t | unexpected end of statement [expected='(', position=14]
            17 | CREATE TABLE t (a) | unexpected token [expected=column type, found=), position=17]
            18 | CREATE TABLE t (a 1) | unexpected token [expected=column type, found=1, position=18]
            22 | CREATE TABLE t (a LONG | unexpected end of statement [expected=')', position=22]
            33 | CREATE TABLE t (a LONG DESIGNATED) | unexpected token [expected=one designated TIMESTAMP or \
            TIMESTAMP_NS, found=), position=33]
            62 | CREATE TABLE t (a TIMESTAMP DESIGNATED, b TIMESTAMP DESIGNATED) | unexpected token [expected=one \
            designated TIMESTAMP or TIMESTAMP_NS, found=), position=62]
            49 | CREATE TABLE t (a TIMESTAMP DESIGNATED) TIMESTAMP(a) | unexpected token [expected=one designated \
            TIMESTAMP or TIMESTAMP_NS, found=(, position=49]
            70 | CREATE TABLE t (a TIMESTAMP DESIGNATED PARTITION BY DAY) PARTITION BY DAY | unexpected token \
            [expected=one PARTITION BY clause, found=DAY, position=70]
            52 | CREATE TABLE t (a TIMESTAMP DESIGNATED PARTITION BY 1) | unexpected token [expected=partition unit, \
            found=1, position=52]
            55 | CREATE TABLE t (a TIMESTAMP) TIMESTAMP(a) PARTITION BY 1 | unexpected token [expected=partition \
            unit, found=1, position=55]
            46 | CREATE TABLE t (a TIMESTAMP) TIMESTAMP(a) TTL x | unexpected token [expected=ttl count, found=x, \
            position=46]
            48 | CREATE TABLE t (a TIMESTAMP) TIMESTAMP(a) TTL 1 1 | unexpected token [expected=ttl unit, found=1, \
            position=48]
            54 | CREATE TABLE t (a TIMESTAMP) TIMESTAMP(a) COMPRESSION x | unexpected token [expected=ON or OFF, \
            found=x, position=54]
            34 | CREATE TABLE t (a SYMBOL CAPACITY x) | unexpected token [expected=capacity, found=x, position=34]
            40 | CREATE TABLE t (a SYMBOL INDEX CAPACITY x) | unexpected token [expected=capacity, found=x, position=40]
            22 | CREATE TABLE t (a JSON(1)) | unexpected token [expected=')', found=(, position=22]
            22 | CREATE TABLE t (a JSON([1])) | unexpected token [expected=')', found=(, position=22]
            22 | CREATE TABLE t (a JSON({"type":"object"}) | unexpected token [expected=')', found=(, position=22]
            53 | CREATE TABLE t (a JSON GENERATED ALWAYS AS (b) STORED({"type":"object"})) | unexpected token \
            [expected=')', found=(, position=53]
            33 | CREATE TABLE t (a LONG GENERATED x) | unexpected token [expected=ALWAYS, found=x, position=33]
            16 | CREATE TABLE IF x | unexpected token [expected=NOT, found=x, position=16]
            20 | CREATE MATERIALIZED x | unexpected token [expected=VIEW, found=x, position=20]
            27 | CREATE MATERIALIZED VIEW v x | unexpected token [expected=AS, found=x, position=27]
            35 | CREATE MATERIALIZED VIEW v REFRESH x | unexpected token [expected=ON or EVERY, found=x, position=35]
            38 | CREATE MATERIALIZED VIEW v REFRESH ON x | unexpected token [expected=READ, COMMIT or CLOSE, found=x, \
            position=38]
            41 | CREATE MATERIALIZED VIEW v REFRESH EVERY x | unexpected token [expected=interval count, found=x, \
            position=41]
            43 | CREATE MATERIALIZED VIEW v REFRESH EVERY 1 x | unexpected token [expected=fixed interval unit, \
            found=x, position=43]
            41 | CREATE MATERIALIZED VIEW v REFRESH EVERY 0 s AS SELECT 1 | invalid refresh interval [count=0, unit=s]
            41 | CREATE MATERIALIZED VIEW v REFRESH EVERY 1 n AS SELECT 1 | cannot refresh at an interval under a \
            microsecond [interval=1 n, position=41]
            27 | CREATE MATERIALIZED VIEW v SCHEMA({"a":1}) AS SELECT 1 | SCHEMA of a materialized view is not \
            supported yet [position=27]
            37 | CREATE MATERIALIZED VIEW v AS SELECT $1 | cannot create a materialized view with a parameter: write \
            its value [view=v, position=37]
            30 | CREATE MATERIALIZED VIEW v AS 1 | unexpected token [expected=SELECT, found=1, position=30]
            6 | ALTER x | unexpected token [expected=TABLE, found=x, position=6]
            14 | ALTER TABLE t x | unexpected token [expected=ADD, found=x, position=14]
            19 | ALTER TABLE t ADD x | unexpected end of statement [expected=column type, position=19]
            26 | ALTER TABLE t ADD COLUMN a | unexpected end of statement [expected=column type, position=26]
            19 | ALTER TABLE t DROP x | unexpected token [expected=PARTITION or COLUMN, found=x, position=19]
            29 | ALTER TABLE t DROP PARTITION x | unexpected token [expected=LIST, found=x, position=29]
            34 | ALTER TABLE t DROP PARTITION LIST x | unexpected token [expected=partition name, found=x, position=34]
            18 | ALTER TABLE t SET x | unexpected token [expected=TTL or COMPRESSION, found=x, position=18]
            22 | ALTER TABLE t SET TTL x | unexpected token [expected=ttl count, found=x, position=22]
            30 | ALTER TABLE t SET COMPRESSION x | unexpected token [expected=ON or OFF, found=x, position=30]
            21 | ALTER TABLE t RENAME x | unexpected token [expected=COLUMN, found=x, position=21]
            20 | ALTER TABLE t ALTER x | unexpected token [expected=COLUMN, found=x, position=20]
            29 | ALTER TABLE t ALTER COLUMN a x | unexpected token [expected=SET, found=x, position=29]
            19 | ALTER MATERIALIZED x | unexpected token [expected=VIEW, found=x, position=19]
            26 | ALTER MATERIALIZED VIEW v x | unexpected token [expected=SET, found=x, position=26]
            5 | DROP x | unexpected token [expected=TABLE, found=x, position=5]
            10 | DROP TABLE | unexpected end of statement [expected=name, position=10]
            14 | DROP TABLE IF x | unexpected token [expected=EXISTS, found=x, position=14]
            22 | DROP MATERIALIZED VIEW | unexpected end of statement [expected=name, position=22]
            25 | REFRESH MATERIALIZED VIEW | unexpected end of statement [expected=name, position=25]
            5 | SHOW x | unexpected token [expected=TABLES, COLUMNS, CREATE, PARTITIONS, WAL or STORAGE, found=x, \
            position=5]
            13 | SHOW STORAGE x | unexpected token [expected=end of statement, found=x, position=13]
            14 | SHOW WAL FROM 1 | unexpected token [expected=name, found=1, position=14]
            13 | SHOW COLUMNS x | unexpected token [expected=FROM, found=x, position=13]
            16 | SHOW PARTITIONS x | unexpected token [expected=FROM, found=x, position=16]
            12 | SHOW CREATE x | unexpected token [expected=TABLE, found=x, position=12]
            7 | INSERT x | unexpected token [expected=INTO, found=x, position=7]
            21 | INSERT INTO t VALUES 1 | unexpected token [expected='(', found=1, position=21]
            23 | INSERT INTO t VALUES (1 | unexpected end of statement [expected=')', position=23]
            17 | INSERT INTO t (a b) VALUES (1) | unexpected token [expected=')', found=b, position=17]
            8 | UPDATE t | unexpected end of statement [expected=SET, position=8]
            14 | UPDATE t SET a | unexpected end of statement [expected='=', position=14]
            19 | UPDATE t SET a = 1 x | unexpected token [expected=end of statement, found=x, position=19]
            7 | DELETE x | unexpected token [expected=FROM, found=x, position=7]
            12 | DELETE FROM 1 | unexpected token [expected=name, found=1, position=12]
            9 | TRUNCATE x | unexpected token [expected=TABLE, found=x, position=9]
            19 | BACKUP DATABASE TO x | unexpected token [expected=folder, found=x, position=19]
            13 | BACKUP TABLE t TO 1 | unexpected token [expected=end of statement, found=t, position=13]
            17 | SELECT json_any(a) | unexpected token [expected=',', found=), position=17]
            19 | SELECT json_any(a, 1) | unexpected token [expected=JSON lambda parameter, found=1, position=19]
            20 | SELECT json_any(a, x) | unexpected token [expected='=>', found=), position=20]
            24 | SELECT json_any(a, x => ) | unexpected token [expected=JSON lambda value, found=), position=24]
            30 | SELECT json_any(a, x => x.b = ) | unexpected token [expected=JSON lambda value, found=), position=30]
            25 | SELECT json_any(a, x => x.1) | unexpected token [expected=')', found=.1, position=25]
            27 | SELECT json_any(a, x => x. = 1) | unexpected token [expected=JSON member name, found==, position=27]
            26 | SELECT json_any(a, x => x[b] = 1) | unexpected token [expected=JSON array index or quoted member \
            name, found=b, position=26]
            26 | SELECT json_any(a, x => x[99999999999999999999] = 1) | invalid JSON array index \
            [index=99999999999999999999]
            26 | SELECT json_any(a, x => x[1.5] = 1) | invalid JSON array index [index=1.5]
            26 | SELECT json_any(a, x => x > true) | JSON ordering operator requires a number or string [operator=>]
            29 | SELECT json_any(a, x => true > x) | JSON ordering operator requires a number or string [operator=>]
            31 | SELECT json_any(a, x => x like 1) | unexpected token [expected=LIKE pattern, found=1, position=31]
            31 | SELECT json_any(a, x => x like 'a\\') | LIKE pattern must not end with escape character [pattern=a\\]
            29 | SELECT json_any(a, x => x in 1) | unexpected token [expected='(', found=1, position=29]
            32 | SELECT json_any(a, x => x in (1) | unexpected end of statement [expected=')', position=32]
            27 | SELECT json_any(a, x => !x = 1) | use !(...) to negate a comparison [position=27]
            27 | SELECT json_any(a, x => !x > true) | use !(...) to negate a comparison [position=27]
            32 | SELECT json_any(a, x => (x = 1) > true) | JSON ordering operator requires a number or string \
            [operator=>]
            34 | SELECT json_any(a, x => (x = 1) = b) | unexpected token [expected=JSON scalar literal, found=b, \
            position=34]
            35 | SELECT json_any(a, x => (x = 1) = -b) | unexpected token [expected=JSON numeric literal, found=b, \
            position=35]
            35 | SELECT json_any(a, x => (x = 1) = (b)) | unexpected token [expected=JSON numeric literal, found=b, \
            position=35]
            33 | SELECT json_any(a, x => json_any(1, y => y = 1)) | cannot test a JSON lambda array that is no path \
            or column [position=33]
            24 | SELECT json_any(a, x => * = 1) | unexpected token [expected=JSON lambda value, found=*, position=24]
            32 | SELECT json_any(a, x => (x = 1) > 'a') | JSON ordering operator requires a number or string \
            [operator=>]
            33 | SELECT json_any(a, x => b = 1 && t.* = 1) | cannot use * in a JSON lambda
            24 | SELECT json_any(a, x => t.* = 1) | cannot use * in a JSON lambda
            29 | SELECT json_any(a, x => x = 1 | unexpected end of statement [expected=')', position=29]
            26 | SELECT json_any(a, x => (x | unexpected end of statement [expected=')', position=26]
            17 | SELECT a NOT LIKE | unexpected end of statement [expected=expression, position=17]
            13 | SELECT a LIKE | unexpected end of statement [expected=expression, position=13]
            9 | SELECT 1;; | unexpected token [expected=end of statement, found=;, position=9]
            15 | SELECT DISTINCT | unexpected end of statement [expected=expression, position=15]
            10 | SELECT a[1 | unexpected end of statement [expected=':', position=10]
            11 | SELECT a[1: | unexpected end of statement [expected=expression, position=11]
            11 | SELECT a.b. | unexpected end of statement [expected=name, position=11]
            22 | SELECT date_trunc('a',) | unexpected token [expected=expression, found=), position=22]
            17 | SELECT extract(x y) | unexpected token [expected=')', found=y, position=17]
            14 | SELECT count(* | unexpected end of statement [expected=')', position=14]
            21 | SELECT count(DISTINCT | unexpected end of statement [expected=expression, position=21]
            10 | SELECT NOT | unexpected end of statement [expected=expression, position=10]
            0 | `` | unexpected end of statement [expected=SELECT, position=0]
            14 | SELECT case 1 end | unexpected token [expected=WHEN, found=end, position=14]
            30 | CREATE TABLE t (a JSON SCHEMA([1])) | unexpected token [expected=JSON schema object, found=[1], \
            position=30]
            30 | CREATE TABLE t (a JSON SCHEMA(1)) | unexpected token [expected=JSON schema object, found=1, \
            position=30]
            59 | CREATE TABLE t (a JSON SCHEMA({"type":"object"}) GENERATED ALWAYS AS (b) STORED) | cannot give a \
            generated column a JSON schema [column=a]
            7 | SELECT 1e5L | invalid number [number=1e5L, position=7]
            12 | SELECT JSON:1x | invalid JSON literal [position=12]
            12 | SELECT JSON: | invalid JSON literal [position=12]
            12 | SELECT JSON:tru | invalid JSON literal [position=12]
            7 | SELECT [1, 2 | invalid JSON literal [position=7]
            10 | SELECT a; SELECT b | unexpected token [expected=end of statement, found=SELECT, position=10]
            19 | DELETE FROM t WHERE | unexpected end of statement [expected=expression, position=19]
            26 | SELECT * FROM t SAMPLE BY 1.5 h | expected an integer [found=1.5, position=26]
            12 | SELECT json: | invalid JSON literal [position=12]
            13 | SELECT json: nope | invalid JSON literal [position=13]
            7 | SELECT . | unexpected token [expected=expression, found=., position=7]
            37 | CREATE MATERIALIZED VIEW v AS SELECT $ | unexpected character [char=$, position=37]
            24 | CREATE VIEW v AS SELECT $1 | unexpected character [char=$, position=24]
            32 | SELECT json_filter([1], x => x[1:2] = 1) | unexpected character [char=:, position=32]
            29 | SELECT json_filter([1], x => foo(x) = 1) | unexpected token [expected=JSON lambda value, found=foo, \
            position=29]
            40 | SELECT json_filter([1], x => json_any (x) = 1) | unexpected token [expected=',', found=), position=40]
            31 | SELECT json_filter([1], x => x not 1) | unexpected token [expected=')', found=not, position=31]
            36 | SELECT json_filter([1], x => x like (null x)) | unexpected token [expected=LIKE pattern, found=(, \
            position=36]
            32 | SELECT json_filter([1], x => (x 'a') = 1) | unexpected token [expected=')', found=a, position=32]
            36 | SELECT json_filter([1], x => x > (1 1)) | unexpected token [expected=')', found=1, position=36]
            33 | SELECT json_filter([1], x => x = * ) | unexpected token [expected=JSON lambda value, found=*, \
            position=33]
            33 | SELECT a[json_filter([1], x => x : 1)] | unexpected character [char=:, position=33]
            7 | SELECT $x | unexpected character [char=$, position=7]
            """)
    void aRefusedStatementSaysWhatAndWhere(final int position, final String sql, final String message) {
        assertThatThrownBy(() -> Parser.parse(sql)).isInstanceOfSatisfying(CdbException.class, refused -> {
            assertThat(refused).hasMessage(message);
            assertThat(refused.position()).isEqualTo(position);
        });
    }

    /// A number with letters after its `L` is refused where the letters start when a parameter's value ends there, and
    /// at its own start when no parameter does.
    @ParameterizedTest
    @CsvSource({"9, 9", "11, 7", "-1, 7"})
    void aNumberAfterAParameterIsRefusedAtItsEnd(final int parameterEnd, final int position) {
        assertThatThrownBy(() -> ScopedValue.where(Parser.DESCRIBE_PARAMETER_END, _ -> parameterEnd)
                .call(() -> Parser.parse("SELECT 12Lx"))).isInstanceOfSatisfying(CdbException.class, refused -> {
                    assertThat(refused).hasMessage("invalid number [number=12Lx, position=" + position + ']');
                    assertThat(refused.position()).isEqualTo(position);
                });
    }
}
