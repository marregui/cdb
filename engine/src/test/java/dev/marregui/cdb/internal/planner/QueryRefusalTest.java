package dev.marregui.cdb.internal.planner;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.plan.PlanText;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.schema.ColumnDef;
import dev.marregui.cdb.internal.store.schema.PartitionBy;
import dev.marregui.cdb.internal.store.schema.TableDef;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// What the planner refuses in a statement, with the whole message and the word of the statement it points at. A `^` in
/// a statement stands before that word and is taken out; a statement without one is refused with no position.
class QueryRefusalTest {

    static final long NOW = Times.parse("2026-11-19T12:00:00", 0);

    static final Map<String, TableDef> TABLES = Map.of(
            "trades", new TableDef("trades", List.of(
                    new ColumnDef("ts", CdbType.TIMESTAMP),
                    new ColumnDef("sym", CdbType.SYMBOL),
                    new ColumnDef("price", CdbType.DOUBLE),
                    new ColumnDef("qty", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0),
            "kinds", new TableDef("kinds", List.of(
                    new ColumnDef("ns", CdbType.TIMESTAMP_NS),
                    new ColumnDef("at", CdbType.TIMESTAMP),
                    new ColumnDef("doc", CdbType.JSON),
                    new ColumnDef("arr", CdbType.DOUBLE_ARRAY),
                    new ColumnDef("bin", CdbType.BINARY),
                    new ColumnDef("id", CdbType.UUID),
                    new ColumnDef("n", CdbType.LONG)), 0, PartitionBy.DAY, List.of(), 0),
            "plain", new TableDef("plain", List.of(
                    new ColumnDef("ts", CdbType.TIMESTAMP),
                    new ColumnDef("qty", CdbType.LONG)), -1, PartitionBy.NONE, List.of(), 0)
    );

    /// A function that does not exist is named, at its place, whatever column it reads, as PostgreSQL looks a function
    /// up before it checks the grouping; a known function of such a column is refused for the column, and so is a query
    /// whose column stands in an item before the function.
    @ParameterizedTest
    @MethodSource("groupedRows")
    void aGroupedQueryNamesTheUnknownFunction(final String sql, final String message) {
        assertRefused(sql, message);
    }

    /// A constant written as JSON is read as an array before it is known to be JSON: one with an empty element is
    /// refused at the cast.
    @ParameterizedTest
    @ValueSource(strings = {"[1,]", "[,]", "[,1]", "[1,,2]"})
    void aJsonConstantWithAnEmptyElementIsNoArray(final String text) {
        assertRefused("SELECT ^'" + text + "'::JSON::LONG[]", "cannot read text as LONG[] [text=" + text + ']');
        assertRefused("SELECT ^'" + text + "'::JSON::DOUBLE[]", "cannot read text as DOUBLE[] [text=" + text + ']');
    }

    private static Stream<Arguments> groupedRows() {
        final String unknown = "cannot type unknown function [function=foo, args=[DOUBLE]]";
        final String outside = "cannot select column outside GROUP BY [column=price]";
        return Stream.of(
                Arguments.of("SELECT ^foo(price) FROM trades", unknown),
                Arguments.of("SELECT ^foo(price) FROM trades GROUP BY sym", unknown),
                Arguments.of("SELECT sym, 1 + abs(^foo(price)) FROM trades GROUP BY sym", unknown),
                Arguments.of("SELECT sym, count() FROM trades GROUP BY sym HAVING ^foo(price) > 1", unknown),
                Arguments.of("SELECT sym, count() FROM trades GROUP BY sym ORDER BY ^foo(price)", unknown),
                Arguments.of("SELECT ^foo(price, sum(qty)) FROM trades GROUP BY sym",
                        "cannot type unknown function [function=foo, args=[DOUBLE, LONG]]"),
                Arguments.of("SELECT ts, ^foo(price) FROM trades SAMPLE BY 1h", unknown),
                Arguments.of("SELECT ^price, foo(price) FROM trades GROUP BY sym", outside),
                Arguments.of("SELECT abs(^price) FROM trades GROUP BY sym", outside),
                Arguments.of("SELECT ^price, abs(price) FROM trades GROUP BY sym", outside),
                Arguments.of("SELECT sym FROM trades GROUP BY sym HAVING ^price > 1", outside),
                Arguments.of("SELECT sym FROM trades GROUP BY sym ORDER BY ^price", outside)
        );
    }

    /// A column that does not exist is refused for that, as in the same query without grouping, and not for standing
    /// outside the `GROUP BY`.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT ^gone FROM trades",
            "SELECT ^gone FROM trades GROUP BY sym",
            "SELECT sym, 1 + abs(^gone) FROM trades GROUP BY sym",
            "SELECT ^gone, sum(qty) FROM trades SAMPLE BY 1h",
            "SELECT sym FROM trades GROUP BY sym HAVING ^gone > 1",
            "SELECT count() AS gone FROM trades HAVING ^gone > 1",
            "SELECT sym FROM trades GROUP BY sym ORDER BY ^gone",
            "SELECT ts, sym, sum(qty) AS q FROM trades SAMPLE BY 1h ORDER BY ^gone",
            "SELECT qty + 1 AS n FROM trades ORDER BY ^gone"
    })
    void aGroupedQueryNamesTheUnknownColumn(final String sql) {
        assertRefused(sql, "cannot find column [column=gone]");
    }

