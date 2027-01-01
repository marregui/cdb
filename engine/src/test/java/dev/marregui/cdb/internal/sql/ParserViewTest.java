package dev.marregui.cdb.internal.sql;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.request.WireTexts;

import static org.assertj.core.api.Assertions.assertThat;

/// The trees of the materialised view statements, `CREATE`, `DROP`, `ALTER` and `REFRESH MATERIALIZED VIEW`, where a
/// malformed or unsupported one fails, and that their words stay usable as names and functions.
class ParserViewTest {

    private static final String QUERY = "SELECT ts, robot_id, avg(tcp_speed) AS speed FROM palletizer SAMPLE BY 1m";

    /// Without any clause: no refresh, no full refresh and no partition unit, and the query after `AS`.
    @Test
    void createWithNoClause() {
        final String sql = "CREATE MATERIALIZED VIEW cell_minute AS " + QUERY;
        assertThat(Parser.parse(sql)).isEqualTo(new Ast.CreateView("cell_minute", false, null, false, null,
                queryIn(sql, QUERY), QUERY, 0));
    }

    /// Every clause at once, in any case: the partition unit is upper case and the refresh has its own position.
    @Test
    void createWithEveryClause() {
        final String sql = "create materialized view if not exists \"Cell\" refresh on close delay 5s full refresh"
                + " partition by day as " + QUERY + ";";
        assertThat(Parser.parse(sql)).isEqualTo(new Ast.CreateView("Cell", true,
                new Ast.Refresh("on close", 5_000_000L, at(sql, "refresh")), true, "DAY", queryIn(sql, QUERY), QUERY,
                0));
    }

    /// The name may be in single quotes, as for `CREATE TABLE`.
    @Test
    void createWithANameInSingleQuotes() {
        assertThat(created("CREATE MATERIALIZED VIEW 'cell minute' AS SELECT 1").name()).isEqualTo("cell minute");
    }

    /// `FULL REFRESH` and `PARTITION BY` each stand without a `REFRESH` clause.
    @Test
    void createWithOneClauseOnly() {
        final Ast.CreateView full = created("CREATE MATERIALIZED VIEW v FULL REFRESH AS SELECT 1");
        assertThat(full.fullRefresh()).isTrue();
        assertThat(full.refresh()).isNull();
        assertThat(full.partitionBy()).isNull();
        final Ast.CreateView partitioned = created("CREATE MATERIALIZED VIEW v PARTITION BY month AS SELECT 1");
        assertThat(partitioned.partitionBy()).isEqualTo("MONTH");
        assertThat(partitioned.fullRefresh()).isFalse();
    }

    /// Each refresh clause, with an interval in every unit of fixed length, in microseconds; `CREATE` and `ALTER` read
    /// it alike.
    @ParameterizedTest
    @CsvSource({
            "REFRESH ON READ, on read, 0",
            "REFRESH ON COMMIT, on commit, 0",
            "REFRESH ON CLOSE, on close, 0",
            "REFRESH ON CLOSE DELAY 5s, on close, 5000000",
            "refresh every 2000n, every, 2",
            "REFRESH EVERY 7U, every, 7",
            "REFRESH EVERY 250T, every, 250000",
            "REFRESH EVERY 1m, every, 60000000",
            "REFRESH EVERY 1h, every, 3600000000",
            "REFRESH EVERY 1d, every, 86400000000",
            "REFRESH EVERY 2w, every, 1209600000000"
    })
    void refreshClause(final String clause, final String kind, final long micros) {
        final String create = "CREATE MATERIALIZED VIEW v " + clause + " AS SELECT 1";
        assertThat(created(create).refresh()).isEqualTo(new Ast.Refresh(kind, micros, at(create, clause)));
        final String alter = "ALTER MATERIALIZED VIEW v SET " + clause;
        assertThat(Parser.parse(alter)).isEqualTo(new Ast.AlterView("v",
                new Ast.Refresh(kind, micros, at(alter, clause)), 0));
    }

    /// The query's text is kept as written, its spaces, lines, comments and case included, without what surrounds it.
    @Test
    void queryTextIsAsWritten() {
        final String query = "with a AS (\n  select ts,  \"V\" -- the value\n  FROM t)\n/* all */ SELECT * from a";
        final String sql = "CREATE MATERIALIZED VIEW v AS  /* before */ " + query + "  -- after\n ; ";
        final Ast.CreateView view = created(sql);
        assertThat(view.queryText()).isEqualTo(query);
        assertThat(view.query()).isEqualTo(queryIn(sql, query));
    }

