package dev.marregui.cdb;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A constant that is no UUID, array or BINARY fails the statement that casts it to one. NULL equals NULL here, so read
/// as NULL it would match every row without a value.
class UnreadableConstantTest {

    private Cdb cdb;

    /// One row without values, and one with a value of each type.
    @BeforeEach
    void open(@TempDir final Path root) {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (ts TIMESTAMP, s VARCHAR, u UUID, d DOUBLE[], l LONG[], b BINARY) TIMESTAMP(ts)"
                + " PARTITION BY DAY");
        cdb.run("INSERT INTO t VALUES (0, 'typo', NULL, NULL, NULL, NULL), (1, 'typo',"
                + " '11111111-1111-1111-1111-111111111111', ARRAY[1.5], ARRAY[1], '\\x01'::BINARY)");
    }

    /// Closes the database.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// Every statement is refused with the type and the text in its message, and no row changes.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "u | UUID     | typo", "u | UUID     | ", "d | DOUBLE[] | [1.0, x]", "d | DOUBLE[] | 1.0",
            "l | LONG[]   | [1.5]", "b | BINARY   | dead", "b | BINARY   | \\xabc", "b | BYTEA    | \\xag"})
    void isRefused(final String column, final String type, final String written) {
        final String text = written == null ? "" : written;
        final String cast = '\'' + text + "'::" + type;
        for (final String sql : new String[] {
                "DELETE FROM t WHERE " + column + " = " + cast,
                "UPDATE t SET s = 'hit' WHERE " + column + " = " + cast,
                "UPDATE t SET " + column + " = " + cast,
                "INSERT INTO t (ts, " + column + ") VALUES (2, " + cast + ')',
                "SELECT count() FROM t WHERE " + column + " = CAST('" + text + "' AS " + type + ')',
                "SELECT '" + text + "'::VARCHAR::" + type,
                "DELETE FROM t WHERE " + column + " = '" + text + "'::SYMBOL::" + type,
                "SELECT coalesce(" + column + ", " + cast + ") FROM t"}) {
            assertThatThrownBy(() -> cdb.run(sql)).as(sql).isInstanceOf(CdbException.class)
                    .hasMessageContaining("cannot read text as " + type.replace("BYTEA", "BINARY") + " [text=" + text
                            + ']');
        }
        assertThat(cdb.run("SELECT count() FROM t WHERE s = 'typo' AND (u IS NULL) = (b IS NULL)").getLong(0, 0))
                .isEqualTo(2L);
        assertThat(cdb.run("SELECT count() FROM t WHERE " + column + " IS NULL").getLong(0, 0)).isEqualTo(1L);
    }

    /// A JSON constant that is no array of numbers is refused too; JSON null writes NULL, and a number a LONG cannot
    /// hold is a NULL element.
    @Test
    void aJsonConstantIsReadAsJson() {
        assertThatThrownBy(() -> cdb.run("DELETE FROM t WHERE d = (JSON: {\"a\": 1})::DOUBLE[]"))
                .isInstanceOf(CdbException.class).hasMessageContaining("cannot read text as DOUBLE[]");
        for (final String value : new String[] {"{\"a\": 1}", "[1, \"2\"]", "[[1, 2]]", "7"}) {
            assertThatThrownBy(() -> cdb.run("DELETE FROM t WHERE l = '" + value + "'::JSON::LONG[]")).as(value)
                    .isInstanceOf(CdbException.class).hasMessageContaining("cannot read text as LONG[]");
        }
        assertThat(cdb.run("SELECT count() FROM t").getLong(0, 0)).isEqualTo(2L);
        for (final String value : new String[] {"(JSON: null)", "'null'::JSON", "' null '"}) {
            assertThat(cdb.run("SELECT " + value + "::DOUBLE[]").isNull(0, 0)).as(value).isTrue();
        }
        assertThat(cdb.run("SELECT '[1, 2.5]'::JSON::LONG[]::VARCHAR").getText(0, 0)).isEqualTo("[1,null]");
        assertThat(cdb.run("SELECT (JSON: [1, 2.5])::LONG[]::VARCHAR").getText(0, 0)).isEqualTo("[1,null]");
    }

    /// The text of a row, and a text the statement computes, still become NULL.
    @ParameterizedTest
    @ValueSource(strings = {"UUID", "DOUBLE[]", "LONG[]", "BINARY"})
    void aComputedTextIsNull(final String type) {
        final CdbResult rows = cdb.run("SELECT s::" + type + ", lower('TYPO')::" + type + " FROM t");
        assertThat(rows.rowCount()).isEqualTo(2);
        for (int row = 0; row < 2; row++) {
            assertThat(rows.isNull(row, 0)).isTrue();
            assertThat(rows.isNull(row, 1)).isTrue();
        }
        assertThat(cdb.run("SELECT NULL::" + type).isNull(0, 0)).isTrue();
    }

    /// A readable constant keeps its value through casts to text types.
    @Test
    void aReadableConstantPassesThroughTextTypes() {
        final String uuid = "11111111-1111-1111-1111-111111111111";
        assertThat(cdb.run("SELECT '" + uuid + "'::UUID::VARCHAR::SYMBOL::UUID").getUuid(0, 0)).hasToString(uuid);
        assertThat(cdb.run("SELECT '\\x01ff'::SYMBOL::BINARY::VARCHAR::BINARY").getBinary(0, 0)).containsExactly(1, -1);
        assertThat(cdb.run("SELECT '[1.5]'::JSON::VARCHAR::DOUBLE[]::VARCHAR").getText(0, 0)).isEqualTo("[1.5]");
    }

    /// The message holds the start of a long constant, not all of it.
    @Test
    void aLongConstantIsCutInTheMessage() {
        assertThatThrownBy(() -> cdb.run("SELECT '" + "z".repeat(100_000) + "'::BINARY"))
                .isInstanceOf(CdbException.class).hasMessageContaining("[text=" + "z".repeat(64) + "...]");
    }
}