    /// An expression that has no type, no place or no meaning where it stands.
    @ParameterizedTest
    @MethodSource("expressionRows")
    void anExpressionIsRefused(final String sql, final String message) {
        assertRefused(sql, message);
    }

    private static Stream<Arguments> expressionRows() {
        return Stream.of(
                Arguments.of("SELECT * FROM ^(SELECT * FROM trades a CROSS JOIN json_each('[1]' COLUMNS (at TIMESTAMP))"
                        + " e) TIMESTAMP(at) a ASOF JOIN trades b",
                        "ASOF input requires an ascending designated timestamp [side=left]"),
                Arguments.of("SELECT ^date_trunc('day', {}) AS b FROM trades",
                        "cannot apply function to argument types [function=date_trunc, args=[VARCHAR, JSON]]"),
                Arguments.of("SELECT ^datediff('s', {}, ts::timestamp_ns) AS b FROM trades",
                        "cannot apply function to argument types"
                                + " [function=datediff, args=[VARCHAR, JSON, TIMESTAMP_NS]]"),
                Arguments.of("SELECT qty + ^* FROM trades", "cannot use * in an expression"),
                Arguments.of("SELECT ts FROM trades WHERE ^row_number() OVER (ORDER BY ts) = 1",
                        "cannot use window function here [function=row_number]"),
                Arguments.of("SELECT ts FROM trades WHERE ^sum(qty) > 1", "cannot use aggregate here [function=sum]"),
                Arguments.of("SELECT ^lag(qty) FROM trades",
                        "cannot call window function without OVER [function=lag]"),
                Arguments.of("SELECT ^abs(DISTINCT qty) FROM trades",
                        "cannot use DISTINCT outside an aggregate [function=abs]"),
                Arguments.of("SELECT ^json_any(n, x => x > 0) FROM kinds",
                        "cannot apply a JSON array function to a non-text value [function=json_any, type=LONG]"),
                Arguments.of("SELECT json_any(doc, x => x = ^at) FROM kinds",
                        "cannot use a TIMESTAMP column in a JSON lambda"),
                Arguments.of("SELECT json_any(doc, x => x = ^bin) FROM kinds",
                        "cannot use a BINARY column in a JSON lambda"),
                Arguments.of("SELECT json_schema_errors(doc, ^sym) FROM kinds CROSS JOIN trades",
                        "the schema must be a constant [function=json_schema_errors]"),
                Arguments.of("SELECT json_schema_errors(doc, ^NULL) FROM kinds",
                        "the schema must be a constant [function=json_schema_errors]"),
                Arguments.of("SELECT ^doc = arr FROM kinds",
                        "cannot compare an array with JSON; cast one of them [type=DOUBLE[]]"),
                Arguments.of("SELECT ^doc = bin FROM kinds",
                        "cannot compare a BINARY value with JSON; encode it as text [type=BINARY]"),
                Arguments.of("SELECT ^doc = ' {\"a\":1} ' FROM kinds", "cannot compare JSON with a text that holds a"
                        + " document; write it as JSON:  {\"a\":1} "),
                Arguments.of("SELECT ^id = 'x' FROM kinds", "cannot read text as UUID [text=x]"),
                Arguments.of("SELECT ^n = '-L' FROM kinds", "cannot read text as number [text=-L, type=LONG]"),
                Arguments.of("SELECT ^n = '1_' FROM kinds", "cannot read text as number [text=1_, type=LONG]"),
                Arguments.of("SELECT ^n = '1_x' FROM kinds", "cannot read text as number [text=1_x, type=LONG]"),
                Arguments.of("SELECT ^n = '1_/' FROM kinds", "cannot read text as number [text=1_/, type=LONG]"),
                Arguments.of("SELECT ^n = '1/' FROM kinds", "cannot read text as number [text=1/, type=LONG]"),
                Arguments.of("SELECT ^dateadd('h', 1) FROM trades",
                        "cannot apply function to argument types [function=dateadd, args=[VARCHAR, LONG]]"),
                Arguments.of("SELECT ^datediff('h', ts) FROM trades",
                        "cannot apply function to argument types [function=datediff, args=[VARCHAR, TIMESTAMP]]"),
                Arguments.of("SELECT ^to_str(ts) FROM trades",
                        "cannot apply function to argument types [function=to_str, args=[TIMESTAMP]]"),
                Arguments.of("SELECT ^date_trunc('hour') FROM trades",
                        "cannot apply function to argument types [function=date_trunc, args=[VARCHAR]]"),
                Arguments.of("SELECT ^json_contains(doc) FROM kinds",
                        "cannot apply function to argument types [function=json_contains, args=[JSON]]"),
                Arguments.of("SELECT ^json_schema_errors(doc) FROM kinds",
                        "cannot apply function to argument types [function=json_schema_errors, args=[JSON]]"),
                Arguments.of("SELECT CASE WHEN qty > 1 THEN ^qty IN (SELECT qty FROM plain) END FROM trades",
                        "cannot plan unsupported IN subquery"),
                Arguments.of("SELECT ts FROM trades WHERE ^ts IN (SELECT 'x' FROM plain)",
                        "cannot compare a timestamp with an IN subquery of text; cast its column to TIMESTAMP"),
                Arguments.of("SELECT ts FROM trades WHERE ^ts IN (SELECT qty FROM plain)", "cannot compare an IN"
                        + " subquery across TIMESTAMP and LONG; cast its column [operand=TIMESTAMP, column=LONG]"),
                Arguments.of("SELECT ts FROM trades WHERE ^qty IN (SELECT ts FROM plain)", "cannot compare an IN"
                        + " subquery across TIMESTAMP and LONG; cast its column [operand=LONG, column=TIMESTAMP]"),
                Arguments.of("SELECT a.sym FROM trades a JOIN trades b ON a.ts = b.ts WHERE a.qty IN"
                        + " (SELECT qty FROM plain WHERE qty > ^price)",
                        "cannot plan a correlated IN subquery [column=price]"),
                Arguments.of("SELECT ^n = '1x' FROM kinds", "cannot read text as number [text=1x, type=LONG]"),
                Arguments.of("SELECT ^n = '99999999999999999999' FROM kinds",
                        "cannot read text as number [text=99999999999999999999, type=LONG]"),
                Arguments.of("SELECT ts FROM trades WHERE ^abs(*) > 1", "cannot use aggregate here [function=abs]"),
                Arguments.of("SELECT ^-'a' AS c FROM trades",
                        "cannot apply function to argument types [function=neg, args=[VARCHAR]]"),
                Arguments.of("SELECT ^ts = '2026-11-01'::json AS b FROM trades",
                        "cannot apply function to argument types [function==, args=[TIMESTAMP, JSON]]"),
                Arguments.of("SELECT ^ns = '2026-11-01'::json AS b FROM kinds",
                        "cannot apply function to argument types [function==, args=[TIMESTAMP_NS, JSON]]"),
                Arguments.of("SELECT ^date_trunc('hour', NULL::long) AS b FROM kinds",
                        "cannot apply function to argument types [function=date_trunc, args=[VARCHAR, LONG]]")
        );
    }

