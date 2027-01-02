package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// PostgreSQL's names of types, in the four places a statement writes one.
class TypeNamesTest {

    @TempDir
    private Path root;

    /// Each name is a column's type in CREATE TABLE and ALTER TABLE, and a cast's in both forms.
    @ParameterizedTest
    @CsvSource({"BIGINT, LONG", "smallint, LONG", "INT2, LONG", "INT4, LONG", "INT8, LONG", "INTEGER, LONG",
        "TEXT, VARCHAR", "FLOAT4, DOUBLE", "REAL, DOUBLE", "VARCHAR, VARCHAR", "CHARACTER VARYING, VARCHAR",
        "TIMESTAMP WITHOUT TIME ZONE, TIMESTAMP"})
    void namesATypeEverywhere(final String name, final String type) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (a " + name + ", b LONG)");
            cdb.run("ALTER TABLE t ADD COLUMN c " + name);
            final CdbResult columns = cdb.run("SHOW COLUMNS FROM t");
            assertThat(columns.getText(0, 1)).isEqualTo(type);
            assertThat(columns.getText(2, 1)).isEqualTo(type);
            for (final String cast : new String[] {"CAST(NULL AS " + name + ")", "NULL::" + name}) {
                assertThat(cdb.run("SELECT " + cast).type(0).toString()).as(cast).isEqualTo(type);
            }
        }
    }

    /// A length is refused by both names of a VARCHAR, with what to write instead.
    @ParameterizedTest
    @ValueSource(strings = {"CREATE TABLE u (a VARCHAR(10))", "CREATE TABLE u (a CHARACTER VARYING(10))",
        "ALTER TABLE t ADD COLUMN c varchar(10)", "SELECT CAST('a' AS VARCHAR(10))", "SELECT 'a'::VARCHAR(10)",
        "SELECT 'a'::character varying(10)"})
    void aLengthIsRefused(final String sql) {
        try (final Cdb cdb = Cdb.open(root)) {
            cdb.run("CREATE TABLE t (a LONG)");
            assertThatThrownBy(() -> cdb.run(sql)).isInstanceOf(CdbException.class)
                    .hasMessage("cannot limit the length of a VARCHAR; leave the length out [position="
                            + sql.indexOf("(10)") + ']');
        }
    }

    /// CHARACTER alone, a fixed length in PostgreSQL, is no type here.
    @Test
    void characterAloneIsNoType() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("CREATE TABLE u (a CHARACTER)")).isInstanceOf(CdbException.class)
                    .hasMessage("cannot map unsupported type [type=CHARACTER]");
        }
    }

    /// The functions of older views are no functions of a statement.
    @ParameterizedTest
    @ValueSource(strings = {"wrapping_add(1, 2)", "wrapping_sub(1, 2)", "wrapping_mul(1, 2)", "wrapping_neg(1)",
        "truncating_cast(1.5)", "round_half_up(1.5)", "wrapping_dateadd('d', 1, now())",
        "wrapping_array_sum(ARRAY[1])", "wrapping_array_cum_sum(ARRAY[1])",
        "wrapping_dot_product(ARRAY[1], ARRAY[1])"})
    void functionsOfOlderViewsHaveNoName(final String call) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("SELECT " + call)).isInstanceOf(CdbException.class)
                    .hasMessageContaining("unknown function [function=" + call.substring(0, call.indexOf('(')));
        }
    }

    /// Nor are the words the planner has for operators.
    @ParameterizedTest
    @ValueSource(strings = {"distinct_from(1, 2)", "NOT_DISTINCT_FROM(1, 2)", "between_symmetric(1, 2, 0)"})
    void operatorsAreNoFunctions(final String call) {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThatThrownBy(() -> cdb.run("SELECT " + call)).isInstanceOf(CdbException.class).hasMessage(
                    "cannot call unknown function [function=" + call.substring(0, call.indexOf('(')) + ", position=7]");
        }
    }

    /// A number with its digits in groups is the number, and a broken exponent is refused.
    @Test
    void numbersOfAStatement() {
        try (final Cdb cdb = Cdb.open(root)) {
            assertThat(cdb.run("SELECT 1_000 + 1").getLong(0, 0)).isEqualTo(1001L);
            assertThatThrownBy(() -> cdb.run("SELECT 1e")).isInstanceOf(CdbException.class)
                    .hasMessageContaining("invalid number [number=1e");
        }
    }
}