    /// `DROP MATERIALIZED VIEW` with and without `IF EXISTS`.
    @Test
    void drop() {
        assertThat(Parser.parse("DROP MATERIALIZED VIEW v")).isEqualTo(new Ast.DropView("v", false, 0));
        assertThat(Parser.parse("drop materialized view if exists \"V\";")).isEqualTo(new Ast.DropView("V", true, 0));
    }

    /// `REFRESH MATERIALIZED VIEW` alone, `FULL`, and with a range, whose two ends are expressions.
    @Test
    void refresh() {
        assertThat(Parser.parse("REFRESH MATERIALIZED VIEW v"))
                .isEqualTo(new Ast.RefreshView("v", null, null, false, 0));
        assertThat(Parser.parse("refresh materialized view v full"))
                .isEqualTo(new Ast.RefreshView("v", null, null, true, 0));
        final String sql = "REFRESH MATERIALIZED VIEW v RANGE '2026-12-01' TO '2026-12-02'";
        assertThat(Parser.parse(sql)).isEqualTo(new Ast.RefreshView("v",
                new Ast.Literal("2026-12-01", at(sql, "'2026-12-01'")),
                new Ast.Literal("2026-12-02", at(sql, "'2026-12-02'")), false, 0));
    }

    /// `EXPLAIN` takes the statements as any other.
    @Test
    void explain() {
        assertThat(Parser.parse("EXPLAIN DROP MATERIALIZED VIEW v"))
                .isEqualTo(new Ast.Explain(new Ast.DropView("v", false, 8), 0));
        assertThat(Parser.parse("EXPLAIN REFRESH MATERIALIZED VIEW v"))
                .isEqualTo(new Ast.Explain(new Ast.RefreshView("v", null, null, false, 8), 0));
    }

    /// The first character no token starts with is the one named, a `$1` like any other, in every statement but a
    /// view's: there each token before the `$1` is read, and the `$1` is refused once the statement is.
    @Test
    void aStatementsFirstErrorIsTheOneNamed() {
        for (final String after : List.of("'abc", "/* open", "\"open", "# 2", "? 2", "@ 2", "~ 2", "\u0001", "")) {
            assertThat(refusal("SELECT $1 " + after)).as(after).hasMessage("unexpected character [char=$, position=7]")
                    .extracting(CdbException::position).isEqualTo(7);
            assertThat(Parser.createsView("SELECT $1 " + after)).isFalse();
        }
        assertThat(refusal("SELECT # $1")).hasMessage("unexpected character [char=#, position=7]");
        for (final String start : List.of("$1", "CREATE $1", "CREATE MATERIALIZED $1", "EXPLAIN $1",
                "EXPLAIN CREATE TABLE q AS (SELECT $1 x)", "REFRESH MATERIALIZED VIEW $1")) {
            assertThat(refusal(start)).as(start)
                    .hasMessage("unexpected character [char=$, position=" + at(start, "$1") + ']');
            assertThat(Parser.createsView(start)).as(start).isFalse();
        }
        for (final String sql : List.of("CREATE MATERIALIZED VIEW v AS SELECT $1 'abc",
                "EXPLAIN /* one */ create materialized view v AS SELECT $1 'abc")) {
            assertThat(refusal(sql)).as(sql).hasMessage("unterminated string [position=" + at(sql, "'abc") + ']');
            assertThat(Parser.createsView(sql)).as(sql).isTrue();
        }
        for (final String none : List.of("", ";", "'open", "CREATE", "EXPLAIN", "MATERIALIZED VIEW v")) {
            assertThat(Parser.createsView(none)).as(none).isFalse();
        }
    }