    /// A clause of a SELECT that asks for what its rows cannot give.
    @ParameterizedTest
    @MethodSource("clauseRows")
    void aClauseIsRefused(final String sql, final String message) {
        assertRefused(sql, message);
    }

    private static Stream<Arguments> clauseRows() {
        final String typed = " FROM kinds CROSS JOIN json_each(doc COLUMNS(a TIMESTAMP, b LONG)) e";
        return Stream.of(
                Arguments.of("^SELECT ts FROM trades WHERE qty + 1", "cannot filter by non-boolean condition"
                        + " [type=LONG]"),
                Arguments.of("^SELECT * FROM trades LATEST ON qty PARTITION BY sym",
                        "cannot take latest on non-timestamp column [column=qty]"),
                Arguments.of("^SELECT *" + typed + " LATEST ON a PARTITION BY n", "cannot take latest on a column of"
                        + " json_each's COLUMNS; select it in a subquery first [column=a]"),
                Arguments.of("SELECT ^gone.* FROM trades", "cannot expand * of unknown table [table=gone]"),
                Arguments.of("^SELECT count() FROM plain SAMPLE BY 1h", "cannot sample without designated timestamp"),
                Arguments.of("^SELECT count() FROM trades SAMPLE BY 5n", "cannot sample by nanoseconds"
                        + " [type=TIMESTAMP]"),
                Arguments.of("SELECT sym, count() FROM trades GROUP BY ^0",
                        "cannot group by position out of range [position=0]"),
                Arguments.of("SELECT sym, count() FROM trades GROUP BY ^3",
                        "cannot group by position out of range [position=3]"),
                Arguments.of("SELECT sym FROM trades ORDER BY ^0",
                        "cannot order by position out of range [position=0]"),
                Arguments.of("SELECT sym FROM trades ORDER BY ^2",
                        "cannot order by position out of range [position=2]"),
                Arguments.of("SELECT ^abs(*) FROM trades GROUP BY sym",
                        "cannot call unknown aggregate [function=abs]"),
                Arguments.of("SELECT ^sum(sym) FROM trades",
                        "cannot apply function to argument types [function=sum, args=[SYMBOL]]"),
                Arguments.of("SELECT ^count_if(*) FROM trades",
                        "cannot call count_if without exactly one boolean argument"),
                Arguments.of("SELECT ^count_if(DISTINCT qty > 1) FROM trades",
                        "cannot call count_if without exactly one boolean argument"),
                Arguments.of("SELECT ^count_if(qty > 1, qty > 2) FROM trades",
                        "cannot call count_if without exactly one boolean argument"),
                Arguments.of("SELECT ^count_if(qty) FROM trades", "cannot count by non-boolean condition [type=LONG]"),
                Arguments.of("SELECT ^count(DISTINCT qty) OVER () FROM trades",
                        "cannot use DISTINCT in a window function [function=count]"),
                Arguments.of("SELECT ^row_number() OVER (ORDER BY qty + 1) FROM trades",
                        "cannot order window by expression [function=row_number]"),
                Arguments.of("SELECT ^foo(qty) OVER () FROM trades",
                        "cannot type unknown window function [function=foo]"),
                Arguments.of("^SELECT sum(qty), row_number() OVER () FROM trades",
                        "cannot mix window functions with aggregates"),
                Arguments.of("SELECT sym FROM trades HAVING ^qty > 1",
                        "cannot use HAVING without grouping or an aggregate"),
                Arguments.of("SELECT sym FROM trades GROUP BY sym HAVING ^sum(qty)",
                        "cannot filter by non-boolean HAVING condition [type=LONG]"),
                Arguments.of("^SELECT DISTINCT sym FROM trades ORDER BY qty",
                        "cannot order DISTINCT rows by unselected expression"),
                Arguments.of("SELECT sym FROM trades LIMIT ^qty", "cannot find column [column=qty]"),
                Arguments.of("SELECT sym FROM trades LIMIT 1.5", "cannot limit by non-constant value"),
                Arguments.of("SELECT sym FROM trades LIMIT now()", "cannot limit by non-constant value"),
                Arguments.of("SELECT sym FROM trades LIMIT '5'", "cannot limit by non-constant value"),
                Arguments.of("SELECT ^trades.gone FROM trades", "cannot find column [column=trades.gone]"),
                Arguments.of("SELECT sym FROM trades GROUP BY sym ORDER BY ^trades.gone",
                        "cannot find column [column=trades.gone]"),
                Arguments.of("SELECT sym FROM trades GROUP BY sym ORDER BY ^trades.price",
                        "cannot select column outside GROUP BY [column=trades.price]")
        );
    }

