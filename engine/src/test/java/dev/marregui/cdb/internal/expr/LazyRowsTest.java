package dev.marregui.cdb.internal.expr;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// An error is that of a row whose `case`, `coalesce`, `and` or `or` asks for the value, and of no other row of its
/// page, as in PostgreSQL: an overflow, or any other. The table `t` has six rows, whose `k` is 1, 2, 9, 1000, the
/// largest LONG and NULL.
class LazyRowsTest {

    private static final String E18 = "1000000000000000000";

    @TempDir
    private static Path root;
    private static Cdb cdb;

    /// One table for the class, which no test writes.
    @BeforeAll
    static void open() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (id LONG, k LONG, s SYMBOL, v VARCHAR, d DOUBLE, u UUID, a LONG[], "
                + "x BINARY, b BOOLEAN)");
        cdb.run("INSERT INTO t VALUES (1, 1, 'one', 'uno', 1.5, 'a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11'::UUID, "
                + "ARRAY[1, 2], '\\x01'::BINARY, true), (2, 2, 'two', NULL, 2.5, NULL, ARRAY[3], '\\x02'::BINARY, "
                + "false), "
                + "(3, 9, NULL, 'nueve', NULL, NULL, NULL, NULL, NULL), (4, 1000, 'two', 'mil', 4.5, NULL, NULL, NULL, "
                + "true), (5, 9223372036854775807, 'max', 'gran', 5.5, NULL, NULL, NULL, false)");
        cdb.run("INSERT INTO t (id) VALUES (6)");
    }

    /// Closes the class's database.
    @AfterAll
    static void close() {
        cdb.close();
    }

    /// A branch, a term or a value a row does not ask for raises nothing, at any depth.
    @Test
    void aRowNotAskingForTheValueIsNoError() {
        final String product = "k * " + E18;
        assertThat(column("CASE WHEN k < 9 THEN " + product + " END")).containsExactly(E18, "2" + E18.substring(1),
                null, null, null, null);
        assertThat(column("CASE WHEN k < 9 THEN " + product + " WHEN k < 1000 THEN k ELSE 0 END"))
                .containsExactly(E18, "2" + E18.substring(1), "9", "0", "0", "0");
        assertThat(column("k IS NOT NULL AND k < 9 AND " + product + " > 0")).containsExactly("true", "true", "false",
                "false", "false", "false");
        assertThat(column("k IS NOT NULL AND (k >= 1000 OR " + product + " > " + E18 + ")")).containsExactly("false",
                "true", "true", "true", "true", "false");
        assertThat(column("coalesce(CASE WHEN k > 9 THEN k END, k * 1000000000000000000)")).containsExactly(E18,
                "2" + E18.substring(1), "9" + E18.substring(1), "1000", "9223372036854775807", null);
        assertThat(column("CASE WHEN k < 9 AND " + product + " > " + E18 + " THEN coalesce(k, k + 1) "
                + "WHEN k < 1000 THEN 0 WHEN k > 0 OR " + product + " > 0 THEN CASE WHEN k > 1000 THEN 1 ELSE k + "
                + "9223372036854774000 END END")).containsExactly("0", "2", "0", "9223372036854775000", "1", null);
    }

    /// A value and a condition of every type is the same read from the row's own page as from the whole one.
    @Test
    void valuesOfEveryType() {
        final String overflows = " AND k * " + E18 + " > 0";
        for (final String column : List.of("id", "s", "v", "d", "u", "a", "x", "b")) {
            final List<String> plain = column(column);
            final List<String> chosen = column("CASE WHEN k < 3" + overflows + " THEN " + column + " END");
            assertThat(chosen.subList(0, 2)).as(column).isEqualTo(plain.subList(0, 2));
            assertThat(chosen.subList(2, 6)).as(column).containsOnlyNulls();
        }
        assertThat(column("CASE WHEN k < 3" + overflows + " THEN s ELSE v END")).containsExactly("one", "two", "nueve",
                "mil", "gran", null);
        assertThat(column("CASE WHEN k < 3" + overflows + " THEN k ELSE d END")).containsExactly("1.0", "2.0", null,
                "4.5", "5.5", null);
    }

    /// A row that asks for the value fails, in each of the four and nested.
    @ParameterizedTest
    @ValueSource(strings = {
        "CASE WHEN k > 9 THEN k * 1000000000000000000 END",
        "CASE WHEN k * 1000000000000000000 > 0 THEN 1 END",
        "CASE WHEN k < 9 THEN 0 ELSE k * 1000000000000000000 END",
        "k * 1000000000000000000 > 0 AND k < 9",
        "k * 1000000000000000000 > 0 OR k > 9",
        "k IS NOT NULL AND k * 1000000000000000000 > 0",
        "coalesce(NULL, k * 1000000000000000000, 1)",
        "coalesce(CASE WHEN k > 9 THEN k * 1000000000000000000 END, 1)"
    })
    void aRowAskingForTheValueFails(final String expression) {
        assertThatThrownBy(() -> column(expression)).as(expression).isInstanceOf(CdbException.class)
                .hasMessageStartingWith("value out of range for LONG [operation=*, left=");
    }

    /// A lambda reads the columns of the row's own page too; its arithmetic is the exact one of JSON, which has no
    /// range to leave.
    @Test
    void aLambdaInACondition() {
        assertThat(column("CASE WHEN json_any('[5, 7]'::JSON, e => e > k + 4) THEN k * " + E18
                + " WHEN k < 10 THEN 0 END")).containsExactly(E18, "2" + E18.substring(1), "0", null, null, null);
        assertThat(column("k > 1 AND json_any('[2000000000000000000]'::JSON, e => e < k * " + E18 + ")").subList(0, 5))
                .containsExactly("false", "false", "true", "true", "true");
    }

    /// Any other error of a branch is raised for a row that takes the branch, and not when none does.
    @Test
    void anotherErrorIsOfARowThatAsksToo() {
        assertThat(column("CASE WHEN k < 0 THEN substring(v, 1, 0 - id) ELSE 'x' END")).containsOnly("x");
        assertThatThrownBy(() -> column("CASE WHEN k > 9 THEN substring(v, 1, 0 - id) ELSE 'x' END"))
                .isInstanceOf(CdbException.class).hasMessageNotContaining("out of range");
    }

    /// A function that gives a new value each time is asked once a page, before or after the operand that overflowed.
    @Test
    void aNewValueEachTimeIsTakenOnce() {
        final String sequence = "timestamp_sequence(0::TIMESTAMP, 1)::LONG";
        final String product = "x * 4000000000000000000";
        for (final String expression : List.of("CASE WHEN x < 3 THEN " + product + " ELSE " + sequence + " END",
                "CASE WHEN x > 2 THEN " + sequence + " ELSE " + product + " END")) {
            final CdbResult result = cdb.run("SELECT " + expression + " FROM long_sequence(6)");
            final long[] expected = {4_000_000_000_000_000_000L, 8_000_000_000_000_000_000L, 2, 3, 4, 5};
            for (int i = 0; i < expected.length; i++) {
                assertThat(result.getLong(i, 0)).as(expression + " row " + i).isEqualTo(expected[i]);
            }
        }
    }

    /// The first row whose step leaves the range is named, past rows with a NULL step or a NULL time.
    @Test
    void theFirstStepOutOfRange() {
        assertThatThrownBy(() -> cdb.run("SELECT dateadd('h', CASE WHEN x <> 2 THEN x * x * x * 1000000000 END, "
                + "CASE WHEN x <> 3 THEN 0::TIMESTAMP END) FROM long_sequence(5)")).isInstanceOf(CdbException.class)
                .hasMessage("value out of range for TIMESTAMP [operation=dateadd, left=0, right=64000000000]");
    }

    /// Pages before, with and after the rows that overflow answer alike, and a filter keeps the rows it should.
    @Test
    void manyPages() {
        final CdbResult result = cdb.run("SELECT CASE WHEN x % 1000 < 10 THEN (x % 1000) * 900000000000000000 "
                + "WHEN x % 2 = 0 THEN x END FROM long_sequence(5000)");
        for (int i = 0; i < 5000; i++) {
            final long x = i + 1L;
            final long expected = x % 1000 < 10 ? x % 1000 * 900_000_000_000_000_000L
                    : x % 2 == 0 ? x : Long.MIN_VALUE;
            assertThat(result.getLong(i, 0)).as("x = %s", x).isEqualTo(expected);
        }
        assertThat(cdb.run("SELECT x FROM long_sequence(5000) WHERE x % 1000 < 10 "
                + "AND x % 1000 * 900000000000000000 > 0").rowCount()).isEqualTo(45);
    }

    // the expression for each row of t, by id, as text, NULL as null
    private static List<String> column(final String expression) {
        final CdbResult result = cdb.run("SELECT (" + expression + ")::VARCHAR FROM t ORDER BY id");
        final List<String> values = new ArrayList<>();
        for (int i = 0; i < result.rowCount(); i++) {
            values.add(result.getText(i, 0));
        }
        return values;
    }
}
