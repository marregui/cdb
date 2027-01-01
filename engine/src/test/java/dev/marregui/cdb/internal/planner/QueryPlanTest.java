package dev.marregui.cdb.internal.planner;

import java.util.List;
import java.util.Locale;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.vector.Field;

import static dev.marregui.cdb.internal.planner.TimeOrderPlanTest.assertPlans;
import static org.assertj.core.api.Assertions.assertThat;

/// What a query, a literal and a change of rows are planned as.
class QueryPlanTest {

    /// The outputs of a grouped query are its keys and aggregates, each computed once, in the order and under the
    /// names it selects them.
    @Test
    void groupedOutputs() {
        assertPlans("""
                SELECT sym AS s, qty AS q FROM trades GROUP BY S, qty
                Aggregate keys=[s:SYMBOL=$1, q:LONG=$3] aggs=[]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT sym, sym, sum(qty) AS q, sum(qty) AS r FROM trades GROUP BY sym, sym
                Project [sym:SYMBOL=$0, sym_2:SYMBOL=$0, q:LONG=$1, r:LONG=$1]
                  Aggregate keys=[sym:SYMBOL=$1] aggs=[sum(qty):LONG=sum($3)]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT sum(qty) AS q, sym FROM trades GROUP BY 2
                Project [q:LONG=$1, sym:SYMBOL=$0]
                  Aggregate keys=[sym:SYMBOL=$1] aggs=[sum(qty):LONG=sum($3)]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT a.sym AS s, count() AS n FROM trades a GROUP BY a.sym ORDER BY a.sym
                Sort [$0]
                  Aggregate keys=[s:SYMBOL=$1] aggs=[n:LONG=count()]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT qty + 1 AS k, count() AS n FROM trades GROUP BY qty + 1 ORDER BY qty + 1
                Sort [$0]
                  Aggregate keys=[k:LONG=+($3, 1)] aggs=[n:LONG=count()]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT sym FROM trades GROUP BY sym ORDER BY sum(qty) + 1
                Project [sym:SYMBOL=$0]
                  Sort [$1]
                    Project [sym:SYMBOL=$0, $order0:LONG=+($1, 1)]
                      Aggregate keys=[sym:SYMBOL=$1] aggs=[sum(qty):LONG=sum($3)]
                        Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT CASE sym WHEN 'a' THEN sum(qty) WHEN 'b' THEN 0 END AS c FROM trades GROUP BY sym
                Project [c:LONG=case(=($0, 'a'), $1, =($0, 'b'), 0)]
                  Aggregate keys=[sym:SYMBOL=$1] aggs=[sum(qty):LONG=sum($3)]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT CASE WHEN sum(qty) > 1 THEN 1 ELSE max(qty) END AS c FROM trades
                Project [c:LONG=case(>($0, 1), 1, $1)]
                  Aggregate keys=[] aggs=[sum(qty):LONG=sum($3), max(qty):LONG=max($3)]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT sum(qty) BETWEEN 1 AND 2 AS b, max(sym) IS NULL AS i, max(sym) LIKE 'a%' AS l, sum(qty) IN \
                (1, 2) AS n FROM trades
                Project [b:BOOLEAN=between($0, 1, 2), i:BOOLEAN=is_null($1), l:BOOLEAN=like($1, 'a%'), \
                n:BOOLEAN=in($0, 1, 2)]
                  Aggregate keys=[] aggs=[sum(qty):LONG=sum($3), max(sym):VARCHAR=max($1)]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT (SELECT sum(pos) FROM json_each('[1]')) AS s, count() AS n FROM trades
                Project [s:LONG=each_query($0 of [sum($1)] from json_each('[1]')), n:LONG=$0]
                  Aggregate keys=[] aggs=[count():LONG=count()]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT (SELECT sum(pos) FROM json_each(doc)) AS s, count() AS n FROM kinds
                Aggregate keys=[s:LONG=each_query($0 of [sum($2)] from json_each($1), $2)] aggs=[n:LONG=count()]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT row_number() OVER (ORDER BY ts) AS r, row_number() OVER (ORDER BY ts) AS s FROM trades
                Project [r:LONG=$4, s:LONG=$4]
                  Window [row_number():LONG=row_number() over(partition=[] order=[$0])]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// A literal takes the type of what it meets, and a NULL that of the other branches; a text that is no JSON is a
    /// JSON string.
    @Test
    void literals() {
        assertPlans("""
                SELECT CASE WHEN qty > 1 THEN NULL ELSE 2 END AS a, CASE WHEN qty > 1 THEN NULL END AS b, CASE 1 \
                WHEN qty THEN 2 END AS c FROM trades
                Project [a:LONG=case(>($3, 1), NULL:LONG, 2), b:VARCHAR=case(>($3, 1), NULL:VARCHAR), \
                c:LONG=case(=(1, $3), 2)]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT -(1.5) AS a, -(2) AS b, -price AS c, NOT (qty > 1) AS d FROM trades
                Project [a:DOUBLE=-1.5, b:LONG=-2, c:DOUBLE=neg($2), d:BOOLEAN=not(>($3, 1))]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT * FROM kinds WHERE ns IN ('0001-01-01')
                Filter false
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT * FROM kinds WHERE ns IN ('0001-01-01', '2026-11-15')
                Scan kinds [0, 1, 2, 3, 4, 5, 6] [2026-11-15T00:00:00.000000000Z, 2026-11-16T00:00:00.000000000Z)

                SELECT * FROM kinds WHERE ns IN ('2026-11-15', 1)
                Filter in($0, 1794700800000000000, 1)
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT ts IN (1, 2) AS a, NULL IN ('a') AS b, coalesce(NULL, NULL) AS c FROM trades
                Project [a:BOOLEAN=in($0, 1, 2), b:BOOLEAN=in(NULL:VARCHAR, 'a'), c:VARCHAR=coalesce(NULL:VARCHAR, \
                NULL:VARCHAR)]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT doc = NULL AS a, doc = NULL::VARCHAR AS b, doc = '[x' AS c, doc = 'x' AS d, doc = n AS e FROM \
                kinds
                Project [a:BOOLEAN==($2, NULL:JSON), b:BOOLEAN==($2, NULL:JSON), c:BOOLEAN==($2, '"[x"'), \
                d:BOOLEAN==($2, '"x"'), e:BOOLEAN==($2, json_scalar($6))]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT datediff('h', ns, '2026-11-15') AS a, datediff('h', '2026-11-15', ns) AS b, datediff('h', \
                NULL, ns) AS c, datediff('h', at, '2026-11-15') AS d, datediff('h', NULL, at) AS e FROM kinds
                Project [a:LONG=datediff('h', $0, 1794700800000000000), b:LONG=datediff('h', 1794700800000000000, \
                $0), c:LONG=datediff('h', NULL:TIMESTAMP_NS, $0), d:LONG=datediff('h', $1, 2026-11-15T00:00:00Z), \
                e:LONG=datediff('h', NULL:TIMESTAMP, $1)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT to_str('2026-11-15', 'yyyy') AS a, hour(NULL) AS b, hour('2026-11-15') AS c FROM trades
                Project [a:VARCHAR=to_str(2026-11-15T00:00:00Z, 'yyyy'), b:LONG=hour(NULL:TIMESTAMP), \
                c:LONG=hour(2026-11-15T00:00:00Z)]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT n = '1_0' AS a, n = '12L' AS b, n = '-12l' AS c FROM kinds
                Project [a:BOOLEAN==($6, 10), b:BOOLEAN==($6, 12), c:BOOLEAN==($6, -12)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT n = NULL::VARCHAR AS a FROM kinds
                Project [a:BOOLEAN==($6, NULL:LONG)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT id = '11111111-1111-1111-1111-111111111111' AS a, id = NULL::VARCHAR AS b FROM kinds
                Project [a:BOOLEAN==($5, 11111111-1111-1111-1111-111111111111), b:BOOLEAN==($5, NULL:UUID)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)
                """);
    }

    /// A join, a set operation, a named query, a catalog table and a query without a table.
    @Test
    void sources() {
        assertPlans("""
                SELECT * FROM kinds a JOIN kinds b ON a.arr = a.arr
                Join inner on =($3, $3)
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT * FROM kinds a JOIN kinds b ON a.arr = ARRAY[1.0]
                Join inner on =($3, array literal(1.0))
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT * FROM kinds a JOIN kinds b ON a.arr + b.arr = a.arr
                Join inner on =(+($3, $10), $3)
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT * FROM trades a JOIN kinds b ON a.qty = b.doc AND a.price > 1
                Join inner on and(=(json_scalar($3), $6), >($2, 1))
                  Scan trades [0, 1, 2, 3] [-inf, +inf)
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                WITH a AS (SELECT * FROM trades WHERE qty > 1) SELECT x.qty FROM a x JOIN a y ON x.qty = y.qty
                Project [qty:LONG=$3]
                  Join inner on =($3, $7)
                    Filter >($3, 1)
                      Scan trades [0, 1, 2, 3] [-inf, +inf) terms [$3 > 1]
                    Filter >($3, 1)
                      Scan trades [0, 1, 2, 3] [-inf, +inf) terms [$3 > 1]

                SELECT qty FROM trades UNION ALL SELECT price FROM trades ORDER BY 1
                Sort [$0]
                  SetOp union all
                    Project [qty:DOUBLE=cast($0)::DOUBLE]
                      Project [qty:LONG=$3]
                        Scan trades [0, 1, 2, 3] [-inf, +inf)
                    Project [price:DOUBLE=$2]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT c.column_name FROM information_schema.columns c WHERE c.table_name = 'x'
                Project [column_name:VARCHAR=$3]
                  Filter =($2, 'x')
                    Source information_schema.columns[]

                SELECT columns.column_name FROM information_schema.columns
                Project [column_name:VARCHAR=$3]
                  Source information_schema.columns[]

                SELECT 1 AS a WHERE true
                Project [a:LONG=1]
                  Filter true
                    Source one_row[]

                SELECT qty FROM trades WHERE qty NOT IN (SELECT n FROM kinds LIMIT 3)
                Project [qty:LONG=$3]
                  Filter not(in_query($3, subquery))
                    Subquery
                      Limit 0, 3
                        Project [n:LONG=$6]
                          Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT (SELECT sum(e.pos) FROM json_each(doc) e JOIN json_each(e.value) f ON f.pos > n) AS a FROM \
                kinds
                Project [a:LONG=each_query($0 of [sum($3)] from json_each($1) json_each($5) filter >($6, $2), $2, $6)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT (SELECT sum(e.pos) FROM json_each(doc) e LEFT JOIN json_each(e.value) f ON true) AS a FROM \
                kinds
                Project [a:LONG=each_query($0 of [sum($2)] from json_each($1) left json_each($4), $2)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT (SELECT count(*) + n FROM json_each(doc) WHERE pos > n) AS a FROM kinds
                Project [a:LONG=each_query(+($0, $2) of [count()] from json_each($1) filter >($3, $2), $2, $6)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)
                """);
    }

    /// A changed value is converted to its column's type where no value is lost; a text is checked as JSON or UUID
    /// when it is written.
    @Test
    void changes() {
        assertPlans("""
                INSERT INTO trades (ts, price) VALUES ('2026-11-15', 1)
                Insert trades [0, 2]
                  Project [ts:TIMESTAMP=2026-11-15T00:00:00Z, price:DOUBLE=cast(1)::DOUBLE]
                    Source one_row[]

                INSERT INTO trades SELECT ts, sym, qty, qty FROM trades
                Insert trades [0, 1, 2, 3]
                  Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1, price:DOUBLE=cast($2)::DOUBLE, qty:LONG=$3]
                    Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1, qty:LONG=$3, qty_2:LONG=$3]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                INSERT INTO trades (ts, qty) SELECT ns, 1 FROM kinds
                Insert trades [0, 3]
                  Project [ts:TIMESTAMP=cast($0)::TIMESTAMP, qty:LONG=$1]
                    Project [ns:TIMESTAMP_NS=$0, 1:LONG=1]
                      Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                INSERT INTO kinds (ns, arr) VALUES ('2026-11-15', ARRAY[1, 2])
                Insert kinds [0, 3]
                  Project [ns:TIMESTAMP_NS=1794700800000000000, arr:DOUBLE[]=cast(array literal(1, 2))::DOUBLE[]]
                    Source one_row[]

                INSERT INTO kinds (ns, at) VALUES (5, 5)
                Insert kinds [0, 1]
                  Project [ns:TIMESTAMP_NS=cast(5)::TIMESTAMP_NS, at:TIMESTAMP=cast(5)::TIMESTAMP]
                    Source one_row[]

                INSERT INTO kinds (ns, doc) SELECT ts, sym FROM trades
                Insert kinds [0, 2]
                  Project [ns:TIMESTAMP_NS=cast($0)::TIMESTAMP_NS, doc:JSON=$1]
                    Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                INSERT INTO kinds (ns, id) SELECT ts, sym FROM trades
                Insert kinds [0, 5]
                  Project [ns:TIMESTAMP_NS=cast($0)::TIMESTAMP_NS, id:SYMBOL=$1]
                    Project [ts:TIMESTAMP=$0, sym:SYMBOL=$1]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                INSERT INTO trades (ts, sym) SELECT NULL, NULL FROM trades
                Insert trades [0, 1]
                  Project [ts:TIMESTAMP=cast($0)::TIMESTAMP, sym:SYMBOL=cast($1)::SYMBOL]
                    Project [NULL:VARCHAR=NULL:VARCHAR, NULL_2:VARCHAR=NULL:VARCHAR]
                      Scan trades [0, 1, 2, 3] [-inf, +inf)

                UPDATE trades SET price = qty, sym = NULL WHERE qty = 1
                Update trades set $2=cast($3)::DOUBLE, $1=NULL:SYMBOL where =($3, 1)
                """);
    }

    /// A NULL, a text or an array beside a typed value takes the type of that value, or is compared as what it is.
    @Test
    void aConstantTakesTheTypeBesideIt() {
        assertPlans("""
                UPDATE kinds SET arr = ARRAY[1, 2]
                Update kinds set $3=cast(array literal(1, 2))::DOUBLE[]

                SELECT array_sum(NULL) AS s FROM trades
                Project [s:DOUBLE=array_sum(NULL:DOUBLE[])]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT doc = NULL AS a, doc IN (NULL, '1') AS b FROM kinds
                Project [a:BOOLEAN==($2, NULL:JSON), b:BOOLEAN=in($2, NULL:JSON, '"1"')]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT NULL = arr AS a, bin = NULL AS b FROM kinds
                Project [a:BOOLEAN==(NULL:DOUBLE[], $3), b:BOOLEAN==($4, NULL:BINARY)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT id IN (NULL, 'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11') AS b FROM kinds
                Project [b:BOOLEAN=in($5, NULL:UUID, a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT price IN ('1.5', NULL::double) AS a, datediff('s', NULL::timestamp_ns, ts) AS b FROM trades
                Project [a:BOOLEAN=in($2, 1.5, NULL:DOUBLE), b:LONG=datediff('s', NULL:TIMESTAMP_NS, $0)]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT json_contains(doc, NULL) AS a, NULL = NULL AS b FROM kinds
                Project [a:BOOLEAN=json_contains($2, NULL:JSON), b:BOOLEAN==(NULL:VARCHAR, NULL:VARCHAR)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT price IN ('1.5') AS a, price NOT IN ('1.5') AS b FROM trades
                Project [a:BOOLEAN=in($2, 1.5), b:BOOLEAN=not_in($2, 1.5)]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT n = NULL::varchar AS a, n = NULL::json AS b FROM kinds
                Project [a:BOOLEAN==($6, NULL:LONG), b:BOOLEAN==(json_scalar($6), NULL:JSON)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT ns = NULL AS a, ns = NULL::long AS b, ns = 5 AS c FROM kinds
                Project [a:BOOLEAN==($0, NULL:TIMESTAMP_NS), b:BOOLEAN==($0, NULL:LONG), c:BOOLEAN==($0, 5)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT ts = NULL::varchar AS a, ts = NULL::long AS b, ts = 5 AS c FROM trades
                Project [a:BOOLEAN==($0, NULL:TIMESTAMP), b:BOOLEAN==($0, NULL:LONG), c:BOOLEAN==($0, 5)]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT date_trunc('hour', NULL::varchar) AS b FROM kinds
                Project [b:TIMESTAMP=date_trunc('hour', NULL:TIMESTAMP)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)

                SELECT '1.5' IN (price) AS a, '1.5' NOT IN (price) AS b FROM trades
                Project [a:BOOLEAN=in(1.5, $2), b:BOOLEAN=not_in(1.5, $2)]
                  Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// A scalar subquery over a constant document is no key of a grouped query, and its aggregate may stand in a call.
    @Test
    void scalarSubqueriesBesideAggregates() {
        assertPlans("""
                SELECT (SELECT sum(pos) FROM json_each('[1]')) AS x, count() AS n FROM trades
                Project [x:LONG=each_query($0 of [sum($1)] from json_each('[1]')), n:LONG=$0]
                  Aggregate keys=[] aggs=[count():LONG=count()]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)

                SELECT (SELECT abs(sum(pos)) FROM json_each(doc)) AS x FROM kinds
                Project [x:LONG=each_query(abs($0) of [sum($2)] from json_each($1), $2)]
                  Scan kinds [0, 1, 2, 3, 4, 5, 6] [-inf, +inf)
                """);
    }

    /// A WITH query read under two names, its own and that of a WITH query that only passes its rows on, is shared
    /// under one of them, the same whichever is written first.
    @Test
    void aWithQueryUnderTwoNamesIsSharedOnce() {
        assertPlans("""
                WITH a AS (SELECT DISTINCT qty FROM trades), b AS (SELECT * FROM a) \
                SELECT count() AS n FROM a p CROSS JOIN b q CROSS JOIN b r
                Aggregate keys=[] aggs=[n:LONG=count()]
                  Join cross
                    Join cross
                      Shared a
                        Distinct
                          Project [qty:LONG=$3]
                            Scan trades [0, 1, 2, 3] [-inf, +inf)
                      Shared a
                        Distinct
                          Project [qty:LONG=$3]
                            Scan trades [0, 1, 2, 3] [-inf, +inf)
                    Shared a
                      Distinct
                        Project [qty:LONG=$3]
                          Scan trades [0, 1, 2, 3] [-inf, +inf)

                WITH b AS (SELECT DISTINCT qty FROM trades), a AS (SELECT * FROM b) \
                SELECT count() AS n FROM a p CROSS JOIN b q CROSS JOIN b r
                Aggregate keys=[] aggs=[n:LONG=count()]
                  Join cross
                    Join cross
                      Shared a
                        Distinct
                          Project [qty:LONG=$3]
                            Scan trades [0, 1, 2, 3] [-inf, +inf)
                      Shared a
                        Distinct
                          Project [qty:LONG=$3]
                            Scan trades [0, 1, 2, 3] [-inf, +inf)
                    Shared a
                      Distinct
                        Project [qty:LONG=$3]
                          Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// A table function named by an alias and a window function without arguments are read like any other.
    @Test
    void anAliasedSourceAndACountOverAWindow() {
        assertPlans("""
                SELECT s.x FROM long_sequence(3) s
                Source long_sequence[3]

                SELECT count(*) OVER () AS n FROM trades
                Project [n:LONG=$4]
                  Window [count():LONG=count() over(partition=[] order=[])]
                    Scan trades [0, 1, 2, 3] [-inf, +inf)
                """);
    }

    /// The values of an INSERT that is only described are not known yet, so its REPLACE condition names no range and is
    /// not refused for that.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            INSERT INTO trades REPLACE WHERE qty > 1 SELECT * FROM trades | Insert trades [0, 1, 2, 3] replacing
            INSERT INTO kinds REPLACE WHERE n > 1 SELECT * FROM kinds | Insert kinds [0, 1, 2, 3, 4, 5, 6] replacing
            """)
    void aDescribedReplaceNamesNoRange(final String sql, final String first) {
        assertThat(ScopedValue.where(Parser.DESCRIBE_PARAMETER_END, _ -> -1).call(() -> PlanText.of(Planner.plan(
                Parser.parse(sql), name -> QueryRefusalTest.TABLES.get(name), QueryRefusalTest.NOW)))
                .lines().findFirst()).hasValueSatisfying(line -> assertThat(line.strip()).isEqualTo(first));
    }

    /// A statement that changes the database answers no rows, so it is described without fields and without a look at
    /// its tables, which need not exist yet.
    @ParameterizedTest
    @ValueSource(strings = {
            "CREATE TABLE gone (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY",
            "UPDATE gone SET n = 1",
            "INSERT INTO gone VALUES (1)",
            "ALTER TABLE gone SET TTL 2 DAYS",
            "DROP TABLE gone",
            "TRUNCATE TABLE gone",
            "ALTER TABLE gone DROP PARTITION LIST '2026-10'",
            "ALTER TABLE gone DROP COLUMN n",
            "ALTER TABLE gone RENAME COLUMN n TO m",
            "DELETE FROM gone",
            "BACKUP DATABASE TO 'nightly'",
            "CREATE MATERIALIZED VIEW v AS SELECT ts FROM gone",
            "DROP MATERIALIZED VIEW v",
            "REFRESH MATERIALIZED VIEW v"
    })
    void aChangeIsDescribedWithoutFields(final String sql) {
        assertThat(describe(sql)).isEmpty();
    }

    /// A query is described by the columns it answers, an `EXPLAIN` by those of its text.
    @Test
    void aQueryIsDescribedByItsColumns() {
        assertThat(describe("SELECT qty AS q, sym FROM trades")).extracting(Field::name).containsExactly("q", "sym");
        final List<Field> explained = describe("EXPLAIN SELECT qty FROM trades");
        assertThat(explained).hasSize(1);
        assertThat(ScopedValue.where(Parser.DESCRIBE_PARAMETER_END, _ -> -1)
                .call(() -> describe("EXPLAIN SELECT qty FROM trades"))).isEqualTo(explained);
        assertThat(ScopedValue.where(Parser.DESCRIBE_PARAMETER_END, _ -> -1)
                .call(() -> describe("SHOW TABLES"))).isEqualTo(describe("SHOW TABLES"));
    }

    private static List<Field> describe(final String sql) {
        return Planner.describe(Parser.parse(sql),
                name -> QueryRefusalTest.TABLES.get(name.toLowerCase(Locale.ROOT)), QueryRefusalTest.NOW);
    }
}