    /// A join, an ASOF join or a set operation whose sides do not fit each other.
    @ParameterizedTest
    @MethodSource("sidesRows")
    void twoSidesThatDoNotFitAreRefused(final String sql, final String message) {
        assertRefused(sql, message);
    }

    private static Stream<Arguments> sidesRows() {
        final String opposite = "ASOF ON requires equality between columns from opposite sides";
        final String asof = "SELECT * FROM trades a ASOF JOIN trades b ON ";
        final String right = "ASOF input requires an ascending designated timestamp [side=right]";
        return Stream.of(
                Arguments.of("SELECT * FROM ^trades a JOIN trades b ON a.qty + b.qty",
                        "cannot join on non-boolean condition [kind=inner]"),
                Arguments.of("SELECT * FROM ^kinds a JOIN kinds b ON a.arr = b.arr",
                        "cannot join on an array [type=DOUBLE[]]"),
                Arguments.of("SELECT * FROM ^kinds a JOIN kinds b ON a.bin = b.bin AND a.n = b.n",
                        "cannot join on a BINARY value [type=BINARY]"),
                Arguments.of("SELECT * FROM ^kinds JOIN json_each(doc) e ON e.pos",
                        "cannot join on non-boolean condition [kind=inner]"),
                Arguments.of("SELECT * FROM ^kinds LEFT JOIN json_each(doc) e ON e.pos = 1",
                        "cannot left join json_each on a condition other than true"),
                Arguments.of("SELECT * FROM kinds CROSS JOIN ^json_each(doc, doc) e",
                        "cannot call json_each with other than one argument [args=2]"),
                Arguments.of("SELECT * FROM kinds CROSS JOIN ^json_each(n) e",
                        "cannot apply json_each to a non-text value [type=LONG]"),
                Arguments.of("SELECT * FROM kinds CROSS JOIN json_each(doc COLUMNS(a LONG, ^A LONG)) e",
                        "cannot repeat column name [name=A]"),
                Arguments.of("SELECT * FROM kinds CROSS JOIN json_each(doc COLUMNS(^a BINARY)) e", "cannot read a"
                        + " BINARY value from JSON; name the column VARCHAR and decode it [column=a]"),
                Arguments.of("SELECT * FROM ^long_sequence(1 + 1)",
                        "cannot call table function with non-constant argument [function=long_sequence]"),
                Arguments.of("SELECT * FROM ^long_sequence(NULL)",
                        "cannot call table function with non-constant argument [function=long_sequence]"),
                Arguments.of("SELECT * FROM ^information_schema.gone", "cannot find table"
                        + " [table=information_schema.gone]"),
                Arguments.of(asof + "^a.sym > b.sym", opposite),
                Arguments.of(asof + "^a.sym = 'x'", opposite),
                Arguments.of(asof + "^'x' = a.sym", opposite),
                Arguments.of(asof + "^a.sym = a.sym", opposite),
                Arguments.of(asof + "^true", opposite),
                Arguments.of(asof + "a.sym = b.sym AND ^a.qty = b.price",
                        "incompatible ASOF key [key=a.qty = b.price, left=LONG, right=DOUBLE]"),
                Arguments.of(asof + "^a.sym = b.qty",
                        "incompatible ASOF key [key=a.sym = b.qty, left=SYMBOL, right=LONG]"),
                Arguments.of("SELECT * FROM kinds a ASOF JOIN kinds b ON ^a.doc = b.doc",
                        "incompatible ASOF key [key=a.doc = b.doc, left=JSON, right=JSON]"),
                Arguments.of("SELECT * FROM kinds a ASOF JOIN kinds b ON ^a.doc = b.n",
                        "incompatible ASOF key [key=a.doc = b.n, left=JSON, right=LONG]"),
                Arguments.of("SELECT * FROM kinds a ASOF JOIN kinds b ON ^a.n = b.doc",
                        "incompatible ASOF key [key=a.n = b.doc, left=LONG, right=JSON]"),
                Arguments.of("SELECT * FROM kinds a ASOF JOIN kinds b ON ^a.arr = b.n",
                        "incompatible ASOF key [key=a.arr = b.n, left=DOUBLE[], right=LONG]"),
                Arguments.of("SELECT * FROM ^trades a ASOF JOIN plain b", right),
                Arguments.of("SELECT * FROM ^trades a ASOF JOIN (SELECT * FROM plain) TIMESTAMP(gone) b", right),
                Arguments.of("SELECT * FROM ^trades a ASOF JOIN (SELECT * FROM plain) TIMESTAMP(qty) b", right),
                Arguments.of("^SELECT ts FROM trades UNION SELECT ts, qty FROM plain",
                        "cannot combine queries of different widths [left=1, right=2]"),
                Arguments.of("^SELECT ts FROM trades UNION ALL SELECT qty FROM plain",
                        "cannot combine column types [column=ts, left=TIMESTAMP, right=LONG]"),
                Arguments.of("SELECT qty FROM trades UNION SELECT qty FROM plain ORDER BY ^0",
                        "cannot order by position out of range [position=0]"),
                Arguments.of("SELECT qty FROM trades UNION SELECT qty FROM plain ORDER BY ^2",
                        "cannot order by position out of range [position=2]"),
                Arguments.of("SELECT qty FROM trades UNION SELECT qty FROM plain ORDER BY ^t.gone",
                        "cannot find order column [column=t.gone]"),
                Arguments.of("SELECT qty FROM trades UNION SELECT qty FROM plain ORDER BY qty + 1",
                        "cannot order a set operation by an expression"),
                Arguments.of("SELECT qty FROM trades UNION SELECT qty FROM plain ORDER BY ^trades.qty",
                        "cannot find order column [column=trades.qty]"),
                Arguments.of("SELECT qty FROM trades UNION SELECT qty FROM plain ORDER BY 1.5",
                        "cannot order a set operation by an expression"),
                Arguments.of("SELECT * FROM ^kinds LEFT JOIN json_each(doc) e ON false",
                        "cannot left join json_each on a condition other than true"),
                Arguments.of("SELECT * FROM ^trades a ASOF JOIN json_each('[1]' COLUMNS(a TIMESTAMP)) TIMESTAMP(a) e",
                        "ASOF input requires an ascending designated timestamp [side=right]"),
                Arguments.of("SELECT * FROM ^table_partitions('trades') TIMESTAMP(min_timestamp) a"
                        + " ASOF JOIN trades b", "ASOF input requires an ascending designated timestamp [side=left]"),
                Arguments.of("SELECT * FROM ^read_csv('a.csv')", "cannot read files without a files folder; start cdb"
                        + " with --files-dir DIR, or open it with CdbOptions.filesDir [function=read_csv]")
        );
    }