    /// A view keeps its query's text, so a parameter in it is refused at its place: written as `$1`, and as the literal
    /// a wire puts there, whether the statement is described or run. The same literal in a query is taken.
    @Test
    void aParameterIsRefusedAtItsPosition() {
        final String raw = "CREATE MATERIALIZED VIEW v AS SELECT ts, a FROM t WHERE a > $1";
        assertThat(refusal(raw)).hasMessage("cannot create a materialized view with a parameter: write its value"
                + " [view=v, position=" + at(raw, "$1") + ']').extracting(CdbException::position)
                .isEqualTo(at(raw, "$1"));
        assertThat(refusal("EXPLAIN " + raw))
                .hasMessageContaining("cannot create a materialized view with a parameter");
        // no view: as any character a statement has no use for
        final String select = "SELECT ts, a FROM t WHERE a > $1";
        assertThat(refusal(select)).hasMessage("unexpected character [char=$, position=" + at(select, "$1") + ']');

        final String sql = "EXPLAIN CREATE MATERIALIZED VIEW v AS SELECT ts, a FROM t WHERE a > '\\x41'";
        final int pos = at(sql, "'");
        final String message = "cannot create a materialized view with a parameter: write its value [view=v, position="
                + pos + ']';
        final ScopedValue.Carrier described = ScopedValue.where(Parser.DESCRIBE_PARAMETER_END,
                offset -> offset == pos ? sql.length() : -1);
        final ScopedValue.Carrier run = ScopedValue.where(Parser.WIRE_TEXTS, new WireTexts() {
            @Override
            public boolean parameter(final int offset) {
                return offset == pos;
            }

            @Override
            public String read(final String text, final CdbType type) {
                return null;
            }
        });
        for (final ScopedValue.Carrier wire : List.of(described, run)) {
            assertThat(wire.call(() -> refusal(sql))).hasMessage(message)
                    .extracting(CdbException::position).isEqualTo(pos);
            // the query alone, its literal where it was
            final String query = " ".repeat(at(sql, "SELECT")) + sql.substring(at(sql, "SELECT"));
            assertThat(wire.call(() -> Parser.parse(query))).isInstanceOf(Ast.Query.class);
        }
        assertThat(Parser.parse(sql)).isInstanceOf(Ast.Explain.class);
    }

    /// `SCHEMA` is refused by name at the word, wherever a clause may stand.
    @ParameterizedTest
    @ValueSource(strings = {
            "CREATE MATERIALIZED VIEW v SCHEMA '{}' AS SELECT 1",
            "CREATE MATERIALIZED VIEW v REFRESH ON CLOSE DELAY 5s SCHEMA '{}' AS SELECT 1",
            "CREATE MATERIALIZED VIEW v FULL REFRESH SCHEMA '{}' PARTITION BY DAY AS SELECT 1",
            "CREATE MATERIALIZED VIEW v PARTITION BY DAY SCHEMA '{}' AS SELECT 1"
    })
    void schemaIsNotSupportedYet(final String sql) {
        final CdbException refusal = refusal(sql);
        assertThat(refusal).hasMessageContaining("SCHEMA").hasMessageContaining("not supported yet");
        assertThat(refusal.position()).isEqualTo(at(sql, "SCHEMA"));
    }

    /// `AS OF NOW` is refused by name at `AS`, before or after the alias, in a view's query and in any other.
    @ParameterizedTest
    @ValueSource(strings = {
            "CREATE MATERIALIZED VIEW v AS SELECT * FROM p JOIN limits l AS OF NOW ON (robot_id)",
            "SELECT * FROM p JOIN limits AS OF NOW ON (robot_id)",
            "SELECT * FROM p JOIN limits l AS OF NOW ON (robot_id)"
    })
    void asOfNowIsNotSupportedYet(final String sql) {
        final CdbException refusal = refusal(sql);
        assertThat(refusal).hasMessageContaining("AS OF NOW").hasMessageContaining("not supported yet");
        assertThat(refusal.position()).isEqualTo(at(sql, "AS OF"));
    }

