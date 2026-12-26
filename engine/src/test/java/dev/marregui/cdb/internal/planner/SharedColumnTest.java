package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;
import java.util.StringJoiner;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.sql.Parser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Which expressions of a statement share one computed column, a group's key, an aggregate, a window or the output an
/// ORDER BY names: only those that are the same expression. A column whose name is spelt as another expression is that
/// column, and a name that finds its column in one spelling finds it in the others.
class SharedColumnTest {

    @TempDir
    private static Path root;

    // read by every test, written only here
    private static Cdb db;

    /// Table `t` of `g` and `x`; table `n`, whose columns are named as expressions over its `x` print.
    @BeforeAll
    static void open() {
        db = Cdb.open(root);
        db.run("create table t (g long, x long)");
        db.run("insert into t values (1, 1), (2, 1), (4, 2)");
        db.run("create table n (x long, \"x + 1\" long, \"n.x\" long, \"row_number()\" long)");
        db.run("insert into n values (1, 100, 50, 9), (2, 200, 60, 8)");
    }

    /// The database is the class's own.
    @AfterAll
    static void close() {
        db.close();
    }

    /// An expression and a column named as it prints are each their own value, in one select list, as keys and as
    /// arguments of aggregates.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
            "select max(\"x * 2\") from (select g x, x * 2 from t) ; 4",
            "select max(x * 2), max(\"x * 2\") from (select g x, x * 2 from t) ; 8 4",
            "select max(\"x * 2\"), max(x * 2) from (select g x, x * 2 from t) ; 4 8",
            "select sum(x), \"sum(x)\" from (select x, sum(g) \"sum(x)\" from t group by x) order by 2 ; 1 3, 2 4",
            "select sum(n.x), sum(\"n.x\") from n ; 3 110",
            "select sum(\"n.x\"), sum(n.x) from n ; 110 3",
            "select x + 1, \"x + 1\", count() from n group by x + 1, \"x + 1\" order by 1 ; 2 100 1, 3 200 1",
            "select x + 1, \"x + 1\", count() from n order by 1 ; 2 100 1, 3 200 1",
            "select sum(x + 1), sum(\"x + 1\") from n ; 5 300",
            "select x, max(\"x + 1\") over (order by x), max(x + 1) over (order by x) from n ; 1 100 2, 2 200 3",
            "select x, x + 1 as y from n order by \"x + 1\" desc ; 2 3, 1 2",
            "select count() from (select x = 1 a, g = 1 b from t) group by (a = b) is null, a = (b is null) order by 1"
                    + " ; 1, 2",
    })
    void onlyTheSameExpressionSharesAColumn(final String sql, final String rows) {
        assertThat(rows(sql)).isEqualTo(rows);
    }

    /// A group's key and an output are found by their name quoted, qualified, in capitals, by an alias, by a position
    /// and by the same expression.
    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
            "select x, count() from t group by x order by x ; 1 2, 2 1",
            "select t.x, count() from t group by x order by x ; 1 2, 2 1",
            "select x, count() from t group by t.x order by t.x ; 1 2, 2 1",
            "select \"X\", count() from t group by T.x order by \"T\".\"X\" ; 1 2, 2 1",
            "select x, count() from t group by \"X\" order by x desc ; 2 1, 1 2",
            "select x as k, count() from t group by k order by K ; 1 2, 2 1",
            "select x as k, count() from t group by \"K\" order by \"k\" ; 1 2, 2 1",
            "select x as k, count() from t group by 1 order by 1 desc ; 2 1, 1 2",
            "select x + 1, count() from t group by X + 1 order by x+1 desc ; 3 1, 2 2",
            "select x + 1, count() from t group by x + 1 order by \"X + 1\" desc ; 3 1, 2 2",
            "select x + 1, count() from t group by x + 1 having \"x + 1\" > 2 ; 3 1",
            "select x + 1 as y, count() from t group by y order by \"x + 1\" desc ; 3 1, 2 2",
            "select x, sum(g) from t group by x order by sum(g) desc ; 2 4, 1 3",
            "select x, sum(g) from t group by x order by \"sum(g)\" ; 1 3, 2 4",
            "select x, sum(g) from t group by x order by SUM(\"G\") desc ; 2 4, 1 3",
            "select x, sum(g) from t group by x having sum(G) > 3 ; 2 4",
            "select g from t order by \"G\" desc ; 4, 2, 1",
            "select g from t order by t.g desc ; 4, 2, 1",
            "select distinct x from t order by X desc ; 2, 1",
            "select distinct t.x from t order by T.X desc ; 2, 1",
            "select g, row_number() over (order by g) from t order by \"row_number()\" desc ; 4 3, 2 2, 1 1",
            "select g + 1 as y from t order by \"g + 1\" desc ; 5, 3, 2",
            "select distinct x + 1 as y from t order by \"x + 1\" desc ; 3, 2",
            "select t.g from t order by \"t.g\" desc ; 4, 2, 1",
            "select t.g as k from t order by \"t.g\" desc ; 4, 2, 1",
            "select x, sum(g) s from t group by x order by \"sum(g)\" desc ; 2 4, 1 3",
            "select t.x, count() from t group by t.x having \"t.x\" > 1 ; 2 1",
            "select x + 1, count() from t group by x + 1 order by \"x + 1\" + 0 desc ; 3 1, 2 2",
            "select x + 1 as y from n order by \"x + 1\" desc ; 3, 2",
    })
    void aNameIsFoundInEverySpelling(final String sql, final String rows) {
        assertThat(rows(sql)).isEqualTo(rows);
        // as a PostgreSQL client's statement with a parameter is planned
        assertThat(ScopedValue.where(Parser.PARAMETER_NULL_TYPES, _ -> null).call(() -> rows(sql))).isEqualTo(rows);
    }

    /// The columns of `*` beside an aggregate of the same names, and a name that is no key, keep their answers: the
    /// first groups by every column, the second is refused.
    @Test
    void starsGroupAndOtherColumnsAreRefused() {
        assertThat(rows("select t.*, count() from t order by g")).isEqualTo("1 1 1, 2 1 1, 4 2 1");
        assertThatThrownBy(() -> db.run("select g, count() from t group by x")).isInstanceOf(CdbException.class);
        assertThatThrownBy(() -> db.run("select \"x + 1\", count() from n group by x + 1"))
                .isInstanceOf(CdbException.class);
    }

    /// The rows of numbers `sql` answers: the cells of a row apart by a space, the rows by a comma.
    private static String rows(final String sql) {
        final CdbResult result = db.run(sql);
        final StringJoiner rows = new StringJoiner(", ");
        for (int r = 0; r < result.rowCount(); r++) {
            final StringJoiner cells = new StringJoiner(" ");
            for (int c = 0; c < result.columnCount(); c++) {
                cells.add(result.isNull(r, c) ? "null" : String.valueOf(result.getLong(r, c)));
            }
            rows.add(cells.toString());
        }
        return rows.toString();
    }
}