    /// A change that names what its table does not have, or gives it what it does not hold.
    @ParameterizedTest
    @MethodSource("changeRows")
    void aChangeIsRefused(final String sql, final String message) {
        assertRefused(sql, message);
    }

    private static Stream<Arguments> changeRows() {
        return Stream.of(
                Arguments.of("^UPDATE gone SET qty = 1", "cannot find table [table=gone]"),
                Arguments.of("^UPDATE trades SET gone = 1", "cannot find column [column=gone]"),
                Arguments.of("^UPDATE trades SET qty = 1.5",
                        "cannot assign value of other type [column=qty, type=DOUBLE, target=LONG]"),
                Arguments.of("^UPDATE kinds SET n = at",
                        "cannot assign value of other type [column=n, type=TIMESTAMP, target=LONG]"),
                Arguments.of("^UPDATE kinds SET arr = n",
                        "cannot assign value of other type [column=arr, type=LONG, target=DOUBLE[]]"),
                Arguments.of("^UPDATE kinds SET id = 'x'", "cannot read text as UUID [column=id, text=x]"),
                Arguments.of("^DELETE FROM gone", "cannot find table [table=gone]"),
                Arguments.of("^DELETE FROM trades WHERE qty",
                        "cannot delete by non-boolean condition [table=trades, type=LONG]"),
                Arguments.of("^INSERT INTO plain VALUES (1)",
                        "cannot insert row of other value count [table=plain, expected=2, actual=1]"),
                Arguments.of("^INSERT INTO plain SELECT qty FROM trades",
                        "cannot insert query of other column count [table=plain, expected=2, actual=1]"),
                Arguments.of("^INSERT INTO plain (qty, QTY) VALUES (1, 2)", "cannot insert column twice [column=QTY]"),
                Arguments.of("^INSERT INTO plain (gone) VALUES (1)", "cannot find column [column=gone]"),
                Arguments.of("^INSERT INTO trades (qty) VALUES (1)",
                        "cannot insert without designated timestamp [table=trades, column=ts]"),
                Arguments.of("^INSERT INTO trades (ts) VALUES (NULL)",
                        "cannot insert NULL designated timestamp [column=ts]"),
                Arguments.of("^INSERT INTO plain (qty) VALUES (1.5)",
                        "cannot insert value of other type [column=qty, type=DOUBLE, target=LONG]"),
                Arguments.of("^SHOW COLUMNS FROM gone", "cannot find table [table=gone]"),
                Arguments.of("^UPDATE kinds SET n = ARRAY[1, 2]",
                        "cannot assign value of other type [column=n, type=LONG[], target=LONG]"),
                Arguments.of("^INSERT INTO kinds (ns, id) SELECT ns, doc FROM kinds",
                        "cannot insert value of other type [column=id, type=JSON, target=UUID]"),
                Arguments.of("^INSERT INTO trades REPLACE WHERE qty > 1 SELECT * FROM trades",
                        "cannot replace rows by this condition: only IN with intervals, BETWEEN, =, <, <=, > and >="
                                + " between the designated timestamp and constants or now(), joined by AND and OR"
                                + " [table=trades, column=ts]")
        );
    }