    /// A malformed statement fails at the first token that does not fit.
    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', value = {
            "CREATE MATERIALIZED v AS SELECT 1, v AS",
            "CREATE MATERIALIZED VIEW v SELECT 1, SELECT",
            "CREATE MATERIALIZED VIEW v (a LONG), (",
            "CREATE MATERIALIZED VIEW v REFRESH AS SELECT 1, AS",
            "CREATE MATERIALIZED VIEW v REFRESH ON WRITE AS SELECT 1, WRITE",
            "CREATE MATERIALIZED VIEW v REFRESH ON READ DELAY 5s AS SELECT 1, DELAY",
            "CREATE MATERIALIZED VIEW v REFRESH EVERY minute AS SELECT 1, minute",
            "CREATE MATERIALIZED VIEW v REFRESH EVERY 1M AS SELECT 1, M AS",
            "CREATE MATERIALIZED VIEW v REFRESH EVERY 0s AS SELECT 1, 0s",
            "CREATE MATERIALIZED VIEW v REFRESH EVERY 999n AS SELECT 1, 999n",
            "CREATE MATERIALIZED VIEW v PARTITION BY DAY REFRESH ON READ AS SELECT 1, REFRESH",
            "CREATE MATERIALIZED VIEW v AS 1, 1",
            "DROP MATERIALIZED v, v",
            "DROP MATERIALIZED VIEW v w, w",
            "ALTER MATERIALIZED VIEW v REFRESH ON READ, REFRESH",
            "ALTER MATERIALIZED VIEW v SET READ, READ",
            "REFRESH MATERIALIZED VIEW v RANGE 1 2, 2",
            "REFRESH MATERIALIZED VIEW v FULL RANGE 1 TO 2, RANGE"
    })
    void malformed(final String sql, final String offending) {
        assertThat(refusal(sql).position()).isEqualTo(sql.lastIndexOf(offending));
    }

    /// An interval shorter than a microsecond is refused with the interval as it was written.
    @Test
    void anIntervalUnderAMicrosecondIsShown() {
        final String sql = "ALTER MATERIALIZED VIEW v SET REFRESH EVERY 500n";
        assertThat(refusal(sql)).hasMessage("cannot refresh at an interval under a microsecond [interval=500n,"
                + " position=" + at(sql, "500n") + ']');
    }

    /// A statement that ends early fails at its end.
    @ParameterizedTest
    @ValueSource(strings = {
            "CREATE MATERIALIZED VIEW",
            "CREATE MATERIALIZED VIEW v AS",
            "CREATE MATERIALIZED VIEW v REFRESH ON CLOSE DELAY",
            "DROP MATERIALIZED VIEW IF EXISTS",
            "ALTER MATERIALIZED VIEW v SET",
            "REFRESH MATERIALIZED VIEW",
            "REFRESH MATERIALIZED VIEW v RANGE 1 TO"
    })
    void endsEarly(final String sql) {
        assertThat(refusal(sql).position()).isEqualTo(sql.length());
    }

    /// The words of the statements name tables, columns, aliases and functions as before, and a query may start with a
    /// table called `refresh`.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT materialized, view, refresh, delay, every, range FROM t",
            "SELECT materialized(view), refresh(1), view(2) FROM t",
            "SELECT a AS materialized, b AS view, c AS refresh FROM t",
            "SELECT * FROM materialized JOIN view ON (refresh)",
            "SELECT * FROM t AS of",
            "SELECT * FROM t of WHERE of.now = 1",
            "refresh",
            "refresh LIMIT 5",
            "refresh materialized",
            "materialized",
            "view WHERE refresh > 1"
    })
    void wordsStayNamesInQueries(final String sql) {
        assertThat(Parser.parse(sql)).isInstanceOf(Ast.Query.class);
    }

    /// Tables and columns are created, altered and dropped under the same words.
    @Test
    void wordsStayNamesInChanges() {
        assertThat(Parser.parse("CREATE TABLE materialized (view LONG, refresh LONG)"))
                .isInstanceOfSatisfying(Ast.CreateTable.class, table -> {
                    assertThat(table.name()).isEqualTo("materialized");
                    assertThat(table.columns()).extracting(Ast.ColumnSpec::name).containsExactly("view", "refresh");
                });
        assertThat(Parser.parse("DROP TABLE materialized")).isEqualTo(new Ast.DropTable("materialized", false, 0));
        assertThat(Parser.parse("ALTER TABLE view ADD COLUMN materialized LONG")).isInstanceOf(Ast.AlterTable.class);
        assertThat(Parser.parse("INSERT INTO refresh (view) VALUES (1)")).isInstanceOfSatisfying(Ast.Insert.class,
                insert -> assertThat(insert.columns()).isEqualTo(List.of("view")));
    }

    private static int at(final String sql, final String text) {
        final int i = sql.indexOf(text);
        assertThat(i).as("offset of %s in %s", text, sql).isGreaterThanOrEqualTo(0);
        return i;
    }

    private static Ast.CreateView created(final String sql) {
        return (Ast.CreateView) Parser.parse(sql);
    }

    // the tree of `query` parsed alone, moved to where it stands in `sql` so that its positions are the same
    private static Ast.QueryBody queryIn(final String sql, final String query) {
        return ((Ast.Query) Parser.parse(" ".repeat(at(sql, query)) + query)).body();
    }

    private static CdbException refusal(final String sql) {
        try {
            Parser.parse(sql);
        } catch (final CdbException e) {
            return e;
        }
        throw new AssertionError("parsed [sql=" + sql + "]");
    }
}
