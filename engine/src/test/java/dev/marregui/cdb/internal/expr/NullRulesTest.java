package dev.marregui.cdb.internal.expr;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;

/// What a NULL makes of each condition, as PostgreSQL 18 answers it. The table `t` has one column of each type and
/// three rows: a value, a larger one and NULL, so the rows of `t a CROSS JOIN t b` are every pair of them.
class NullRulesTest {

    private static final List<String> OPERATORS = List.of("=", "!=", "<", "<=", ">", ">=", "IS DISTINCT FROM",
            "IS NOT DISTINCT FROM");
    private static final int ROWS = 3;

    @TempDir
    private static Path root;
    private static Cdb cdb;

    /// One table for the class, which no test writes.
    @BeforeAll
    static void open() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (id LONG, l LONG, d DOUBLE, b BOOLEAN, s SYMBOL, v VARCHAR, u UUID, j JSON, "
                + "a DOUBLE[], n TIMESTAMP_NS)");
        cdb.run("INSERT INTO t VALUES (0, 1, 1.5, false, 'a', 'a', '10000000-0000-4000-8000-000000000000'::UUID, "
                + "JSON: 1, ARRAY[1.0], '2026-01-01'::TIMESTAMP_NS), "
                + "(1, 2, 2.5, true, 'b', 'b', '20000000-0000-4000-8000-000000000000'::UUID, JSON: 2, ARRAY[2.0], "
                + "'2026-01-02'::TIMESTAMP_NS)");
        cdb.run("INSERT INTO t (id) VALUES (2)");
    }

    /// Closes the class's database.
    @AfterAll
    static void close() {
        cdb.close();
    }

    /// The comparisons of two columns over every pair of a type's values: NULL beside a NULL, but for the two that hold
    /// NULL for one value.
    @ParameterizedTest
    @ValueSource(strings = {"l", "d", "b", "s", "v", "u", "j", "n"})
    void comparesTwoColumns(final String column) {
        for (final String operator : OPERATORS) {
            comparesTwoColumns(column, operator);
        }
    }

    /// Arrays are equal or not by the same rules.
    @ParameterizedTest
    @ValueSource(strings = {"=", "!=", "IS DISTINCT FROM", "IS NOT DISTINCT FROM"})
    void comparesTwoArrays(final String operator) {
        comparesTwoColumns("a", operator);
    }

    /// BETWEEN is `x >= low AND x <= high`, so reversed bounds hold nothing and the bound a value is beyond makes it
    /// false beside a NULL; BETWEEN SYMMETRIC is that or the same with the bounds swapped.
    @ParameterizedTest
    @ValueSource(strings = {"l", "d", "s", "v", "u", "j", "n"})
    void betweenEveryPairOfBounds(final String column) {
        final CdbResult result = cdb.run(("SELECT a.id, b.id, c.id, a.%1$s BETWEEN b.%1$s AND c.%1$s, "
                + "a.%1$s BETWEEN SYMMETRIC b.%1$s AND c.%1$s FROM t a CROSS JOIN t b CROSS JOIN t c")
                .formatted(column));
        assertThat(result.rowCount()).isEqualTo(ROWS * ROWS * ROWS);
        for (int i = 0; i < result.rowCount(); i++) {
            final long x = result.getLong(i, 0);
            final long low = result.getLong(i, 1);
            final long high = result.getLong(i, 2);
            final String row = "%s: %d between %d and %d".formatted(column, x, low, high);
            final String within = and(holds(">=", x, low), holds("<=", x, high));
            final String swapped = and(holds(">=", x, high), holds("<=", x, low));
            assertThat(text(result, i, 3)).as(row).isEqualTo(within);
            assertThat(text(result, i, 4)).as("symmetric " + row).isEqualTo(or(within, swapped));
        }
    }

    /// A list, by constants and by columns, short and long enough to be read as a set: the answers of the row with the
    /// first value, of the row with the second and of the row of NULL.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "l IN (1) | true false null",
        "l IN (1, NULL) | true null null",
        "l NOT IN (1, NULL) | false null null",
        "l NOT IN (1) | false true null",
        "l IN (id, 7) | false false null",
        "l IN (id + 1, NULL) | true true null",
        "l NOT IN (id, NULL) | null null null",
        "d IN (1.5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18) | true false null",
        "d IN (1.5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, NULL) | true null null",
        "d NOT IN (1.5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, NULL) | false null null",
        "s IN ('a', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'k', 'l', 'm', 'n') | true false null",
        "s IN ('a', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'k', 'l', 'm', NULL) | true null null",
        "v NOT IN ('a', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'k', 'l', 'm', NULL) | false null null",
        "v IN ('a', NULL) | true null null",
        "u IN ('10000000-0000-4000-8000-000000000000') | true false null",
        "u IN ('10000000-0000-4000-8000-000000000000', NULL) | true null null",
        "u NOT IN ('10000000-0000-4000-8000-000000000000', NULL) | false null null",
        "b IN (true, NULL) | null true null",
        "b NOT IN (true) | true false null",
        "j IN (JSON: 1) | true false null",
        "j IN (JSON: 1, NULL) | true null null",
        "j NOT IN (JSON: 1, NULL) | false null null",
        "j IN (JSON: 7, j) | true true null",
        "j IN (JSON: 1, CASE WHEN l > 5 THEN j END) | true null null",
        "NULL IN (l) | null null null",
    })
    void lists(final String condition, final String expected) {
        assertThat(answers(condition)).as(condition).isEqualTo(expected);
    }

    /// A subquery as a list: NULL for a NULL, and for a value not found beside a NULL; false for every operand when the
    /// subquery has no row.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "l IN (SELECT l FROM t WHERE id = 0) | 0",
        "l NOT IN (SELECT l FROM t WHERE id = 0) | 1",
        "l IN (SELECT l FROM t WHERE id != 1) | 0",
        "l NOT IN (SELECT l FROM t WHERE id != 1) | ",
        "l IN (SELECT l FROM t WHERE id > 5) | ",
        "l NOT IN (SELECT l FROM t WHERE id > 5) | 0 1 2",
        "(l IN (SELECT l FROM t WHERE id = 0)) IS NULL | 2",
        "(l IN (SELECT l FROM t WHERE id != 1)) IS NULL | 1 2",
        "(l IN (SELECT l FROM t WHERE id > 5)) IS NULL | ",
        "(d IN (SELECT d FROM t WHERE id != 1)) IS NULL | 1 2",
        "(v IN (SELECT v FROM t WHERE id != 1)) IS NULL | 1 2",
        "(u IN (SELECT u FROM t WHERE id != 1)) IS NULL | 1 2",
        "(j IN (SELECT j FROM t WHERE id != 1)) IS NULL | 1 2",
        "j IN (SELECT j FROM t WHERE id != 1) | 0",
        "j NOT IN (SELECT j FROM t WHERE id = 0) | 1",
    })
    void subqueries(final String condition, final String expected) {
        assertThat(rows(condition)).as(condition).isEqualTo(expected == null ? "" : expected);
    }

    /// LIKE and ILIKE are NULL for a NULL on either side, and an empty pattern matches the empty text, whether the
    /// pattern is a constant or each row's.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "v LIKE 'a' | true false null",
        "v NOT LIKE 'a' | false true null",
        "v LIKE NULL | null null null",
        "v ILIKE NULL | null null null",
        "v LIKE v | true true null",
        "'a' LIKE v | true false null",
        "v LIKE '' | false false null",
        "replace(v, 'a', '') LIKE '' | true false null",
        "replace(v, 'a', '') ILIKE replace(v, 'a', '') | true true null",
        "v LIKE replace(v, 'a', '') | false true null",
    })
    void like(final String condition, final String expected) {
        assertThat(answers(condition)).as(condition).isEqualTo(expected);
    }

    /// IS DISTINCT FROM reads its operands as `=` does: a text as a number, an instant
    /// or a UUID, a number as JSON, and one array's elements as the other's.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "l IS DISTINCT FROM '1' | false true true",
        "l IS NOT DISTINCT FROM '1' | true false false",
        "l IS DISTINCT FROM 1.0 | false true true",
        "n IS DISTINCT FROM '2026-01-01' | false true true",
        "n IS NOT DISTINCT FROM '2026-01-01'::TIMESTAMP | true false false",
        "u IS DISTINCT FROM '10000000-0000-4000-8000-000000000000' | false true true",
        "a IS DISTINCT FROM ARRAY[1] | false true true",
        "j IS NOT DISTINCT FROM 1 | true false false",
        "s IS DISTINCT FROM 'a' | false true true",
        "NULL IS NOT DISTINCT FROM s | false false true",
        "NULL IS DISTINCT FROM NULL | false false false",
        "l BETWEEN SYMMETRIC 2.0 AND 1 | true true null",
        "n BETWEEN SYMMETRIC '2026-01-01T12:00:00' AND '2025-01-01' | true false null",
        "l BETWEEN 2.0 AND 1 | false false null",
    })
    void textsAreReadAsForEquality(final String condition, final String expected) {
        assertThat(answers(condition)).as(condition).isEqualTo(expected);
    }

    /// JSON values of unlike kinds have no order: every ordering of them is false, and they are distinct.
    @Test
    void jsonValuesWithoutAnOrder() {
        for (final String operator : List.of("<", "<=", ">", ">=")) {
            assertThat(answers("j " + operator + " JSON: \"x\"")).as(operator).isEqualTo("false false null");
        }
        assertThat(answers("j BETWEEN JSON: \"x\" AND JSON: 2")).isEqualTo("false false null");
        assertThat(answers("j IS DISTINCT FROM JSON: \"x\"")).isEqualTo("true true true");
    }

    private static String and(final String a, final String b) {
        if ("false".equals(a) || "false".equals(b)) {
            return "false";
        }
        return "null".equals(a) ? a : b;
    }

    private static String or(final String a, final String b) {
        if ("true".equals(a) || "true".equals(b)) {
            return "true";
        }
        return "null".equals(a) ? a : b;
    }

    private static String answers(final String condition) {
        final CdbResult result = cdb.run("SELECT " + condition + " FROM t ORDER BY id");
        assertThat(result.rowCount()).isEqualTo(ROWS);
        return text(result, 0, 0) + ' ' + text(result, 1, 0) + ' ' + text(result, 2, 0);
    }

    private static void comparesTwoColumns(final String column, final String operator) {
        final CdbResult result = cdb.run(("SELECT a.id, b.id, a.%1$s " + operator
                + " b.%1$s FROM t a CROSS JOIN t b").formatted(column));
        assertThat(result.rowCount()).isEqualTo(ROWS * ROWS);
        for (int i = 0; i < result.rowCount(); i++) {
            final long x = result.getLong(i, 0);
            final long y = result.getLong(i, 1);
            assertThat(text(result, i, 2)).as("%s: %d %s %d", column, x, operator, y)
                    .isEqualTo(holds(operator, x, y));
        }
    }

    /// The answer for the rows `x` and `y`, whose values are in the order of the rows but for the last, which is NULL.
    private static String holds(final String operator, final long x, final long y) {
        final boolean unknown = x == ROWS - 1 || y == ROWS - 1;
        return switch (operator) {
            case "IS DISTINCT FROM" -> Boolean.toString(x != y);
            case "IS NOT DISTINCT FROM" -> Boolean.toString(x == y);
            case "=" -> unknown ? "null" : Boolean.toString(x == y);
            case "!=" -> unknown ? "null" : Boolean.toString(x != y);
            case "<" -> unknown ? "null" : Boolean.toString(x < y);
            case "<=" -> unknown ? "null" : Boolean.toString(x <= y);
            case ">" -> unknown ? "null" : Boolean.toString(x > y);
            default -> unknown ? "null" : Boolean.toString(x >= y);
        };
    }

    private static String rows(final String condition) {
        final CdbResult result = cdb.run("SELECT id FROM t WHERE " + condition + " ORDER BY id");
        final StringBuilder ids = new StringBuilder();
        for (int i = 0; i < result.rowCount(); i++) {
            ids.append(i == 0 ? "" : " ").append(result.getLong(i, 0));
        }
        return ids.toString();
    }

    private static String text(final CdbResult result, final int row, final int column) {
        return result.isNull(row, column) ? "null" : Boolean.toString(result.getBoolean(row, column));
    }
}