    /// A scalar subquery takes one aggregate expression over the elements of a document, and says what else it found.
    @ParameterizedTest
    @MethodSource("scalarRows")
    void aScalarSubqueryIsRefused(final String sql, final String message) {
        assertRefused(sql, message);
    }

    private static Stream<Arguments> scalarRows() {
        final String generated = "cannot generate values in a scalar subquery";
        final String bare = "cannot plan a scalar subquery without an aggregate, which gives its one value; first(x)"
                + " takes the first element's";
        return Stream.of(
                unsupported("(WITH a AS (SELECT 1) SELECT sum(pos) FROM json_each(doc))", "WITH or a set operation"),
                unsupported("(SELECT sum(pos) FROM json_each(doc) UNION SELECT 1)", "WITH or a set operation"),
                unsupported("(SELECT 1)", "no FROM"),
                unsupported("(SELECT DISTINCT sum(pos) FROM json_each(doc))", "DISTINCT"),
                unsupported("(SELECT sum(pos) FROM json_each(doc) LATEST ON pos PARTITION BY pos)", "LATEST ON"),
                unsupported("(SELECT sum(pos) FROM json_each(doc) SAMPLE BY 1h)", "SAMPLE BY"),
                unsupported("(SELECT sum(pos) FROM json_each(doc) GROUP BY pos)", "GROUP BY"),
                unsupported("(SELECT sum(pos) FROM json_each(doc) HAVING sum(pos) > 1)", "HAVING"),
                unsupported("(SELECT sum(pos) FROM json_each(doc) ORDER BY 1)", "ORDER BY"),
                unsupported("(SELECT sum(pos) FROM json_each(doc) LIMIT 1)", "LIMIT"),
                unsupported("(SELECT sum(qty) FROM trades)", "a source other than json_each"),
                unsupported("(SELECT sum(e.pos) FROM json_each(doc) e JOIN trades t ON true)",
                        "a source other than json_each"),
                unsupported("(SELECT sum(pos) FROM json_each(doc) ASOF JOIN json_each(doc))",
                        "a source other than json_each"),
                unsupported("(SELECT sum(pos) FROM (SELECT * FROM json_each(doc)))", "a source other than json_each"),
                Arguments.of("SELECT ^(SELECT sum(pos), 1 FROM json_each(doc)) AS x FROM kinds",
                        "cannot plan a scalar subquery of other than one column [items=2]"),
                Arguments.of("SELECT ^(SELECT * FROM json_each(doc)) AS x FROM kinds",
                        "cannot plan a scalar subquery of other than one column [items=1]"),
                Arguments.of("SELECT ^(SELECT sum(rnd_double()) FROM json_each(doc)) AS x FROM kinds", generated),
                Arguments.of("SELECT ^(SELECT sum(pos) FROM json_each(doc) WHERE rnd_double() > 1) AS x FROM kinds",
                        generated),
                Arguments.of("SELECT (SELECT ^pos FROM json_each(doc)) AS x FROM kinds", bare),
                Arguments.of("SELECT (SELECT ^1 FROM json_each(doc)) AS x FROM kinds", bare),
                Arguments.of("SELECT (SELECT sum(pos) + ^pos FROM json_each(doc)) AS x FROM kinds",
                        "cannot select column outside an aggregate in a scalar subquery [column=pos]"),
                Arguments.of("SELECT (SELECT sum(pos) FROM json_each(doc) WHERE ^pos) AS x FROM kinds",
                        "cannot filter by non-boolean condition [type=LONG]"),
                Arguments.of("SELECT (SELECT sum(^sum(pos)) FROM json_each(doc)) AS x FROM kinds",
                        "cannot use aggregate here [function=sum]"),
                Arguments.of("SELECT (SELECT sum(pos) FROM ^json_each(n)) AS x FROM kinds",
                        "cannot apply json_each to a non-text value [type=LONG]"),
                unsupported("(SELECT sum(e.pos) FROM json_each(doc) e CROSS JOIN long_sequence(2) s)",
                        "a source other than json_each")
        );
    }

