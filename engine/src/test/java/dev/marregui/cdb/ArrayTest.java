package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.internal.request.WireTexts;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Arrays in statements: the DDL that takes them, literals, elements, slices, casts and functions by example, the
/// statements that write and fold them, and what would order or hash them, each refused by its message.
class ArrayTest {

    private static final int WIDE_ROWS = 200;
    private static final int WIDE_ELEMENTS = 10_000;
    /// The wide rows hold 16 MB of elements.
    private static final long SMALL_BYTES = 4L << 20;
    private static final long LARGE_BYTES = 1L << 30;

    @TempDir
    private Path root;

    private Cdb cdb;

    @BeforeEach
    void create() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG, d DOUBLE[], l LONG[]) TIMESTAMP(ts) PARTITION BY DAY");
        try (final CdbAppender appender = cdb.appender()) {
            appender.table("t").longColumn("n", 1L).doubleArrayColumn("d", new double[]{1.5, 2.5})
                    .longArrayColumn("l", new long[]{1L}).at(0L);
            appender.table("t").longColumn("n", 2L).doubleArrayColumn("d", new double[0]).at(1L);
            appender.table("t").longColumn("n", 3L).at(2L);
        }
    }

    @AfterEach
    void close() {
        cdb.close();
    }

    /// `ALTER TABLE` adds, renames and drops an array column; the rows there before read NULL in the added one.
    @Test
    void alterTableTakesArrays() {
        cdb.run("ALTER TABLE t ADD COLUMN e DOUBLE[]");
        cdb.run("ALTER TABLE t RENAME COLUMN d TO f");
        final CdbResult rows = cdb.run("SELECT e, f FROM t ORDER BY ts");
        assertThat(rows.type(0)).isEqualTo(CdbType.DOUBLE_ARRAY);
        assertThat(rows.isNull(0, 0)).isTrue();
        assertThat(rows.getDoubleArray(0, 1)).containsExactly(1.5, 2.5);
        cdb.run("ALTER TABLE t DROP COLUMN f");
        assertThat(cdb.run("SELECT * FROM t").columnCount()).isEqualTo(4);
    }

    /// An array is neither a designated timestamp nor a dedup key: each table is refused by the type's name.
    @ParameterizedTest
    @ValueSource(strings = {
            "CREATE TABLE x (a LONG[], n LONG) TIMESTAMP(a) PARTITION BY DAY",
            "CREATE TABLE x (ts TIMESTAMP, a LONG[]) TIMESTAMP(ts) PARTITION BY DAY DEDUP UPSERT KEYS(ts, a)",
    })
    void anArrayIsNoTimestampAndNoKey(final String sql) {
        assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class).hasMessageContaining("LONG[]");
        assertThatThrownBy(() -> cdb.run("SELECT * FROM x")).isInstanceOf(CdbException.class);
    }

    /// Statements that only pass an array on return it: a filter on another column, a join, an order by another column,
    /// a subquery, a union that keeps every row, a copy into another table, and a count of the arrays there.
    @Test
    void statementsPassArraysOn() {
        assertDoubles("SELECT d FROM t WHERE n = 1");
        assertDoubles("SELECT d FROM t ORDER BY n LIMIT 1");
        assertDoubles("SELECT q.d FROM (SELECT n, d FROM t) q WHERE q.n < 2");
        assertDoubles("SELECT a.d FROM t a JOIN t b ON a.n = b.n WHERE b.n = 1");
        assertDoubles("SELECT d FROM t WHERE n = 1 UNION ALL SELECT d FROM t WHERE n = 9");
        cdb.run("CREATE TABLE copied (ts TIMESTAMP, d DOUBLE[]) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO copied SELECT ts, d FROM t");
        assertDoubles("SELECT d FROM copied ORDER BY ts LIMIT 1");
        assertThat(cdb.run("SELECT count(d), count() FROM t").getLong(0, 0)).isEqualTo(2L);
        assertThat(cdb.run("SELECT n FROM t WHERE d IS NULL").getLong(0, 0)).isEqualTo(3L);
        assertThat(cdb.run("SELECT count() FROM t WHERE d IS NOT NULL").getLong(0, 0)).isEqualTo(2L);
    }

    /// What would order, hash, group or convert an array is refused before a row is read, naming the array's type.
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT d FROM t ORDER BY d",
            "SELECT d, count() FROM t GROUP BY d",
            "SELECT DISTINCT d FROM t",
            "SELECT d FROM t UNION SELECT d FROM t",
            "SELECT d FROM t EXCEPT SELECT d FROM t",
            "SELECT a.n FROM t a JOIN t b ON a.d = b.d",
            "SELECT n FROM t WHERE d < d",
            "SELECT n FROM t WHERE d IN (SELECT d FROM t)",
            "SELECT count(DISTINCT d) FROM t",
            "SELECT count_distinct(d) FROM t",
            "SELECT min(d) FROM t",
            "SELECT sum(d) FROM t",
            "SELECT row_number() OVER (PARTITION BY d) FROM t",
            "SELECT row_number() OVER (ORDER BY d) FROM t",
            "SELECT ts, d, count() FROM t SAMPLE BY 1h",
            "SELECT length(d) FROM t",
            "SELECT d % 2 FROM t",
            "SELECT -d FROM t",
    })
    void whatInterpretsAnArrayIsRefused(final String sql) {
        assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class).hasMessageContaining("DOUBLE[]");
    }

    /// The refusals of what needs an order or a key say what cannot be done with an array and name its type.
    @ParameterizedTest
    @CsvSource(delimiter = '~', quoteCharacter = '`', textBlock = """
            SELECT n FROM t WHERE d < d ~cannot apply function to argument types [function=<, args=[DOUBLE[], DOUBLE[]]]
            SELECT n FROM t WHERE l > d ~ cannot apply function to argument types [function=>, args=[LONG[], DOUBLE[]]]
            SELECT n FROM t ORDER BY d ~ cannot order by an array [type=DOUBLE[]]
            SELECT count() FROM t GROUP BY l ~ cannot group by an array [type=LONG[]]
            SELECT DISTINCT d FROM t ~ cannot take distinct rows of an array [type=DOUBLE[]]
            SELECT a.n FROM t a JOIN t b ON a.d = b.d ~ cannot join on an array [type=DOUBLE[]]
            SELECT a.n FROM t a JOIN t b ON a.d IS NOT DISTINCT FROM b.d ~ cannot join on an array [type=DOUBLE[]]
            SELECT a.n FROM t a LEFT JOIN t b ON a.n = b.n AND a.l = b.l ~ cannot join on an array [type=LONG[]]
            SELECT ts, l, count() FROM t SAMPLE BY 1h ~ cannot group by an array [type=LONG[]]
            CREATE TABLE x (ts TIMESTAMP, a LONG[]) TIMESTAMP(ts) PARTITION BY DAY DEDUP UPSERT KEYS(ts, a) \
            ~ cannot dedup by array column [column=a, type=LONG[]]
            CREATE TABLE x (a LONG[]) TIMESTAMP(a) ~ cannot designate non-timestamp column [column=a, type=LONG[]]
            SELECT n FROM t WHERE d = '[1.0]' \
            ~ cannot apply function to argument types [function==, args=[DOUBLE[], VARCHAR]]
            SELECT n FROM t WHERE d = JSON: [1] ~ cannot compare an array with JSON; cast one of them [type=DOUBLE[]]
            SELECT ARRAY[] ~ cannot type an empty array; write ARRAY[]::DOUBLE[] or ARRAY[]::LONG[]
            SELECT ARRAY['a'] ~ cannot apply function to argument types [function=array literal, args=[VARCHAR]]
            SELECT ARRAY[ARRAY[1]] ~ cannot apply function to argument types [function=array literal, args=[LONG[]]]
            SELECT dim_length(d, 2) FROM t ~ cannot measure a dimension the array does not have \
            [dimension=2, dimensions=1]
            SELECT d + ARRAY[1] FROM t WHERE n = 1 ~ cannot combine arrays of different lengths [left=2, right=1]
            SELECT dot_product(ARRAY[1], d) FROM t WHERE n = 1 \
            ~ cannot combine arrays of different lengths [left=1, right=2]
            """)
    void aRefusalSaysWhy(final String sql, final String message) {
        assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class).hasMessageStartingWith(message);
    }

    /// An array column no statement names changes no answer: each statement orders, folds or joins by others.
    @ParameterizedTest
    @CsvSource(delimiter = '~', textBlock = """
            SELECT n FROM t LATEST ON ts PARTITION BY n ~ 1,2,3
            SELECT count() n FROM (SELECT n FROM t LATEST ON ts PARTITION BY n) ~ 3
            SELECT ts, sum(n) n FROM t SAMPLE BY 1h FILL(PREV) ~ 6
            SELECT row_number() OVER (PARTITION BY ts ORDER BY n) n FROM t ~ 1,1,1
            SELECT sum(n) OVER (ORDER BY ts) n FROM t ~ 1.0,3.0,6.0
            SELECT lag(n, 1, 0) OVER (ORDER BY ts) n FROM t ~ 0,1,2
            SELECT a.n FROM t a JOIN t b ON a.n = b.n ~ 1,2,3
            SELECT a.n FROM t a LEFT JOIN t b ON a.n = b.n ~ 1,2,3
            SELECT a.n FROM t a ASOF JOIN t b ON a.n = b.n ~ 1,2,3
            SELECT a.n FROM t a CROSS JOIN t b WHERE b.n = 1 ~ 1,2,3
            SELECT DISTINCT n FROM t ~ 1,2,3
            SELECT n FROM t UNION SELECT n FROM t ~ 1,2,3
            SELECT n FROM t WHERE n IN (SELECT n FROM t WHERE n > 1) ~ 2,3
            SELECT n FROM t GROUP BY n ~ 1,2,3
            SELECT n FROM t ORDER BY n DESC LIMIT 2 ~ 3,2
            SELECT count() n FROM t ~ 3
            """)
    void anArrayBesideWhatAStatementNamesChangesNothing(final String sql, final String expected) {
        assertThat(String.join(",", texts("SELECT n::VARCHAR FROM (" + sql + ')'))).isEqualTo(expected);
    }

    /// `LATEST ON` answers arrays, and takes a table an array column was added to.
    @Test
    void latestOnTakesArrays() {
        cdb.run("ALTER TABLE t ADD COLUMN e LONG[]");
        assertThat(texts("SELECT n::VARCHAR FROM t LATEST ON ts PARTITION BY n")).containsExactly("1", "2", "3");
        assertThat(texts("SELECT d::VARCHAR, l::VARCHAR, e::VARCHAR FROM t LATEST ON ts PARTITION BY n"))
                .containsExactly("[1.5,2.5]|[1]|NULL", "[]|NULL|NULL", "NULL|NULL|NULL");
        assertThatThrownBy(() -> cdb.run("SELECT n FROM t LATEST ON ts PARTITION BY d"))
                .isInstanceOf(CdbException.class).hasMessage("cannot partition by an array [type=DOUBLE[]]");
    }

    /// `UPDATE` and `DELETE` over other columns leave the arrays of the rows they rewrite and keep.
    @Test
    void anUpdateOfAnotherColumnKeepsTheArrays() {
        cdb.run("UPDATE t SET n = n + 10 WHERE n < 3");
        cdb.run("DELETE FROM t WHERE n = 12");
        assertThat(texts("SELECT n::VARCHAR, d::VARCHAR, l::VARCHAR FROM t ORDER BY ts"))
                .containsExactly("11|[1.5,2.5]|[1]", "3|NULL|NULL");
    }

    /// Literals, elements, slices, casts, operators and functions, each beside its value in the text form of an array.
    @ParameterizedTest
    @CsvSource(delimiter = '~', quoteCharacter = '`', nullValues = "NULL", textBlock = """
            ARRAY[1, 2] ~ [1,2]
            ARRAY[n, n + 0.5] ~ [1.0,1.5]
            ARRAY[1, NULL] ~ [1,null]
            ARRAY[]::DOUBLE[] ~ []
            d[1] ~ 1.5
            d[n + 1] ~ 2.5
            d[0] ~ NULL
            d[3] ~ NULL
            d[NULL] ~ NULL
            ARRAY[7, 8, 9][2:3] ~ [8]
            ARRAY[7, 8, 9][2:] ~ [8,9]
            ARRAY[7, 8, 9][-4:9] ~ [7,8,9]
            ARRAY[7, 8, 9][3:2] ~ []
            ARRAY[7, 8, 9][2:][2] ~ 9
            d = ARRAY[1.5, 2.5] ~ true
            d <> l ~ true
            ARRAY[1, NULL] = ARRAY[1.0, NULL] ~ true
            ARRAY[0.0] = ARRAY[-0.0] ~ true
            coalesce(NULL::LONG[], d) ~ [1.5,2.5]
            CASE WHEN n = 1 THEN l ELSE d END ~ [1.0]
            CASE WHEN n = 1 THEN d ELSE l END[2] ~ 2.5
            CAST(ARRAY[1.9, -1.9, 2.5, 1e300, NULL] AS LONG[]) ~ [2,-2,3,null,null]
            CAST('[1.0, 2, null]' AS DOUBLE[]) ~ [1.0,2.0,null]
            CAST(lower('[1.0, x]') AS DOUBLE[]) ~ NULL
            CAST(JSON: [1, 2.5, null] AS DOUBLE[]) ~ [1.0,2.5,null]
            CAST(json_object('a', 1) AS DOUBLE[]) ~ NULL
            CAST(JSON: null AS DOUBLE[]) ~ NULL
            ARRAY[1.5, NULL]::JSON ~ [1.5,null]
            d || 'x' ~ [1.5,2.5]x
            dim_length(d, 1) ~ 2
            array_count(ARRAY[1, NULL]) ~ 1
            array_sum(d) ~ 4.0
            array_avg(ARRAY[1, 2, NULL]) ~ 1.5
            array_min(d) ~ 1.5
            array_max(ARRAY[3, NULL]) ~ 3
            array_max(ARRAY[]::LONG[]) ~ NULL
            dot_product(d, ARRAY[2, 4]) ~ 13.0
            array_cum_sum(ARRAY[1, NULL, 3]) ~ [1,1,4]
            array_position(d, 2.5) ~ 2
            array_position(d, 7) ~ NULL
            d + ARRAY[1, 1] ~ [2.5,3.5]
            d * 2 ~ [3.0,5.0]
            10 / ARRAY[2, 0] ~ [5,null]
            """)
    void anExpressionAnswers(final String expression, final String expected) {
        final CdbResult rows = cdb.run("SELECT (" + expression + ")::VARCHAR FROM t WHERE n = 1");
        assertThat(rows.isNull(0, 0) ? null : rows.getText(0, 0)).isEqualTo(expected);
    }

    /// Whole numbers make a `LONG[]`, one number with a fraction a `DOUBLE[]`.
    @Test
    void aLiteralTakesTheTypeOfItsElements() {
        final CdbResult rows = cdb.run("SELECT ARRAY[1, 2], ARRAY[1, 2.5], ARRAY[1, 2][1], ARRAY[1.5][1:]");
        assertThat(rows.type(0)).isEqualTo(CdbType.LONG_ARRAY);
        assertThat(rows.type(1)).isEqualTo(CdbType.DOUBLE_ARRAY);
        assertThat(rows.type(2)).isEqualTo(CdbType.LONG);
        assertThat(rows.type(3)).isEqualTo(CdbType.DOUBLE_ARRAY);
    }

    /// Brackets are a JSON array where a value starts, and an element of what stands before them.
    @Test
    void aJsonArrayStaysOne() {
        final CdbResult rows = cdb.run(
                "SELECT [1, 2], json_any([[1], [2]], x => x[0] > 1), '{\"a\":[5]}' ->> 'a', [] FROM t LIMIT 1");
        assertThat(rows.type(0)).isEqualTo(CdbType.JSON);
        assertThat(rows.getText(0, 0)).isEqualTo("[1, 2]");
        assertThat(rows.getBoolean(0, 1)).isTrue();
        assertThat(rows.getText(0, 2)).isEqualTo("[5]");
        assertThat(rows.getText(0, 3)).isEqualTo("[]");
    }

    /// `INSERT … VALUES`, `INSERT … SELECT` and `UPDATE` store array expressions, a `LONG[]` in a `DOUBLE[]` too.
    @Test
    void statementsWriteArrayExpressions() {
        cdb.run("INSERT INTO t (ts, n, d, l) VALUES (3, 4, ARRAY[1, 2], ARRAY[3, NULL])");
        cdb.run("INSERT INTO t SELECT dateadd('s', 1, ts), n + 1, d * 2, l[1:2] FROM t WHERE n = 4");
        cdb.run("UPDATE t SET d = d + 1, l = ARRAY[n] WHERE n = 5");
        assertThat(texts("SELECT d::VARCHAR, l::VARCHAR FROM t WHERE n > 3 ORDER BY n"))
                .containsExactly("[1.0,2.0]|[3,null]", "[3.0,5.0]|[5]");
    }

    /// The element aggregates answer as long an array as their longest input; `first`, `last` and `count` take arrays.
    @Test
    void aggregatesFoldArrays() {
        cdb.run("INSERT INTO t (ts, n, d) VALUES (3600000000, 4, ARRAY[0.5, NULL, 4])");
        assertThat(texts("SELECT array_elem_sum(d)::VARCHAR, array_elem_avg(d)::VARCHAR, array_elem_min(d)::VARCHAR, "
                + "array_elem_max(d)::VARCHAR, first(d)::VARCHAR, last(d)::VARCHAR, count(d)::VARCHAR FROM t"))
                .containsExactly("[2.0,2.5,4.0]|[1.0,2.5,4.0]|[0.5,2.5,4.0]|[1.5,2.5,4.0]|[1.5,2.5]|[0.5,null,4.0]|3");
        assertThat(texts("SELECT m::VARCHAR FROM (SELECT ts, array_elem_max(d) m FROM t SAMPLE BY 30m FILL(PREV))"))
                .containsExactly("[1.5,2.5]", "[1.5,2.5]", "[0.5,null,4.0]");
        assertThat(texts("SELECT m::VARCHAR FROM (SELECT ts, array_elem_max(d) m FROM t SAMPLE BY 30m FILL(0))"))
                .containsExactly("[1.5,2.5]", "NULL", "[0.5,null,4.0]");
    }

    /// The arrays an aggregate or `LATEST ON` keeps count as query memory: a small budget refuses them, a large one
    /// ends empty.
    @ParameterizedTest
    @ValueSource(strings = {
            "first(d) a FROM wide GROUP BY n",
            "last(d) a FROM wide GROUP BY n",
            "array_elem_sum(d) a FROM wide GROUP BY n",
            "array_elem_avg(d) a FROM wide GROUP BY n",
            "array_elem_min(d) a FROM wide GROUP BY n",
            "array_elem_max(d) a FROM wide GROUP BY n",
            "d a FROM wide LATEST ON ts PARTITION BY n",
    })
    void keptArraysCountAsMemory(final String kept) {
        cdb.run("CREATE TABLE wide (ts TIMESTAMP, n LONG, d DOUBLE[]) TIMESTAMP(ts) PARTITION BY DAY");
        try (final CdbAppender appender = cdb.appender()) {
            for (int i = 0; i < WIDE_ROWS; i++) {
                appender.table("wide").longColumn("n", i).doubleArrayColumn("d", new double[WIDE_ELEMENTS]).at(i);
            }
        }
        final String sql = "SELECT count() FROM (SELECT n, " + kept + ") WHERE a IS NOT NULL";
        final QueryMemory.Budget small = new QueryMemory.Budget(SMALL_BYTES);
        assertThatThrownBy(() -> QueryMemory.scoped(small, () -> cdb.run(sql)))
                .isInstanceOfSatisfying(CdbException.class, e -> assertThat(e.isOverMemory()).isTrue());
        assertThat(small.usedBytes()).isZero();
        final QueryMemory.Budget large = new QueryMemory.Budget(LARGE_BYTES);
        assertThat(QueryMemory.scoped(large, () -> cdb.run(sql)).getLong(0, 0)).isEqualTo(WIDE_ROWS);
        assertThat(large.usedBytes()).isZero();
    }

    /// A value of another type written into an array column is refused, naming both.
    @ParameterizedTest
    @CsvSource({"'1', LONG", "'''[1.0]''', VARCHAR", "1.5, DOUBLE"})
    void anotherTypeIsNotStoredAsAnArray(final String value, final String type) {
        assertThatThrownBy(() -> cdb.run("INSERT INTO t (ts, d) VALUES (9, " + value + ')'))
                .isInstanceOf(CdbException.class).hasMessageContaining("DOUBLE[]").hasMessageContaining(type);
        assertThat(cdb.run("SELECT count() FROM t").getLong(0, 0)).isEqualTo(3L);
    }

    /// The text form of a client's own, read by the reader its session binds, is an array where one is wanted: in an
    /// `INSERT`, an `UPDATE` and a comparison. A text column keeps the text.
    @Test
    void aClientsTextIsAnArrayWhereOneIsWanted() {
        final WireTexts reader = (text, _) -> text.startsWith("{")
                ? '[' + text.substring(1, text.length() - 1) + ']' : null;
        cdb.run("ALTER TABLE t ADD COLUMN s VARCHAR");
        ScopedValue.where(Parser.WIRE_TEXTS, reader).run(() -> {
            cdb.run("INSERT INTO t (ts, n, d, l, s) VALUES (3, 4, '{4.5}', '{7}', '{4.5}')");
            cdb.run("UPDATE t SET d = '{2.5,3.5}' WHERE n = 1");
            assertThat(cdb.run("SELECT n FROM t WHERE d = '{2.5,3.5}'").getLong(0, 0)).isEqualTo(1L);
            assertThatThrownBy(() -> cdb.run("UPDATE t SET d = '[1.0]'")).isInstanceOf(CdbException.class);
        });
        final CdbResult rows = cdb.run("SELECT d, l, s FROM t WHERE n IN (1, 4) ORDER BY ts");
        assertThat(rows.getDoubleArray(0, 0)).containsExactly(2.5, 3.5);
        assertThat(rows.getDoubleArray(1, 0)).containsExactly(4.5);
        assertThat(rows.getLongArray(1, 1)).containsExactly(7L);
        assertThat(rows.getText(1, 2)).isEqualTo("{4.5}");
        assertThatThrownBy(() -> cdb.run("UPDATE t SET d = '{1.5}'")).isInstanceOf(CdbException.class);
    }

    /// A JSON array goes into the array column that is there, a whole number into either type and any other only into
    /// a `DOUBLE[]`; an element the column cannot hold is refused by its place.
    @Test
    void aJsonArrayIsWritten() {
        try (final CdbAppender appender = cdb.appender()) {
            appender.table("t").longColumn("n", 4L);
            Store.ingestJsonArray(appender, "d", "[1, null, -2.5e1]");
            Store.ingestJsonArray(appender, "l", "[9223372036854775807,null]");
            appender.at(3L);
            appender.table("t");
            assertThatThrownBy(() -> {
                Store.ingestJsonArray(appender, "l", "[1,1.0]");
                appender.at(4L);
            }).isInstanceOf(CdbException.class).hasMessageContaining("columnType=LONG[], index=1");
        }
        final CdbResult rows = cdb.run("SELECT d, l FROM t WHERE n = 4");
        assertThat(rows.getDoubleArray(0, 0)).containsExactly(1.0, Double.NaN, -25.0);
        assertThat(rows.getLongArray(0, 1)).containsExactly(Long.MAX_VALUE, Long.MIN_VALUE);
        assertThat(cdb.run("SELECT count() FROM t").getLong(0, 0)).isEqualTo(4L);
    }

    /// NULL is written into an array column by an `INSERT` and by an `UPDATE`.
    @Test
    void nullIsWritten() {
        cdb.run("INSERT INTO t (ts, n, d) VALUES (3, 4, NULL)");
        cdb.run("UPDATE t SET d = NULL WHERE n = 1");
        assertThat(cdb.run("SELECT count(d) FROM t").getLong(0, 0)).isEqualTo(1L);
    }

    private List<String> texts(final String sql) {
        final CdbResult result = cdb.run(sql);
        final List<String> rows = new ArrayList<>(result.rowCount());
        for (int row = 0; row < result.rowCount(); row++) {
            final StringJoiner cells = new StringJoiner("|");
            for (int column = 0; column < result.columnCount(); column++) {
                cells.add(result.isNull(row, column) ? "NULL" : result.getText(row, column));
            }
            rows.add(cells.toString());
        }
        return rows;
    }

    private void assertDoubles(final String sql) {
        final CdbResult rows = cdb.run(sql);
        assertThat(rows.rowCount()).as(sql).isEqualTo(1);
        assertThat(rows.getDoubleArray(0, 0)).as(sql).containsExactly(1.5, 2.5);
    }
}
