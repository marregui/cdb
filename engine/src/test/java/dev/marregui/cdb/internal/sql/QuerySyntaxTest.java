package dev.marregui.cdb.internal.sql;

import java.nio.file.Path;
import java.util.List;
import java.util.StringJoiner;
import java.util.function.IntFunction;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.request.WireTexts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Query forms that are told apart by what follows a word or a parenthesis, each by its answer.
class QuerySyntaxTest {

    @TempDir
    private static Path root;
    private static Cdb cdb;

    /// A store with two tables whose rows join by time, and one with a column named after a keyword.
    @BeforeAll
    static void open() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE q (ts TIMESTAMP, k LONG) TIMESTAMP(ts)");
        cdb.run("CREATE TABLE r (ts TIMESTAMP, k LONG) TIMESTAMP(ts)");
        cdb.run("CREATE TABLE a (ts TIMESTAMP, array LONG, doc JSON) TIMESTAMP(ts)");
        cdb.run("INSERT INTO q VALUES (1, 1), (100, 1)");
        cdb.run("INSERT INTO r VALUES (0, 1), (90, 2)");
        cdb.run("INSERT INTO a VALUES (1, 5, '[1,2]')");
    }

    /// Closes the store.
    @AfterAll
    static void close() {
        cdb.close();
    }

    /// A query in parentheses keeps its own order and bound; what follows them applies to its rows.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            (SELECT ts FROM q ORDER BY ts DESC LIMIT 1) ORDER BY ts LIMIT 5 | 100
            (SELECT ts FROM q ORDER BY ts DESC) LIMIT 1 | 100
            (SELECT ts FROM q LIMIT 1) ORDER BY ts DESC | 1
            (SELECT k FROM r UNION SELECT 3 ORDER BY 1 DESC LIMIT 2) ORDER BY 1 LIMIT 1 | 2
            (SELECT k FROM r UNION SELECT 3) ORDER BY 1 DESC LIMIT 1 | 3
            (SELECT k FROM r UNION SELECT 3 ORDER BY 1 DESC) LIMIT 1 | 3
            (SELECT k FROM r UNION SELECT 3 LIMIT 3) ORDER BY 1 DESC | 3 2 1
            (WITH w AS (SELECT k FROM r) SELECT k FROM w) ORDER BY k DESC | 2 1
            """)
    void whatFollowsAQueryInParenthesesAppliesToItsRows(final String sql, final String rows) {
        assertThat(longs(sql)).isEqualTo(rows);
    }

    /// A word that starts a clause is an alias where the clause does not follow, and a designated timestamp is named
    /// before the alias or after it.
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            SELECT r.ts FROM q ASOF JOIN r TOLERANCE 5 U | 0 null
            SELECT tolerance.ts FROM q ASOF JOIN r tolerance | 0 90
            SELECT tolerance.ts FROM q ASOF JOIN r tolerance ON (k) | 0 0
            SELECT asof.ts FROM q asof | 1 100
            SELECT timestamp.ts FROM q timestamp | 1 100
            SELECT of.ts FROM q AS of | 1 100
            SELECT x.ts FROM q TIMESTAMP(ts) x | 1 100
            SELECT x.ts FROM q x TIMESTAMP(ts) | 1 100
            SELECT x.ts FROM q TIMESTAMP(ts) x TIMESTAMP(ts) | 1 100
            SELECT array FROM a | 5
            SELECT array b FROM a | 5
            """)
    void aWordIsAnAliasWhereItsClauseDoesNotFollow(final String sql, final String rows) {
        assertThat(longs(sql)).isEqualTo(rows);
    }

    /// Numbers with and without an exponent: an `e` without digits after it is an error.
    @Test
    void anExponentNeedsDigits() {
        final CdbResult doubles = cdb.run("SELECT 1E3, 2.5E-1, 1e+2, 1., .5");
        assertThat(doubles.getDouble(0, 0)).isEqualTo(1_000.0);
        assertThat(doubles.getDouble(0, 1)).isEqualTo(0.25);
        assertThat(doubles.getDouble(0, 2)).isEqualTo(100.0);
        assertThat(doubles.getDouble(0, 3)).isEqualTo(1.0);
        assertThat(doubles.getDouble(0, 4)).isEqualTo(0.5);

        for (final String number : List.of("1e", "1e+", "2.5E-")) {
            assertThatThrownBy(() -> cdb.run("SELECT " + number)).as(number).isInstanceOf(CdbException.class);
        }
    }

    /// Type names of two and four words, as PostgreSQL's clients write them.
    @Test
    void typeNamesOfSeveralWords() {
        final CdbResult result = cdb.run("SELECT cast('2026-01-01T00:00:00Z' AS timestamp without time zone),"
                + " cast('1' AS double precision)");

        assertThat(result.type(0)).isEqualTo(CdbType.TIMESTAMP);
        assertThat(result.getLong(0, 0)).isEqualTo(1_767_225_600_000_000L);
        assertThat(result.getDouble(0, 1)).isEqualTo(1.0);
    }

    /// A column may be named the designated timestamp where it is defined, the partitions right after it.
    @Test
    void aColumnIsDesignatedInItsDefinition() {
        cdb.run("CREATE TABLE d (ts TIMESTAMP_NS DESIGNATED PARTITION BY DAY, v LONG)");

        assertThat(cdb.run("SHOW CREATE TABLE d").getText(0, 0))
                .endsWith("ts TIMESTAMP_NS,\n\tv LONG\n) timestamp(ts) PARTITION BY DAY;");
    }

    /// One name in the parentheses of a time join is a column of both sides; a qualified one is a condition.
    @Test
    void aQualifiedNameInAJoinsParenthesesIsACondition() {
        final Ast.AsOfJoin condition = asOfJoin("SELECT 1 FROM q ASOF JOIN r ON (q.k)");

        assertThat(condition.on()).isInstanceOfSatisfying(Ast.Ident.class,
                name -> assertThat(name.parts()).containsExactly("q", "k"));
        assertThat(asOfJoin("SELECT 1 FROM q ASOF JOIN r ON (k)").on()).isNull();
    }

    /// A comment ends with the text; brackets after a comment still index the value before it, and start a JSON
    /// literal where no value stands.
    @Test
    void commentsLeaveTheTokenBeforeThemAsItIs() {
        assertThat(longs("SELECT 1 -- to the end")).isEqualTo("1");
        assertThat(longs("SELECT (ARRAY[1,2,3]) /* second */ [2]")).isEqualTo("2");
        final CdbResult literals = cdb.run("SELECT 'a', [1], 2 /* then */, [2]");
        assertThat(literals.getText(0, 1)).isEqualTo("[1]");
        assertThat(literals.getText(0, 3)).isEqualTo("[2]");
    }

    /// Subqueries in `IN` are compared by their text: a quoted name and a string of the same letters differ, a JSON
    /// literal keeps its tag, a parameter is its key, and a parameter's NULL says its type unless a cast gives one.
    @Test
    void theTextOfASubqueryTellsItsTokensApart() {
        final String sql = "SELECT a IN (SELECT \"it\"\"s\" FROM t WHERE s = 'it''s' AND j = JSON:1 AND p = 7"
                + " AND n = NULL AND m = NULL::LONG)";
        final WireTexts texts = new WireTexts() {
            @Override
            public String key(final int offset) {
                return offset == sql.indexOf('7') ? "$1" : null;
            }

            @Override
            public String read(final String text, final CdbType type) {
                return text;
            }
        };
        final IntFunction<CdbType> nulls = _ -> CdbType.DOUBLE;

        final String plain = subquery(Parser.parse(sql));
        final String bound = ScopedValue.where(Parser.WIRE_TEXTS, texts).where(Parser.PARAMETER_NULL_TYPES, nulls)
                .call(() -> subquery(Parser.parse(sql)));

        assertThat(plain).isEqualTo("SELECT \"it\"\"s\" FROM t WHERE s = 'it''s' AND j = JSON: 1 AND p = 7"
                + " AND n = NULL AND m = NULL :: LONG");
        assertThat(bound).isEqualTo("SELECT \"it\"\"s\" FROM t WHERE s = 'it''s' AND j = JSON: 1 AND p = $1"
                + " AND n = NULL::DOUBLE AND m = NULL :: LONG");
        // an offset without a parameter of the client's has no text and no flag, and comparing it changes nothing
        texts.compared(0);
        assertThat(texts.parameter(0)).isFalse();
        assertThat(texts.bound(0)).isNull();
    }

    /// A parameter that is NULL keeps its type in a subquery's text only where the type can matter: a test for NULL
    /// answers alike for every type.
    @Test
    void aNullParameterUnderATestForNullHasNoType() {
        final String sql = "SELECT 1 IN (SELECT NULL FROM t WHERE a IS NULL AND NULL IS NULL)";
        final IntFunction<CdbType> nulls = pos -> pos == sql.lastIndexOf("AND NULL") + 4
                || pos == sql.indexOf("NULL") ? CdbType.DOUBLE : null;
        assertThat(ScopedValue.where(Parser.PARAMETER_NULL_TYPES, nulls).call(() -> subquery(Parser.parse(sql))))
                .isEqualTo("SELECT NULL::DOUBLE FROM t WHERE a IS NULL AND NULL IS NULL");
    }

    private static Ast.AsOfJoin asOfJoin(final String sql) {
        return (Ast.AsOfJoin) ((Ast.Select) ((Ast.Query) Parser.parse(sql)).body()).from();
    }

    private static String longs(final String sql) {
        final CdbResult result = cdb.run(sql);
        final StringJoiner rows = new StringJoiner(" ");
        for (int row = 0; row < result.rowCount(); row++) {
            rows.add(result.isNull(row, 0) ? "null" : Long.toString(result.getLong(row, 0)));
        }
        return rows.toString();
    }

    private static String subquery(final Ast.Statement statement) {
        final Ast.Select select = (Ast.Select) ((Ast.Query) statement).body();
        return ((Ast.In) select.items().getFirst().expr()).queryText();
    }
}