    private static Arguments unsupported(final String subquery, final String found) {
        return Arguments.of("SELECT ^" + subquery + " AS x FROM kinds", "cannot plan unsupported scalar subquery; it"
                + " takes one aggregate expression FROM json_each(...) and a WHERE [found=" + found + ']');
    }

    /// Each side of an ASOF join is read in time order, so one whose rows may come in another is refused.
    @ParameterizedTest
    @ValueSource(strings = {
            "(SELECT * FROM trades ORDER BY ts DESC)",
            "(SELECT * FROM trades ORDER BY qty)",
            "(SELECT dateadd('h', 1, ts) AS ts FROM trades)",
            "plain",
            "(SELECT at AS ts FROM kinds)",
            "(SELECT b.ts FROM trades a ASOF JOIN trades b)",
            "(SELECT b.ts FROM trades a JOIN trades b ON a.qty = b.qty)",
            "(SELECT a.ts FROM plain a JOIN trades b ON a.qty = b.qty)",
            "(SELECT a.ts FROM plain a CROSS JOIN json_each('[1]') e)",
            "(SELECT e.pos::timestamp AS ts FROM trades a CROSS JOIN json_each('[1]') e)",
            "(SELECT ts FROM trades UNION ALL SELECT ts FROM trades)",
            "(SELECT ts, count() AS n FROM trades SAMPLE BY 1h)",
            "(SELECT ts, count() AS n FROM trades GROUP BY ts)",
            "(SELECT DISTINCT ts FROM trades)",
            "(SELECT * FROM trades LATEST ON ts PARTITION BY sym)",
            "(SELECT ts, row_number() OVER (ORDER BY qty) AS n FROM trades)"
    })
    void anAsofSideOutOfTimeOrderIsRefused(final String side) {
        final String message = "ASOF input requires an ascending designated timestamp [side=";
        assertRefused("SELECT * FROM ^" + side + " TIMESTAMP(ts) a ASOF JOIN trades b", message + "left]");
        assertRefused("SELECT * FROM ^trades a ASOF JOIN " + side + " TIMESTAMP(ts) b", message + "right]");
    }

    /// An IN subquery reads no column of the query around it, whether one table there has the column or two do.
    @Test
    void aCorrelatedSubqueryIsRefused() {
        final String message = "cannot plan a correlated IN subquery [column=qty]";
        assertRefused("SELECT qty FROM trades WHERE qty IN (SELECT n FROM kinds WHERE n = ^qty)", message);
        assertRefused("SELECT a.qty FROM trades a JOIN trades b ON a.ts = b.ts"
                + " WHERE a.qty IN (SELECT n FROM kinds WHERE n = ^qty)", message);
        assertRefused("SELECT qty FROM trades WHERE qty IN (SELECT n FROM kinds GROUP BY n HAVING n = ^qty)", message);
        assertRefused("SELECT qty FROM trades WHERE qty IN (SELECT n FROM kinds WHERE ^gone = 1)",
                "cannot find column [column=gone]");
    }

    /// A column that a deduplication key is generated from keeps its value, as the key would change with it; the other
    /// columns of its table are changed.
    @Test
    void theSourceOfAGeneratedKeyIsNotUpdated() {
        final TableDef keyed = ((Plan.CreateTable) Planner.plan(Parser.parse("CREATE TABLE keyed (ts TIMESTAMP,"
                + " doc JSON, n LONG, k VARCHAR GENERATED ALWAYS AS (doc ->> 'k') STORED) TIMESTAMP(ts)"
                + " PARTITION BY DAY DEDUP UPSERT KEYS(ts, k)"), _ -> null, NOW)).def();
        assertThatThrownBy(() -> Planner.plan(Parser.parse("UPDATE keyed SET doc = '{}'"), _ -> keyed, NOW))
                .isInstanceOf(CdbException.class).hasMessage("cannot update column a deduplication key is generated"
                        + " from [table=keyed, column=doc, key=k]");
        assertThat(PlanText.of(Planner.plan(Parser.parse("UPDATE keyed SET n = 1"), _ -> keyed, NOW)).strip())
                .isEqualTo("Update keyed set $2=1");
    }

    /// A table dropped after its scan was planned gives the scan no time order, so an ASOF join of it is refused.
    @Test
    void anAsofSideDroppedMeanwhileIsRefused() {
        final AtomicInteger lookups = new AtomicInteger();
        assertThatThrownBy(() -> Planner.plan(Parser.parse("SELECT * FROM trades a ASOF JOIN kinds b"), name ->
                "trades".equals(name) && lookups.getAndIncrement() > 0 ? null : TABLES.get(name), NOW))
                .isInstanceOf(CdbException.class)
                .hasMessage("ASOF input requires an ascending designated timestamp [side=left]");
    }

    /// A parameter has no value while its statement is described: as a schema it is checked later, where a written NULL
    /// is refused, and a grouped expression with one is its key only where the parameter has the key's type.
    @Test
    void aParameterNotYetBound() {
        final String schema = "SELECT json_schema_errors(doc, NULL) AS e FROM kinds";
        assertRefused(schema.replace("NULL", "^NULL"),
                "the schema must be a constant [function=json_schema_errors]");
        assertThat(ScopedValue.where(Parser.PARAMETER_NULL_TYPES, _ -> CdbType.VARCHAR).call(() -> plan(schema)))
                .startsWith("Project [e:");
        final String grouped = "SELECT coalesce(NULL, qty) AS q FROM trades GROUP BY sym, coalesce(NULL, qty)";
        assertThat(ScopedValue.where(Parser.PARAMETER_NULL_TYPES, _ -> null).call(() -> plan(grouped)))
                .startsWith("Project [q:LONG=$1]");
        final int second = grouped.lastIndexOf("NULL");
        ScopedValue.where(Parser.PARAMETER_NULL_TYPES, pos -> pos < second ? CdbType.DOUBLE : CdbType.LONG)
                .run(() -> assertRefused(grouped.replaceFirst("qty", "^qty"),
                        "cannot select column outside GROUP BY [column=qty]"));
    }

    /// A listing that no statement asks for is refused by its name.
    @Test
    void anUnknownListingIsRefused() {
        assertThatThrownBy(() -> Planner.plan(new Ast.Show("gone", null, 0), _ -> null, NOW))
                .isInstanceOf(CdbException.class).hasMessage("cannot show unsupported listing [what=gone]");
    }

    private static String plan(final String sql) {
        return PlanText.of(Planner.plan(Parser.parse(sql), TABLES::get, NOW));
    }

    private static void assertRefused(final String marked, final String message) {
        final int pos = marked.indexOf('^');
        final String sql = pos < 0 ? marked : marked.substring(0, pos) + marked.substring(pos + 1);
        assertThatThrownBy(() -> Planner.plan(Parser.parse(sql),
                name -> TABLES.get(name.toLowerCase(Locale.ROOT)), NOW)).as(sql)
                .isInstanceOfSatisfying(CdbException.class,
                        e -> assertThat(e.getMessage() + " @" + e.position()).isEqualTo(message + " @" + pos));
    }
}
